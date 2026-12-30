#!/usr/bin/env bash
# Host test of the abstract socket namespace (--ratbox-abstract,
# native/ext/abstract.c): names prefixed on the way in and stripped on the
# way out (recvfrom, recvmsg with and without an address, getsockname,
# accept, getpeername, stream and datagram), what the host sees, and the
# cost of a receive under proot: a Unix socket ping-pong (recv-bench.c)
# natively, under proot without the option and with it. Builds proot for
# the build machine (as usb-host-test.sh does). No phone needed.
#
#   native/test/abstract-host-test.sh            # build + checks + benchmark
#   BENCH=0 native/test/abstract-host-test.sh    # checks only
#   KEEP=1 native/test/abstract-host-test.sh     # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/abstract-host-test.sh   # reuse a host build
#
# Needs: gcc (static libc for the benchmark), make, talloc (headers + lib),
# python3. See native/README.md → Abstract Unix sockets.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-abstract-test.XXXXXX")
[ -n "${KEEP:-}" ] || trap 'rm -rf "$W"' EXIT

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
R=$W/rootfs TAG=t$$
mkdir -p "$PROOT_TMP_DIR" "$R/work" "$R/tmp"
for d in bin sbin lib lib64; do [ -e "/$d" ] && ln -s "usr/$d" "$R/$d" 2>/dev/null; done
[ -L /lib64 ] || [ ! -e /lib64 ] || { rm -f "$R/lib64"; ln -s usr/lib64 "$R/lib64"; }

# shellcheck disable=SC2086  # $OPTS unquoted on purpose: empty means no option
g() {  # a guest command line; $OPTS: proot options
    "$PROOT" -0 ${OPTS---ratbox-abstract=$TAG} -r "$R" -b /usr -b /etc -b /proc -b /dev -b /sys -w / \
        /usr/bin/env -i PATH=/usr/bin:/bin LANG=C.UTF-8 "$@"
}
fails=0
check() {  # name expected guest-python-code
    local got; got=$(g python3 -c "import socket, os
$3" 2>&1 | tr '\n' ' ' | sed 's/ *$//') || true
    if [ "$got" = "$2" ]; then printf 'PASS %-22s %s\n' "$1" "$got"
    else printf 'FAIL %-22s got "%s", want "%s"\n' "$1" "$got" "$2"; fails=$((fails + 1)); fi
}

echo "==> checks"
DGRAM='s = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM); s.bind(b"\0rb-srv")
c = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM); c.bind(b"\0rb-cli")'
check dgram-recvfrom "b'hi' b'\\x00rb-cli'" "$DGRAM
c.sendto(b\"hi\", b\"\\0rb-srv\"); d, a = s.recvfrom(16); print(d, a)"
check dgram-recvmsg "b'hi' b'\\x00rb-cli'" "$DGRAM
c.sendto(b\"hi\", b\"\\0rb-srv\"); d, _, _, a = s.recvmsg(16); print(d, a)"
check dgram-recv "b'hi'" "$DGRAM
c.sendto(b\"hi\", b\"\\0rb-srv\"); print(s.recv(16))"
check dgram-sendmsg "b'hi' b'\\x00rb-cli'" "$DGRAM
c.sendmsg([b\"hi\"], [], 0, b\"\\0rb-srv\"); d, a = s.recvfrom(16); print(d, a)"
check getsockname "b'\\x00rb-srv'" "$DGRAM
print(s.getsockname())"
STREAM='l = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); l.bind(b"\0rb-listen"); l.listen(1)
c = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); c.bind(b"\0rb-peer"); c.connect(b"\0rb-listen")
a, peer = l.accept()'
check stream-accept "b'\\x00rb-peer' b'\\x00rb-listen'" "$STREAM
print(peer, c.getpeername())"
check stream-recvmsg-name "b'yo' b'\\x00rb-peer'" "$STREAM
c.send(b\"yo\"); d, _, _, n = a.recvmsg(16); print(d, n)"
check stream-recv "b'yo'" "$STREAM
c.send(b\"yo\"); print(a.recv(16))"
# The host sees the prefixed name, and no unprefixed one.
check host-view "prefixed" "$DGRAM
names = [l.split()[-1] for l in open(\"/proc/net/unix\") if \"rb-srv\" in l]
print(\"prefixed\" if names == [\"@ratbox.$TAG:rb-srv\"] else names)"
# A host abstract socket is out of the guest's reach (its name gets the prefix).
python3 -c "import socket, time
l = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); l.bind(b'\0rb-host-$TAG'); l.listen(1); time.sleep(30)" &
HOSTSRV=$!
sleep 0.3
check host-unreachable "ConnectionRefusedError" "c = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
try: c.connect(b\"\\0rb-host-$TAG\"); print(\"connected\")
except Exception as e: print(type(e).__name__)"
OPTS="" check option-off-reaches "connected" "c = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
try: c.connect(b\"\\0rb-host-$TAG\"); print(\"connected\")
except Exception as e: print(type(e).__name__)"
kill $HOSTSRV 2>/dev/null || true

if [ "${BENCH:-1}" != 0 ]; then
    echo "==> benchmark: Unix socket ping-pong, us per round trip (2 sends + 2 receives)"
    gcc -O2 -static -o "$R/work/recv-bench" "$NATIVE/test/recv-bench.c"
    N=${N:-50000}
    for m in noname recv name read; do
        native=$("$R/work/recv-bench" "$N" $m | cut -d' ' -f3)
        plain=$(OPTS="" g /work/recv-bench "$N" $m | cut -d' ' -f3)
        abs=$(g /work/recv-bench "$N" $m | cut -d' ' -f3)
        printf '%-7s native %7s   proot %7s   proot --ratbox-abstract %7s\n' $m "$native" "$plain" "$abs"
    done
fi

echo
if [ "$fails" -eq 0 ]; then echo "all abstract checks passed"; else echo "$fails check(s) failed"; exit 1; fi
