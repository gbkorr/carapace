#!/usr/bin/env bash
# Host test of the drives' proot side (--ratbox-block, native/ext/block.c; M9
# W28) on the files the app's own code writes: builds proot for the build
# machine (as usb-host-test.sh does), runs the host's programs under it (-r /)
# against a fake control server that plays the app's part, and checks what a
# guest program sees:
#
#   - /dev/sda, /dev/sda1, /dev/mmcblk0p1: listed, block devices with Linux's
#     numbers (stat, lstat, newfstatat, statx), /dev/disk/by-uuid links;
#   - /sys/block (bound whole) and lsblk: names, sizes, removable, labels,
#     uuids, file system types from udev's properties (libudev reading the
#     uevent files), mount points from the mount table, free space through the
#     /media link;
#   - /proc/self/mountinfo: the drives' lines (/dev/sda1 on /media/rat/...),
#     the /storage bind hidden; findmnt;
#   - open() of a node: fake root or group disk only; the descriptor the app
#     hands over (here a disk image), read by dd, fdisk -l and blkid; the
#     block ioctls (blockdev --getsize64, --getss, BLKGETSIZE, HDIO_GETGEO);
#     the app's refusals as errno (busy → EBUSY);
#   - the storage-access notice: an EACCES below Android's /storage reported
#     to the app (privacy.report_refusal {bridge: storage}) once per 10 s,
#     nothing for the never-listable /storage itself.
#   - udisks and GVfs (if the host has gvfs-udisks2-volume-monitor and udisksctl):
#     ratbox-shimd's UDisks2 (ratbox-guest) on a private system bus, fed by the fake
#     server's storage.watch; udisksctl status and gio mount -l under proot: the
#     drives, their volumes and mounts at /media/<user>/..., can_eject (what
#     Thunar's side pane shows).
#
# Each guest check runs without and with --ratbox-onestop (the app's).
#
#   RATBOX_DRIVE_TREE_OUT=DIR ./gradlew :app:testDebugUnitTest --tests '*VolumesTest.writesTheTree'
#   DRIVE_TREE=DIR native/test/block-host-test.sh          # build + test
#   KEEP=1 DRIVE_TREE=DIR native/test/block-host-test.sh   # keep the scratch dir
#   PROOT=… PROOT_LOADER=… DRIVE_TREE=DIR native/test/block-host-test.sh   # reuse a host build
#
# DRIVE_TREE: what VolumesTest leaves (sysfs/, dev/, block/mounts,
# rootfs/media/rat, drives.json): the owner's exFAT drive "USB DISK" (76E8-CACF) as
# sda/sda1, mounted at /media/rat/USB DISK1 (the user has a folder "USB DISK"),
# and Android's virtual disk as mmcblk0p1 at /media/rat/0A51-1F0C.
#
# Needs: gcc, make, talloc (headers + lib), python3, util-linux (lsblk,
# findmnt, blockdev, blkid, fdisk, sfdisk), mkfs.vfat; for the last step dbus-daemon,
# python3-gi, udisks2 (udisksctl), gvfs-daemons. See native/README.md →
# Drives.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
T=${DRIVE_TREE:?set DRIVE_TREE to the files VolumesTest writes (RATBOX_DRIVE_TREE_OUT)}
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-block-test.XXXXXX")
[ -n "${KEEP:-}" ] || trap 'kill $SERVER 2>/dev/null || true; chmod -R u+rwX "$W" 2>/dev/null; rm -rf "$W"' EXIT

if [ -z "${PROOT:-}" ]; then
    echo "==> building proot for the host in $W/build"
    mkdir -p "$W/build/proot"
    git -C "$NATIVE/proot" archive --format=tar HEAD | tar -x -C "$W/build/proot"
    for p in "$NATIVE"/patches/proot/*.patch; do patch -d "$W/build/proot" -p1 --batch --forward -s < "$p"; done
    cp -r "$NATIVE/ext" "$W/build/proot/src/ext"
    make -C "$W/build/proot/src" -j"$(nproc)" -s GIT=false HAS_LOADER_32BIT= \
        CFLAGS="-O2 -fno-jump-tables -fno-asynchronous-unwind-tables -fno-unwind-tables" \
        proot loader/loader > "$W/build.log" 2>&1 || { tail -30 "$W/build.log"; exit 1; }
    PROOT=$W/build/proot/src/proot
    export PROOT_LOADER=$W/build/proot/src/loader/loader
fi
export PROOT_TMP_DIR=$W/ptmp
mkdir -p "$PROOT_TMP_DIR/ratbox-dev" "$W/block" "$W/storage/76E8-CACF/Photos" "$W/storage/0A51-1F0C" "$W/storage/emulated/0" "$W/media"

# --- the app's files ----------------------------------------------------------
cp -a "$T/dev/." "$PROOT_TMP_DIR/ratbox-dev/"          # VolumeBridge writes them into proot's /dev skeleton
cp "$T/block/mounts" "$W/block/mounts"
cp "$T/drives.json" "$W/drives.json"           # what storage.volumes sends (VolumesTest: Volumes.toMap)
cp -a "$T/rootfs/media/." "$W/media/"
echo hello > "$W/storage/76E8-CACF/Photos/a.txt"
mkdir "$W/storage/76E8-CACF/locked"; chmod 000 "$W/storage/76E8-CACF/locked"
chmod 311 "$W/storage"                                 # as Android's /storage for an app: entries open by name, no listing

# A disk image for the raw access: an MBR with one FAT partition at 2048.
truncate -s 64M "$W/disk.img"
printf 'label: dos\nstart=2048, type=c\n' | sfdisk -q "$W/disk.img" > /dev/null
truncate -s $((63 * 1024 * 1024)) "$W/part.img"
mkfs.vfat -n RATBOXTEST -i 12345678 "$W/part.img" > /dev/null
dd if="$W/part.img" of="$W/disk.img" bs=512 seek=2048 conv=notrunc status=none

cat > "$W/server.py" <<'EOF'
import json, os, socket, sys
path, log_path, disk, drives_json = sys.argv[1:5]
log = open(log_path, "a", buffering=1)
def drives(): return json.load(open(drives_json))   # re-read: the GVfs step rewrites it
size = os.path.getsize(disk)
srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); srv.bind(path); srv.listen(8)
def reply(c, r, fds=()):
    data = (json.dumps(r, separators=(",", ":")) + "\n").encode()
    if fds: socket.send_fds(c, [data[:1]], list(fds)); c.sendall(data[1:])
    else: c.sendall(data)
import threading
def serve(c):    # one thread per connection: ratbox-shimd keeps its watch open
    f = c.makefile("rb")
    try:
        for line in f:
            m = json.loads(line); r = {"id": m["id"]}
            if m["method"] == "hello": reply(c, dict(r, result={"protocol": 1, "modules": {"core": 1, "storage": 3, "privacy": 1}})); continue
            if m["method"] == "storage.watch": reply(c, dict(r, result={"sub": 1, "drives": drives()})); continue
            if m["method"] == "storage.volumes": reply(c, dict(r, result={"drives": drives(), "enabled": True, "permission": True})); continue
            p = m.get("params", {})
            if m["method"] == "privacy.report_refusal":
                log.write("refusal %s %s\n" % (p.get("bridge"), p.get("who"))); reply(c, dict(r, result={"cause": None})); continue
            log.write("open %s write=%s %s\n" % (p.get("name"), p.get("write"), p.get("program")))
            if p["name"] == "mmcblk0p1":
                reply(c, dict(r, error={"code": "busy", "message": "Android has it mounted"})); continue
            if p["name"] not in ("sda", "sda1"):
                reply(c, dict(r, error={"code": "not_found", "message": "no such drive"})); continue
            fd = os.open(disk, os.O_RDWR if p.get("write") else os.O_RDONLY)
            if p["name"] == "sda1":   # the partition: a view from sector 2048, as the app's offset does
                part = os.open(disk + ".p1", os.O_RDWR if p.get("write") else os.O_RDONLY); os.close(fd); fd = part
                reply(c, dict(r, result={"fd": 0, "size": os.path.getsize(disk + ".p1"), "start": 2048, "sector": 512}), [fd])
            else:
                reply(c, dict(r, result={"fd": 0, "size": size, "start": 0, "sector": 512}), [fd])
            os.close(fd)
    except (BrokenPipeError, ConnectionResetError):
        pass
    c.close()
while True:
    threading.Thread(target=serve, args=(srv.accept()[0],), daemon=True).start()
EOF
cp "$W/part.img" "$W/disk.img.p1"     # what the app's partition view reads
python3 "$W/server.py" "$W/control.sock" "$W/server.log" "$W/disk.img" "$W/drives.json" & SERVER=$!
for _ in $(seq 50); do [ -S "$W/control.sock" ] && break; sleep 0.1; done

cat > "$W/guest.sh" <<'EOF'
#!/bin/bash
# Runs inside proot. Prints "ok <what>" / "FAIL <what>: <why>".
W=$1
ok() { echo "ok $1"; }
fail() { echo "FAIL $1: $2"; FAILED=1; }
FAILED=0
check() { local what=$1 want=$2 got=$3; if [ "$got" = "$want" ]; then ok "$what"; else fail "$what" "want [$want] got [$got]"; fi; }

# /dev
check "ls /dev/sd*" "/dev/sda /dev/sda1" "$(echo /dev/sd*)"
check "stat /dev/sda1 (statx)" "block special file 8:1 660" "$(stat -c '%F %Hr:%Lr %a' /dev/sda1)"
check "stat /dev/mmcblk0p1" "block special file 179:1 660" "$(stat -c '%F %Hr:%Lr %a' /dev/mmcblk0p1)"
check "os.stat / os.lstat (newfstatat)" "True 8 0 True 179 1" "$(python3 -c '
import os, stat
a = os.stat("/dev/sda"); b = os.lstat("/dev/mmcblk0p1")
print(stat.S_ISBLK(a.st_mode), os.major(a.st_rdev), os.minor(a.st_rdev), stat.S_ISBLK(b.st_mode), os.major(b.st_rdev), os.minor(b.st_rdev))')"
check "test -b" "yes" "$([ -b /dev/sda1 ] && echo yes || echo no)"
check "/dev/disk/by-uuid" "../../sda1" "$(readlink /dev/disk/by-uuid/76E8-CACF)"
check "/dev/null untouched" "character special file" "$(stat -c '%F' /dev/null)"

# /sys and the mount table
check "ls /sys/block" "mmcblk0 sda" "$(ls /sys/block | tr '\n' ' ' | sed 's/ $//')"
check "/sys/class/block/sda1/partition" "1" "$(cat /sys/class/block/sda1/partition)"
grep -q '^[0-9]* [0-9]* 8:1 / /media/rat/USB\\040DISK1 rw,nosuid,nodev,relatime,uid=1000.* - exfat /dev/sda1 ' /proc/self/mountinfo \
    && ok "mountinfo: /dev/sda1" || fail "mountinfo: /dev/sda1" "$(grep -n media /proc/self/mountinfo)"
grep -q '/mnt/.storage' /proc/self/mountinfo && fail "mountinfo: the /storage bind hidden" "$(grep storage /proc/self/mountinfo)" || ok "mountinfo: the /storage bind hidden"
grep -q '^/dev/mmcblk0p1 /media/rat/0A51-1F0C vfat ' /proc/mounts && ok "/proc/mounts" || fail "/proc/mounts" "$(cat /proc/mounts)"
check "findmnt" "/dev/sda1 exfat" "$(findmnt -n -o SOURCE,FSTYPE '/media/rat/USB DISK1')"

# lsblk
lsblk -J -b -o NAME,MAJ:MIN,RM,SIZE,RO,TYPE,FSTYPE,LABEL,UUID,MOUNTPOINTS,FSAVAIL > "$W/lsblk.json" 2> "$W/lsblk.err" || true
python3 - "$W/lsblk.json" <<'PY' || FAILED=1
import json, sys
try: d = json.load(open(sys.argv[1]))["blockdevices"]
except Exception as e: print("FAIL lsblk: no JSON (%s): %s" % (e, open(sys.argv[1]).read()[:400])); sys.exit(1)
by = {b["name"]: b for b in d}
bad = []
def want(name, **kv):
    b = by.get(name) or next((c for p in d for c in p.get("children", []) if c["name"] == name), None)
    if b is None: bad.append("%s missing" % name); return
    for k, v in kv.items():
        if b.get(k) != v: bad.append("%s.%s=%r, want %r" % (name, k, b.get(k), v))
want("sda", **{"maj:min": "8:0", "rm": True, "size": 125829120000, "type": "disk"})
want("sda1", **{"maj:min": "8:1", "type": "part", "fstype": "exfat", "label": "USB DISK", "uuid": "76E8-CACF",
                "mountpoints": ["/media/rat/USB DISK1"], "size": 125800000000})
want("mmcblk0p1", **{"maj:min": "179:1", "fstype": "vfat", "mountpoints": ["/media/rat/0A51-1F0C"]})
sda1 = next(c for c in by["sda"].get("children", []) if c["name"] == "sda1") if "sda" in by else {}
if not sda1.get("fsavail"): bad.append("sda1 has no FSAVAIL (statfs through the /media link)")
print("FAIL lsblk: " + "; ".join(bad) if bad else "ok lsblk (names, sizes, RM, FSTYPE, LABEL, UUID, MOUNTPOINTS, FSAVAIL)")
sys.exit(1 if bad else 0)
PY
[ -s "$W/lsblk.err" ] && fail "lsblk stderr" "$(cat "$W/lsblk.err")"
check "lsblk -f (text)" "USB DISK" "$(lsblk -n -o LABEL /dev/sda1 2>&1)"
check "the files through /media" "hello" "$(cat '/media/rat/USB DISK1/Photos/a.txt')"

# open() of a node
check "dd of the disk" "55aa" "$(dd if=/dev/sda bs=512 count=1 status=none | od -An -tx1 -j510 -N2 | tr -d ' ')"
check "blockdev --getsize64" "67108864" "$(blockdev --getsize64 /dev/sda 2>&1)"
check "blockdev --getss" "512" "$(blockdev --getss /dev/sda 2>&1)"
check "blockdev --getsz (BLKGETSIZE64)" "131072" "$(blockdev --getsz /dev/sda 2>&1)"
check "HDIO_GETGEO start" "2048" "$(python3 -c '
import fcntl, struct
with open("/dev/sda1", "rb") as f: print(struct.unpack("BBHL", fcntl.ioctl(f, 0x0301, bytes(16)))[3])')"
check "BLKGETSIZE (512-byte sectors)" "129024" "$(python3 -c '
import fcntl, struct
with open("/dev/sda1", "rb") as f: print(struct.unpack("L", fcntl.ioctl(f, 0x1260, bytes(8)))[0])')"
fdisk -l /dev/sda 2>&1 | grep -q '^/dev/sda1 *2048 .* c W95 FAT32 (LBA)' && ok "fdisk -l /dev/sda" || fail "fdisk -l" "$(fdisk -l /dev/sda 2>&1)"
check "blkid -p /dev/sda1" "RATBOXTEST vfat" "$(blkid -p -o value -s LABEL -s TYPE /dev/sda1 2>&1 | tr '\n' ' ' | sed 's/ $//')"
check "write through the node" "written" "$(printf written | dd of=/dev/sda1 bs=512 seek=100 conv=notrunc status=none && dd if=/dev/sda1 bs=1 skip=51200 count=7 status=none)"
check "an ioctl on another fd untouched" "Inappropriate ioctl for device" "$(python3 -c '
import fcntl, os
try: fcntl.ioctl(os.open("/etc/hostname", os.O_RDONLY), 0x80081272, bytes(8))
except OSError as e: print(e.strerror)')"
check "busy (Android has it mounted)" "Device or resource busy" "$(python3 -c '
try: open("/dev/mmcblk0p1", "rb")
except OSError as e: print(e.strerror)')"
check "not root, not in group disk" "Permission denied" "$(setpriv --reuid=1000 --regid=1000 --clear-groups python3 -c '
try: open("/dev/sda", "rb")
except OSError as e: print(e.strerror)' 2>&1)"
check "O_PATH keeps the placeholder" "ok" "$(python3 -c '
import os; os.close(os.open("/dev/sda", os.O_PATH)); print("ok")')"
exit $FAILED
EOF
chmod +x "$W/guest.sh"

cat > "$W/notice.sh" <<'EOF'
#!/bin/bash
# The storage-access notice: run inside proot, prints what it did. As the
# desktop user: fake root (-0) gets past permissions as root does.
u() { setpriv --reuid=1000 --regid=1000 --clear-groups "$@"; }
u ls /mnt/.storage > /dev/null 2>&1; echo "listed /mnt/.storage: $? (no report: never listable)"
sleep 0.5
u ls '/media/rat/USB DISK1/locked' > /dev/null 2>&1; echo "listed locked: $? (reported)"
u ls '/media/rat/USB DISK1/locked' > /dev/null 2>&1; echo "again: $? (not reported: within 10 s)"
u cat '/media/rat/USB DISK1/Photos/a.txt' > /dev/null; echo "readable: $?"
EOF
chmod +x "$W/notice.sh"

status=0
for ONESTOP in "" --ratbox-onestop; do
    echo "==> guest checks ${ONESTOP:-without --ratbox-onestop}"
    : > "$W/server.log"
    run() { "$PROOT" -0 --ratbox-ids --ratbox-proc --ratbox-dev $ONESTOP --ratbox-sys="$T/sysfs" \
        --ratbox-block="$W/block:$W/control.sock:$W/storage" -b "$W/storage:/mnt/.storage" -b "$W/media:/media" -r / "$@"; }
    out=$(run "$W/guest.sh" "$W" 2>&1) || status=1
    echo "$out" | sed 's/^/    /'
    echo "$out" | grep -q FAIL && status=1
    grep -q '^open sda write=False' "$W/server.log" && echo "    ok the app was asked (storage.block_open)" || { echo "    FAIL no request: $(cat "$W/server.log")"; status=1; }

    : > "$W/server.log"
    run "$W/notice.sh" 2>&1 | sed 's/^/    /'
    sleep 0.5
    n=$(grep -c '^refusal storage ls' "$W/server.log" || true)
    [ "$n" = 1 ] && echo "    ok storage notice: one report (rate-limited), none for /mnt/.storage itself" \
        || { echo "    FAIL storage notice: $n reports: $(cat "$W/server.log")"; status=1; }
done
# --- udisks and GVfs: ratbox-shimd's UDisks2 on a private system bus, GVfs's udisks2 volume
# monitor on a session bus, both under proot (the monitor matches /proc/self/mountinfo's
# /dev/sda1 to the udisks block object by stat()ing the node: S_ISBLK and st_rdev).
if [ -x /usr/libexec/gvfs-udisks2-volume-monitor ] && command -v udisksctl > /dev/null && command -v dbus-run-session > /dev/null; then
    echo "==> udisksctl and gio mount -l (GVfs's udisks2 monitor) against ratbox-shimd's UDisks2"
    REPO=$(cd "$NATIVE/.." && pwd)
    # GVfs shows /media/<user>/... only for the user it runs as (g_get_user_name()): run this
    # step as the host's user (no -0), the tree's "rat" renamed to that user.
    U=$(id -un)
    mkdir -p "$W/media-gvfs" "$W/block-gvfs"
    cp -a "$W/media/rat" "$W/media-gvfs/$U"
    sed "s|/media/rat/|/media/$U/|" "$W/block/mounts" > "$W/block-gvfs/mounts"
    sed "s|/media/rat/|/media/$U/|g" "$T/drives.json" > "$W/drives.json"
    cat > "$W/gvfs.sh" <<EOF
#!/bin/bash
printf '<busconfig><type>system</type><listen>unix:path=$W/sysbus</listen><policy context="default"><allow send_destination="*"/><allow receive_sender="*"/><allow own="*"/></policy></busconfig>' > $W/sysbus.conf
dbus-daemon --config-file=$W/sysbus.conf --fork --print-pid > $W/sysbus.pid
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=$W/sysbus RATBOX_CONTROL_SOCKET=$W/control.sock
python3 -B -c "import sys; sys.path[:0] = ['$REPO/guest/packages/ratbox-guest/pkg/usr/lib/ratbox/python', '$REPO/guest/packages/ratboxctl/pkg/usr/lib/python3/dist-packages']
import ratbox_guest.shims as s; s.READY_FILE = '$W/shimd.ready'; d = s.Daemon(); d.load_modules(['udisks2']); d.run()" 2> $W/shimd.log &
SHIMD=\$!
for _ in \$(seq 100); do [ -e $W/shimd.ready ] && break; sleep 0.1; done
udisksctl status
echo ---
export XDG_RUNTIME_DIR=$W/xdg; mkdir -p -m 700 \$XDG_RUNTIME_DIR
timeout 60 dbus-run-session -- sh -c 'gio mount -l -i' 2> $W/gio.err
kill \$SHIMD \$(cat $W/sysbus.pid) 2> /dev/null
EOF
    chmod +x "$W/gvfs.sh"
    out=$("$PROOT" --ratbox-proc --ratbox-dev --ratbox-onestop --ratbox-sys="$T/sysfs" \
        --ratbox-block="$W/block-gvfs:$W/control.sock:$W/storage" -b "$W/storage:/mnt/.storage" -b "$W/media-gvfs:/media" -r / "$W/gvfs.sh" 2>&1) || true
    echo "$out" | sed 's/^/    /'
    for want in "Virtual SD card *.*mmcblk0" "Drive(.): .*" "Volume(.): USB DISK" \
                "Mount(.): USB DISK -> file:///media/$U/USB%20DISK1" "can_eject=1" "Mount(.): 536 MB Volume -> file:///media/$U/0A51-1F0C"; do
        echo "$out" | grep -q -- "$want" && echo "    ok $want" || { echo "    FAIL $want"; status=1; }
    done
else
    echo "==> skipped udisks/GVfs (needs gvfs-udisks2-volume-monitor, udisksctl, dbus-run-session)"
fi
[ $status = 0 ] && echo "PASS" || echo "FAILED"
exit $status
