#!/usr/bin/env bash
# Host test of --ratbox-boost (native/ext/boost.c, patch 0003's wake-up): the
# startup boost done by proot. Runs guest shells under proot with -r / and
# the boost on CPU 1 (the build machine has no big.LITTLE cores; any CPU
# set works), and reads Cpus_allowed_list of the guest processes from
# inside and from the host. Checks: no boost without the flag file; a
# program started by the init gets the CPUs, its descendants too;
# sched_getaffinity (nproc) answers every CPU meanwhile; the release after
# 4 s, also for a program that makes no syscall then (the loop's wake-up);
# a program started after that is boosted again; taskset's affinity
# survives the release; one boost per parent at a time; at most 3 at once. Builds proot
# for the build machine (as usb-host-test.sh does). No phone needed.
#
#   native/test/boost-host-test.sh
#   KEEP=1 native/test/boost-host-test.sh   # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/boost-host-test.sh   # reuse a host build
#
# Also --ratbox-eco (power saving's cores, the same file): the restriction to
# CPU 0 from the start, by signal 63 and by a new process; nproc/taskset -p
# answering the base; taskset's choice narrowed or kept; threads; proot
# itself; the base back when it goes off; a reset (Android's cpuset move)
# re-asserted by the next signal; a proot started by a narrowed thread
# (every CPU is its base).
#
# Needs: gcc, make, talloc (headers + lib), python3, taskset, ≥ 3 CPUs.
# See native/README.md → Startup boost.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-boost-test.XXXXXX")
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
PROOT=$(realpath "$PROOT")
export PROOT_LOADER=$(realpath "$PROOT_LOADER")
export PROOT_TMP_DIR=$W/ptmp
mkdir -p "$PROOT_TMP_DIR"

[ "$(nproc)" -ge 3 ] || { echo "SKIP: needs at least 3 CPUs"; exit 0; }
ALL=$(sed -n 's/^Cpus_allowed_list:[[:space:]]*//p' /proc/self/status)
NPROC=$(nproc)
FLAG=$W/boost-on
FLAGS=(-0 --ratbox-ids --ratbox-onestop "--ratbox-boost=1:$FLAG")
g() { "$PROOT" "${FLAGS[@]}" -r / -w / sh -c "$1"; }   # the guest's init: sh
# The calling process's CPUs, from inside (the ": ;" keeps sh from exec'ing it).
CPUS='sed -n "s/^Cpus_allowed_list:[[:space:]]*//p" /proc/self/status'

fails=0
expect() {  # name expected actual
    if [ "$2" = "$3" ]; then printf 'PASS %-34s %s\n' "$1" "$3"
    else printf 'FAIL %-34s expected [%s], got [%s]\n' "$1" "$2" "$3"; fails=$((fails + 1)); fi
}

rm -f "$FLAG"
expect "no flag file: not boosted" "$ALL" "$(g "$CPUS; :")"
touch "$FLAG"
expect "the init itself: never boosted" "$ALL" "$(g "$CPUS")"
expect "a program the init starts" "1" "$(g "$CPUS; :")"
expect "what it starts meanwhile" "1" "$(g "sh -c '$CPUS; :'; :")"
expect "nproc while boosted (all CPUs)" "$NPROC" "$(g "nproc; :")"
expect "taskset -p of a boosted process" "$ALL" "$(g "sh -c 'taskset -cp \$\$ | sed \"s/.*: //\"; :'; :")"
# The program's own CPUs after 4 s (read from its child: /proc/<the program>/status).
OWN='sed -n "s/^Cpus_allowed_list:[[:space:]]*//p" /proc/$$/status'
expect "after 4 s: its parent's CPUs" "$ALL" "$(g "sh -c 'sleep 4.5; $OWN'; :")"
expect "a program it starts then" "1" "$(g "sh -c 'sleep 4.5; $CPUS; :'; :")"
expect "nproc after the boost" "$NPROC" "$(g "sh -c 'sleep 4.5; nproc'; :")"
expect "taskset's own CPUs kept" "0" "$(g "taskset -c 0 sh -c 'sleep 4.5; $OWN'; :")"
expect "parent's last boost still on" "$ALL" "$(g "sleep 2 & $CPUS; wait")"
expect "parent's last boost over" "1" "$(g "sleep 0.2; $CPUS; :")"
# Three parents each with a boosted child (the init's own one released by then), then a fourth.
# ("; :" keeps sh from exec'ing its last command, so that it's a new process.)
expect "at most 3 at once" "$ALL" "$(g "for i in 1 2 3; do sh -c 'sleep 4.3; sleep 2; :' & done; sleep 4.8; sh -c '$CPUS; :'; wait")"
expect "a slot freed by an exit" "1" "$(g "for i in 1 2 3; do sh -c 'sleep 4.3; sleep 0.3; :' & done; sleep 4.9; sh -c '$CPUS; :'; wait")"

# Released without any tracee event: a spinning program (no syscall), read from the host.
g "python3 -c 'import time
t = time.monotonic()
while time.monotonic() - t < 6: pass'; :" &
GPID=$!
sleep 1.5
SPIN=$(pgrep -f -n "while time.monotonic" || true)
early=$(sed -n 's/^Cpus_allowed_list:[[:space:]]*//p' "/proc/$SPIN/status" 2>/dev/null || echo gone)
sleep 3.5
late=$(sed -n 's/^Cpus_allowed_list:[[:space:]]*//p' "/proc/$SPIN/status" 2>/dev/null || echo gone)
wait "$GPID" || true
expect "spinning program at 1.5 s (host view)" "1" "$early"
expect "spinning program at 5 s (host view)" "$ALL" "$late"

rm -f "$FLAG"

# --- --ratbox-eco (power saving's cores): CPU 0 here --------------------------------------
# The flag file at start, a switch by signal 63 from proot's parent (this shell: the guest is a
# child of proot, proot a child of the bash running g_eco's subshell), new processes and
# threads, taskset, nproc, proot itself, and the base coming back.
ECO=$W/eco-on
EFLAGS=(-0 --ratbox-ids --ratbox-onestop --ratbox-freeze "--ratbox-boost=1:$FLAG" "--ratbox-eco=0:$ECO")
ge() { "$PROOT" "${EFLAGS[@]}" -r / -w / sh -c "$1"; }
aff() { sed -n 's/^Cpus_allowed_list:[[:space:]]*//p' "/proc/$1/status" 2>/dev/null || echo gone; }
status() { cat "$PROOT_TMP_DIR"/ratbox-eco/* 2>/dev/null | cut -d' ' -f1 | head -1; }
rm -f "$ECO"
expect "eco: no file, not narrowed" "$ALL" "$(ge "$CPUS; :")"
touch "$ECO"
expect "eco: file at start: the init" "0" "$(ge "$CPUS")"
expect "eco: a program started" "0" "$(ge "sh -c '$CPUS; :'; :")"
expect "eco: nproc answers the base" "$NPROC" "$(ge "nproc; :")"
expect "eco: taskset -p answers the base" "$ALL" "$(ge "sh -c 'taskset -cp \$\$ | sed \"s/.*: //\"; :'; :")"
expect "eco: taskset -c 2 kept (outside)" "2" "$(ge "taskset -c 2 sh -c '$CPUS; :'; :")"
expect "eco: taskset -c 0,2 narrowed" "0" "$(ge "taskset -c 0,2 sh -c '$CPUS; :'; :")"
expect "eco: a thread" "0" "$(ge "python3 -c 'import threading
def f(): print(open(\"/proc/self/task/%d/status\" % threading.get_native_id()).read().split(\"Cpus_allowed_list:\")[1].split()[0])
t = threading.Thread(target=f); t.start(); t.join()'; :")"

# The startup boost under eco: base & the fast CPU (1) for 4 s, then the
# narrowed CPU (0), not every CPU.
touch "$FLAG"
expect "eco+boost: the init itself" "0" "$(ge "$CPUS")"
expect "eco+boost: a program started" "1" "$(ge "sh -c '$CPUS; :'; :")"
expect "eco+boost: what it starts meanwhile" "1" "$(ge "sh -c 'sh -c \"$CPUS; :\"; :'; :")"
expect "eco+boost: nproc meanwhile" "$NPROC" "$(ge "sh -c 'nproc; :'; :")"
expect "eco+boost: taskset -p meanwhile" "$ALL" "$(ge "sh -c 'taskset -cp \$\$ | sed \"s/.*: //\"; :'; :")"
expect "eco+boost: a thread meanwhile" "1" "$(ge "sh -c 'python3 -c \"import threading
def f(): print(open(\\\"/proc/self/task/%d/status\\\" % threading.get_native_id()).read().split(\\\"Cpus_allowed_list:\\\")[1].split()[0])
t = threading.Thread(target=f); t.start(); t.join()\"; :'; :")"
expect "eco+boost: after 4 s: narrowed" "0" "$(ge "sh -c 'sleep 4.5; $OWN'; :")"
expect "eco+boost: nproc after" "$NPROC" "$(ge "sh -c 'sleep 4.5; nproc'; :")"
expect "eco+boost: a program it starts then" "1" "$(ge "sh -c 'sleep 4.5; $CPUS; :'; :")"
expect "eco+boost: taskset -c 1 kept" "1" "$(ge "sh -c 'taskset -cp 1 \$\$ >/dev/null; sleep 4.5; $OWN'; :")"
expect "eco+boost: taskset -c 0,1 narrowed" "0" "$(ge "sh -c 'taskset -cp 0,1 \$\$ >/dev/null; sleep 4.5; $OWN'; :")"
# From the host: a spinner and proot during and after the boost; a reset during it (re-asserted
# to the boost); the mode switched off during a boost (kept until the release, then every CPU).
rm -f "$PROOT_TMP_DIR"/ratbox-eco/*
( exec "$PROOT" "${EFLAGS[@]}" -r / -w / sh -c "python3 -c 'import time
t = time.monotonic()
while time.monotonic() - t < 6.5: pass'; :" ) &
PPROOT=$!
sleep 1.2
SPIN=$(pgrep -f -n "while time.monotonic" || true)
expect "eco+boost: spinner at 1.2 s" "1" "$(aff "$SPIN")"
expect "eco+boost: proot at 1.2 s" "$ALL" "$(aff "$PPROOT")"
taskset -pc "$ALL" "$SPIN" >/dev/null; kill -63 "$PPROOT"; sleep 0.4
expect "eco+boost: reset re-asserted to the boost" "1" "$(aff "$SPIN")"
sleep 3.5
expect "eco+boost: spinner at 5 s" "0" "$(aff "$SPIN")"
expect "eco+boost: proot at 5 s" "0" "$(aff "$PPROOT")"
wait "$PPROOT" || true
( exec "$PROOT" "${EFLAGS[@]}" -r / -w / sh -c "python3 -c 'import time
t = time.monotonic()
while time.monotonic() - t < 6.5: pass'; :" ) &
PPROOT=$!
sleep 1.2
SPIN=$(pgrep -f -n "while time.monotonic" || true)
rm -f "$ECO"; kill -63 "$PPROOT"; sleep 0.4
expect "eco+boost: off during a boost: kept" "1" "$(aff "$SPIN")"
expect "eco+boost: off during a boost: proot" "$ALL" "$(aff "$PPROOT")"
sleep 3.5
expect "eco+boost: off, after the release" "$ALL" "$(aff "$SPIN")"
wait "$PPROOT" || true
# The mode switched on during a boost: released at once, narrowed.
( exec "$PROOT" "${EFLAGS[@]}" -r / -w / sh -c "python3 -c 'import time
t = time.monotonic()
while time.monotonic() - t < 3: pass'; :" ) &
PPROOT=$!
sleep 1.2
SPIN=$(pgrep -f -n "while time.monotonic" || true)
early=$(aff "$SPIN")
touch "$ECO"; kill -63 "$PPROOT"; sleep 0.4
expect "eco+boost: before the switch on" "1" "$early"
expect "eco+boost: on during a boost: narrowed" "0" "$(aff "$SPIN")"
expect "eco+boost: on during a boost: proot" "0" "$(aff "$PPROOT")"
wait "$PPROOT" || true
rm -f "$FLAG"

# Switching a running guest by signal, read from the host: a spinner, proot and the status file.
rm -f "$ECO" "$PROOT_TMP_DIR"/ratbox-eco/*
( exec "$PROOT" "${EFLAGS[@]}" -r / -w / sh -c "python3 -c 'import time
t = time.monotonic()
while time.monotonic() - t < 12: pass'; :" ) &
PPROOT=$!
sleep 1.5
SPIN=$(pgrep -f -n "while time.monotonic" || true)
expect "eco: spinner before" "$ALL" "$(aff "$SPIN")"
expect "eco: status before" "off" "$(status)"
touch "$ECO"; kill -63 "$PPROOT"; sleep 0.5
expect "eco: spinner after signal (on)" "0" "$(aff "$SPIN")"
expect "eco: proot itself (on)" "0" "$(aff "$PPROOT")"
expect "eco: status (on)" "on" "$(status)"
# Android's cpuset moves reset affinities (stand-in: taskset from outside); the next signal re-asserts.
taskset -pc "$ALL" "$SPIN" >/dev/null; taskset -pc "$ALL" "$PPROOT" >/dev/null
kill -63 "$PPROOT"; sleep 0.5
expect "eco: reset spinner re-asserted" "0" "$(aff "$SPIN")"
expect "eco: reset proot re-asserted" "0" "$(aff "$PPROOT")"
expect "eco: status counts the reset" "reset=2" "$(cat "$PROOT_TMP_DIR"/ratbox-eco/* | grep -o 'reset=[0-9]*')"
rm -f "$ECO"; kill -63 "$PPROOT"; sleep 0.5
expect "eco: spinner after signal (off)" "$ALL" "$(aff "$SPIN")"
expect "eco: proot itself (off)" "$ALL" "$(aff "$PPROOT")"
expect "eco: status (off)" "off" "$(status)"
# Not signalled: a new process makes proot look at the file.
touch "$ECO"; ( cd / && kill -0 "$PPROOT" ); sleep 0.3
expect "eco: unsignalled, no new process" "$ALL" "$(aff "$SPIN")"
wait "$PPROOT" || true
rm -f "$ECO"
( exec "$PROOT" "${EFLAGS[@]}" -r / -w / sh -c "sleep 1; touch $ECO; sleep 0.2; true; sh -c ':'; sleep 0.3; $CPUS" ) > "$W/eco-new.txt"
expect "eco: unsignalled, after a new process" "0" "$(cat "$W/eco-new.txt")"
# A taskset choice made while on: narrowed, then back as it was set when the mode goes off.
rm -f "$ECO"
( exec "$PROOT" "${EFLAGS[@]}" -r / -w / sh -c "sleep 1; taskset -c 0-1 sh -c 'sleep 0.5; $OWN; sleep 1.5; $OWN'; :" ) > "$W/eco-own.txt" &
PPROOT=$!; sleep 0.7; touch "$ECO"; kill -63 "$PPROOT"; sleep 1.5; rm -f "$ECO"; kill -63 "$PPROOT"; wait "$PPROOT" || true
expect "eco: taskset while on, then off" "0 0-1" "$(tr '\n' ' ' < "$W/eco-own.txt" | sed 's/ $//')"
# Started by a narrowed thread (the app's, while the mode is on): the base is every CPU, not the narrowed mask.
touch "$ECO"
( exec taskset -c 0 "$PROOT" "${EFLAGS[@]}" -r / -w / sh -c "sleep 1; nproc; $CPUS; sleep 1.5; $CPUS" ) > "$W/eco-inh.txt" &
PPROOT=$!; sleep 1.7; rm -f "$ECO"; kill -63 "$PPROOT"; sleep 0.3
expect "eco: started narrowed, proot back to all" "$ALL" "$(aff "$PPROOT")"
wait "$PPROOT" || true
expect "eco: started narrowed: nproc, on, off" "$NPROC 0 $ALL" "$(tr '\n' ' ' < "$W/eco-inh.txt" | sed 's/ $//')"
rm -f "$ECO"

echo "==> $fails failure(s)"
[ "$fails" -eq 0 ]
