#!/usr/bin/env bash
# Host test of SysV IPC under proot's --sysvipc: PostgreSQL's and Qt 6's call
# sequences and the kernel semantics they rely on (test/sysvipc-probe.c:
# IPC_EXCL, ENOENT, IPC_RMID freeing the key at once, nattch over fork/exit,
# a crashed postmaster's segment, semctl SETVAL with an 8-byte union,
# SETALL/GETPID/GETNCNT/IPC_STAT, SEM_UNDO). Two proot builds for the build
# machine: proot's own shm emulation, and the app's (PROOT_WITH_LIBANDROID_SHMEM:
# libandroid-shmem, patched as build.sh does, on memfds instead of ashmem), each
# under the app's flags as fake root and as a fake user. Also, with
# libandroid-shmem: keyed segments shared by two proot instances, a key left by
# an instance that exited, the helper's key links after IPC_RMID, and a hung
# helper (SIGSTOPped) not hanging proot. Every run is under a timeout: the
# deadlock this was written for (proot blocked on its --shm-helper) shows as a
# FAIL, not a hang. No phone needed.
#
#   native/test/sysvipc-host-test.sh          # build + test
#   KEEP=1 native/test/sysvipc-host-test.sh   # keep the scratch dir
#   PROOT=… PROOT_SHMEM=… PROOT_LOADER=… native/test/sysvipc-host-test.sh   # reuse host builds
#
# Needs: gcc, make, patch, talloc (headers + lib; without libtalloc-dev:
# CPPFLAGS=-I<dir with talloc.h> LDFLAGS=-L<dir with a libtalloc.so link>),
# setpriv (util-linux), and the libandroid-shmem tarball (native/build.sh
# fetch). See native/README.md → SysV IPC.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-sysvipc-test.XXXXXX")
[ -n "${KEEP:-}" ] || trap '{ [ -s "$W/stopped" ] && kill -KILL "$(cat "$W/stopped")"; } 2>/dev/null || true; rm -rf "$W"' EXIT
CACHE_DIR="${RATBOX_CACHE:-$HOME/.cache/ratbox}/dl"
SHMEM_TGZ=$CACHE_DIR/libandroid-shmem-0.7.tar.gz

build_proot() {  # dir [make args...]
    local d=$1; shift
    mkdir -p "$d/proot"
    git -C "$NATIVE/proot" archive --format=tar HEAD | tar -x -C "$d/proot"
    for p in "$NATIVE"/patches/proot/*.patch; do patch -d "$d/proot" -p1 --batch --forward -s < "$p"; done
    cp -r "$NATIVE/ext" "$d/proot/src/ext"
    make -C "$d/proot/src" -j"${JOBS:-4}" -s GIT=false HAS_LOADER_32BIT= "$@" proot loader/loader \
        > "$d/build.log" 2>&1 || { tail -30 "$d/build.log"; exit 1; }
}
if [ -z "${PROOT:-}" ]; then
    echo "==> building proot for the host (own shm emulation) in $W/plain"
    build_proot "$W/plain" CFLAGS="-O2 -fno-jump-tables -fno-asynchronous-unwind-tables -fno-unwind-tables"
    PROOT=$W/plain/proot/src/proot
    export PROOT_LOADER=$W/plain/proot/src/loader/loader
fi
if [ -z "${PROOT_SHMEM:-}" ]; then
    [ -f "$SHMEM_TGZ" ] || "$NATIVE/build.sh" fetch
    echo "==> building libandroid-shmem for the host (memfds for ashmem)"
    S=$W/shmem
    mkdir -p "$S/shim/android" "$S/lib/sys"
    tar -xzf "$SHMEM_TGZ" -C "$S"
    for p in "$NATIVE"/patches/libandroid-shmem/*.patch; do patch -d "$S/libandroid-shmem-0.7" -p1 --batch --forward -s < "$p"; done
    echo '#define __android_log_print(...) 0' > "$S/shim/android/log.h"
    cat > "$S/shim/android/sharedmem.h" <<'EOF'
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
static inline int ASharedMemory_create(const char *name, size_t size)
{
	int fd = memfd_create(name, 0);
	if (fd >= 0 && ftruncate(fd, size) != 0) { close(fd); return -1; }
	return fd;
}
static inline size_t ASharedMemory_getSize(int fd)
{
	struct stat st;
	return fstat(fd, &st) == 0 ? (size_t) st.st_size : 0;
}
EOF
    gcc -O2 -std=c11 -D_GNU_SOURCE -D__ANDROID_API__=26 -I"$S/shim" -Wall -c "$S/libandroid-shmem-0.7/shmem.c" -o "$S/shmem.o"
    ar rcs "$S/lib/libandroid-shmem.a" "$S/shmem.o"
    # proot's sysvipc includes glibc's <sys/msg.h>, whose struct ipc_perm clashes
    # with the one libandroid-shmem's shm.h takes from <linux/shm.h> (bionic has
    # only the latter): glibc's header with libandroid-shmem's names instead.
    { echo '#define shmctl libandroid_shmctl'; echo '#define shmget libandroid_shmget'
      echo '#define shmat libandroid_shmat'; echo '#define shmdt libandroid_shmdt'
      echo '#include_next <sys/shm.h>'
      grep -E '^extern int libandroid_' "$S/libandroid-shmem-0.7/shm.h"; } > "$S/lib/sys/shm.h"
    echo "==> building proot for the host with libandroid-shmem (the app's build) in $W/shmem"
    CPPFLAGS="${CPPFLAGS:-} -DWITH_LIBANDROID_SHMEM -I$S/lib -I$S/shim" LDFLAGS="${LDFLAGS:-} -L$S/lib -lpthread" \
        build_proot "$W/shmem" PROOT_WITH_LIBANDROID_SHMEM=1 \
        CFLAGS="-O2 -fno-jump-tables -fno-asynchronous-unwind-tables -fno-unwind-tables"
    PROOT_SHMEM=$W/shmem/proot/src/proot
fi
PROOT=$(realpath "$PROOT"); PROOT_SHMEM=$(realpath "$PROOT_SHMEM")
export PROOT_LOADER=$(realpath "$PROOT_LOADER")
export PROOT_TMP_DIR=$W/ptmp
R=$W/rootfs
mkdir -p "$PROOT_TMP_DIR" "$R/t" "$R/tmp" "$R/root" "$R/usr" "$R/etc" "$R/proc" "$R/sys" "$R/dev" "$W/sysfs/class" "$W/shm" "$W/usb" "$W/tmp" "$W/keys"
chmod 1777 "$W/keys"
for d in bin sbin lib lib64; do [ -e "/$d" ] && ln -s "usr/$d" "$R/$d" 2>/dev/null; done
[ -L /lib64 ] || [ ! -e /lib64 ] || { rm -f "$R/lib64"; ln -s usr/lib64 "$R/lib64"; }
gcc -O1 -Wall -o "$R/t/probe" "$NATIVE/test/sysvipc-probe.c"
TAG=sv$$
FLAGS=(--kill-on-exit --link2symlink --sysvipc -L -0 --ratbox-ids --ratbox-proc --ratbox-dev
       --ratbox-park --ratbox-xdev --ratbox-freeze --ratbox-onestop "--ratbox-sys=$W/sysfs" "--ratbox-abstract=$TAG"
       "--ratbox-usb=$W/usb:$W/nosock" "--ratbox-attest=$W/nosock")
g() {  # proot-binary timeout guest command...: under the app's flags
    local p=$1 t=$2; shift 2
    timeout -k 2 "$t" "$p" "${FLAGS[@]}" -r "$R" -b /usr -b /etc -b /proc -b /sys \
        -b "$W/tmp:/tmp" -b "$W/shm:/dev/shm" -b "$W/keys:/keys" -w /t \
        /usr/bin/env -i PATH=/usr/bin:/bin HOME=/root LANG=C.UTF-8 "$@"
}
AS_USER=(setpriv --reuid=1000 --regid=1000 --clear-groups)

fails=0
pass() { printf 'PASS %-34s %s\n' "$1" "${2:-}"; }
fail() { printf 'FAIL %-34s %s\n' "$1" "${2:-}"; fails=$((fails + 1)); }
probe() {  # name proot-binary [as-user]: every probe check passes
    local name=$1 p=$2 out rc=0
    shift 2
    out=$(g "$p" 60 "$@" /t/probe /keys 2>&1) || rc=$?
    if [ "$rc" = 0 ]; then pass "$name" "$(echo "$out" | grep -c '^ok') checks"
    elif [ "$rc" = 124 ] || [ "$rc" = 137 ]; then fail "$name" "timed out (proot hung) after: $(echo "$out" | tail -1)"
    else fail "$name" "$(echo "$out" | grep -v '^ok' | tr '\n' ' ')"; fi
}

echo "==> the probe natively (the kernel's answers)"
if out=$("$R/t/probe" "$W/keys" 2>&1); then pass native "$(echo "$out" | grep -c '^ok') checks"
else fail native "$(echo "$out" | grep -v '^ok' | tr '\n' ' ')"; fi

echo "==> proot's own shm emulation"
probe own-root "$PROOT"
probe own-user "$PROOT" "${AS_USER[@]}"
echo "==> libandroid-shmem (the app's build)"
probe shmem-root "$PROOT_SHMEM"
probe shmem-user "$PROOT_SHMEM" "${AS_USER[@]}"
PROOT_DONT_SHARE_LIBANDROID_SHMEM=1 probe shmem-build-own-emulation "$PROOT_SHMEM"

key_links() { find "$PROOT_TMP_DIR" -maxdepth 1 -name 'ashv_key_*' | wc -l; }
if [ "$(key_links)" = 0 ]; then pass no-key-links-left "after the probes"
else fail no-key-links-left "$(key_links) ashv_key_* links in PROOT_TMP_DIR: $(ls "$PROOT_TMP_DIR")"; fi

# A keyed segment made in one proot instance, read and removed from another
# (the session's instances share libandroid-shmem's key links).
cat > "$R/t/keyed.py" <<'EOF'
import ctypes, sys, errno, time
libc = ctypes.CDLL(None, use_errno=True)
libc.shmat.restype = ctypes.c_void_p
key, op = int(sys.argv[1]), sys.argv[2]
if op == "make":
    i = libc.shmget(key, 4096, 0o1600 | 0o2000)   # IPC_CREAT|IPC_EXCL|0600
    assert i >= 0, ("make", ctypes.get_errno())
    a = libc.shmat(i, None, 0); ctypes.memmove(a, b"from-a", 6)
    print("made", flush=True)
    time.sleep(float(sys.argv[3]) if len(sys.argv) > 3 else 0)
elif op == "read":
    i = libc.shmget(key, 0, 0)
    assert i >= 0, ("read", ctypes.get_errno())
    a = libc.shmat(i, None, 0); print(ctypes.string_at(a, 6).decode())
    libc.shmdt(ctypes.c_void_p(a))
elif op == "excl":
    i = libc.shmget(key, 4096, 0o1600 | 0o2000)
    print("created" if i >= 0 else errno.errorcode[ctypes.get_errno()])
    if i >= 0: libc.shmctl(i, 0, None)
elif op == "rm":
    print(libc.shmctl(libc.shmget(key, 0, 0), 0, None))
EOF
echo "==> two instances, libandroid-shmem"
g "$PROOT_SHMEM" 30 python3 /t/keyed.py 4242 make 4 > "$W/a.out" 2>&1 &
for _ in $(seq 50); do grep -q made "$W/a.out" 2>/dev/null && break; sleep 0.1; done
got=$(g "$PROOT_SHMEM" 20 python3 /t/keyed.py 4242 read 2>&1 || true)
[ "$got" = from-a ] && pass shared-between-instances "$got" || fail shared-between-instances "$got"
got=$(g "$PROOT_SHMEM" 20 python3 /t/keyed.py 4242 excl 2>&1 || true)
[ "$got" = EEXIST ] && pass excl-across-instances "$got" || fail excl-across-instances "$got"
wait
# instance A has exited (its helper with it): the key is free again
got=$(g "$PROOT_SHMEM" 20 python3 /t/keyed.py 4242 excl 2>&1 || true)
[ "$got" = created ] && pass key-of-an-exited-instance "$got" || fail key-of-an-exited-instance "$got"
# a removal from another instance frees the key (the segment stays with its owner)
g "$PROOT_SHMEM" 30 python3 /t/keyed.py 4343 make 4 > "$W/b.out" 2>&1 &
for _ in $(seq 50); do grep -q made "$W/b.out" 2>/dev/null && break; sleep 0.1; done
got=$(g "$PROOT_SHMEM" 20 sh -c 'python3 /t/keyed.py 4343 rm; python3 /t/keyed.py 4343 excl' 2>&1 | tr '\n' ' ' || true)
[ "$got" = "0 created " ] && pass rmid-from-another-instance "$got" || fail rmid-from-another-instance "$got"
wait

# A helper that never answers (SIGSTOPped) must not hang proot: the request
# times out, proot starts a new helper.
echo "==> a hung helper"
cat > "$R/t/hung.sh" <<'EOF'
python3 -c 'import ctypes; l = ctypes.CDLL(None); print("first", l.shmget(0, 4096, 0o1600) >= 0)'
for s in "$PROOT_TMP_DIR"/prootshm-*; do   # the helper's socket is prootshm-<its pid>-XXXXXX
    p=${s##*/prootshm-}; p=${p%%-*}
    [ "$(tr '\0' ' ' < /proc/$p/cmdline 2>/dev/null)" = "proot --shm-helper " ] && kill -STOP $p && echo $p > "$1" && echo stopped
done
python3 -c 'import ctypes; l = ctypes.CDLL(None); print("second", l.shmget(0, 4096, 0o1600) >= 0)'
EOF
start=$(date +%s)
got=$(timeout -k 2 60 "$PROOT_SHMEM" --sysvipc -r / sh "$R/t/hung.sh" "$W/stopped" 2>&1 | tr '\n' ' ' || true)
took=$(( $(date +%s) - start ))
case $got in
    "first True stopped "*"second True "*) pass hung-helper "${took}s: $got" ;;
    *) fail hung-helper "${took}s: $got" ;;
esac
[ -s "$W/stopped" ] && kill -KILL "$(cat "$W/stopped")" 2>/dev/null || true

if [ "$fails" -eq 0 ]; then echo "all sysvipc checks passed"; else echo "$fails check(s) failed"; exit 1; fi
