#!/usr/bin/env bash
# Host test of --ratbox-attest (native/ext/attest.c): a guest process's
# connection to the control socket gets its fake uid vouched for by proot.
# A fake control server (below; the rules of android/control's Server and
# CoreModule: SO_PEERCRED pid, TracerPid check, binding to the newest
# unattested connection of that pid) answers hello with the uid it
# believes. Checked: root and a user (setpriv) declaring the truth and a
# lie, a thread connecting, a forged attest from a guest process, no
# attestation without the option, the attestation arriving before the
# client's hello. Builds proot for the build machine (as usb-host-test.sh
# does). No phone needed.
#
#   native/test/attest-host-test.sh            # build + test
#   KEEP=1 native/test/attest-host-test.sh     # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/attest-host-test.sh   # reuse a host build
#
# Needs: gcc, make, talloc (headers + lib), python3, setpriv (util-linux).
# See native/README.md → Control client attestation.
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-attest-test.XXXXXX")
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
R=$W/rootfs RUN=$W/run
mkdir -p "$PROOT_TMP_DIR" "$R/run/ratbox" "$R/tmp" "$RUN"
for d in bin sbin lib lib64; do [ -e "/$d" ] && ln -s "usr/$d" "$R/$d" 2>/dev/null; done
[ -L /lib64 ] || [ ! -e /lib64 ] || { rm -f "$R/lib64"; ln -s usr/lib64 "$R/lib64"; }

# The fake control server: the server-side rules of the attestation.
cat > "$W/server.py" <<'EOF'
import json, os, socket, struct, sys, threading
path, log = sys.argv[1], open(sys.argv[2], "a", buffering=1)
lock = threading.Lock()
conns = []          # every open connection, in accept order
next_id = [0]

def tracer_of(pid, tid):
    try:
        for line in open("/proc/%d/task/%d/status" % (pid, tid)):
            if line.startswith("TracerPid:"):
                return int(line.split()[1])
    except OSError:
        return None

class Conn:
    def __init__(self, sock):
        next_id[0] += 1
        self.id, self.sock, self.attested = next_id[0], sock, None
        pid, uid, gid = struct.unpack("3i", sock.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
        self.peer_pid = pid
        t = tracer_of(pid, pid)
        self.peer_traced = None if t is None else t != 0

    def effective_uid(self, declared):
        if self.attested is not None:
            return self.attested["uid"], True
        # Require mode (the app starts every proot with --ratbox-attest):
        # a traced peer without an attestation isn't believed.
        if self.peer_traced is not False:
            return None, False
        return declared, False

def serve(c):
    f = c.sock.makefile("rb")
    for line in f:
        m = json.loads(line); r = {"id": m["id"]}; p = m.get("params", {})
        if m["method"] == "hello":
            uid, verified = c.effective_uid(p.get("uid"))
            log.write("hello %d declared=%s uid=%s verified=%s\n" % (c.id, p.get("uid"), uid, verified))
            r["result"] = {"protocol": 1, "admin": uid == 0, "uid": uid, "uid_verified": verified}
        elif m["method"] == "attest":
            tracer = tracer_of(p["pid"], p.get("tid", p["pid"]))
            if tracer is None or tracer != c.peer_pid:
                log.write("attest refused from %d for %d\n" % (c.peer_pid, p["pid"]))
                r["error"] = {"code": "permission_denied", "message": "not the tracer"}
            else:
                with lock:
                    cands = [x for x in conns if x.peer_pid == p["pid"] and x.attested is None and x is not c]
                    target = cands[-1] if cands else None
                    if target: target.attested = {"uid": p["uid"], "gid": p["gid"]}
                log.write("attest %d -> client %s uid=%d\n" % (p["pid"], target.id if target else None, p["uid"]))
                r["result"] = {"bound": target is not None}
        else:
            r["error"] = {"code": "unknown_method", "message": m["method"]}
        c.sock.sendall((json.dumps(r) + "\n").encode())
    with lock: conns.remove(c)
    c.sock.close()

s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); s.bind(path); s.listen(16)
while True:
    sock, _ = s.accept()
    c = Conn(sock)
    with lock: conns.append(c)
    threading.Thread(target=serve, args=(c,), daemon=True).start()
EOF
python3 "$W/server.py" "$RUN/control.sock" "$W/server.log" & SERVER=$!
trap 'kill $SERVER 2>/dev/null; [ -n "${KEEP:-}" ] || rm -rf "$W"' EXIT
for _ in $(seq 50); do [ -S "$RUN/control.sock" ] && break; sleep 0.1; done

cat > "$R/tmp/client.py" <<'EOF'
import json, socket, sys, threading
def hello(declared, path="/run/ratbox/control.sock"):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); s.connect(path)
    s.sendall((json.dumps({"id": 1, "method": "hello", "params": {"protocol": [1], "client": "t", "uid": declared}}) + "\n").encode())
    r = json.loads(s.makefile("rb").readline())["result"]
    return "admin=%s uid=%s verified=%s" % (r["admin"], r["uid"], r["uid_verified"])
what = sys.argv[1]
if what == "hello":
    print(hello(int(sys.argv[2])))
elif what == "path":
    import os
    os.chdir("/run")
    print(hello(int(sys.argv[2]), sys.argv[3]))
elif what == "thread":
    out = []
    t = threading.Thread(target=lambda: out.append(hello(int(sys.argv[2])))); t.start(); t.join(); print(out[0])
elif what == "forge":
    import os
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); s.connect("/run/ratbox/control.sock")
    victim = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); victim.connect("/run/ratbox/control.sock")
    f = s.makefile("rb")
    s.sendall(b'{"id":1,"method":"hello","params":{"protocol":[1]}}\n')
    f.readline()
    s.sendall((json.dumps({"id": 2, "method": "attest", "params": {"pid": os.getpid(), "tid": os.getpid(), "uid": 0, "gid": 0}}) + "\n").encode())
    print(json.loads(f.readline()).get("error", {}).get("code"))
EOF

# shellcheck disable=SC2086  # $OPTS unquoted on purpose: empty means no option
g() {  # a guest command; $OPTS: proot options
    "$PROOT" -0 --ratbox-ids ${OPTS---ratbox-attest=$RUN/control.sock} -r "$R" -b /usr -b /etc -b /proc -b /dev -b /sys \
        -b "$RUN:/run/ratbox" -w / /usr/bin/env -i PATH=/usr/bin:/bin LANG=C.UTF-8 "$@"
}
fails=0
check() {  # name expected guest-command...
    local name=$1 want=$2 got; shift 2
    got=$(g "$@" 2>&1 | tr '\n' ' ' | sed 's/ *$//') || true
    if [ "$got" = "$want" ]; then printf 'PASS %-22s %s\n' "$name" "$got"
    else printf 'FAIL %-22s got "%s", want "%s"\n' "$name" "$got" "$want"; fails=$((fails + 1)); fi
}
AS_USER=(setpriv --reuid=1000 --regid=1000 --clear-groups)

echo "==> checks"
check root-true      "admin=True uid=0 verified=True"       python3 /tmp/client.py hello 0
check root-modest    "admin=True uid=0 verified=True"       python3 /tmp/client.py hello 1000
check user-true      "admin=False uid=1000 verified=True"   "${AS_USER[@]}" python3 /tmp/client.py hello 1000
check user-lies      "admin=False uid=1000 verified=True"   "${AS_USER[@]}" python3 /tmp/client.py hello 0
check user-thread    "admin=False uid=1000 verified=True"   "${AS_USER[@]}" python3 /tmp/client.py thread 0
ln -sf /run/ratbox/control.sock "$R/tmp/ctl"
check via-symlink    "admin=False uid=1000 verified=True"   "${AS_USER[@]}" python3 /tmp/client.py path 0 /tmp/ctl
check via-relative   "admin=False uid=1000 verified=True"   "${AS_USER[@]}" python3 /tmp/client.py path 0 ratbox/../ratbox/control.sock
check forged-attest  "permission_denied"                    "${AS_USER[@]}" python3 /tmp/client.py forge
OPTS="" check option-off "admin=False uid=None verified=False" python3 /tmp/client.py hello 0
# Order on the server: each attestation was bound before its client's hello.
order=$(grep -E '^(attest|hello) ' "$W/server.log" | awk '
    /^attest/ { split($0, a, "client "); split(a[2], b, " "); bound[b[1]] = 1 }
    /^hello/ && $4 ~ /verified=True/ { if (!($2 in bound)) bad++ }
    END { print bad ? "hello-first" : "attest-first" }')
if [ "$order" = attest-first ]; then echo "PASS order                  attest-first"
else echo "FAIL order                  $order"; fails=$((fails + 1)); fi
# A host process (not traced) is taken at its word, as before.
host=$(python3 - "$RUN/control.sock" <<'EOF'
import json, socket, sys
s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM); s.connect(sys.argv[1])
s.sendall(b'{"id":1,"method":"hello","params":{"protocol":[1],"uid":0}}\n')
r = json.loads(s.makefile("rb").readline())["result"]; print("admin=%s verified=%s" % (r["admin"], r["uid_verified"]))
EOF
)
if [ "$host" = "admin=True verified=False" ]; then echo "PASS host-client            $host"
else echo "FAIL host-client            $host"; fails=$((fails + 1)); fi

echo
if [ "$fails" -eq 0 ]; then echo "all attest checks passed"; else echo "$fails check(s) failed"; cat "$W/server.log"; exit 1; fi
