#!/usr/bin/env bash
# Host test of --ratbox-onestop (native/ext/onestop.c, patch 0010): a
# probe (onestop-probe.c) and a shell workload run under proot with the
# app's flags, without and with the option, must print the same; the
# option must really have answered the syscalls (--ratbox-stats). Covers
# stat/lstat/statx/readlink/uname/get*id on bound and unbound paths,
# fake_id0 owners as root and as a normal user, symlinks in and out of
# bindings, link2symlink stores, /proc paths (self, thread-self, fds,
# --ratbox-proc files), /dev (--ratbox-dev), descriptors of every kind,
# errno cases (ENOENT, ENOTDIR, ELOOP, EACCES, ENAMETOOLONG, EFAULT,
# EBADF, EINVAL), a thread, a child process, linux32 and UNAME26
# personalities. Builds proot for the build machine (as usb-host-test.sh
# does). No phone needed.
#
#   native/test/onestop-host-test.sh          # build + test
#   native/test/onestop-host-test.sh --all    # also every other *-host-test.sh with the option on
#   KEEP=1 native/test/onestop-host-test.sh   # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/onestop-host-test.sh   # reuse a host build
#
# Needs: gcc, make, talloc (headers + lib), python3, coreutils, findutils.
# See native/README.md → Fewer stops.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-onestop-test.XXXXXX")
[ -n "${KEEP:-}" ] || trap 'chmod -R u+rwx "$W" 2>/dev/null; rm -rf "$W"' EXIT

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
PROOT=$(realpath "$PROOT")
export PROOT_LOADER=$(realpath "$PROOT_LOADER")
export PROOT_TMP_DIR=$W/ptmp
R=$W/rootfs T=$W/t B=$W/b
mkdir -p "$PROOT_TMP_DIR" "$R/t" "$R/b" "$R/tmp" "$R/root" "$R/usr" "$R/etc" "$R/proc" "$R/sys" "$R/dev" "$W/sysfs/class/net" "$W/sysfs/class/power_supply/bat0" "$W/sysfs/devices/virtual" "$W/shm" "$W/usb" "$W/tmp"
for d in bin sbin lib lib64; do [ -e "/$d" ] && ln -s "usr/$d" "$R/$d" 2>/dev/null; done
[ -L /lib64 ] || [ ! -e /lib64 ] || { rm -f "$R/lib64"; ln -s usr/lib64 "$R/lib64"; }
gcc -O1 -Wall -o "$W/onestop-probe" "$NATIVE/test/onestop-probe.c" -lpthread

# The test tree, at /t: files, symlinks of every kind, a locked directory.
mkdir -p "$T/dir/inner" "$T/locked" "$T/sub" "$B"
echo hello > "$T/file"; echo in > "$T/locked/inside"; cp "$W/onestop-probe" "$T/probe"
ln -s file "$T/rel-link"; ln -s "$T/file" "$T/abs-link"; ln -s /t/file "$T/guest-link"
ln -s nowhere "$T/dangling"; ln -s loop "$T/loop"; ln -s dir "$T/dir-link"
ln -s "$(printf 'x%.0s' $(seq 1 200))" "$T/long"
echo b > "$B/file"; ln -s /t/file "$B/link-t"; ln -s file "$B/link-in"; ln -s ../etc/passwd "$B/link-out"
TAG=os$$
FLAGS=(--kill-on-exit --link2symlink --sysvipc -L -0 --ratbox-ids --ratbox-proc --ratbox-dev
       --ratbox-park --ratbox-xdev --ratbox-freeze "--ratbox-sys=$W/sysfs" "--ratbox-abstract=$TAG"
       "--ratbox-usb=$W/usb:$W/nosock" "--ratbox-attest=$W/nosock")
g() {  # [proot options...] -- guest command...
    local opts=()
    while [ "$1" != -- ]; do opts+=("$1"); shift; done; shift
    "$PROOT" "${FLAGS[@]}" "${opts[@]}" -r "$R" -b /usr -b /etc -b /proc -b /sys \
        -b "$T:/t" -b "$B:/b" -b "$W/tmp:/tmp" -b "$W/shm:/dev/shm" -w /t \
        /usr/bin/env -i PATH=/usr/bin:/bin HOME=/root LANG=C.UTF-8 TZ=UTC "$@"
}
# Hard links (link2symlink stores) and the locked directory, made in the guest.
g -- sh -c 'ln file hard1 && ln hard1 hard2 && ln file sub/hard3 && chmod 000 locked'
# Under -0 the guest is root, which may enter a 000 directory; the host can't.

fails=0
compare() {  # name: compare $W/<name>.{off,on}
    if cmp -s "$W/$1.off" "$W/$1.on"; then
        printf 'PASS %-22s identical (%s lines)\n' "$1" "$(wc -l < "$W/$1.on")"
    else
        printf 'FAIL %-22s outputs differ:\n' "$1"; diff "$W/$1.off" "$W/$1.on" | head -20
        fails=$((fails + 1))
    fi
}
answered() {  # name stats-file kind:syscall... : each one answered by onestop (skipped by noexit) at least once
    local missing=()
    for s in "${@:3}"; do grep -Eq "^ +[0-9]+ +[0-9.]+ +[0-9.]+  $s\$" "$2" || missing+=("$s"); done
    if [ ${#missing[@]} -eq 0 ]; then
        printf 'PASS %-22s %s\n' "$1" "$(head -1 "$2" | sed 's/.*), onestop/onestop/; s/, busy.*//')"
    else
        printf 'FAIL %-22s not answered at the entry: %s\n' "$1" "${missing[*]}"; fails=$((fails + 1))
    fi
}

echo "==> probe"
g -- /t/probe /t > /dev/null 2>&1 || true	# a first run creates what proot creates
# The same output file each time (the probe reads its own fd 1), and
# pipe and socket numbers made constant.
g -- /t/probe /t > "$W/probe.out" 2>&1 || true
sed -E 's/:\[[0-9]+\]/:[N]/' "$W/probe.out" > "$W/probe.off"
g --ratbox-onestop "--ratbox-stats=$W/probe.stats" -- /t/probe /t > "$W/probe.out" 2>&1 || true
sed -E 's/:\[[0-9]+\]/:[N]/' "$W/probe.out" > "$W/probe.on"
compare probe
if grep -q 'stat /etc/passwd = 0' "$W/probe.on" && grep -q 'uname26: uname' "$W/probe.on" \
    && grep -q 'user: getuid 1000' "$W/probe.on"; then
    printf 'PASS %-22s %s lines\n' probe-complete "$(wc -l < "$W/probe.on")"
else
    printf 'FAIL %-22s the probe stopped early:\n' probe-complete; tail -5 "$W/probe.on"; fails=$((fails + 1))
fi
case $(uname -m) in aarch64) FSTATAT=fstatat64 ;; *) FSTATAT=newfstatat ;; esac
answered probe-answered "$W/probe.stats" "onestop:$FSTATAT" onestop:fstat onestop:statx onestop:readlinkat \
    onestop:uname onestop:getuid onestop:geteuid onestop:getgid onestop:getegid onestop:statfs onestop:fstatfs \
    noexit:prctl noexit:wait4
# These exits are wanted: never skipped.
if grep -Eq '^ +[0-9]+ +[0-9.]+ +[0-9.]+  exit:prctl$' "$W/probe.stats"; then
    printf 'PASS %-22s %s\n' prctl-exits-kept "$(grep -E '  (exit|noexit):prctl$' "$W/probe.stats" | awk '{print $4 "=" $1}' | tr '\n' ' ')"
else
    printf 'FAIL %-22s no prctl exit stop left (KEEPCAPS, CAPBSET_DROP want theirs)\n' prctl-exits-kept; fails=$((fails + 1))
fi

echo "==> shell workload"
cat > "$T/work.sh" <<'EOF'
ls -la / /t /t/dir /b /dev /proc/self/fd 2>&1 | sed 's/ [A-Z][a-z][a-z] [ 0-9][0-9] [0-9:]\{4,5\} / DATE /'
stat -c '%n %F %U:%G %a %h %s' /etc/passwd /usr/bin/env /t/* /b/* /nonexistent /proc/self /proc/1 /dev/null 2>&1
stat -L -c '%F %U' /proc/self/fd/0 /dev/stdin /dev/fd/1 2>&1
readlink /proc/self/exe /usr/bin/sh /t/abs-link /t/guest-link /b/link-out /nonexistent /proc/self 2>&1
readlink -f /t/dir-link/inner /b/link-t /t/hard2 /dev/stdout 2>&1
id; id -u; uname -a; hostname
find /t /b /usr/share/doc -maxdepth 2 2>&1 | wc -l
find /t -newer /t/file -o -type l -print 2>&1 | sort
du -s /t 2>&1; test -r /etc/shadow; echo "shadow readable $?"
ls -la --time-style=+ /sys /sys/class /sys/class/power_supply /proc/1/fd 2>&1; stat -c '%n %F %a %s' /proc/cgroups /proc/1/fd/0 /sys/.ratbox 2>&1; head -2 /proc/cgroups
python3 -c '
import os, pwd, stat
print(os.getuid(), os.geteuid(), os.getgid(), os.stat("/etc").st_uid, stat.S_IFMT(os.fstat(0).st_mode), os.stat("/usr/bin/env", follow_symlinks=False).st_size)
fd = os.open("/etc", os.O_PATH); print(os.stat(fd).st_ino == os.stat("/etc").st_ino)
print(os.path.realpath("/proc/self/cwd"), os.readlink("/proc/self"), pwd.getpwuid(os.getuid()).pw_name)
print(sorted(os.listdir("/t")))'
EOF
g -- sh /t/work.sh > "$W/work.off" 2>&1 || true
g --ratbox-onestop "--ratbox-stats=$W/work.stats" -- sh /t/work.sh > "$W/work.on" 2>&1 || true
# Each run prints its own pids.
sed -i -E 's/[0-9]{2,}/N/g' "$W/work.off" "$W/work.on"
compare work
case $(uname -m) in x86_64) READLINK=readlink ;; *) READLINK=readlinkat ;; esac
answered work-answered "$W/work.stats" "onestop:$FSTATAT" onestop:statx "onestop:$READLINK" noexit:wait4

echo "==> stock flags"
got=$("$PROOT" --ratbox-onestop -r / /bin/sh -c 'stat -c %U /etc/passwd; readlink /proc/self/exe' 2>&1 | tr '\n' ' ')
if [ "$got" = "root /usr/bin/readlink " ]; then printf 'PASS %-22s %s\n' stock-flags "$got"
else printf 'FAIL %-22s got "%s"\n' stock-flags "$got"; fails=$((fails + 1)); fi

if [ "${1:-}" = --all ]; then
    echo "==> the other host tests, with --ratbox-onestop"
    printf '#!/bin/sh\nexec %q --ratbox-onestop "$@"\n' "$PROOT" > "$W/proot-onestop"
    chmod +x "$W/proot-onestop"
    for t in "$NATIVE"/test/*-host-test.sh; do
        case $t in */onestop-host-test.sh) continue ;; esac
        if PROOT=$W/proot-onestop TMPDIR=$W bash "$t" > "$W/$(basename "$t").log" 2>&1; then
            printf 'PASS %-22s\n' "$(basename "$t")"
        else
            printf 'FAIL %-22s see below\n' "$(basename "$t")"; grep FAIL "$W/$(basename "$t").log" | head -5 || tail -3 "$W/$(basename "$t").log"
            fails=$((fails + 1))
        fi
    done
fi

if [ "$fails" -eq 0 ]; then echo "all onestop checks passed"; else echo "$fails check(s) failed"; exit 1; fi
