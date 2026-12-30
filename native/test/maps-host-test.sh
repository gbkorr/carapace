#!/usr/bin/env bash
# Host test of guest paths in /proc/<pid>/maps and smaps (--ratbox-proc,
# native/ext/proc.c): a program and its library in the rootfs, a file in a
# binding (/home), deleted files, memfds, the loader's lines, another
# process's and a thread's maps, and the VLC pattern (a library finds its
# own directory through the mapping that holds one of its functions).
# Builds proot for the build machine (as usb-host-test.sh does) and runs on
# a small rootfs with /home bound from its own directory, as the app does.
# No phone needed.
#
#   native/test/maps-host-test.sh            # build + test
#   KEEP=1 native/test/maps-host-test.sh     # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/maps-host-test.sh   # reuse a host build
#
# Needs: gcc, make, talloc (headers + lib), python3.
# See native/README.md → Synthesised /proc.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-maps-test.XXXXXX")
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
R=$W/rootfs H=$W/home
mkdir -p "$PROOT_TMP_DIR" "$R/opt/probe/bin" "$R/opt/probe/lib/probe/plugins" "$R/home" "$R/tmp" "$H/u"
for d in bin sbin lib lib64; do [ -e "/$d" ] && ln -s "usr/$d" "$R/$d" 2>/dev/null; done
[ -L /lib64 ] || [ ! -e /lib64 ] || { rm -f "$R/lib64"; ln -s usr/lib64 "$R/lib64"; }

# The VLC pattern (src/linux/dirs.c, config_GetLibDir): the mapping that
# holds one of the library's functions names the library's directory.
cat > "$W/libprobe.c" <<'EOF'
#include <stdio.h>
#include <string.h>
#include <unistd.h>
int probe_where(char *dir, size_t size)
{
    FILE *maps = fopen("/proc/self/maps", "re");
    char line[4096];
    int found = 0;
    while (maps != NULL && fgets(line, sizeof(line), maps) != NULL) {
        void *start, *end;
        char *path, *slash;
        if (sscanf(line, "%p-%p", &start, &end) < 2 || (void *) probe_where < start || (void *) probe_where >= end)
            continue;
        path = strchr(line, '/');
        if (path == NULL)
            break;
        path[strcspn(path, "\n")] = '\0';
        slash = strrchr(path, '/');
        *slash = '\0';
        snprintf(dir, size, "%s", path);
        found = 1;
        break;
    }
    if (maps != NULL)
        fclose(maps);
    return found;
}
EOF
cat > "$W/probe.c" <<'EOF'
#include <stdio.h>
#include <unistd.h>
int probe_where(char *dir, size_t size);
int main(int argc, char **argv)
{
    char dir[4096], plugins[4200];
    if (argc > 1) { sleep(1); return 0; }   /* for a look at its maps from outside */
    if (!probe_where(dir, sizeof(dir))) { puts("no-mapping"); return 1; }
    snprintf(plugins, sizeof(plugins), "%s/probe/plugins", dir);
    printf("%s %s\n", dir, access(plugins, R_OK) == 0 ? "plugins-found" : "plugins-missing");
    return 0;
}
EOF
gcc -O2 -shared -fPIC -o "$R/opt/probe/lib/libprobe.so" "$W/libprobe.c"
# shellcheck disable=SC2016  # $ORIGIN is for the linker
gcc -O2 -o "$R/opt/probe/bin/probe" "$W/probe.c" -L"$R/opt/probe/lib" -lprobe -Wl,-rpath,'$ORIGIN/../lib'
cp "$R/opt/probe/bin/probe" "$H/u/probe2"
cp "$R/opt/probe/lib/libprobe.so" "$H/u/"

# shellcheck disable=SC2086  # $OPTS unquoted on purpose: empty means no option
g() {  # a guest shell command; $OPTS: extra proot options
    "$PROOT" -0 ${OPTS---ratbox-proc} -r "$R" -b /usr -b /etc -b /proc -b /dev -b /sys \
        -b "$H:/home" -w / \
        /usr/bin/env -i PATH=/usr/bin:/bin HOME=/home/u LANG=C.UTF-8 /bin/sh -c "$1"
}
fails=0
check() {  # name expected guest-command
    local got; got=$(g "$3" 2>&1 | tr '\n' ' ' | sed 's/ *$//') || true
    if [ "$got" = "$2" ]; then printf 'PASS %-22s %s\n' "$1" "$got"
    else printf 'FAIL %-22s got "%s", want "%s"\n' "$1" "$got" "$2"; fails=$((fails + 1)); fi
}

echo "==> checks"
# What the kernel would show for this process, mapping by mapping.
check other-process "/opt/probe/bin/probe /opt/probe/lib/libprobe.so" \
    "/opt/probe/bin/probe sleep & sleep 0.3; sed 's/.* //' /proc/\$!/maps | grep /opt/ | uniq; wait"
check vlc-pattern "/opt/probe/lib plugins-found" "/opt/probe/bin/probe"
check binding-path "/home/u plugins-missing" "LD_LIBRARY_PATH=/home/u /home/u/probe2"
LOADER_DIR=$(dirname "$(realpath "$PROOT_LOADER")")
check no-host-paths "0" "cat /proc/self/maps /proc/self/smaps | grep -c -e '$W' -e '$LOADER_DIR' || true"
# The loader is mapped first (lowest address) on x86_64 and arm64.
check loader-anonymous "00000000 00:00 0" \
    "head -1 /proc/self/maps | cut -d' ' -f3- | sed 's/ *\$//'"
check smaps-header "/opt/probe/bin/probe" \
    "/opt/probe/bin/probe sleep & sleep 0.3; grep '^[0-9a-f]*-' /proc/\$!/smaps | grep -m1 -o ' /opt/probe/bin/probe\$' | sed 's/^ //'; wait"
check smaps-fields "yes" "grep -q '^Rss:' /proc/self/smaps && grep -q '^VmFlags:' /proc/self/smaps && echo yes"
check deleted-file "/home/u/gone (deleted)" \
    "python3 -c '
import mmap, os
f = open(\"/home/u/gone\", \"w+b\"); f.write(b\"x\" * 4096); f.flush()
m = mmap.mmap(f.fileno(), 4096); os.unlink(\"/home/u/gone\")
print([l.split(None, 5)[5] for l in open(\"/proc/self/maps\") if \"gone\" in l][0])'"
check memfd-kept "/memfd:ratbox-test (deleted)" \
    "python3 -c '
import mmap, os
fd = os.memfd_create(\"ratbox-test\"); os.ftruncate(fd, 4096); m = mmap.mmap(fd, 4096)
print([l.split(None, 5)[5].rstrip() for l in open(\"/proc/self/maps\") if \"memfd\" in l][0])'"
check task-maps "/usr/bin/python3" \
    "python3 -c '
import os, threading, glob
t = threading.Thread(target=lambda: None); t.start(); t.join()
tid = sorted(os.listdir(\"/proc/self/task\"))[-1]
print(\"/usr/bin/python3\" if any(\"/usr/bin/python3\" in l and \"$W\" not in l for l in open(\"/proc/self/task/%s/maps\" % tid)) else \"no\")'"
check fd-reread "same" "python3 -c '
f = open(\"/proc/self/maps\"); a = f.read(); f.seek(0); b = f.read()
print(\"same\" if a == b and \"/usr/bin/python3\" in a else \"differs\")'"
# Opt-in: without --ratbox-proc the host paths stay (as proot had them).
OPTS="" check option-off "host-path" "grep -q '$R/opt/probe' /proc/self/maps 2>/dev/null; /opt/probe/bin/probe | grep -q '$R' && echo host-path"

echo
if [ "$fails" -eq 0 ]; then echo "all maps checks passed"; else echo "$fails check(s) failed"; exit 1; fi
