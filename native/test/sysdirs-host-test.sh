#!/usr/bin/env bash
# Host test of listable /sys directories (--ratbox-sys, native/ext/sysdirs.c) and of ENOENT
# for hidden /proc and /sys entries (native/ext/denied.c), plus /proc/cgroups' table entry.
# Android's "stat works, listing doesn't" is played by a fake /sys whose directories are
# mode 0311 (search, no read) for the user running the test, bound at /sys as the app binds
# the real one; Android's hidden entries by a 0000 directory and by /proc/1/fd/0 (root's
# process: its fd directory is 0500). Builds proot for the build machine (as
# maps-host-test.sh does). No phone needed; don't run it as root (root reads 0311 dirs).
#
#   native/test/sysdirs-host-test.sh            # build + test
#   KEEP=1 native/test/sysdirs-host-test.sh     # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/sysdirs-host-test.sh   # reuse a host build
#
# Needs: gcc, g++ (optional: the std::filesystem checks), make, talloc, python3.
# See native/README.md → Listable /sys directories.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
[ "$(id -u)" != 0 ] || { echo "run this as a normal user" >&2; exit 2; }
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-sysdirs-test.XXXXXX")
# shellcheck disable=SC2064
[ -n "${KEEP:-}" ] || trap "chmod -R u+rwx '$W' 2>/dev/null; rm -rf '$W'" EXIT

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
R=$W/rootfs F=$W/fakesys T=$W/sysfs
mkdir -p "$PROOT_TMP_DIR" "$R/tmp" "$R/sys" "$R/proc" "$R/opt"
for d in bin sbin lib lib64; do [ -e "/$d" ] && ln -s "usr/$d" "$R/$d" 2>/dev/null; done
[ -L /lib64 ] || [ ! -e /lib64 ] || { rm -f "$R/lib64"; ln -s usr/lib64 "$R/lib64"; }

# The fake /sys: what the phone shows (native/README.md), small.
mkdir -p "$F/devices/system/cpu" "$F/devices/platform/soc" "$F/devices/virtual/net/lo" \
    "$F/class/net" "$F/class/thermal" "$F/block" "$F/kernel/hidden" "$F/fs/cgroup" "$F/firmware"
echo 0-7 > "$F/devices/system/cpu/online"
echo 00:00:00:00:00:00 > "$F/devices/virtual/net/lo/address"
ln -s ../../devices/virtual/net/lo "$F/class/net/lo"
echo x > "$F/kernel/hidden/x"
echo unlisted > "$F/devices/platform/soc/name"
# The --ratbox-sys tree (the app's): a battery and the USB bus.
mkdir -p "$T/class/power_supply/bat" "$T/bus/usb/devices"
echo Battery > "$T/class/power_supply/bat/type"
# Listing denied everywhere but devices/system/cpu, devices/platform and block, as on Android.
chmod 0311 "$F" "$F/devices" "$F/devices/system" "$F/devices/virtual" "$F/devices/virtual/net" \
    "$F/class" "$F/class/net" "$F/class/thermal" "$F/kernel" "$F/fs" "$F/firmware"
chmod 0000 "$F/kernel/hidden"
chmod 0111 "$F/class"   # and not writable: rmdir of a class must fail on the host

if command -v g++ > /dev/null; then
    cat > "$W/fsprobe.cc" <<'EOF'
// What btop and GNOME System Monitor do: exists()/status() and directory_iterator.
#include <filesystem>
#include <iostream>
namespace fs = std::filesystem;
int main(int argc, char **argv) {
    try {
        if (std::string(argv[1]) == "exists") { std::cout << fs::exists(argv[2]) << "\n"; return 0; }
        int n = 0;
        for (const auto &e : fs::directory_iterator(argv[2])) { (void) e; n++; }
        std::cout << n << "\n";
    } catch (const std::exception &e) { std::cout << "throws\n"; return 1; }
    return 0;
}
EOF
    g++ -O1 -std=c++17 -o "$R/opt/fsprobe" "$W/fsprobe.cc"
fi

# Without -0: fake_id0 emulates root's permission override on the host's mode bits, so the
# 0311 directories would read as listable.
# shellcheck disable=SC2086  # $OPTS unquoted on purpose: empty means no option
g() {  # a guest shell command; $OPTS: proot's Ratbox options
    "$PROOT" ${OPTS---ratbox-proc --ratbox-sys=$T} -r "$R" -b /usr -b /etc -b /proc -b "$F:/sys" -b /dev -w / \
        /usr/bin/env -i PATH=/usr/bin:/bin LANG=C.UTF-8 /bin/sh -c "$1"
}
fails=0
check() {  # name expected guest-command
    local got; got=$(g "$3" 2>&1 | tr '\n' ' ' | sed 's/ *$//') || true
    if [ "$got" = "$2" ]; then printf 'PASS %-20s %s\n' "$1" "$got"
    else printf 'FAIL %-20s got "%s", want "%s"\n' "$1" "$got" "$2"; fails=$((fails + 1)); fi
}
py() { echo "python3 -c '$1'"; }

echo "==> without the options (the problem)"
OPTS="" check before-ls-sys "ls: cannot open directory '/sys': Permission denied" "ls /sys"
OPTS="" check before-proc-fd "no" "stat /proc/1/fd/0 2>&1 | grep -q 'No such file' && echo yes || echo no"

echo "==> listable /sys"
check ls-sys "block bus class devices firmware fs kernel" "ls /sys"
check ls-devices "platform system virtual" "ls /sys/devices"
check ls-class "net power_supply thermal" "ls /sys/class"
check ls-empty "ok" "ls /sys/class/thermal && echo ok"
check ls-system "cpu" "ls /sys/devices/system"
check listable-untouched "soc" "ls /sys/devices/platform"
check below-skeleton "0-7" "cat /sys/devices/system/cpu/online"
check unlisted-lookup "unlisted" "cat /sys/devices/platform/soc/name"
check symlink-through "00:00:00:00:00:00" "cat /sys/class/net/lo/address"
check dotdot "platform system virtual" "ls /sys/devices/system/.."
check tree-entries "bat usb" "ls /sys/class/power_supply; ls /sys/bus"
check ls-ld-sys "d" "ls -ld /sys | cut -c1"
check statfs "sysfs" "stat -f -c %T /sys/devices"
check stat-fstat-agree "True" "$(py 'import os; fd = os.open("/sys/devices", os.O_RDONLY); print(os.fstat(fd).st_ino == os.stat("/sys/devices").st_ino)')"
check dirfd-relative "0-7 ['platform', 'system', 'virtual']" \
    "$(py 'import os; fd = os.open("/sys/devices", os.O_RDONLY); f = os.open("system/cpu/online", os.O_RDONLY, dir_fd=fd); print(os.read(f, 9).decode().strip(), sorted(os.listdir(fd)))')"
check readlink-fd "/sys/devices" "exec 3</sys/devices; readlink /proc/self/fd/3"
check fchdir-getcwd "/sys/devices/system ['cpu']" \
    "$(py 'import os; fd = os.open("/sys/devices/system", os.O_RDONLY); os.fchdir(fd); print(os.getcwd(), os.listdir("."))')"
check cd-pwd "/sys/class net power_supply thermal" "cd /sys/class && /bin/pwd && ls"
check rmdir-host "Permission denied net power_supply thermal" "rmdir /sys/class/thermal 2>&1 | sed 's/.*: //'; ls /sys/class"
check find "/sys/devices/system/cpu/online" "find /sys/devices -name online"
check find-errors "0" "find /sys -maxdepth 3 2>&1 >/dev/null | wc -l"
check os-walk "/sys/devices/system/cpu/online" \
    "$(py 'import os; print([os.path.join(d, f) for d, _, fs in os.walk("/sys/devices") for f in fs if f == "online"][0])')"

echo "==> hidden entries: ENOENT"
check sys-hidden "No such file or directory" "cat /sys/kernel/hidden/x 2>&1 | sed 's/.*: //'"
check sys-hidden-stat "No such file or directory" "stat /sys/kernel/hidden/x 2>&1 | sed 's/.*: //'"
check proc-hidden "No such file or directory" "stat /proc/1/fd/0 2>&1 | sed 's/.*: //'"
check proc-visible-unreadable "Permission denied" "ls /proc/1/fd 2>&1 | sed 's/.*: //'"
check pathlib-exists "False" "$(py 'import pathlib; print(pathlib.Path("/proc/1/fd/0").exists())')"
check hidden-write "Permission denied" "$(py 'import os
try:
    os.open("/sys/kernel/hidden/x", os.O_WRONLY)
except OSError as e:
    print(e.strerror)')"
check proc-cgroups "#subsys_name" "head -1 /proc/cgroups | cut -f1"   # the host's here (readable)

if [ -x "$R/opt/fsprobe" ]; then
    echo "==> std::filesystem (btop, GNOME System Monitor)"
    check fs-iterate-devices "3" "/opt/fsprobe list /sys/devices"
    check fs-iterate-empty "0" "/opt/fsprobe list /sys/class/thermal"
    check fs-exists-hidden "0" "/opt/fsprobe exists /proc/1/fd/0"
    OPTS="" check fs-before "throws" "/opt/fsprobe list /sys/devices"
fi

echo "==> $([ $fails = 0 ] && echo PASS || echo "FAIL ($fails)")"
[ $fails = 0 ]
