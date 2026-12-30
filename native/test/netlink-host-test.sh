#!/usr/bin/env bash
# Host test of proot's NETLINK_ROUTE emulation (the AF_UNIX stand-in proot
# uses when the host denies netlink, as Android does for apps; patch 0009):
# nICEr's RTM_GETADDR with NLM_F_ROOT alone (Firefox WebRTC), full dumps,
# RTM_NEWADDR with NLM_F_EXCL acknowledged (not a dump),
# EAGAIN once the reply is read, and the programs on top (glibc getifaddrs,
# if_nameindex, ip). PROOT_FAKE_NETLINK=1 forces the emulation on a host that
# allows netlink. Builds proot for the build machine as usb-host-test.sh does.
#
#   native/test/netlink-host-test.sh            # build + test
#   KEEP=1 native/test/netlink-host-test.sh     # keep the scratch dir
#   PROOT=… PROOT_LOADER=… native/test/netlink-host-test.sh   # reuse a host build
#
# Needs: gcc, make, talloc (headers + lib), python3; iproute2's ip (optional).
set -euo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-netlink-test.XXXXXX")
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
export PROOT_TMP_DIR=$W/ptmp PROOT_FAKE_NETLINK=1
mkdir -p "$PROOT_TMP_DIR"

cat > "$W/nl.py" <<'EOF'
import ctypes, errno, os, signal, socket, struct, sys
signal.alarm(10)            # a hang is the failure we look for
RTM_GETLINK, RTM_GETADDR, NLMSG_DONE, NLMSG_ERROR = 18, 22, 3, 2
NLM_F_REQUEST, NLM_F_ROOT, NLM_F_MATCH = 1, 0x100, 0x200

def request(kind, flags, family=0):
    s = socket.socket(socket.AF_NETLINK, socket.SOCK_RAW, socket.NETLINK_ROUTE)
    body = struct.pack('BBBBI', family, 0, 0, 0, 0) if kind == RTM_GETADDR else struct.pack('BBHiII', family, 0, 0, 0, 0, 0)
    s.send(struct.pack('IHHII', 16 + len(body), kind, flags, 7, 0) + body)
    msgs, done = [], False
    while not done:                       # nICEr: recv until NLMSG_DONE
        data = s.recv(4096)
        off = 0
        while off + 16 <= len(data):
            ln, ty, fl, seq, pid = struct.unpack_from('IHHII', data, off)
            if ty in (NLMSG_DONE, NLMSG_ERROR): done = True; break
            msgs.append((ty, data[off + 16:off + ln])); off += (ln + 3) & ~3
    return s, msgs

def addrs(msgs):
    out = []
    for ty, p in msgs:
        fam, plen, _, _, idx = struct.unpack_from('BBBBI', p)
        off = 8
        while off + 4 <= len(p):
            rl, rt = struct.unpack_from('HH', p, off)
            if rt == 2:   # IFA_LOCAL
                v = p[off + 4:off + rl]
                out.append(socket.inet_ntop(fam, v))
            off += (rl + 3) & ~3
    return out

check = sys.argv[1]
if check == 'nicer':          # NLM_F_ROOT | NLM_F_REQUEST, as nICEr sends it
    s, m = request(RTM_GETADDR, NLM_F_ROOT | NLM_F_REQUEST)
    print('done', '127.0.0.1' in addrs(m))
elif check == 'dump-addr':
    s, m = request(RTM_GETADDR, NLM_F_ROOT | NLM_F_MATCH | NLM_F_REQUEST)
    print('done', '127.0.0.1' in addrs(m))
elif check == 'match-link':   # NLM_F_MATCH alone is a dump too
    s, m = request(RTM_GETLINK, NLM_F_MATCH | NLM_F_REQUEST)
    print('done', len(m) >= 1)
elif check == 'eagain':       # after the reply: nothing pending, no hang
    s, m = request(RTM_GETADDR, NLM_F_ROOT | NLM_F_REQUEST)
    try: s.recv(4096, socket.MSG_DONTWAIT); print('data')
    except BlockingIOError: print('EAGAIN')
elif check == 'new-ack':      # RTM_NEWADDR with NLM_F_EXCL (= NLM_F_MATCH): an ack, not a dump
    s = socket.socket(socket.AF_NETLINK, socket.SOCK_RAW, socket.NETLINK_ROUTE)
    body = struct.pack('BBBBI', socket.AF_INET, 8, 0, 0, 1)
    s.send(struct.pack('IHHII', 16 + len(body), 20, NLM_F_REQUEST | 4 | 0x200 | 0x400, 8, 0) + body)
    print('type', struct.unpack_from('IHHII', s.recv(4096))[1])
elif check == 'ifnameindex':
    print('lo' in [n for i, n in socket.if_nameindex()])
elif check == 'indextoname':  # SIOCGIFNAME, answered by proot
    print(all(socket.if_indextoname(i) == n for i, n in socket.if_nameindex()))
elif check == 'getifaddrs':   # glibc's getifaddrs() over the emulation
    class S(ctypes.Structure): pass
    S._fields_ = [('next', ctypes.POINTER(S)), ('name', ctypes.c_char_p), ('flags', ctypes.c_uint),
                  ('addr', ctypes.c_void_p), ('mask', ctypes.c_void_p), ('dst', ctypes.c_void_p), ('data', ctypes.c_void_p)]
    libc = ctypes.CDLL(None); p = ctypes.POINTER(S)()
    rc = libc.getifaddrs(ctypes.byref(p)); names = set()
    while p: names.add(p.contents.name.decode()); p = p.contents.next
    print(rc, 'lo' in names)
EOF

fails=0
check() {  # name expected args...
    local name=$1 want=$2 got; shift 2
    got=$("$PROOT" -r / "$@" 2>&1 | tail -1) || true
    if [ "$got" = "$want" ]; then printf 'PASS %-22s %s\n' "$name" "$got"
    else printf 'FAIL %-22s got "%s", want "%s"\n' "$name" "$got" "$want"; fails=$((fails + 1)); fi
}
echo "==> checks (emulated NETLINK_ROUTE)"
check nicer-root-only   "done True" python3 -I "$W/nl.py" nicer
check dump-addr         "done True" python3 -I "$W/nl.py" dump-addr
check match-only-link   "done True" python3 -I "$W/nl.py" match-link
check eagain-after      "EAGAIN"    python3 -I "$W/nl.py" eagain
check new-excl-is-ack   "type 2"    python3 -I "$W/nl.py" new-ack
check if-nameindex      "True"      python3 -I "$W/nl.py" ifnameindex
check glibc-getifaddrs  "0 True"    python3 -I "$W/nl.py" getifaddrs
check if-indextoname    "True"      python3 -I "$W/nl.py" indextoname
if command -v ip >/dev/null; then
    check ip-addr       "yes"       sh -c 'ip -o addr show | grep -q "inet 127.0.0.1" && echo yes'
    check ip-link       "yes"       sh -c 'ip -o link show | grep -q " lo:" && echo yes'
fi
echo "$fails failure(s)"
[ "$fails" -eq 0 ]
