#!/usr/bin/env bash
# Host test of the USB device layer (--ratbox-usb, native/ext/usb.c) and the
# /sys/bus binding (--ratbox-sys): builds proot for the build machine
# (x86_64 or arm64 Linux, host gcc and talloc), runs the host's own programs
# under it (-r /) against a fake control server that hands over a memfd in
# place of a usbfs fd, and checks what a guest process sees. No phone needed.
#
#   native/test/usb-host-test.sh            # build + test
#   KEEP=1 native/test/usb-host-test.sh     # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/usb-host-test.sh   # reuse a host build
#
# Needs: gcc, make, talloc (headers + lib), python3; lsusb (usbutils) for the
# libusb checks, which are skipped without it. See native/README.md → USB.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-usb-test.XXXXXX")
[ -n "${KEEP:-}" ] || trap 'rm -rf "$W"' EXIT

if [ -z "${PROOT:-}" ]; then
    echo "==> building proot for the host in $W/build"
    mkdir -p "$W/build/proot"
    git -C "$NATIVE/proot" archive --format=tar HEAD | tar -x -C "$W/build/proot"
    for p in "$NATIVE"/patches/proot/*.patch; do patch -d "$W/build/proot" -p1 --batch --forward -s < "$p"; done
    cp -r "$NATIVE/ext" "$W/build/proot/src/ext"
    # The host loader needs no unwind tables / jump tables (relocations at -Ttext).
    make -C "$W/build/proot/src" -j"$(nproc)" -s GIT=false HAS_LOADER_32BIT= \
        CFLAGS="-O2 -fno-jump-tables -fno-asynchronous-unwind-tables -fno-unwind-tables" \
        proot loader/loader > "$W/build.log" 2>&1 || { tail -30 "$W/build.log"; exit 1; }
    PROOT=$W/build/proot/src/proot
    export PROOT_LOADER=$W/build/proot/src/loader/loader
fi
export PROOT_TMP_DIR=$W/ptmp
mkdir -p "$PROOT_TMP_DIR"

# --- fixtures: placeholders, a kernel-format sysfs tree, the fake server ------
# The descriptors of a Moto G Power (MTP + adb), as the kernel shows them.
DESC=1201000200000040b822762e10050102030109023e0002010480fa0904000003ffff00050705810200020007050102000200070582031c00060904010002ff4201060705020200020007058302000200
mkdir -p "$W/usb/001" "$W/sysfs/bus/usb/devices" "$W/sysfs/class"
for d in 003 007 009; do : > "$W/usb/001/$d"; chmod 0660 "$W/usb/001/$d"; done
python3 - "$W/sysfs/bus/usb/devices" "$DESC" <<'EOF'
import os, sys
root, desc = sys.argv[1], bytes.fromhex(sys.argv[2])
def dev(name, attrs, desc):
    d = os.path.join(root, name); os.makedirs(d)
    for k, v in attrs.items(): open(os.path.join(d, k), "w").write(v + "\n")
    open(os.path.join(d, "descriptors"), "wb").write(desc)
    os.symlink("../../../../bus/usb", os.path.join(d, "subsystem"))
hub = bytes.fromhex("12010002090001406b1d020010050302010109021900010100e0000904000001090000000705810304000c")
dev("usb1", {"busnum": "1", "devnum": "1", "devpath": "0", "speed": "480", "idVendor": "1d6b", "idProduct": "0002",
     "bDeviceClass": "09", "bConfigurationValue": "1", "bNumConfigurations": "1", "maxchild": "1",
     "manufacturer": "Linux 5.10 xhci-hcd", "product": "xHCI Host Controller",
     "uevent": "MAJOR=189\nMINOR=0\nDEVNAME=bus/usb/001/001\nDEVTYPE=usb_device\nDRIVER=usb\nPRODUCT=1d6b/2/510\nTYPE=9/0/1\nBUSNUM=001\nDEVNUM=001"}, hub)
dev("1-3", {"busnum": "1", "devnum": "3", "devpath": "3", "speed": "480", "idVendor": "22b8", "idProduct": "2e76",
     "bDeviceClass": "00", "bConfigurationValue": "1", "bNumConfigurations": "1", "maxchild": "0",
     "manufacturer": "motorola", "product": "moto g power 5G (XT2415V)", "serial": "TEST123",
     "uevent": "MAJOR=189\nMINOR=2\nDEVNAME=bus/usb/001/003\nDEVTYPE=usb_device\nDRIVER=usb\nPRODUCT=22b8/2e76/510\nTYPE=0/0/0\nBUSNUM=001\nDEVNUM=003"}, desc)
EOF

cat > "$W/server.py" <<'EOF'
import json, os, socket, sys
path, desc, log = sys.argv[1], bytes.fromhex(sys.argv[2]), open(sys.argv[3], "a")
s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); s.bind(path); s.listen(8)
while True:
    c, _ = s.accept(); f = c.makefile("rb")
    for line in f:
        m = json.loads(line); r = {"id": m["id"]}; fds = []
        if m["method"] == "hello": r["result"] = {"protocol": 1}
        elif m["method"] == "usb.open":
            p = m["params"]; log.write("open %03d/%03d %s\n" % (p["bus"], p["dev"], p.get("program"))); log.flush()
            if (p["bus"], p["dev"]) == (1, 3):
                fd = os.memfd_create("usbfs"); os.write(fd, desc); os.lseek(fd, 0, 0); fds = [fd]
                r["result"] = {"fd": 0}; r["fds"] = 1
            elif (p["bus"], p["dev"]) == (1, 9): r["error"] = {"code": "permission_denied", "message": "no"}
            else: r["error"] = {"code": "not_found", "message": "gone"}
        data = (json.dumps(r, separators=(",", ":")) + "\n").encode()
        if fds: socket.send_fds(c, [data[:1]], fds); c.sendall(data[1:]); [os.close(x) for x in fds]
        else: c.sendall(data)
    c.close()
EOF
python3 "$W/server.py" "$W/control.sock" "$DESC" "$W/server.log" & SERVER=$!
trap 'kill $SERVER 2>/dev/null; [ -n "${KEEP:-}" ] || rm -rf "$W"' EXIT
for _ in $(seq 50); do [ -S "$W/control.sock" ] && break; sleep 0.1; done

cat > "$W/guest.py" <<'EOF'
import ctypes, errno, fcntl, os, socket, sys
fails = 0
def check(name, ok, detail=""):
    global fails
    print(("PASS " if ok else "FAIL ") + name + ("" if ok else "  " + str(detail)))
    fails += 0 if ok else 1
def err(f):
    try: f(); return 0
    except OSError as e: return e.errno
dev = "/dev/bus/usb/001/003"
fd = os.open(dev, os.O_RDWR)
data = os.read(fd, 18)
check("open hands over the app's fd (descriptors read)", data[:4] == bytes.fromhex("12010002"), data[:4].hex())
libc = ctypes.CDLL(None, use_errno=True)  # os.open always adds O_CLOEXEC
fd3 = libc.open(dev.encode(), os.O_RDWR)
check("no FD_CLOEXEC without O_CLOEXEC", fd3 >= 0 and not fcntl.fcntl(fd3, fcntl.F_GETFD) & fcntl.FD_CLOEXEC, fd3)
os.close(fd3)
fd2 = os.open(dev, os.O_RDWR | os.O_CLOEXEC)
check("FD_CLOEXEC with O_CLOEXEC", fcntl.fcntl(fd2, fcntl.F_GETFD) & fcntl.FD_CLOEXEC)
check("lowest free fd number", fd2 == fd + 1, (fd, fd2))
check("each open is its own description", os.lseek(fd2, 0, os.SEEK_CUR) == 0)
os.close(fd); os.close(fd2)
check("no permission on Android: EACCES", err(lambda: os.open("/dev/bus/usb/001/009", os.O_RDWR)) == errno.EACCES)
check("device gone: ENODEV", err(lambda: os.open("/dev/bus/usb/001/007", os.O_RDWR)) == errno.ENODEV)
check("no placeholder: ENOENT", err(lambda: os.open("/dev/bus/usb/001/005", os.O_RDWR)) == errno.ENOENT)
check("bus directory lists the placeholders", sorted(os.listdir("/dev/bus/usb/001")) == ["003", "007", "009"])
check("O_PATH opens the placeholder", err(lambda: os.close(os.open(dev, os.O_PATH))) == 0)
check("stat of a placeholder works", os.stat(dev).st_size == 0)
# udev monitor socket (NETLINK_KOBJECT_UEVENT = 15)
try:
    s = socket.socket(socket.AF_NETLINK, socket.SOCK_RAW | socket.SOCK_NONBLOCK | socket.SOCK_CLOEXEC, 15)
    s.bind((0, 2)); name = s.getsockname()
    check("uevent socket: bind and getsockname as netlink", name[0] == os.getpid(), name)
    check("uevent socket: nothing to read (EAGAIN)", err(lambda: s.recv(4096)) == errno.EAGAIN)
except OSError as e:
    check("uevent socket", False, e)
check("/sys/bus is listable", "usb" in os.listdir("/sys/bus"), os.listdir("/sys/bus"))
class StatFs(ctypes.Structure): _fields_ = [("f_type", ctypes.c_long), ("rest", ctypes.c_byte * 112)]
st = StatFs(); libc.statfs(b"/sys/bus/usb/devices/1-3", ctypes.byref(st))
check("statfs in the /sys tree: sysfs", st.f_type == 0x62656572, hex(st.f_type))
dfd = os.open("/sys/bus/usb/devices/1-3", os.O_PATH); st = StatFs(); libc.fstatfs(dfd, ctypes.byref(st))
check("fstatfs of an O_PATH fd in the tree: sysfs", st.f_type == 0x62656572, hex(st.f_type))
# Access as a user: mode 0660 root:plugdev.
pid = os.fork()
if pid == 0:
    os.setgroups([]); os.setgid(1000); os.setuid(1000)
    e = err(lambda: os.open(dev, os.O_RDWR))
    os._exit(0 if e == errno.EACCES else 1)
check("user not in plugdev: EACCES", os.waitpid(pid, 0)[1] == 0)
pid = os.fork()
if pid == 0:
    os.setgroups([46]); os.setgid(1000); os.setuid(1000)
    e = err(lambda: os.close(os.open(dev, os.O_RDWR)))
    os._exit(0 if e == 0 else 1)
check("user in plugdev: allowed", os.waitpid(pid, 0)[1] == 0)
# A program run by setpriv as a user isn't privileged (fake caps dropped at exec).
import subprocess
r = subprocess.run(["setpriv", "--reuid=65534", "--regid=65534", "--clear-groups", sys.executable, "-c",
                    "import os\ntry: os.open('%s', os.O_RDWR); print('allowed')\nexcept OSError as e: print(e.errno)" % dev],
                   capture_output=True, text=True)
check("setpriv to a user without plugdev: EACCES", r.stdout.strip() == str(errno.EACCES), r.stdout + r.stderr)
sys.exit(1 if fails else 0)
EOF

run() { "$PROOT" -0 --ratbox-ids --ratbox-dev --ratbox-sys="$W/sysfs" --ratbox-usb="$W/usb:$W/control.sock" -r / "$@"; }

echo "==> guest checks"
status=0
run python3 "$W/guest.py" || status=1
if grep -q "open 001/003 python3" "$W/server.log"; then echo "PASS request names bus, device and program"
else echo "FAIL request names bus, device and program: $(head -1 "$W/server.log")"; status=1; fi

if command -v lsusb > /dev/null; then
    echo "==> libusb (lsusb $(lsusb --version | awk '{print $NF}'))"
    out=$(run lsusb 2>&1 || true)
    if echo "$out" | grep -q "Bus 001 Device 003: ID 22b8:2e76" && echo "$out" | grep -q "Bus 001 Device 001: ID 1d6b:0002"; then
        echo "PASS lsusb lists the sysfs devices"; else echo "FAIL lsusb: $out"; status=1; fi
    out=$(run lsusb -v -d 22b8:2e76 2>&1 || true)
    if echo "$out" | grep -q "bInterfaceSubClass *66" && echo "$out" | grep -q "idVendor *0x22b8"; then
        echo "PASS lsusb -v opens the device and shows its descriptors"; else echo "FAIL lsusb -v: $(echo "$out" | head -5)"; status=1; fi
    out=$(run lsusb -t 2>&1 || true)
    if echo "$out" | grep -q "Port 003: Dev 003"; then echo "PASS lsusb -t"; else echo "FAIL lsusb -t: $out"; status=1; fi
else
    echo "SKIP libusb checks: no lsusb on this machine"
fi

# The app's own tree (M9 USB): UsbSysfsTreeTest leaves the tree UsbSysfsTree writes for the bug
# report's ESP32-S3 (bus 2, device 2, three interfaces) in $USB_TREE/sysfs when run with
# RATBOX_USB_TREE_OUT=$USB_TREE (android/README.md → USB). PYUSB_PYTHON: a python with pyusb.
if [ -n "${USB_TREE:-}" ] && command -v lsusb > /dev/null; then
    echo "==> libusb on the app's tree ($USB_TREE)"
    mkdir -p "$W/usb-tree/002"
    for d in 001 002; do : > "$W/usb-tree/002/$d"; chmod 0660 "$W/usb-tree/002/$d"; done
    run_tree() { "$PROOT" -0 --ratbox-ids --ratbox-dev --ratbox-sys="$USB_TREE/sysfs" --ratbox-usb="$W/usb-tree:$W/control.sock" -r / "$@"; }
    out=$(run_tree lsusb 2>&1 || true)
    if echo "$out" | grep -q "Bus 002 Device 002: ID 303a:1001" && echo "$out" | grep -q "Bus 002 Device 001: ID 1d6b:0002"; then
        echo "PASS lsusb lists the device and its root hub"; else echo "FAIL lsusb: $out"; status=1; fi
    out=$(run_tree lsusb -t 2>&1 || true)
    if echo "$out" | grep -q "Bus 002.Port 001: Dev 001, Class=root_hub" && echo "$out" | grep -q "Port 002: Dev 002, If 2, Class=Vendor Specific"; then
        echo "PASS lsusb -t: the root hub and three interfaces"; else echo "FAIL lsusb -t: $out"; status=1; fi
    py=${PYUSB_PYTHON:-python3}
    if "$py" -c "import usb.core" 2> /dev/null; then
        out=$(run_tree "$py" -c 'import usb.core; d = usb.core.find(idVendor=0x303a, idProduct=0x1001); print(d is not None and d.parent is not None and (d.bus, d.address, d.port_number, d.parent.address, d[0].bNumInterfaces))' 2>&1 || true)
        if [ "$out" = "(2, 2, 2, 1, 3)" ]; then echo "PASS pyusb find(): bus, address, port, parent, interfaces (no open)"
        else echo "FAIL pyusb find(): $out"; status=1; fi
    else
        echo "SKIP pyusb: no pyusb for $py (PYUSB_PYTHON=…)"
    fi
fi
[ "$status" = 0 ] && echo "==> all passed" || echo "==> FAILURES"
exit $status
