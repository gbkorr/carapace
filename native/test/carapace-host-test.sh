#!/usr/bin/env bash
# Host test of Carapace's session isolation (native/ext/carapace.c, secret.c,
# loopback.c): --carapace-rw (writes outside the session's directories fail
# as on a read-only mount, a read-only file bound inside a writable
# directory stays read-only, a socket proot moved to a shorter name can be
# removed), --carapace-pids (other processes, on the host
# and in another proot instance, are hidden and unreachable; the session's
# own are not), --carapace-secret (a variable only the first process keeps:
# its children's environment, its /proc entries, memory and descriptors)
# and --carapace-lo (two sessions with their own loopback addresses: each
# reaches its own servers, not the other's or a host port it's denied; ::1
# binds fail, so dual-stack "localhost" servers like chromedriver start).
# Each check also runs without the options where that tells the filter's
# effect from the host's own permissions. Builds proot for the build
# machine. No phone needed.
#
#   native/test/carapace-host-test.sh          # build + test
#   KEEP=1 native/test/carapace-host-test.sh   # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/carapace-host-test.sh   # reuse a host build
#   CHROMEDRIVER=/path/to/chromedriver native/test/carapace-host-test.sh   # + a real chromedriver (host arch)
#
# Needs: gcc, make, patch, talloc (headers + lib), python3 (3.9+: pidfd_open), curl; node optional.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/carapace-test.XXXXXX")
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

# The guest: a rootfs whose /opt the host user can write (so only the
# filter refuses it), a session dir bound at /work, /tmp, and the "global
# CLAUDE.md" bound read-only into the session's home.
R=$W/rootfs
mkdir -p "$PROOT_TMP_DIR" "$R/t" "$R/opt" "$R/tmp" "$R/root" "$R/usr" "$R/etc" "$R/proc" "$R/sys" "$R/dev" "$R/work" \
         "$W/session/work/home" "$W/session/tmp" "$W/host"
for d in bin sbin lib lib64; do [ -e "/$d" ] && ln -s "usr/$d" "$R/$d" 2>/dev/null; done
echo original > "$R/opt/f"
echo "global instructions" > "$W/host/CLAUDE.md"
: > "$W/session/work/home/CLAUDE.md"
TAG=bt$$
FLAGS=(--kill-on-exit --link2symlink --sysvipc -L -0 --ratbox-ids --ratbox-proc --ratbox-dev
       --ratbox-xdev --ratbox-onestop "--ratbox-abstract=$TAG")
CARAPACE=("--carapace-rw=$W/session/work:$W/session/tmp" --carapace-pids)
g() {  # [--plain] guest command...: with (or, --plain, without) the Carapace options
    local extra=("${CARAPACE[@]}")
    if [ "$1" = --plain ]; then shift; extra=(); fi
    while [ "$1" = --with ]; do extra+=("$2"); shift 2; done
    timeout -s KILL 60 "$PROOT" "${FLAGS[@]}" -r "$R" -b /usr -b /etc -b /proc -b /sys \
        -b "$W/session/work:/work" -b "$W/session/tmp:/tmp" \
        -b "$W/host/CLAUDE.md:/work/home/CLAUDE.md" -w /work \
        "${extra[@]}" \
        /usr/bin/env -i PATH=/usr/bin:/bin HOME=/work/home LANG=C.UTF-8 "$@"
}

fails=0
check() {  # name want got
    if [ "$2" = "$3" ]; then printf 'PASS %-34s %s\n' "$1" "$3"
    else printf 'FAIL %-34s got "%s", want "%s"\n' "$1" "$3" "$2"; fails=$((fails + 1)); fi
}

# Each op prints "ok" or the errno name.
cat > "$R/t/op.py" <<'EOF'
import errno, os, sys
def run(op, *a):
    try:
        f = OPS[op]; f(*a); return "ok"
    except OSError as e:
        return errno.errorcode.get(e.errno, str(e.errno))
def write(p): open(p, "w").write("x")
def append(p): open(p, "a").write("x")
def read(p): open(p).read()
def rdcreat(p): os.close(os.open(p, os.O_RDONLY | os.O_CREAT))
def excl(p): os.close(os.open(p, os.O_WRONLY | os.O_CREAT | os.O_EXCL))
def fchmod(p):
    fd = os.open(p, os.O_RDONLY)
    try: os.fchmod(fd, 0o600)
    finally: os.close(fd)
def tmpfile(d): os.close(os.open(d, os.O_TMPFILE | os.O_WRONLY))
OPS = dict(write=write, append=append, read=read, rdcreat=rdcreat, excl=excl, fchmod=fchmod, tmpfile=tmpfile,
    mkdir=os.mkdir, makedirs=lambda p: os.makedirs(p, exist_ok=True), rmdir=os.rmdir, unlink=os.unlink,
    rename=os.rename, link=os.link, symlink=lambda t, p: os.symlink(t, p),
    chmod=lambda p: os.chmod(p, 0o600), utime=lambda p: os.utime(p),
    truncate=lambda p: os.truncate(p, 0), setxattr=lambda p: os.setxattr(p, "user.x", b"1"),
    listdir=os.listdir)
print(" ".join(run(*a.split("|")) for a in sys.argv[1:]))
EOF

echo "==> --carapace-rw"
check "control: /opt writable without it" "ok" "$(g --plain python3 /t/op.py 'write|/opt/control')"
rm -f "$R/opt/control"
check "write/append in /work, /tmp"       "ok ok ok" "$(g python3 /t/op.py 'write|/work/a' 'append|/work/a' 'write|/tmp/b')"
check "mkdir, rename, rm in /work"        "ok ok ok ok" "$(g python3 /t/op.py 'mkdir|/work/d' 'rename|/work/a|/work/d/a' 'unlink|/work/d/a' 'rmdir|/work/d')"
check "O_TMPFILE in /work"                "ok" "$(g python3 /t/op.py 'tmpfile|/work')"
check "write/append/truncate /opt/f"      "EROFS EROFS EROFS" "$(g python3 /t/op.py 'write|/opt/f' 'append|/opt/f' 'truncate|/opt/f')"
check "create in /opt"                    "EROFS EROFS EROFS" "$(g python3 /t/op.py 'write|/opt/new' 'mkdir|/opt/newd' 'symlink|x|/opt/sl')"
check "O_TMPFILE in /opt"                 "EROFS" "$(g python3 /t/op.py 'tmpfile|/opt')"
check "existing names: EEXIST"            "EEXIST EEXIST EEXIST" "$(g python3 /t/op.py 'mkdir|/opt' 'excl|/opt/f' 'symlink|x|/opt/f')"
check "missing names: ENOENT"             "ENOENT ENOENT" "$(g python3 /t/op.py 'unlink|/opt/nope' 'chmod|/opt/nope')"
check "makedirs(exist_ok) of /opt"        "ok" "$(g python3 /t/op.py 'makedirs|/opt')"
check "read, O_RDONLY|O_CREAT existing"   "ok ok" "$(g python3 /t/op.py 'read|/opt/f' 'rdcreat|/opt/f')"
check "unlink, rmdir, chmod, utime /opt"  "EROFS EROFS EROFS EROFS" "$(g python3 /t/op.py 'unlink|/opt/f' 'rmdir|/opt' 'chmod|/opt/f' 'utime|/opt/f')"
check "fchmod of a read-only fd"          "EROFS" "$(g python3 /t/op.py 'fchmod|/opt/f')"
check "setxattr /opt/f"                   "EROFS" "$(g python3 /t/op.py 'setxattr|/opt/f')"
check "rename across: in and out"         "EROFS EROFS" "$(g sh -c 'echo x > /work/m; python3 /t/op.py "rename|/work/m|/opt/m" "rename|/opt/f|/work/f"')"
check "link /opt/f into /work: EXDEV"     "EXDEV" "$(g python3 /t/op.py 'link|/opt/f|/work/l')"
check "cp falls back for the link"        "original" "$(g sh -c 'cp /opt/f /work/copy && cat /work/copy')"
check "/opt/f unchanged"                  "original" "$(cat "$R/opt/f")"
check "bound CLAUDE.md: read ok"          "ok" "$(g python3 /t/op.py 'read|/work/home/CLAUDE.md')"
check "bound CLAUDE.md: write, rm"        "EROFS EROFS" "$(g python3 /t/op.py 'write|/work/home/CLAUDE.md' 'chmod|/work/home/CLAUDE.md')"
check "host CLAUDE.md unchanged"          "global instructions" "$(cat "$W/host/CLAUDE.md")"
check "/dev/null writable"                "ok" "$(g python3 /t/op.py 'write|/dev/null')"
check "shell redirect into /usr"          "1" "$(g sh -c 'echo x > /usr/carapace-test 2>/dev/null; echo $?')"
check "pip-style: venv in /work"          "ok" "$(g sh -c 'python3 -m venv --without-pip /work/venv >/dev/null 2>&1 && [ -x /work/venv/bin/python3 ] && echo ok')"
# A Unix socket whose host path is too long for sun_path: proot binds it to
# a shorter name in PROOT_TMP_DIR. Removing it and binding the name again
# must work (LibreOffice's single-instance pipe in /tmp: a stale one made
# every soffice after the first exit 1).
cat > "$R/t/sock.py" <<'EOF'
import errno, os, socket, sys
def e(f, *a):
    try: f(*a); return "ok"
    except OSError as x: return errno.errorcode.get(x.errno, str(x.errno))
name = sys.argv[1]
s = socket.socket(socket.AF_UNIX); s.bind(name); s.listen(1); s.close()   # a stale socket, as a crash leaves
c = socket.socket(socket.AF_UNIX)
out = [e(c.connect, name), e(os.unlink, name)]
s = socket.socket(socket.AF_UNIX); out.append(e(s.bind, name)); s.listen(1)
c = socket.socket(socket.AF_UNIX); out.append(e(c.connect, name))
s.close(); out.append(e(os.unlink, name))
print(" ".join(out))
EOF
# (Under 108 bytes in the guest, over it on the host, like a session's /tmp in app storage.)
D=$(printf 'd%.0s' $(seq 1 56)); mkdir -p "$W/session/tmp/$D"
LONG=/tmp/$D/OSL_PIPE_1000_SingleOfficeIPC_b14e
check "control: long socket path without"  "ECONNREFUSED ok ok ok ok" "$(g --plain python3 /t/sock.py "$LONG")"
check "long socket path: rm, bind again"   "ECONNREFUSED ok ok ok ok" "$(g python3 /t/sock.py "$LONG")"
check "short socket path: rm, bind again"  "ECONNREFUSED ok ok ok ok" "$(g python3 /t/sock.py /tmp/s)"
check "no sockets left in PROOT_TMP_DIR"   "0" "$(find "$PROOT_TMP_DIR" -maxdepth 1 -type s | wc -l)"

echo "==> --carapace-pids"
sleep 600 & HOSTPIDS+=($!); HOST=$!
# Another session: a second proot instance with a sleeping guest.
g sleep 600 & HOSTPIDS+=($!)
sleep 1
OTHER=$(pgrep -n -x sleep -P "$(pgrep -n -f "carapace-rw=$W" | head -1)" 2>/dev/null || true)
[ -n "$OTHER" ] || OTHER=$(pgrep -x sleep | grep -v "^$HOST\$" | tail -1)
cat > "$R/t/pids.py" <<'EOF'
import errno, os, signal, subprocess, sys
def e(f, *a):
    try: f(*a); return "ok"
    except OSError as x: return errno.errorcode.get(x.errno, str(x.errno))
out = []
for pid in map(int, sys.argv[1:]):
    out.append("/".join([
        "exists" if os.path.exists(f"/proc/{pid}") else "hidden",
        "listed" if str(pid) in os.listdir("/proc") else "unlisted",
        e(os.kill, pid, 0),
        e(os.pidfd_open, pid),
        e(os.sched_setaffinity, pid, os.sched_getaffinity(0)),
        e(os.setpriority, os.PRIO_PROCESS, pid, 0),
        e(open, f"/proc/{pid}/mem", "rb"),
    ]))
child = subprocess.Popen(["sleep", "30"])
out.append("child:" + "/".join([
    "exists" if os.path.exists(f"/proc/{child.pid}") else "hidden",
    "listed" if str(child.pid) in os.listdir("/proc") else "unlisted",
    e(os.kill, child.pid, signal.SIGTERM)]))
child.wait()
out.append("self:" + ("listed" if str(os.getpid()) in os.listdir("/proc") else "unlisted") + "/" + e(open, "/proc/self/status"))
out.append("prio_user:" + e(os.setpriority, os.PRIO_USER, os.getuid(), 0))
print(" ".join(out))
EOF
# Without --carapace-pids the guest sees the host's processes (--ratbox-ids
# already keeps its signals from reaching them).
check "control: host pid visible without it" "exists/listed" "$(g --plain python3 -c "
import os; p=$HOST; print('exists' if os.path.exists(f'/proc/{p}') else 'hidden', 'listed' if str(p) in os.listdir('/proc') else 'unlisted', sep='/')")"
R2=$(g python3 /t/pids.py "$HOST" "$OTHER")
set -- $R2
WANT="hidden/unlisted/ESRCH/ESRCH/ESRCH/ESRCH/ENOENT"
check "host process"                       "$WANT" "$1"
check "another session's process (pid $OTHER)" "$WANT" "$2"
check "own child visible, killable"        "child:exists/listed/ok" "$3"
check "own /proc/self"                     "self:listed/ok" "$4"
check "setpriority(PRIO_USER)"             "prio_user:EPERM" "$5"
check "host process survived"              "alive" "$(kill -0 "$HOST" 2>/dev/null && echo alive || echo dead)"
check "ps shows only the session"          "ok" "$(g sh -c 'n=$(ps -e --no-headers 2>/dev/null | wc -l); [ "$n" -ge 1 ] && [ "$n" -le 4 ] && echo ok || echo "n=$n"')"

echo "==> --carapace-secret"
# A stand-in for Claude Code at /t/claude: it has the secret, keeps a
# thread and a forked child that never executes anything, and runs the
# checks in a child (like the Bash tool), then reports what it has.
cat > "$R/t/claude" <<'PY'
#!/usr/bin/python3
import os, subprocess, sys, threading, time
if sys.argv[1:] == ["again"]:      # executed again (by a child, or re-executed)
    print("again:" + ("has" if "SECRET_T" in os.environ else "none"), flush=True); os._exit(0)
if sys.argv[1:] == ["reexec"]:     # the protected process executes itself again
    os.execv("/t/claude", ["/t/claude", "again"])
import warnings; warnings.simplefilter("ignore")
threading.Thread(target=time.sleep, args=(30,), daemon=True).start()
forked = os.fork()
if forked == 0:
    time.sleep(30); os._exit(0)
time.sleep(0.2)
tid = [t for t in os.listdir("/proc/self/task") if int(t) != os.getpid()][0]
out = subprocess.run(["python3", "/t/sec.py", str(os.getpid()), tid, str(forked)],
                     capture_output=True, text=True).stdout.strip()
own = "has" if "SECRET_T=s3cr3t" in open("/proc/self/environ").read() else "none"
direct = subprocess.run(["/t/claude", "again"], capture_output=True, text=True).stdout.strip().split(":")[1]
print(out, "self:" + own, "env:" + os.environ.get("SECRET_T", "none"), "direct:" + direct)
os.kill(forked, 9)
PY
chmod +x "$R/t/claude"
mkdir -p "$R/t/bin"; ln -sf ../claude "$R/t/bin/claude"
cat > "$R/t/sec.py" <<'PY'
import ctypes, errno, os, subprocess, sys, time
libc = ctypes.CDLL(None, use_errno=True)
parent, tid, forked = map(int, sys.argv[1:])
def e(f, *a):
    try: f(*a); return "ok"
    except OSError as x: return errno.errorcode.get(x.errno, str(x.errno))
def rd(p): return open(p, "rb").read()
def err(r): return "ok" if r >= 0 else errno.errorcode.get(ctypes.get_errno(), "?")
class iovec(ctypes.Structure): _fields_ = [("base", ctypes.c_void_p), ("len", ctypes.c_size_t)]
buf = ctypes.create_string_buffer(16)
local = iovec(ctypes.cast(buf, ctypes.c_void_p), 16); remote = iovec(0x10000, 16)
def ptrace():
    r = libc.ptrace(16, parent, 0, 0)
    if r == 0: libc.ptrace(17, parent, 0, 0)
    return err(r)
libc.syscall.restype = ctypes.c_long
pidfd = os.pidfd_open(parent)
sleeper = subprocess.Popen(["sleep", "5"])
time.sleep(0.3)
def again(p): return subprocess.run([p, "again"], capture_output=True, text=True,
                                     env=dict(os.environ, SECRET_T="x")).stdout.strip()
print(" ".join([
    "envcount:%d" % sum(1 for k in os.environ if k == "SECRET_T"),
    "other:" + os.environ.get("OTHER_T", "none"),
    "environ:" + e(rd, f"/proc/{parent}/environ"),
    "mem:" + e(rd, f"/proc/{parent}/mem"),
    "fd:" + e(os.listdir, f"/proc/{parent}/fd"),
    "thread:" + e(rd, f"/proc/{parent}/task/{tid}/environ") + "/" + e(rd, f"/proc/{tid}/environ"),
    "forked:" + e(rd, f"/proc/{forked}/environ"),
    "cmdline:" + e(rd, f"/proc/{parent}/cmdline"),
    "vm:" + err(libc.process_vm_readv(parent, ctypes.byref(local), 1, ctypes.byref(remote), 1, 0)),
    "ptrace:" + ptrace(),
    "getfd:" + err(libc.syscall(438, pidfd, 0, 0)),
    "pidfd:ok",
    "sibling:" + e(rd, f"/proc/{sleeper.pid}/environ"),
    "again:" + again("/t/claude").split(":")[1] + "/" + again("/t/bin/claude").split(":")[1],
]))
sleeper.kill()
PY
SEC=(/usr/bin/env SECRET_T=s3cr3t OTHER_T=1)
SECRET=(--carapace-secret=SECRET_T:/t/claude)
check "control: child sees it without"     "envcount:1" "$(g --plain "${SEC[@]}" /t/claude | tr ' ' '\n' | grep '^envcount:')"
OUT=$(g --with "${SECRET[0]}" "${SEC[@]}" /t/bin/claude)
for want in envcount:0 other:1 environ:EACCES mem:EACCES fd:EACCES thread:EACCES/EACCES forked:EACCES \
            cmdline:ok vm:EPERM ptrace:EPERM getfd:EPERM pidfd:ok sibling:ok again:none/none self:has env:s3cr3t direct:none; do
    check "secret: ${want%%:*}" "$want" "$(tr ' ' '\n' <<< "$OUT" | grep -m1 "^${want%%:*}:" || true)"
done
check "PATH re-executing itself: lost"   "again:none" "$(g --with "${SECRET[0]}" "${SEC[@]}" /t/claude reexec)"
check "control: kept before PATH"        "again:has" "$(g --with "${SECRET[0]}" "${SEC[@]}" /usr/bin/env /t/claude again)"
check "not the first process: lost"    "0" "$(g --with "${SECRET[0]}" sh -c 'SECRET_T=x /usr/bin/env | grep -c "^SECRET_T=" || true')"

echo "==> --carapace-lo"
cat > "$R/t/net.py" <<'PY'
import errno, socket, sys, urllib.request
def e(f):
    try: return f()
    except socket.timeout: return "timeout"
    except OSError as x:
        if x.errno: return errno.errorcode.get(x.errno, str(x.errno))
        r = getattr(x, "reason", None)
        return errno.errorcode.get(getattr(r, "errno", 0) or 0, type(x).__name__)
def tcp(host, port):
    fam = socket.AF_INET6 if ":" in host else socket.AF_INET
    def f():
        s = socket.socket(fam); s.settimeout(3); s.connect((host, int(port)))
        name = s.getsockname()[0]; s.close(); return "ok@" + name
    return e(f)
def http(url):
    return e(lambda: "%d" % urllib.request.urlopen(url, timeout=5).status)
def udp(host, port):
    def f():
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.settimeout(2)
        s.sendto(b"ping", (host, int(port))); data, peer = s.recvfrom(100)
        return data.decode() + "@" + peer[0]
    return e(f)
def wild():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind(("0.0.0.0", 0)); return s.getsockname()[0]
out = []
for a in sys.argv[1:]:
    op, *args = a.split("|")
    out.append({"tcp": tcp, "http": http, "udp": udp, "wild": wild}[op](*args))
print(" ".join(out))
PY
cat > "$R/t/udpecho.py" <<'PY'
import socket, sys
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind(("127.0.0.1", int(sys.argv[1])))
while True:
    data, peer = s.recvfrom(100); s.sendto(b"pong:" + peer[0].encode(), peer)
PY
P=$((20000 + RANDOM % 20000)); U=$((P + 1)); D=$((P + 2))
LO_A=(--carapace-lo=127.31.0.7:$D); LO_B=(--carapace-lo=127.31.0.9:$D)
# Like the app's server: a host listener on every address.
python3 -c "
import socket; s=socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1); s.bind(('0.0.0.0', $D)); s.listen()
while True: c,_=s.accept(); c.close()" & HOSTPIDS+=($!)
# Session A: a web server (python's default: dual-stack ::) and a UDP echo, left running.
g --with "${LO_A[0]}" sh -c "cd /t && python3 -m http.server $P >/dev/null 2>&1 & python3 /t/udpecho.py $U & sleep 600" & HOSTPIDS+=($!)
sleep 2
check "control: app port reachable without" "ok@127.0.0.1" "$(g --plain python3 /t/net.py "tcp|127.0.0.1|$D")"
OUT=$(g --with "${LO_A[0]}" python3 /t/net.py "http|http://127.0.0.1:$P/" "http|http://localhost:$P/" "http|http://[::1]:$P/" "tcp|127.0.0.1|$P" "udp|127.0.0.1|$U" "tcp|127.0.0.1|$D" "tcp|::1|$D" "wild")
set -- $OUT
check "same session: http 127.0.0.1"      "200" "${1:-}"
check "same session: http localhost"      "200" "${2:-}"
check "same session: http [::1]"          "200" "${3:-}"
check "same session: getsockname"         "ok@127.0.0.1" "${4:-}"
check "same session: udp, peer shown"     "pong:127.0.0.1@127.0.0.1" "${5:-}"
check "app port refused (v4, v6)"         "ECONNREFUSED ECONNREFUSED" "${6:-} ${7:-}"
check "udp wildcard port 0 left alone"    "0.0.0.0" "${8:-}"
OUT=$(g --with "${LO_B[0]}" python3 /t/net.py "tcp|127.0.0.1|$P" "tcp|127.31.0.7|$P" "tcp|::1|$P" "tcp|0.0.0.0|$P" "udp|127.0.0.1|$U")
set -- $OUT
check "other session: 127.0.0.1"          "ECONNREFUSED" "${1:-}"
check "other session: A's address"        "ECONNREFUSED" "${2:-}"
check "other session: ::1, 0.0.0.0"       "ECONNREFUSED ECONNREFUSED" "${3:-} ${4:-}"
check "other session: udp"                "timeout" "${5:-}"
check "host: A's server not on 127.0.0.1" "ECONNREFUSED" "$(python3 "$R/t/net.py" "tcp|127.0.0.1|$P")"
check "host: A's server on its address"   "ok" "$(python3 "$R/t/net.py" "tcp|127.31.0.7|$P" | cut -d@ -f1)"
# No IPv6 loopback: a ::1 bind fails with EADDRNOTAVAIL, so a
# server binding "localhost" as ::1 and 127.0.0.1 on one port (chromedriver)
# goes on with IPv4 instead of exiting on EADDRINUSE. (The guest's
# /etc/hosts is the host's: localhost is 127.0.0.1 and ::1, as in the rootfs.)
cat > "$R/t/bind.py" <<'PY'
# Each arg: [v6only:]tcp|udp:HOST, bound on one port in order; prints ok or the errno per bind.
import errno, socket, sys
port, out, keep = int(sys.argv[1]), [], []
for a in sys.argv[2:]:
    v6only = a.startswith("v6only:"); a = a.removeprefix("v6only:")
    kind, host = a.split(":", 1)
    s = socket.socket(socket.AF_INET6 if ":" in host else socket.AF_INET,
                      socket.SOCK_STREAM if kind == "tcp" else socket.SOCK_DGRAM)
    if v6only: s.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 1)
    try: s.bind((host, port)); keep.append(s); out.append("ok")
    except OSError as x: out.append(errno.errorcode.get(x.errno, str(x.errno)))
print(" ".join(out))
PY
cat > "$R/t/dualstack.py" <<'PY'
# chromedriver's pattern: listen on ::1, then 127.0.0.1, one port; EADDRINUSE is fatal, other errors mean "no IPv6".
import errno, socket, sys
port, socks, log = int(sys.argv[1]), [], []
for fam, host in ((socket.AF_INET6, "::1"), (socket.AF_INET, "127.0.0.1")):
    s = socket.socket(fam); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try: s.bind((host, port)); s.listen(); socks.append(s); log.append("ok")
    except OSError as x:
        log.append(errno.errorcode.get(x.errno, str(x.errno)))
        if x.errno == errno.EADDRINUSE: print(" ".join(log), flush=True); sys.exit(1)
print(" ".join(log), flush=True)
while True:
    for s in socks:
        s.settimeout(0.05)
        try: c, _ = s.accept(); c.sendall(b"HTTP/1.0 200 OK\r\nContent-Length: 2\r\n\r\nok"); c.close()
        except socket.timeout: pass
PY
V=$((P + 3)); N=$((P + 4)); H=$((P + 5)); Q=$((P + 6))
check "control: ::1 binds without"        "ok ok" "$(g --plain python3 /t/bind.py "$V" tcp:::1 udp:::1)"
check "::1 bind: EADDRNOTAVAIL (tcp, udp, v6only)" "EADDRNOTAVAIL EADDRNOTAVAIL EADDRNOTAVAIL" \
    "$(g --with "${LO_A[0]}" python3 /t/bind.py "$V" tcp:::1 udp:::1 v6only:tcp:::1)"
check "v6only :: and 0.0.0.0, one port"   "ok ok" "$(g --with "${LO_A[0]}" python3 /t/bind.py "$V" v6only:tcp::: tcp:0.0.0.0)"
check "::ffff:127.0.0.1 bind not refused" "ok EADDRINUSE" "$(g --with "${LO_A[0]}" python3 /t/bind.py "$V" tcp:::ffff:127.0.0.1 tcp:127.0.0.1)"
check "control: dual-stack server without" "ok ok" "$(g --plain timeout 2 python3 /t/dualstack.py "$V" | head -1)"
OUT=$(g --with "${LO_A[0]}" sh -c "
python3 /t/dualstack.py $Q > /tmp/ds.out 2>&1 &
python3 -m http.server --bind localhost $H --directory /t >/dev/null 2>&1 &
if command -v node >/dev/null; then node -e \"const s=require('http').createServer((q,r)=>r.end('ok')).listen($N,'localhost');s.on('error',e=>{console.error(e.code);process.exit(1)})\" 2>/tmp/node.err & fi
sleep 2
c() { curl -s -m 5 -o /dev/null -w '%{http_code}' \"\$1\" || true; }
echo \"\$(head -1 /tmp/ds.out | tr ' ' ,) \$(c http://127.0.0.1:$Q/) \$(c http://localhost:$Q/) \$(c http://[::1]:$Q/)\"
echo \"\$(c http://localhost:$H/) \$(c http://127.0.0.1:$H/)\"
if command -v node >/dev/null; then echo \"\$(c http://localhost:$N/) \$(c http://127.0.0.1:$N/)\$(cat /tmp/node.err)\"; else echo skip; fi
python3 -c \"import socket; print(socket.getaddrinfo('localhost', 80, type=socket.SOCK_STREAM)[0][4][0])\"
kill %1 %2 %3 2>/dev/null")
{ read -r DS; read -r PY; read -r NODE; read -r FIRST; } <<< "$OUT" || true
check "dual-stack server: binds, curl"    "EADDRNOTAVAIL,ok 200 200 200" "$DS"
check "http.server --bind localhost"      "200 200" "$PY"
if [ "$NODE" = skip ]; then echo "SKIP node listen(port, 'localhost') (no node on this machine)"
else check "node listen(port, 'localhost')" "200 200" "$NODE"; fi
check "getaddrinfo(localhost): v4 first"  "127.0.0.1" "$FIRST"
if [ -n "${CHROMEDRIVER:-}" ]; then  # CHROMEDRIVER=/path/to/chromedriver (the build machine's architecture)
    cp "$CHROMEDRIVER" "$R/t/chromedriver"
    check "chromedriver starts, answers"  "200 200" "$(g --with "${LO_A[0]}" sh -c "
/t/chromedriver --port=$Q >/dev/null 2>&1 & sleep 2
for u in http://127.0.0.1:$Q/status http://localhost:$Q/status; do curl -s -m 5 -o /dev/null -w '%{http_code} ' \$u; done; kill %1" | sed 's/ $//')"
else
    echo "SKIP chromedriver (set CHROMEDRIVER=/path/to/chromedriver)"
fi
if timeout 5 python3 -c "import socket; socket.create_connection(('1.1.1.1', 443), 3)" 2>/dev/null; then
    check "internet still reachable"      "ok" "$(g --with "${LO_A[0]}" python3 /t/net.py 'tcp|1.1.1.1|443' | cut -d@ -f1)"
else
    echo "SKIP internet still reachable (no internet on this machine)"
fi

echo
[ "$fails" = 0 ] && echo "all passed" || { echo "$fails failed"; exit 1; }
