#!/usr/bin/env bash
# Host test of faked hard links (--link2symlink with patch 0007, and the
# per-tree link stores and EXDEV rule of --ratbox-xdev): renaming and
# removing directories that hold links, cp -a, the store hidden from
# listings, O_TMPFILE + linkat, git (objects are hard links), links made
# in the old format. Builds proot for the build machine (as
# usb-host-test.sh does) and runs the host's programs under it, on a small
# rootfs with /home and /tmp bound from their own directories, as the app
# does. No phone needed.
#
#   native/test/l2s-host-test.sh            # build + test
#   KEEP=1 native/test/l2s-host-test.sh     # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/l2s-host-test.sh   # reuse a host build
#
# Needs: gcc, make, talloc (headers + lib), python3, git.
# See native/README.md → Hardlinks.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-l2s-test.XXXXXX")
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
R=$W/rootfs H=$W/home T=$W/tmp
mkdir -p "$PROOT_TMP_DIR" "$R/work" "$R/home" "$R/tmp" "$H/u" "$T"
for d in bin sbin lib lib64; do [ -e "/$d" ] && ln -s "usr/$d" "$R/$d" 2>/dev/null; done
[ -L /lib64 ] || [ ! -e /lib64 ] || { rm -f "$R/lib64"; ln -s usr/lib64 "$R/lib64"; }

g() {  # a guest shell command
    "$PROOT" -0 --link2symlink --ratbox-xdev -r "$R" -b /usr -b /etc -b /proc -b /dev -b /sys \
        -b "$H:/home" -b "$T:/tmp" -w / \
        /usr/bin/env -i PATH=/usr/bin:/bin HOME=/home/u LANG=C.UTF-8 \
        GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@x GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@x \
        GIT_CONFIG_NOSYSTEM=1 /bin/sh -c "$1"
}
fails=0
check() {  # name expected guest-command
    local got; got=$(g "$3" 2>&1 | tr '\n' ' ' | sed 's/ *$//') || true
    if [ "$got" = "$2" ]; then printf 'PASS %-24s %s\n' "$1" "$got"
    else printf 'FAIL %-24s got "%s", want "%s"\n' "$1" "$got" "$2"; fails=$((fails + 1)); fi
}
hcheck() {  # name expected host-command (state of the host directories)
    local got; got=$(eval "$3" 2>&1 | tr '\n' ' ' | sed 's/ *$//') || true
    if [ "$got" = "$2" ]; then printf 'PASS %-24s %s\n' "$1" "$got"
    else printf 'FAIL %-24s got "%s", want "%s"\n' "$1" "$got" "$2"; fails=$((fails + 1)); fi
}
stores() { find "$R/.l2s" "$H/.l2s" "$T/.l2s" -mindepth 1 2>/dev/null | wc -l; }

echo "==> checks"
check rename-dir        "hi hi 2 same" 'cd /home/u && mkdir a && echo hi > a/f && ln a/f a/g && mv a b && cat b/f b/g && stat -c %h b/f && [ "$(stat -c %i b/f)" = "$(stat -c %i b/g)" ] && echo same'
check rename-parent     "x x"          'cd /home/u && mkdir -p c/sub && echo x > c/f && ln c/f c/sub/g && mv c c2 && cat c2/sub/g c2/f'
check names-clean       "f g"          'ls -A /home/u/b'
check rm-rf-3-links     "gone"         'cd /home/u && mkdir r && echo y > r/f && ln r/f r/g && ln r/f r/h && rm -rf r && [ ! -e r ] && echo gone'
check cp-a              "f g 2 2 same" 'cd /home/u && mkdir p && echo z > p/f && ln p/f p/g && cp -a p q && ls -A q | tr "\n" " " && stat -c %h q/f q/g | tr "\n" " " && [ "$(stat -c %i q/f)" = "$(stat -c %i q/g)" ] && echo same'
check hidden-in-listing "u"            'ls -A /home'
check store-reachable   "yes"          'ls -A /home/.l2s | grep -q "^\.l2s\." && echo yes'
hcheck store-on-host    "yes"          '[ -d "$H/.l2s" ] && echo yes'
check store-per-tree    "t w"          'echo t > /tmp/t1 && ln /tmp/t1 /tmp/t2 && cat /tmp/t2 && mkdir -p /work && echo w > /work/w1 && ln /work/w1 /work/w2 && cat /work/w2'
hcheck stores-in-trees  "1 1"          'echo $(ls -A "$T/.l2s" | grep -c "^\.l2s\.t1[0-9]*$") $(ls -A "$R/.l2s" | grep -c "^\.l2s\.w1[0-9]*$")'
check xdev              "EXDEV"        'ln /home/u/b/f /tmp/xx 2>&1 | grep -q "cross-device" && echo EXDEV'
check last-link-removed "0"            'rm -rf /home/u/b /home/u/c2 /home/u/p /home/u/q /tmp/t1 /tmp/t2 /work/w1 /work/w2; ls -A /home/.l2s /tmp/.l2s /.l2s | grep -c "^\.l2s\."'
hcheck stores-empty     "0"            'stores'
check same-names        "200 2"        'cd /home/u && for i in $(seq 200); do mkdir -p n/$i && echo $i > n/$i/package.json && ln n/$i/package.json n/$i/copy.json; done && ls -A /home/.l2s | grep -c "package.json[0-9]*$" && stat -c %h n/77/copy.json && rm -rf n'
cat > "$H/u/tmpf.py" <<'EOF'
import ctypes, errno, os
libc = ctypes.CDLL(None, use_errno=True)
def linkat(src, dst):  # linkat(AT_FDCWD, src, AT_FDCWD, dst, AT_SYMLINK_FOLLOW), as open(2) suggests
    if libc.linkat(-100, src.encode(), -100, dst.encode(), 0x400) == 0: return 'ok'
    return errno.errorcode[ctypes.get_errno()]
out = []
for i, fmt in enumerate(('/proc/self/fd/%d', '/proc/%d/fd/%%d' % os.getpid(), '/proc/thread-self/fd/%d')):
    fd = os.open('.', os.O_TMPFILE | os.O_WRONLY, 0o644); os.write(fd, b'tmpfile')
    name = 'tl%d' % i
    r = linkat(fmt % fd, name)
    out.append('%s:%s' % (r, open(name).read() if r == 'ok' and not os.path.islink(name) else '-'))
out.append(linkat('/proc/self/fd/%d' % fd, 'tl0'))   # an existing name: EEXIST, never replaced
print(' '.join(out))
EOF
cat > "$H/u/race.py" <<'EOF'
# npm's cache (cacache): link(tmp, dest), then unlink(tmp) and chmod(dest)
# at the same time, in two threads. Any name of the file must stay valid.
import os, threading
errors = 0
os.makedirs('race', exist_ok=True)
for i in range(300):
    src, dst = 'race/t%d' % i, 'race/c%d' % i
    open(src, 'w').write('x')
    os.link(src, dst)
    def a():
        global errors
        try: os.unlink(src)
        except OSError: errors += 1
    def b():
        global errors
        try: os.chmod(dst, 0o444); open(dst).read()
        except OSError: errors += 1
    ts = [threading.Thread(target=a), threading.Thread(target=b)]
    [t.start() for t in ts]; [t.join() for t in ts]
print(errors, len(os.listdir('race')))
EOF
check concurrent-names  "0 300"        'cd /home/u && python3 race.py && rm -rf race race.py'
check name-max          "255 ok, link ok, 256 ENAMETOOLONG" 'cd /home/u && python3 -c "
import os, errno
f = \"n\" * 255; open(f, \"w\").write(\"x\"); os.link(f, \"short\"); ok = open(\"short\").read() == \"x\"
os.unlink(f); os.unlink(\"short\")
try: open(\"n\" * 256, \"w\")
except OSError as e: print(\"255 ok, link %s, 256 %s\" % (\"ok\" if ok else \"bad\", errno.errorcode[e.errno]))
"'
check o-tmpfile-linkat  "ok:tmpfile ok:tmpfile ok:tmpfile EEXIST" 'cd /home/u && python3 tmpf.py && rm -f tl0 tl1 tl2 tmpf.py'
check git-objects       "ok"           'cd /home/u && git init -q -b main r1 && cd r1 && for i in 1 2 3; do echo $i > f$i && git add f$i && git commit -qm c$i; done && git fsck --no-progress --no-dangling >/dev/null && echo ok'
check git-garbage       "garbage: 0"   'cd /home/u/r1 && git count-objects -v | grep "^garbage:"'
check git-local-clone   "c3 c3"        'cd /home/u && git -C r1 gc -q && git clone -q r1 r2 && mv r1 r1-renamed && mv r2 r2-renamed && git -C r1-renamed log -1 --format=%s && git -C r2-renamed log -1 --format=%s'
check git-push-quarantine "c4"         'cd /home/u && git init -q --bare -b main b.git && git -C r1-renamed push -q /home/u/b.git main && cd r2-renamed && echo 4 > f4 && git add f4 && git commit -qm c4 && git push -q /home/u/b.git main && mv /home/u/b.git /home/u/b2.git && git -C /home/u/b2.git log -1 --format=%s main'
check git-fsck-after    "ok"           'cd /home/u && git -C b2.git fsck --no-progress --no-dangling >/dev/null && git -C r2-renamed fsck --no-progress --no-dangling >/dev/null && echo ok'
check git-cleanup       "0"            'cd /home/u && rm -rf r1-renamed r2-renamed b2.git && ls -A /home/.l2s | wc -l'
# A link made in the old format (files next to the names), by hand on the host.
mkdir -p "$H/u/old"; echo old > "$H/u/old/.l2s.f0001.0002"
ln -s "$H/u/old/.l2s.f0001.0002" "$H/u/old/.l2s.f0001"
ln -s "$H/u/old/.l2s.f0001" "$H/u/old/f"; ln -s "$H/u/old/.l2s.f0001" "$H/u/old/g"
check old-format-read   "old old 2"    'cd /home/u/old && cat f g && stat -c %h f'
check old-format-link   "3"            'cd /home/u/old && ln f h && stat -c %h h'
check old-format-unlink "0"            'cd /home/u && rm old/f old/g old/h && ls -A old | wc -l'

echo "$fails failure(s)"
[ "$fails" -eq 0 ]
