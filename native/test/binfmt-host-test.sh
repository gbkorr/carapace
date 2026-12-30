#!/usr/bin/env bash
# Host test of --ratbox-binfmt (native/ext/binfmt.c, patch 0014): binfmt_misc
# emulated from the guest's update-binfmts registrations (/var/lib/binfmts,
# binfmt-support's ten-line admin files). A rootfs with registrations by
# magic (a JAR's PK\x03\x04), by magic with an offset and a mask, by
# extension, and two for one magic of which only one has a detector; the
# interpreter is a #! script that prints its argv. Checked: each runs through
# its interpreter with the kernel's argv (interpreter, the file's path, the
# arguments), also found through PATH and by a relative path; a file that
# matches nothing, ELF programs and #! scripts behave as before; without the
# option ENOEXEC as before. Builds proot for the build machine. No phone
# needed.
#
#   native/test/binfmt-host-test.sh          # build + test
#   KEEP=1 native/test/binfmt-host-test.sh   # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/binfmt-host-test.sh   # reuse a host build
#
# Needs: gcc, make, patch, talloc (headers + lib), python3.
# See native/README.md → binfmt_misc, emulated.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-binfmt-test.XXXXXX")
[ -n "${KEEP:-}" ] || trap 'rm -rf "$W"' EXIT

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
mkdir -p "$PROOT_TMP_DIR" "$R/t/bin" "$R/tmp" "$R/usr" "$R/etc" "$R/proc" "$R/dev" "$R/var/lib/binfmts"
for d in bin sbin lib lib64; do [ -e "/$d" ] && ln -s "usr/$d" "$R/$d" 2>/dev/null; done
[ -L /lib64 ] || [ ! -e /lib64 ] || { rm -f "$R/lib64"; ln -s usr/lib64 "$R/lib64"; }

# The interpreters: #! scripts printing their name and argv.
for i in jar masked ext detected undetected; do
    printf '#!/bin/sh\necho "%s: $0 $*"\n' "$i" > "$R/t/$i-interp"; chmod +x "$R/t/$i-interp"
done
# Admin files: package, type, offset, magic, mask, interpreter, detector,
# credentials, preserve, fix_binary (blank lines for unset ones).
admin() { printf '%s\n' "$@" > "$R/var/lib/binfmts/$1"; }
admin jarwrapper magic 0 'PK\x03\x04' '' /t/jar-interp '' '' '' ''
admin masked magic 2 'RB\x00\x07' '\xff\xff\x00\xff' /t/masked-interp '' '' '' ''
admin rbx extension 0 rbx '' /t/ext-interp '' '' '' ''
admin a-detected magic 0 'ZZ' '' /t/detected-interp /t/no-such-detector '' '' ''
admin b-undetected magic 0 'ZZ' '' /t/undetected-interp '' '' '' ''
admin broken magic 0 'QQ'   # too short: ignored
printf 'PK\003\004rest of a jar' > "$R/t/bin/app.jar"
printf '..RB\377\007rest' > "$R/t/masked.bin"
printf 'plain text\n' > "$R/t/thing.rbx"
printf 'ZZtop' > "$R/t/zz.bin"
printf 'QQ' > "$R/t/qq.bin"
printf 'nothing registered\n' > "$R/t/other.bin"
printf '#!/bin/sh\necho "script: $0 $*"\n' > "$R/t/script.sh"
chmod +x "$R/t/bin/app.jar" "$R/t/masked.bin" "$R/t/thing.rbx" "$R/t/zz.bin" "$R/t/qq.bin" "$R/t/other.bin" "$R/t/script.sh"

g() {  # [proot options...] -- command...
    local opts=()
    while [ "$1" != -- ]; do opts+=("$1"); shift; done; shift
    timeout -s KILL 60 "$PROOT" -0 "${opts[@]}" -r "$R" -b /usr -b /etc -b /proc -b /dev -w /t \
        /usr/bin/env -i PATH=/t/bin:/usr/bin:/bin "$@" 2>&1
}
# execve itself, not a shell (dash runs a file that fails with ENOEXEC as a script).
EXEC='import os, sys
try: os.execv(sys.argv[1], sys.argv[1:])
except OSError as e: print("errno", e.errno, e.strerror)'

fails=0
check() {  # name want got
    if [ "$2" = "$3" ]; then printf 'PASS %-24s %s\n' "$1" "$3"
    else printf 'FAIL %-24s got "%s", want "%s"\n' "$1" "$3" "$2"; fails=$((fails + 1)); fi
}
B=--ratbox-binfmt
check jar-by-magic      "jar: /t/jar-interp /t/bin/app.jar a b"  "$(g $B -- python3 -c "$EXEC" /t/bin/app.jar a b)"
check jar-through-path  "jar: /t/jar-interp /t/bin/app.jar x"    "$(g $B -- sh -c 'app.jar x')"
check jar-relative      "jar: /t/jar-interp bin/app.jar"         "$(g $B -- python3 -c "$EXEC" bin/app.jar)"
check magic-offset-mask "masked: /t/masked-interp /t/masked.bin" "$(g $B -- python3 -c "$EXEC" /t/masked.bin)"
check by-extension      "ext: /t/ext-interp /t/thing.rbx 1"      "$(g $B -- python3 -c "$EXEC" /t/thing.rbx 1)"
check no-detector-first "undetected: /t/undetected-interp /t/zz.bin" "$(g $B -- python3 -c "$EXEC" /t/zz.bin)"
check broken-entry      "errno 8 Exec format error"              "$(g $B -- python3 -c "$EXEC" /t/qq.bin)"
check unregistered      "errno 8 Exec format error"              "$(g $B -- python3 -c "$EXEC" /t/other.bin)"
check script-unchanged  "script: /t/script.sh s"                 "$(g $B -- python3 -c "$EXEC" /t/script.sh s)"
check elf-unchanged     "elf"                                    "$(g $B -- python3 -c "$EXEC" /bin/echo elf)"
check without-option    "errno 8 Exec format error"              "$(g -- python3 -c "$EXEC" /t/bin/app.jar)"
# The app's other flags with it, as the app runs proot.
check app-flags "jar: /t/jar-interp /t/bin/app.jar" "$(g $B --kill-on-exit --link2symlink --sysvipc -L --ratbox-ids --ratbox-proc --ratbox-onestop -- python3 -c "$EXEC" /t/bin/app.jar)"

if [ "$fails" -eq 0 ]; then echo "all binfmt checks passed"; else echo "$fails check(s) failed"; exit 1; fi
