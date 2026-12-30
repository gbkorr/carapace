#!/usr/bin/env bash
# Host test of the ID emulation on execve (fake_id0 with patch 0006, under
# -0 --ratbox-ids): saved IDs, setuid/setgid programs, privilege drops and
# AT_SECURE. Builds proot for the build machine (as usb-host-test.sh does)
# and runs a small probe program under it with -r /. No phone needed.
#
#   native/test/ids-host-test.sh            # build + test
#   KEEP=1 native/test/ids-host-test.sh     # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/ids-host-test.sh   # reuse a host build
#
# Needs: gcc, make, talloc (headers + lib). See native/README.md → Identities.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-ids-test.XXXXXX")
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
mkdir -p "$PROOT_TMP_DIR"

# idt show                  -> "uid r e s gid r e s secure S"
# idt drop PROG ARGS...     -> setegid(getgid()); setgid(getgid()) (ssh-agent's drop), then exec
# idt user ID PROG ARGS...  -> as root: setgroups, setresgid, setresuid to ID, then exec
cat > "$W/idt.c" <<'EOF'
#define _GNU_SOURCE
#include <grp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/auxv.h>
#include <unistd.h>
int main(int argc, char **argv)
{
	uid_t r, e, s; gid_t gr, ge, gs;
	if (argc > 1 && strcmp(argv[1], "show") == 0) {
		getresuid(&r, &e, &s); getresgid(&gr, &ge, &gs);
		printf("uid %u %u %u gid %u %u %u secure %lu\n", r, e, s, gr, ge, gs, getauxval(AT_SECURE));
		return 0;
	}
	if (argc > 2 && strcmp(argv[1], "drop") == 0) {
		if (setegid(getgid()) < 0 || setgid(getgid()) < 0) { perror("drop"); return 1; }
		execv(argv[2], argv + 2); perror("execv"); return 1;
	}
	if (argc > 3 && strcmp(argv[1], "user") == 0) {
		unsigned id = atoi(argv[2]); gid_t g = id;
		if (setgroups(1, &g) < 0 || setresgid(id, id, id) < 0 || setresuid(id, id, id) < 0) { perror("user"); return 1; }
		execv(argv[3], argv + 3); perror("execv"); return 1;
	}
	return 2;
}
EOF
gcc -O2 -o "$W/idt" "$W/idt.c"
cp "$W/idt" "$W/idt-sgid"; chmod 2755 "$W/idt-sgid"
cp "$W/idt" "$W/idt-suid"; chmod 4755 "$W/idt-suid"
cp "$W/idt" "$W/idt-sgid-noexec"; chmod 2744 "$W/idt-sgid-noexec"   # setgid without g+x: not setgid

run() { "$PROOT" -0 --ratbox-ids -r / "$@"; }
I=$W/idt
fails=0
check() {  # name expected command...
    local name=$1 want=$2; shift 2
    local got; got=$(run "$@" 2>&1 | tail -1) || true
    if [ "$got" = "$want" ]; then printf 'PASS %-28s %s\n' "$name" "$got"
    else printf 'FAIL %-28s got "%s", want "%s"\n' "$name" "$got" "$want"; fails=$((fails + 1)); fi
}

echo "==> checks"
check root-plain            "uid 0 0 0 gid 0 0 0 secure 0"              "$I" show
check root-setgid           "uid 0 0 0 gid 0 0 0 secure 0"              "$W/idt-sgid" show
check user-plain            "uid 1000 1000 1000 gid 1000 1000 1000 secure 0" "$I" user 1000 "$I" show
check user-setgid           "uid 1000 1000 1000 gid 1000 0 0 secure 1"  "$I" user 1000 "$W/idt-sgid" show
check user-setuid           "uid 1000 0 0 gid 1000 1000 1000 secure 1"  "$I" user 1000 "$W/idt-suid" show
check user-setgid-no-gx     "uid 1000 1000 1000 gid 1000 1000 1000 secure 0" "$I" user 1000 "$W/idt-sgid-noexec" show
# ssh-agent: a setgid program drops its group with setgid(getgid()) and
# starts the session; the next program must look unprivileged (GTK, D-Bus).
check setgid-drop-exec      "uid 1000 1000 1000 gid 1000 1000 1000 secure 0" "$I" user 1000 "$W/idt-sgid" drop "$I" show
# sudo's pattern: setuid root, then root for good, then the command.
check setuid-to-root-exec   "uid 0 0 0 gid 0 0 0 secure 0"              "$I" user 1000 "$W/idt-suid" user 0 "$I" show
# A user that keeps no capability after exec can't become root again.
check user-no-caps-after-exec "user: Operation not permitted"          "$I" user 1000 "$I" user 0 "$I" show

echo "$fails failure(s)"
[ "$fails" -eq 0 ]
