#!/usr/bin/env bash
# Host test of guest-only signals (native/ext/signals.c, part of --ratbox-ids)
# and of a killed proot ending its guest (patch 0012, PTRACE_O_EXITKILL with
# --kill-on-exit). Stand-ins for the app's host processes: a "main" (the X
# server's process name) and a "virgl" sleeping outside proot, in the test's
# process group (a proot the app starts shares the app's). Checked under the
# app's flags: pkill -x main, kill/kill -0 of a host pid, tkill, tgkill,
# rt_sigqueueinfo, pidfd_open, pidfd_send_signal through a /proc/<pid>
# descriptor all fail with ESRCH and leave the host processes alive; signals
# within the guest work (a child, kill -0, job control with set -m and
# kill %1, kill 0 and kill -1 from a shell in the app's process group,
# tgkill of a guest thread, pidfd_send_signal to a guest child); another
# proot instance's guest processes can be signalled; without --ratbox-ids
# the host "main" is killed (the test can tell). Then: a proot SIGKILLed
# while its guest runs (and while it is SIGSTOPped, standing in for one
# blocked on its helper) takes its guest along. Builds proot for the build
# machine. No phone needed.
#
#   native/test/signals-host-test.sh          # build + test
#   KEEP=1 native/test/signals-host-test.sh   # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/signals-host-test.sh   # reuse a host build
#
# Needs: gcc, make, patch, talloc (headers + lib), python3, procps (pkill).
# See native/README.md → Guest-only signals.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-signals-test.XXXXXX")
HOSTPIDS=()
cleanup() {
    for p in "${HOSTPIDS[@]}"; do kill -9 "$p" 2>/dev/null || true; done
    [ -n "${KEEP:-}" ] || rm -rf "$W"
}
trap cleanup EXIT

if [ -z "${PROOT:-}" ]; then
    echo "==> building proot for the host in $W/build"
    mkdir -p "$W/build/proot"
    git -C "$NATIVE/proot" archive --format=tar HEAD | tar -x -C "$W/build/proot"
    for p in "$NATIVE"/patches/proot/*.patch; do patch -d "$W/build/proot" -p1 --batch --forward -s < "$p"; done
    cp -r "$NATIVE/ext" "$W/build/proot/src/ext"
    make -C "$W/build/proot/src" -j"${JOBS:-4}" -s GIT=false HAS_LOADER_32BIT= \
        CFLAGS="-O2 -fno-jump-tables -fno-asynchronous-unwind-tables -fno-unwind-tables" \
        proot loader/loader > "$W/build.log" 2>&1 || { tail -30 "$W/build.log"; exit 1; }
    PROOT=$W/build/proot/src/proot
    export PROOT_LOADER=$W/build/proot/src/loader/loader
fi
PROOT=$(realpath "$PROOT")
export PROOT_LOADER=$(realpath "$PROOT_LOADER")
export PROOT_TMP_DIR=$W/ptmp
R=$W/rootfs
mkdir -p "$PROOT_TMP_DIR" "$R/t" "$R/tmp" "$R/root" "$R/usr" "$R/etc" "$R/proc" "$R/sys" "$R/dev" "$W/sysfs/class" "$W/shm" "$W/usb" "$W/tmp"
for d in bin sbin lib lib64; do [ -e "/$d" ] && ln -s "usr/$d" "$R/$d" 2>/dev/null; done
[ -L /lib64 ] || [ ! -e /lib64 ] || { rm -f "$R/lib64"; ln -s usr/lib64 "$R/lib64"; }
TAG=sg$$
FLAGS=(--kill-on-exit --link2symlink --sysvipc -L -0 --ratbox-ids --ratbox-proc --ratbox-dev
       --ratbox-park --ratbox-xdev --ratbox-freeze --ratbox-onestop "--ratbox-sys=$W/sysfs" "--ratbox-abstract=$TAG"
       "--ratbox-usb=$W/usb:$W/nosock" "--ratbox-attest=$W/nosock")
g() {  # [--no-ids] guest command...: under the app's flags
    local flags=("${FLAGS[@]}")
    if [ "$1" = --no-ids ]; then shift; flags=("${flags[@]/--ratbox-ids}"); fi
    timeout -s KILL 60 "$PROOT" ${flags[@]} -r "$R" -b /usr -b /etc -b /proc -b /sys \
        -b "$W/tmp:/tmp" -b "$W/shm:/dev/shm" -w /t \
        /usr/bin/env -i PATH=/usr/bin:/bin HOME=/root LANG=C.UTF-8 "$@"
}

# The host processes: "main" (Termux:X11's X server's name) and "virgl".
cp "$(command -v sleep)" "$W/rbxtest-main"; cp "$(command -v sleep)" "$W/rbxtest-virgl"
start_host() { "$W/rbxtest-main" 600 & MAIN=$!; "$W/rbxtest-virgl" 600 & VIRGL=$!; HOSTPIDS+=("$MAIN" "$VIRGL"); }
alive() { kill -0 "$1" 2>/dev/null && [ "$(awk '{print $3}' /proc/$1/stat)" != Z ]; }
start_host
set +e   # the checks look at failures themselves

fails=0
check() {  # name want got
    if [ "$2" = "$3" ]; then printf 'PASS %-28s %s\n' "$1" "$3"
    else printf 'FAIL %-28s got "%s", want "%s"\n' "$1" "$3" "$2"; fails=$((fails + 1)); fi
}
hosts_alive() { local s=""; alive "$MAIN" && s+=main; alive "$VIRGL" && s+=+virgl; echo "${s:-none}"; }

cat > "$R/t/sig.py" <<'EOF'
import ctypes, os, signal, sys, threading, errno
libc = ctypes.CDLL(None, use_errno=True)
def sc(*a):
    r = libc.syscall(*[ctypes.c_long(x) for x in a]); return "ok" if r >= 0 else errno.errorcode[ctypes.get_errno()]
NR = {"x86_64": dict(tkill=200, tgkill=234, rt_sigqueueinfo=129, pidfd_open=434, pidfd_send_signal=424),
      "aarch64": dict(tkill=130, tgkill=131, rt_sigqueueinfo=138, pidfd_open=434, pidfd_send_signal=424)}[os.uname().machine]
host = int(sys.argv[1])
child = os.fork()
if child == 0:
    signal.pause(); os._exit(0)
info = ctypes.create_string_buffer(128); ctypes.c_int.from_buffer(info, 8).value = -1   # si_code SI_QUEUE
out = []
for name, target in (("host", host), ("guest", child)):
    out.append("%s:tkill=%s tgkill=%s sigqueue=%s pidfd_open=%s" % (name,
        sc(NR["tkill"], target, 0), sc(NR["tgkill"], target, target, 0),
        sc(NR["rt_sigqueueinfo"], target, 0, ctypes.addressof(info)), sc(NR["pidfd_open"], target, 0)))
    fd = os.open("/proc/%d" % target, os.O_RDONLY | os.O_DIRECTORY)
    out.append("%s:pidfd_send_signal=%s" % (name, sc(NR["pidfd_send_signal"], fd, 0, 0, 0)))
    os.close(fd)
try: os.kill(host, 0); out.append("os.kill(host)=ok")
except OSError as e: out.append("os.kill(host)=" + errno.errorcode[e.errno])
t = threading.Thread(target=signal.pause, daemon=True); t.start()
signal.signal(signal.SIGUSR1, lambda *a: None)
out.append("own-thread:tgkill=" + sc(NR["tgkill"], os.getpid(), t.native_id, signal.SIGUSR1))
fd = os.open("/proc/%d" % child, os.O_RDONLY | os.O_DIRECTORY)
out.append("child:pidfd_send_signal(TERM)=" + sc(NR["pidfd_send_signal"], fd, signal.SIGTERM, 0, 0))
_, status = os.waitpid(child, 0)
out.append("child:killed=%s" % (os.WIFSIGNALED(status) and os.WTERMSIG(status) == signal.SIGTERM))
print(" ".join(out))
EOF

echo "==> host processes are out of reach"
g sh -c 'pkill -x rbxtest-main; pkill -x rbxtest-virgl; true' > /dev/null 2>&1; sleep 0.3
check pkill-x-main "main+virgl" "$(hosts_alive)"
got=$(g sh -c "kill $MAIN; kill -0 $VIRGL; kill -9 $VIRGL" 2>&1 | grep -c 'No such process')
check kill-host-pid "3 main+virgl" "$got $(hosts_alive)"
# Without the filter, a guest kill(-1) would hit every process of the user
# running this test: those checks run only once the filter has been seen.
FILTERED=false; [ "$got $(hosts_alive)" = "3 main+virgl" ] && FILTERED=true
got=$(g python3 /t/sig.py "$MAIN" 2>&1)
check host-syscalls "host:tkill=ESRCH tgkill=ESRCH sigqueue=ESRCH pidfd_open=ESRCH" "$(echo "$got" | grep -o 'host:tkill[^h]*' | sed 's/ *$//')"
check host-pidfd "host:pidfd_send_signal=ESRCH os.kill(host)=ESRCH" "$(echo "$got" | grep -o 'host:pidfd_send_signal=[A-Z]*') $(echo "$got" | grep -o 'os.kill(host)=[a-zA-Z]*')"
check host-still-alive "main+virgl" "$(hosts_alive)"

echo "==> signals within the guest"
check guest-syscalls "guest:tkill=ok tgkill=ok sigqueue=ok pidfd_open=ok guest:pidfd_send_signal=ok" "$(echo "$got" | grep -o 'guest:tkill.*guest:pidfd_send_signal=[a-zA-Z]*')"
check guest-thread-and-pidfd "own-thread:tgkill=ok child:pidfd_send_signal(TERM)=ok child:killed=True" "$(echo "$got" | grep -o 'own-thread.*')"
got=$(g sh -c 'sleep 100 & p=$!; kill -0 $p && kill $p; wait $p; echo status=$?' 2>&1)
check kill-child "status=143" "$(echo "$got" | grep status)"
got=$(g bash -c 'set -m; sleep 100 & sleep 0.2; kill %1; wait; jobs -l | wc -l; echo done' 2>&1 | tr '\n' ' ')
check job-control-kill-%1 "0 done " "$got"
got=$(g bash -c 'set -m; (trap "echo term; exit 0" TERM; sleep 100 & wait) & sleep 0.3; kill -TERM -$!; wait; echo done' 2>&1 | tr '\n' ' ')
check kill-own-pgrp "term done " "$got"

# A proot the app starts is in the app's process group, with the X server:
# here a new group (setsid) with a host stand-in ("grp") in it.
cp "$(command -v sleep)" "$W/rbxtest-grp"
gs() {  # guest command...: in a new process group that has a host process in it too
    rm -f "$W/grp.pid"
    setsid --wait bash -c '"$1" 600 < /dev/null > /dev/null 2>&1 & echo $! > "$2"; shift 2; exec timeout --foreground -s KILL 60 "$@"' \
        _ "$W/rbxtest-grp" "$W/grp.pid" "$PROOT" "${FLAGS[@]}" -r "$R" -b /usr -b /etc -b /proc -b /sys \
        -b "$W/tmp:/tmp" -b "$W/shm:/dev/shm" -w /t /usr/bin/env -i PATH=/usr/bin:/bin HOME=/root LANG=C.UTF-8 "$@"
}
grp_alive() { local p; p=$(cat "$W/grp.pid"); HOSTPIDS+=("$p"); alive "$p" && echo grp-alive || echo grp-killed; kill -9 "$p" 2>/dev/null || true; }
got=$(gs sh -c 'trap "echo caller-got-term" TERM; sleep 100 & p=$!; sleep 0.2; kill 0; wait $p; echo child=$?' 2>&1 | tr '\n' ' ')
check kill-0-mixed-group "caller-got-term child=143 grp-alive" "$(echo $got | sed 's/Terminated //g') $(grp_alive)"
got=$(gs sh -c 'trap "echo caller-got-term" TERM; sleep 100 & p=$!; sleep 0.2; kill -TERM -$(ps -o pgid= $$ | tr -d " "); wait $p; echo child=$?' 2>&1 | tr '\n' ' ')
check kill-minus-pgrp-mixed "caller-got-term child=143 grp-alive" "$(echo $got | sed 's/Terminated //g') $(grp_alive)"
if $FILTERED; then
    got=$(gs sh -c 'sleep 100 & a=$!; sleep 100 & b=$!; sleep 0.2; kill -TERM -1; wait $a; x=$?; wait $b; echo $x $?' 2>&1 | tr '\n' ' ')
    check kill-minus-1 "143 143 grp-alive main+virgl" "$(echo $got | sed 's/Terminated //g') $(grp_alive) $(hosts_alive)"
    got=$(g sh -c 'kill -0 -1 2>/dev/null && echo found || echo none' 2>&1)
    check kill-0-minus-1-alone "none" "$got"
else
    printf 'FAIL %-28s not run: the filter is off (it would signal all your processes)\n' kill-minus-1; fails=$((fails + 1))
fi

echo "==> another proot instance's guest processes"
rm -f "$W/tmp/a.pid"
g sh -c 'echo $$ > /tmp/a.pid; exec sleep 100' & A=$!
for _ in $(seq 50); do [ -s "$W/tmp/a.pid" ] && break; sleep 0.1; done
got=$(g sh -c "kill -0 $(cat "$W/tmp/a.pid") && kill $(cat "$W/tmp/a.pid") && echo sent" 2>&1)
for _ in $(seq 30); do kill -0 $A 2>/dev/null || break; sleep 0.1; done
check other-instance "sent ended" "$got $(kill -0 $A 2>/dev/null && echo running || echo ended)"

echo "==> without --ratbox-ids (as before)"
g --no-ids sh -c 'pkill -x rbxtest-main' > /dev/null 2>&1; sleep 0.3
check no-ids-kills-main "virgl" "$(alive "$MAIN" && echo main+)virgl"
start_host
set +e   # the checks look at failures themselves

echo "==> a killed proot takes its guest along (--kill-on-exit)"
for how in running stopped; do
    rm -f "$W/tmp/g.pids"
    "$PROOT" "${FLAGS[@]}" -r "$R" -b /usr -b /etc -b /proc -b /sys -b "$W/tmp:/tmp" -w /t \
        /usr/bin/env -i PATH=/usr/bin:/bin sh -c 'sleep 300 & echo $! >> /tmp/g.pids; (setsid sleep 301 & echo $! >> /tmp/g.pids); echo $$ >> /tmp/g.pids; wait' &
    P=$!
    for _ in $(seq 50); do [ -f "$W/tmp/g.pids" ] && [ "$(wc -l < "$W/tmp/g.pids")" -ge 3 ] && break; sleep 0.1; done
    sleep 0.3
    before=0; for p in $(cat "$W/tmp/g.pids"); do alive "$p" && before=$((before + 1)); done
    [ $how = stopped ] && kill -STOP $P
    alive $P && proot=alive || proot=gone
    kill -KILL $P; wait $P 2>/dev/null || true; sleep 0.5
    left=0; for p in $(cat "$W/tmp/g.pids"); do alive "$p" && { left=$((left + 1)); kill -9 "$p"; }; done
    check "sigkill-proot-$how" "proot alive, 3 running, 0 left" "proot $proot, $before running, $left left"
done

if [ "$fails" -eq 0 ]; then echo "all signals checks passed"; else echo "$fails check(s) failed"; exit 1; fi
