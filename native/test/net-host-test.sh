#!/usr/bin/env bash
# Host test of --ratbox-net (ext/net.c; M8 W10 probe, M9 W10f): the port map
# with the app's table (22 -> 8022, 10000 + port below 1024; IPv4 and IPv6,
# loopback and this machine's own address), two rules files, dnat (glibc's
# resolver through it, TCP too, IPv4-mapped IPv6, a rule that can't fit),
# the accept and datagram filter, blocking and non-blocking. A non-loopback
# address of this machine plays the remote peer. Builds proot for the build
# machine as usb-host-test.sh does.
#
#   native/test/net-host-test.sh            # build + test (~30 s)
#   PEER=<local IPv4> native/test/net-host-test.sh
#   PROOT=… PROOT_LOADER=… native/test/net-host-test.sh   # reuse a host build
#
# Needs: gcc, make, talloc (headers + lib), python3, getent.
set -uo pipefail
NATIVE=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
W=$(mktemp -d "${TMPDIR:-/tmp}/ratbox-net-test.XXXXXX")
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
T=$W/test; mkdir -p "$T/ptmp"; export PROOT_TMP_DIR=$T/ptmp
PEER=${PEER:-$(hostname -I | tr ' ' '\n' | grep -E '^[0-9.]+$' | grep -v '^127\.' | head -1)}
[ -n "$PEER" ] || { echo "no non-loopback IPv4 address: set PEER"; exit 1; }
RULES=$T/net.rules FW=$T/fw.rules     # the app's file, the guest firewall's (missing at first)
pass=0; fail=0
ok() { if [ "$1" = "$2" ]; then echo "PASS $3"; pass=$((pass+1)); else echo "FAIL $3: got '$1' want '$2'"; fail=$((fail+1)); fi; }
G() { "$PROOT" --ratbox-net="$RULES:$FW" -r / -b "$T/resolv.conf:/etc/resolv.conf" "$@"; }
TABLE='port 22 8022\nport 1-1023 +10000\n'   # the app's table (session/NetRules.kt)
printf 'nameserver 127.0.0.53\noptions timeout:1 attempts:1\n' > "$T/resolv.conf"

cat > "$T/srv.py" <<'EOF'
import socket, sys, time, select
kind, port = sys.argv[1], int(sys.argv[2]); count = int(sys.argv[3]) if len(sys.argv) > 3 else 1
if kind in ("tcp6", "udp6"):
    fam = socket.AF_INET6
    s = socket.socket(fam, socket.SOCK_STREAM if kind == "tcp6" else socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1); s.bind(("::", port))
    print("listening", s.getsockname()[1], flush=True)
    for _ in range(count):
        if kind == "tcp6":
            s.listen(5); c, a = s.accept(); c.sendall(b"hi %d\n" % s.getsockname()[1]); c.close()
        else:
            d, a = s.recvfrom(100); s.sendto(d, a)
        print("peer", a[0], flush=True)
elif kind == "tcp":
    s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("0.0.0.0", port)); s.listen(5)
    print("listening", s.getsockname()[1], flush=True)
    for _ in range(count):
        c, a = s.accept(); c.sendall(b"hi %d\n" % s.getsockname()[1]); print("accepted", a[0], flush=True); c.close()
elif kind == "tcpnb":
    s = socket.socket(); s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    s.bind(("0.0.0.0", port)); s.listen(5); s.setblocking(False)
    print("listening", s.getsockname()[1], flush=True)
    done = 0
    while done < count:
        select.select([s], [], [], 5)
        try: c, a = s.accept()
        except BlockingIOError: print("eagain", flush=True); continue
        c.setblocking(True); c.sendall(b"hi %d\n" % s.getsockname()[1]); print("accepted", a[0], flush=True); c.close(); done += 1
elif kind in ("udp", "udpnb"):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind(("0.0.0.0", port))
    if kind == "udpnb": s.setblocking(False)
    print("listening", s.getsockname()[1], flush=True)
    got = 0
    while got < count:
        if kind == "udpnb":
            select.select([s], [], [], 5)
            try: d, a = s.recvfrom(100)
            except BlockingIOError: print("eagain", flush=True); continue
        else:
            d, a = s.recvfrom(100)
        print("got", d.decode(), a[0], a[1], flush=True); s.sendto(d, a); got += 1
EOF
cat > "$T/cli.py" <<'EOF'
import socket, sys
kind, host, port = sys.argv[1], sys.argv[2], int(sys.argv[3]); src = sys.argv[4] if len(sys.argv) > 4 else None
try:
    if kind == "tcp":
        s = socket.create_connection((host, port), timeout=3, source_address=(src, 0) if src else None)
        print(s.recv(100).decode().strip(), s.getpeername()[1])
    elif kind == "tcp6":
        s = socket.socket(socket.AF_INET6); s.settimeout(3); s.connect((host, port))
        print(s.recv(100).decode().strip(), s.getpeername()[0], s.getpeername()[1])
    elif kind == "udp6":
        s = socket.socket(socket.AF_INET6, socket.SOCK_DGRAM); s.settimeout(3)
        s.sendto(b"ping", (host, port)); d, a = s.recvfrom(100); print(d.decode(), a[0], a[1])
    elif kind == "dnstcp":   # a TCP DNS query (length-prefixed) for example.test A
        q = b"\x12\x34\x01\x00\x00\x01\x00\x00\x00\x00\x00\x00\x07example\x04test\x00\x00\x01\x00\x01"
        s = socket.create_connection((host, port), timeout=3); s.sendall(len(q).to_bytes(2, "big") + q)
        n = int.from_bytes(s.recv(2), "big"); r = b""
        while len(r) < n: r += s.recv(n - len(r))
        print(".".join(str(b) for b in r[-4:]), s.getpeername()[0], s.getpeername()[1])
    elif kind == "udpc":   # connected: connect + send, then recvfrom (an address buffer: filtered)
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.settimeout(3)
        s.connect((host, port)); s.send(b"ping"); d, a = s.recvfrom(100); print(d.decode(), a[0], a[1])
    else:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.settimeout(3)
        if src: s.bind((src, 0))
        s.sendto(b"ping", (host, port)); d, a = s.recvfrom(100); print(d.decode(), a[0], a[1])
except Exception as e:
    print(type(e).__name__)
EOF
cat > "$T/dns.py" <<'EOF'
import socket, struct, sys, threading
port = int(sys.argv[1])
def answer(q):
    qid, flags, qd = struct.unpack(">HHH", q[:6]); end = q.index(b"\0", 12) + 5
    qtype = struct.unpack(">H", q[end-4:end-2])[0]
    ans = b"" if qtype != 1 else b"\xc0\x0c" + struct.pack(">HHIH", 1, 1, 60, 4) + bytes([10, 1, 2, 3])
    return struct.pack(">HHHHHH", qid, 0x8180, 1, 1 if ans else 0, 0, 0) + q[12:end] + ans
def tcp():
    t = socket.socket(); t.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1); t.bind(("127.0.0.1", port)); t.listen(5)
    while True:
        c, _ = t.accept(); n = int.from_bytes(c.recv(2), "big"); q = c.recv(n); r = answer(q)
        c.sendall(len(r).to_bytes(2, "big") + r); c.close()
threading.Thread(target=tcp, daemon=True).start()
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind(("127.0.0.1", port))
while True:
    q, a = s.recvfrom(4096)
    if len(q) < 12: s.sendto(q, a); continue
    s.sendto(answer(q), a)
EOF

echo "== port map (the app's table; the second rules file missing)"
printf "$TABLE" > "$RULES"
G python3 "$T/srv.py" tcp 22 3 > "$T/o1" 2>&1 & sleep 1
ok "$(head -1 "$T/o1")" "listening 22" "bind 22 in the guest, getsockname shows 22"
ok "$(python3 "$T/cli.py" tcp 127.0.0.1 8022)" "hi 22 8022" "host client on 8022 reaches it"
ok "$(G python3 "$T/cli.py" tcp 127.0.0.1 22)" "hi 22 22" "guest client on 22 reaches it, getpeername 22"
ok "$(G python3 "$T/cli.py" tcp "$PEER" 22)" "hi 22 22" "guest client to the machine's own address on 22 (getpeername 22)"
wait
ok "$(python3 "$T/cli.py" tcp 127.0.0.1 10022)" "ConnectionRefusedError" "10022 isn't 22's outside port (22 -> 8022 comes first)"
G python3 "$T/srv.py" tcp 80 1 > "$T/o1b" 2>&1 & sleep 1
ok "$(head -1 "$T/o1b")" "listening 80" "bind 80 in the guest (10000 + port)"
ok "$(python3 "$T/cli.py" tcp 127.0.0.1 10080)" "hi 80 10080" "host client on 10080 reaches it"
wait
G python3 "$T/srv.py" udp 53 1 > "$T/o2" 2>&1 & sleep 1
ok "$(G python3 "$T/cli.py" udp 127.0.0.1 53)" "ping 127.0.0.1 53" "guest UDP to 53, reply source shows 53"
wait
G python3 "$T/srv.py" tcp6 22 2 > "$T/o2b" 2>&1 & sleep 1
ok "$(head -1 "$T/o2b")" "listening 22" "IPv6: bind [::]:22, getsockname 22"
ok "$(G python3 "$T/cli.py" tcp6 ::1 22)" "hi 22 ::1 22" "IPv6: guest client to [::1]:22"
ok "$(G python3 "$T/cli.py" tcp6 ::ffff:127.0.0.1 22)" "hi 22 ::ffff:127.0.0.1 22" "IPv4-mapped [::ffff:127.0.0.1]:22"
wait
G python3 "$T/srv.py" udp6 631 1 > "$T/o2c" 2>&1 & sleep 1
ok "$(G python3 "$T/cli.py" udp6 ::1 631)" "ping ::1 631" "IPv6 UDP to 631, reply source shows 631"
wait
ok "$(G python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1", 0)); print("ephemeral", s.getsockname()[1] > 1023)')" "ephemeral True" "port 0 isn't mapped"

echo "== dnat + glibc resolver"
printf "${TABLE}dnat 127.0.0.53 53 127.0.0.1 15354\n" > "$RULES"; sleep 1.1
python3 "$T/dns.py" 15354 & DNS=$!; sleep 0.5
ok "$(G getent ahostsv4 example.test | head -1 | awk '{print $1}')" "10.1.2.3" "getaddrinfo through 127.0.0.53 → forwarder"
ok "$(getent ahostsv4 example.test >/dev/null 2>&1; echo $?)" "2" "without proot the name doesn't resolve"
ok "$(G python3 "$T/cli.py" udp 127.0.0.53 53 2>&1 | awk '{print $2, $3}')" "127.0.0.53 53" "recvfrom shows the dnat'ed source (before the port map)"
ok "$(G python3 "$T/cli.py" dnstcp 127.0.0.53 53 2>&1)" "10.1.2.3 127.0.0.53 53" "TCP DNS through the dnat, getpeername 127.0.0.53:53"
ok "$(G python3 "$T/cli.py" udp6 ::ffff:127.0.0.53 53 2>&1 | awk '{print $2, $3}')" "::ffff:127.0.0.53 53" "IPv4-mapped IPv6 socket through the dnat"
printf "dnat 127.0.0.53 53 ::1 15354\n" > "$RULES"; sleep 1.1
ok "$(G python3 "$T/cli.py" udp 127.0.0.53 53 2>&1)" "TimeoutError" "a dnat to IPv6 is skipped for an IPv4 socket (left alone)"
kill $DNS

echo "== two rules files (map in the first, filter in the second)"
printf "$TABLE" > "$RULES"; printf 'filter on\ndefault deny\n' > "$FW"; sleep 1.1
G python3 "$T/srv.py" tcp 22 1 > "$T/o2d" 2>&1 & SRV=$!; sleep 1
ok "$(python3 "$T/cli.py" tcp "$PEER" 8022 "$PEER")" "ConnectionResetError" "default deny from the second file: remote peer reset"
ok "$(python3 "$T/cli.py" tcp 127.0.0.1 8022)" "hi 22 8022" "the first file's map still applies"
wait $SRV
rm -f "$FW"; sleep 1.1
G python3 "$T/srv.py" tcp 22 1 > "$T/o2e" 2>&1 & SRV=$!; sleep 1
ok "$(python3 "$T/cli.py" tcp "$PEER" 8022 "$PEER")" "hi 22 8022" "second file removed: filter off again"
wait $SRV

echo "== filter: accept"
printf 'filter on\ndefault deny\nallow tcp 22 127.0.0.1\nport 22 10022\n' > "$RULES"; sleep 1.1
G python3 "$T/srv.py" tcp 2222 1 > "$T/o3" 2>&1 & SRV=$!; sleep 1
ok "$(python3 "$T/cli.py" tcp "$PEER" 2222 "$PEER")" "ConnectionResetError" "default deny: remote peer reset"
ok "$(python3 "$T/cli.py" tcp 127.0.0.1 2222)" "hi 2222 2222" "loopback always allowed"
wait $SRV
printf 'filter on\ndefault deny\nallow tcp 2222 %s/24\n' "${PEER%.*}.0" > "$RULES"; sleep 1.1
G python3 "$T/srv.py" tcp 2222 1 > "$T/o4" 2>&1 & SRV=$!; sleep 1
ok "$(python3 "$T/cli.py" tcp "$PEER" 2222 "$PEER")" "hi 2222 2222" "allow by port + CIDR"
wait $SRV
printf 'filter on\ndeny any any %s\ndefault allow\nallow tcp 22 any\nport 22 10022\n' "$PEER" > "$RULES"; sleep 1.1
G python3 "$T/srv.py" tcp 22 1 > "$T/o5" 2>&1 & SRV=$!; sleep 1
ok "$(python3 "$T/cli.py" tcp "$PEER" 10022 "$PEER")" "ConnectionResetError" "banned address (first rule) before allow 22"
ok "$(python3 "$T/cli.py" tcp 127.0.0.1 10022)" "hi 22 10022" "server still serving after the refusal"
wait $SRV
printf 'filter on\ndefault allow\nallow tcp 22 any\nport 22 10022\n' > "$RULES"; sleep 1.1
G python3 "$T/srv.py" tcp 22 1 > "$T/o6" 2>&1 & SRV=$!; sleep 1
ok "$(python3 "$T/cli.py" tcp "$PEER" 10022 "$PEER")" "hi 22 10022" "unbanned: allowed again (rules re-read)"
wait $SRV

printf 'filter on\ndefault deny\n' > "$RULES"; sleep 1.1
G python3 "$T/srv.py" tcpnb 2224 1 > "$T/o8" 2>&1 & SRV=$!; sleep 1
ok "$(python3 "$T/cli.py" tcp "$PEER" 2224 "$PEER")" "ConnectionResetError" "non-blocking listener: remote peer reset"
ok "$(python3 "$T/cli.py" tcp 127.0.0.1 2224)" "hi 2224 2224" "non-blocking listener: EAGAIN, then the next one served"
wait $SRV; tr '\n' ' ' < "$T/o8"; echo

echo "== filter: datagrams"
printf 'filter on\ndefault deny\n' > "$RULES"; sleep 1.1
for k in udp udpnb; do
  G python3 "$T/srv.py" $k 2223 1 > "$T/o7$k" 2>&1 & SRV=$!; sleep 1
  ok "$(python3 "$T/cli.py" udp "$PEER" 2223 "$PEER")" "TimeoutError" "$k: remote datagram dropped"
  ok "$(python3 "$T/cli.py" udp 127.0.0.1 2223)" "ping 127.0.0.1 2223" "$k: loopback datagram delivered after the drop"
  wait $SRV; cat "$T/o7$k" | tr '\n' ' '; echo
done

echo "== filter: port ranges, replies to the guest's own datagrams"
printf 'filter on\ndefault deny\nallow tcp 2230-2232 %s\n' "$PEER" > "$RULES"; sleep 1.1
G python3 "$T/srv.py" tcp 2231 1 > "$T/o9" 2>&1 & SRV=$!; sleep 1
ok "$(python3 "$T/cli.py" tcp "$PEER" 2231 "$PEER")" "hi 2231 2231" "allow tcp 2230-2232: a port inside the range"
wait $SRV
G python3 "$T/srv.py" tcp 2233 1 > "$T/o9" 2>&1 & SRV=$!; sleep 1
ok "$(python3 "$T/cli.py" tcp "$PEER" 2233 "$PEER")" "ConnectionResetError" "port 2233, outside the range: reset"
python3 "$T/cli.py" tcp 127.0.0.1 2233 >/dev/null; wait $SRV
python3 "$T/srv.py" udp 2234 2 > "$T/o10" 2>&1 & SRV=$!; sleep 0.5    # an echo server outside the guest
ok "$(G python3 "$T/cli.py" udp "$PEER" 2234)" "ping $PEER 2234" "default deny: the reply to a guest's sendto passes (sent-to peer)"
ok "$(G python3 "$T/cli.py" udpc "$PEER" 2234)" "ping $PEER 2234" "and to a connected socket's send"
wait $SRV
printf 'filter on\ndefault deny\nreplies 0\n' > "$RULES"; sleep 1.1
python3 "$T/srv.py" udp 2235 2 > "$T/o10" 2>&1 & SRV=$!; sleep 0.5
ok "$(G python3 "$T/cli.py" udp "$PEER" 2235)" "TimeoutError" "replies 0: an unconnected socket's reply dropped"
ok "$(G python3 "$T/cli.py" udpc "$PEER" 2235)" "ping $PEER 2235" "replies 0: a connected socket's reply still passes"
wait $SRV

echo "passed $pass, failed $fail"
[ "$fail" -eq 0 ]
