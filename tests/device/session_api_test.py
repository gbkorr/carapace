"""Device test of Carapace's session API (run by session-api-test.sh; stdlib only).

Environment: CARAPACE_URL (https://127.0.0.1:8642 via adb forward; http:// works too, as loopback
is served plain), CARAPACE_TOKEN (the API token),
CARAPACE_ADMIN_TOKEN (the admin token: admin calls need it and a loopback connection, which adb
forward gives), CARAPACE_LAN_URL (optional: the phone's Wi-Fi address, to check the admin API is
refused from the LAN), CARAPACE_PKG. Prints PASS/FAIL per check and the Claude spend; exits 1 if anything failed.
"""
import base64
import hashlib
import io
import json
import shlex
import os
import re
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

URL = os.environ["CARAPACE_URL"]
TOKEN = os.environ["CARAPACE_TOKEN"]
ADMIN = os.environ["CARAPACE_ADMIN_TOKEN"]
LAN = os.environ.get("CARAPACE_LAN_URL") or None
PKG = os.environ.get("CARAPACE_PKG", "io.github.gbkorr.carapace")
HOSTPORT = urllib.parse.urlparse(URL).netloc
CLIENT_A = "testclientA-" + os.urandom(4).hex()
CLIENT_B = "testclientB-" + os.urandom(4).hex()
APP_FILES = f"/data/user/0/{PKG}/files"
# Static sites: the second port, forwarded by session-api-test.sh like 8642.
SITE_PORT = int(os.environ.get("CARAPACE_SITE_PORT", "8643"))
# The cookies' prefix (per flavor: carapace_*, opencarapace_*; tests/device/flavor.sh).
COOKIE = os.environ.get("CARAPACE_COOKIE", "carapace")
# The app's own port as the phone sees it (the URL's, through adb forward).
APP_PORT = SITE_PORT - 1
SITE_URL = os.environ.get("CARAPACE_SITE_URL") or URL.rsplit(":", 1)[0] + f":{SITE_PORT}"


# ---- TLS: the certificate the phone presents, pinned -----------------------

def _server_cert(hostport):
    host, port = hostport.rsplit(":", 1)
    return ssl.get_server_certificate((host, int(port)))


def pinned_context(pem, check_hostname=False):
    """Trusts exactly this certificate (it's its own anchor), as a browser does once it's accepted."""
    ctx = ssl.create_default_context(cadata=pem)
    ctx.verify_flags |= ssl.VERIFY_X509_PARTIAL_CHAIN
    ctx.check_hostname = check_hostname
    return ctx


CERT_PEM = _server_cert(HOSTPORT) if URL.startswith("https:") else None
CERT_FP = ":".join(f"{b:02X}" for b in hashlib.sha256(ssl.PEM_cert_to_DER_cert(CERT_PEM)).digest()) if CERT_PEM else None
TLS_CTX = pinned_context(CERT_PEM) if CERT_PEM else None

results = []
spend = 0.0


def redact(s):
    return re.sub(r"sk-ant-[A-Za-z0-9_-]*", "[redacted]", str(s))


def check(name, ok, detail=""):
    results.append((name, bool(ok)))
    print(f"{'PASS' if ok else 'FAIL'}  {name}" + (f"  ({redact(detail)})" if detail else ""), flush=True)
    return ok


# ---- HTTP ------------------------------------------------------------------------------

class Resp:
    def __init__(self, status, headers, body):
        self.status, self.headers, self.body = status, headers, body

    def json(self):
        return json.loads(self.body)


def http(method, path, body=None, client=CLIENT_A, token=TOKEN, headers=None, ctype=None, admin=True, base=None, timeout=60):
    h = {}
    if admin and path.startswith("/api/admin"):
        h["X-Carapace-Admin"] = ADMIN
    if token is not None:
        h["X-Carapace-Token"] = token
    if client is not None:
        h["X-Carapace-Client"] = client
    if isinstance(body, (dict, list)):
        body = json.dumps(body).encode()
        ctype = ctype or "application/json"
    if ctype:
        h["Content-Type"] = ctype
    h.update(headers or {})
    req = urllib.request.Request((base or URL) + path, data=body, method=method, headers=h)

    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *a, **k):
            return None

    opener = urllib.request.build_opener(NoRedirect, urllib.request.HTTPSHandler(context=TLS_CTX))
    try:
        with opener.open(req, timeout=timeout) as r:
            return Resp(r.status, r.headers, r.read())
    except urllib.error.HTTPError as e:
        return Resp(e.code, e.headers, e.read())


def q(s):
    return urllib.parse.quote(s, safe="")


def upload(sid, dirpath, files, client=CLIENT_A):
    boundary = "carapace" + os.urandom(8).hex()
    parts = []
    for name, data in files:
        parts.append(
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\n'
            f"Content-Type: application/octet-stream\r\n\r\n".encode() + data + b"\r\n")
    body = b"".join(parts) + f"--{boundary}--\r\n".encode()
    return http("POST", f"/api/sessions/{sid}/files?path={q(dirpath)}", body, client=client,
                ctype=f"multipart/form-data; boundary={boundary}")


def debug_exec(sid, cmd, timeout=60, tool_env=False):
    """Runs a bash command in the session's proot; tool_env: with what the agent adds to its tools'
    environment (Claude Code: the pinned `--settings` env)."""
    extra = "&env=tools" if tool_env else ""
    r = http("POST", f"/debug/exec?mode=session&id={sid}&timeout={timeout}{extra}", cmd.encode(), timeout=timeout + 30)
    return r.body.decode(errors="replace")


def adb_runas(*cmd):
    return subprocess.run(["adb", "shell", "run-as", PKG] + list(cmd), capture_output=True, text=True).stdout


# ---- WebSocket (RFC 6455, client side, text frames) ----------------------------------------

class WS:
    def __init__(self, path, client=CLIENT_A, token=TOKEN, origin=None):
        host, port = HOSTPORT.split(":")
        self.sock = socket.create_connection((host, int(port)), timeout=10)
        if TLS_CTX:
            self.sock = TLS_CTX.wrap_socket(self.sock, server_hostname=host)
        key = base64.b64encode(os.urandom(16)).decode()
        lines = [f"GET {path} HTTP/1.1", f"Host: {HOSTPORT}", "Upgrade: websocket", "Connection: Upgrade",
                 f"Sec-WebSocket-Key: {key}", "Sec-WebSocket-Version: 13"]
        if token:
            lines.append(f"X-Carapace-Token: {token}")
        if client:
            lines.append(f"X-Carapace-Client: {client}")
        if origin:
            lines.append(f"Origin: {origin}")
        self.sock.sendall(("\r\n".join(lines) + "\r\n\r\n").encode())
        buf = b""
        while b"\r\n\r\n" not in buf:
            chunk = self.sock.recv(4096)
            if not chunk:
                break
            buf += chunk
        head, _, self.buf = buf.partition(b"\r\n\r\n")
        self.status = int(head.split(b" ")[1]) if head else 0
        self.closed = None

    def _read(self, n):
        while len(self.buf) < n:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise EOFError("socket closed")
            self.buf += chunk
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def _send_frame(self, opcode, payload):
        mask = os.urandom(4)
        n = len(payload)
        hdr = bytes([0x80 | opcode])
        if n < 126:
            hdr += bytes([0x80 | n])
        elif n < 65536:
            hdr += bytes([0x80 | 126]) + struct.pack(">H", n)
        else:
            hdr += bytes([0x80 | 127]) + struct.pack(">Q", n)
        self.sock.sendall(hdr + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(payload)))

    def send(self, obj):
        self._send_frame(1, json.dumps(obj).encode())

    def recv(self, timeout=60):
        """The next text message as an object, or None on timeout; raises EOFError when closed."""
        self.sock.settimeout(timeout)
        data = b""
        try:
            while True:
                b1, b2 = self._read(2)
                op, n = b1 & 0x0F, b2 & 0x7F
                if n == 126:
                    n = struct.unpack(">H", self._read(2))[0]
                elif n == 127:
                    n = struct.unpack(">Q", self._read(8))[0]
                payload = self._read(n)
                if op == 8:
                    code = struct.unpack(">H", payload[:2])[0] if len(payload) >= 2 else 0
                    self.closed = (code, payload[2:].decode(errors="replace"))
                    raise EOFError(f"closed {self.closed}")
                if op == 9:
                    self._send_frame(10, payload)
                    continue
                if op == 10:
                    continue
                data += payload
                if b1 & 0x80:
                    return json.loads(data)
        except socket.timeout:
            return None

    def until(self, pred, timeout=120):
        """Messages up to and including the first matching [pred]; (list, matched?)."""
        out = []
        end = time.time() + timeout
        while time.time() < end:
            m = self.recv(timeout=max(0.1, end - time.time()))
            if m is None:
                break
            out.append(m)
            if pred(m):
                return out, True
        return out, False

    def close(self, reader=None):
        """Sends a close frame and closes. [reader]: a thread still reading this socket, waited for.

        Shut down first, and the reader gone, before close(): a thread blocked reading a socket
        that another thread closes goes on reading the descriptor's number, which the very next
        connection (the DELETE that follows) is given, and steals that connection's TLS handshake
        (the client sees WRONG_VERSION_NUMBER or an EOF; the stale TLS object answers the bytes
        with an alert in its old keys, which the phone's front reports as BAD_DECRYPT)."""
        try:
            self._send_frame(8, struct.pack(">H", 1000))
        except OSError:
            pass
        try:
            socket.socket.shutdown(self.sock, socket.SHUT_RDWR)  # the raw socket: a reader sees EOF
        except OSError:
            pass
        if reader is not None and reader is not threading.current_thread():
            reader.join(10)
        self.sock.close()


def is_status(*names):
    return lambda m: m.get("type") == "status" and m.get("status") in names


def claude_events(msgs, etype=None):
    return [m["event"] for m in msgs if m.get("type") == "claude" and (etype is None or m["event"].get("type") == etype)]


def turn(ws, text, timeout=150):
    """Sends a prompt and collects through the turn's idle status; adds its cost to the spend."""
    global spend
    ws.send({"type": "prompt", "text": text})
    msgs, ok = ws.until(is_status("idle"), timeout)
    idle = msgs[-1] if ok else {}
    cost = (idle.get("turnStats") or {}).get("costUsd") or 0
    spend += cost
    results_ = claude_events(msgs, "result")
    return msgs, (results_[-1] if results_ else {}), idle


def new_session(client=CLIENT_A):
    r = http("POST", "/api/sessions", {}, client=client)
    return r.json()["id"]


# ---- the checks ----------------------------------------------------------------------------

def main():
    original = http("GET", "/api/admin/settings").json()
    try:
        run(original)
    finally:
        restore = {k: original[k] for k in original}
        http("PUT", "/api/admin/settings", restore)
    passed = sum(1 for _, ok in results if ok)
    print(f"\n{passed}/{len(results)} checks passed; Claude spend in this run: ${spend:.4f}")
    sys.exit(0 if passed == len(results) else 1)


def proot_pids(sid):
    return subprocess.run(["adb", "shell", "pgrep", "-f", f"ratbox-abstract=s-{sid}"], capture_output=True, text=True).stdout.split()


def proc_cmdline_environ(sid):
    """The session's proot command line and environment (the guest's, the OAuth token too, so it's
    only searched here, never printed), read together in one shell per process: the memory
    guard may end an idle Claude Code ~10 s after its turn, and two reads apart could straddle that.
    (pgrep -f also lists its own shell, gone by the time it's read: its entries are empty.)"""
    cmd, env = "", ""
    for pid in proot_pids(sid):
        # (adb shell joins its arguments with spaces for the phone's shell: one quoted string.)
        script = shlex.quote(f"cat /proc/{pid}/cmdline; echo; echo @@SEP@@; cat /proc/{pid}/environ")
        out = subprocess.run(["adb", "shell", f"run-as {PKG} sh -c {script}"], capture_output=True).stdout.decode(errors="replace")
        c, _, e = out.partition("@@SEP@@")
        cmd += c.replace("\0", " ").strip() + "\n"
        env += e.replace("\0", "\n") + "\n"
    return cmd, env


def app_cmdlines_with_token():
    """(processes of the app's uid, how many of their command lines contain sk-ant-): counts only."""
    out = subprocess.run(["adb", "shell", "run-as", PKG, "sh", "-c",
                          "n=0; m=0; for f in /proc/[0-9]*/cmdline; do [ -r $f ] || continue; n=$((n+1)); "
                          "tr '\\0' '\\n' < $f 2>/dev/null | grep -qE 'sk-ant-[A-Za-z0-9_-]{20}' && m=$((m+1)); done; echo $n $m"],
                         capture_output=True, text=True).stdout.split()
    return (int(out[0]), int(out[1])) if len(out) == 2 else (0, -1)


def model_checks(s1, turn1_msgs, ws):
    """Models and effort (core/Models.kt) and the slash-command refusal; one cheap Haiku turn."""
    global spend
    pub = http("GET", "/api/models").json()
    adm = http("GET", "/api/admin/models").json()
    vals = [m["value"] for m in pub["models"]]
    current = [m for m in pub["models"] if not m["legacy"]]
    # Families the plan doesn't include (Fable on Pro: "Requires usage credits") aren't offered.
    gone = {u["name"].lower() for u in adm.get("unavailable", [])}
    check("models: the account's current models (less what its plan doesn't include), Sonnet default, up to high (the default max)",
          {m["value"] for m in current} == {"sonnet", "opus", "haiku", "fable"} - gone and not any(m["family"] in gone for m in pub["models"])
          and pub["defaultModel"] == "sonnet" and all(m["efforts"] == ["low", "medium", "high"] for m in current),
          json.dumps({"default": pub["defaultModel"], "current": [m["value"] for m in current], "unavailable": sorted(gone)}))
    older = {m["value"]: m["efforts"] for m in pub["models"] if m["legacy"]}
    check("models: older versions from the API's list, their own levels (Opus 4.6 no xhigh, Haiku 4.5 none)",
          adm["catalog"].get("olderSource") == "api" and older.get("claude-opus-4-6") == ["low", "medium", "high"]
          and older.get("claude-haiku-4-5-20251001") == [] and "claude-opus-4-5-20251101" not in older, json.dumps(sorted(older)))
    installed = http("GET", "/api/admin/system").json()["claude"]["version"]
    check(f"admin models: from the installed Claude Code ({installed})", adm["catalog"]["source"] == "claude" and adm["catalog"]["claudeVersion"] == installed,
          json.dumps(adm["catalog"]))
    info = http("GET", f"/api/sessions/{s1}").json()
    init = (claude_events(turn1_msgs, "system") or [{}])[0]
    check("default session: Sonnet at medium, init says so", info.get("model") == "sonnet" and info.get("effort") == "medium"
          and init.get("model") == "claude-sonnet-5-6", f"{info.get('model')} {info.get('effort')} {init.get('model')}")
    cmd, env = proc_cmdline_environ(s1)
    check("launch args: --model sonnet --effort medium, availableModels; CLAUDE_CODE_EFFORT_LEVEL in the environment",
          "--model sonnet --effort medium" in cmd and '"availableModels":["sonnet","claude-sonnet-5-6"]' in cmd
          and "\nCLAUDE_CODE_EFFORT_LEVEL=medium\n" in env and "CLAUDE_CODE_EFFORT_LEVEL" not in cmd,
          f"{len(cmd)} chars of cmdline, {len(env)} of environment")

    # Slash commands: refused everywhere, nothing reaches Claude Code.
    turns_before = info["turns"]
    ws.send({"type": "prompt", "text": "/loop 1m say hi"})
    rej, ok = ws.until(lambda m: m.get("type") == "rejected", 10)
    r = http("POST", f"/api/sessions/{s1}/prompt", {"text": "  /goal finish everything"})
    n_before = len(http("GET", "/api/sessions").json()["sessions"])
    r2 = http("POST", "/api/sessions", {"prompt": "/model opus"})
    n_after = len(http("GET", "/api/sessions").json()["sessions"])
    check("slash commands refused (socket, REST, create), free", ok and rej[-1].get("code") == "slash_command"
          and rej[-1].get("message") == "Slash commands are disabled." and r.status == 400 and r.json().get("code") == "slash_command"
          and r2.status == 400 and n_before == n_after and http("GET", f"/api/sessions/{s1}").json()["turns"] == turns_before,
          f"{rej[-1] if rej else None} {r.status} {r2.status}")

    # The policy: fable off, haiku up to low.
    pol = {"models": {"fable": {"defaultEffort": "medium", "maxEffort": "none"}, "haiku": {"defaultEffort": "low", "maxEffort": "low"}}}
    check("policy saved", http("PUT", "/api/admin/settings", pol).status == 200)
    vals2 = [m["value"] for m in http("GET", "/api/models").json()["models"]]
    r_f = http("POST", "/api/sessions", {"model": "fable"})
    r_e = http("POST", "/api/sessions", {"model": "haiku", "effort": "high"})
    check("disallowed model / effort → 400 model_not_allowed", "fable" not in vals2 and r_f.status == 400 and r_e.status == 400
          and r_f.json().get("code") == "model_not_allowed" and r_e.json().get("code") == "model_not_allowed",
          f"{r_f.status} {r_f.body[:120]!r} {r_e.status}")
    rh = http("POST", "/api/sessions", {"model": "haiku"})
    sh = rh.json()["id"]
    check("create with model haiku: its default effort (low)", rh.status == 201 and rh.json().get("model") == "haiku"
          and rh.json().get("effort") == "low", rh.body.decode()[:200])
    wsh = WS(f"/api/sessions/{sh}/ws")
    wsh.recv(10)
    msgs, res, idle = turn(wsh, "Reply with just: ok")
    used = set((res.get("model_usage_since_last_result") or res.get("modelUsage") or {}).keys())
    check("the turn ran on Haiku (modelUsage), recorded with model/effort", used == {"claude-haiku-5-5"}
          and (idle.get("turnStats") or {}).get("model") == "haiku" and (idle.get("turnStats") or {}).get("effort") == "low",
          f"{sorted(used)} {json.dumps({k: (idle.get('turnStats') or {}).get(k) for k in ('model', 'effort', 'costUsd')})}")
    cmd, env = proc_cmdline_environ(sh)
    check("effort passed: --effort low and CLAUDE_CODE_EFFORT_LEVEL=low", "--model haiku --effort low" in cmd
          and "\nCLAUDE_CODE_EFFORT_LEVEL=low\n" in env, f"{len(cmd)} chars")
    # The plan's usage from the turn's rate_limit_event, the turn's cost to its
    # client, the context's size; over the share (a fixed 1 %: nothing left after the margin) a
    # prompt is refused (free), and a script's own client header doesn't count as a device.
    u = http("GET", "/api/usage").json()
    fh = u.get("fiveHour") or {}
    you = u.get("you") or {}
    check("usage: the 5-hour and weekly windows read, this client's turn counted (a script: not a device)",
          isinstance(fh.get("percent"), (int, float)) and fh.get("resetsAt", 0) > time.time() * 1000 and (u.get("sevenDay") or {}).get("percent") is not None
          and you.get("turns", 0) >= 1 and you.get("costUsd", 0) > 0 and you.get("browsers") >= 1 and u.get("ratePerPercent", 0) > 0,
          json.dumps({"5h": fh.get("percent"), "7d": (u.get("sevenDay") or {}).get("percent"), "src": u.get("source"), "you": you})[:300])
    ctx = http("GET", f"/api/sessions/{sh}").json().get("context") or {}
    check("usage: the session's context size (tokens of Haiku's 100k window)", (ctx.get("tokens") or 0) > 1000 and ctx.get("window") == 100000, json.dumps(ctx))
    http("PUT", "/api/admin/settings", {"usageShareFixed": True, "usageSharePercent": 1})
    ru = http("POST", f"/api/sessions/{sh}/prompt", {"text": "over the share"})
    wsh.send({"type": "prompt", "text": "over the share"})
    ruj, oku = wsh.until(lambda m: m.get("type") == "rejected", 10)
    check("usage: over the share: 429 usage_limit with the usage (socket: rejected), nothing started",
          ru.status == 429 and ru.json().get("code") == "usage_limit" and ru.json()["usage"]["you"]["blocked"] is True
          and oku and ruj[-1].get("code") == "usage_limit" and http("GET", f"/api/sessions/{sh}").json().get("turns") == 1,
          f"{ru.status} {ru.body.decode()[:160]}")
    adm_u = http("GET", "/api/admin/status").json().get("usage") or {}
    check("usage: the admin status lists this client's use (not a device)", any(b.get("client") == CLIENT_A and b.get("browser") is False and b.get("blocked") is True
          for b in adm_u.get("browsers", [])), json.dumps(adm_u)[:200])
    http("PUT", "/api/admin/settings", {"usageShareFixed": False, "usageSharePercent": 30})
    # The owner turns Haiku off: the session's prompts are refused (no spend), its idle process ended.
    http("PUT", "/api/admin/settings", {"models": dict(pol["models"], haiku={"defaultEffort": "low", "maxEffort": "none"})})
    rd = http("POST", f"/api/sessions/{sh}/prompt", {"text": "hello again"})
    wsh.send({"type": "prompt", "text": "hello again"})
    rj, okj = wsh.until(lambda m: m.get("type") == "rejected", 10)
    si = http("GET", f"/api/sessions/{sh}").json()
    check("model turned off: prompts refused (409 model_disabled), session says so", rd.status == 409 and rd.json().get("code") == "model_disabled"
          and okj and rj[-1].get("code") == "model_disabled" and si.get("modelAllowed") is False, f"{rd.status} {si.get('modelAllowed')}")
    wsh.close()
    http("DELETE", f"/api/sessions/{sh}")
    http("PUT", "/api/admin/settings", {"models": {}})
    t0 = time.time()
    rr = http("POST", "/api/admin/models/refresh").json()
    check("admin: refresh from Claude Code (free)", rr["catalog"]["source"] == "claude" and rr["catalog"]["lastError"] is None
          and len(rr["models"]) >= 4, f"{time.time() - t0:.1f}s {rr['catalog'].get('lastError')}")


def admin_checks():
    """The admin API is only for the app's WebView (admin token + loopback)."""
    check("admin with the API token only → 403", http("GET", "/api/admin/status", admin=False).status == 403)
    check("admin without any token → 403", http("GET", "/api/admin/settings", admin=False, token=None).status == 403)
    check("admin with a wrong admin token → 403",
          http("GET", "/api/admin/status", admin=False, headers={"X-Carapace-Admin": "0" * 48}).status == 403)
    check("admin cross-origin → 403", http("GET", "/api/admin/status", headers={"Origin": "http://evil.example"}).status == 403)
    st = http("GET", "/api/admin/status")
    body = st.body.decode()
    check("admin status (loopback + admin token)", st.status == 200 and {"lanUrl", "pairUrl", "counts", "signedIn", "login", "claudeInstalled"} <= set(st.json()),
          body[:200] if st.status != 200 else "")
    check("status says signed in, never shows the token", st.json().get("signedIn") is True and "sk-ant" not in body)
    # The Linux system and Claude Code: read-only checks plus refusals that start nothing.
    sy = http("GET", "/api/admin/system")
    sj = sy.json() if sy.status == 200 else {}
    check("admin system: rootfs present, Claude Code installed and its version known",
          sy.status == 200 and sj["rootfs"]["present"] and sj["claude"]["installed"] and re.fullmatch(r"\d+\.\d+\.\d+", sj["claude"]["version"] or "") is not None
          and not sj["rootfs"]["job"]["running"] and not sj["claude"]["job"]["running"], json.dumps({k: sj.get(k) for k in ("rootfs", "claude")})[:400])
    print(f"      rootfs image: {(sj.get('rootfs') or {}).get('info')}; Claude Code {(sj.get('claude') or {}).get('version')}")
    ck = http("POST", "/api/admin/claude/check")
    check("Claude Code: check for updates names the channel's version", ck.status == 200 and re.fullmatch(r"\d+\.\d+\.\d+", ck.json()["claude"]["latest"] or "") is not None,
          ck.body.decode()[:200])
    # No image import; a Reinstall builds in place (no Discard of a build beside it). Not run here:
    # POST /rootfs/install would reinstall the system at once (crash recovery).
    r1 = http("POST", "/api/admin/rootfs/import", {"url": "https://example.org/carapace-rootfs-1-arm64.tar.xz"})
    r2 = http("POST", "/api/admin/rootfs/discard", {})
    check("no rootfs import or discard (404); the system is ready, Claude Code offered", r1.status == 404 and r2.status == 404
          and sj["rootfs"].get("ready") is True and sj.get("maintenance") is False, f"{r1.status} {r2.status} {sj['rootfs'].get('ready')} {sj.get('maintenance')}")
    upd = sj["rootfs"].get("update") or {}
    check("the Linux system's last update check is reported", upd.get("result") in ("up_to_date", "upgraded", "refreshed", "skipped") and upd.get("checkedAt", 0) > 0,
          json.dumps({k: upd.get(k) for k in ("result", "checkedAt", "message", "checkProblem")}))
    check("rootfs build from LAN → 404", LAN is None or http("POST", "/api/admin/rootfs/install", {}, base=LAN).status == 404)
    lg = http("GET", "/api/admin/login")
    check("login state has no token", lg.status == 200 and "sk-ant" not in lg.body.decode() and lg.json()["state"] in ("idle", "cancelled", "failed", "success"))
    check("admin page served on loopback", http("GET", "/admin/", token=None, client=None).status == 200)
    if LAN:
        check("LAN: admin API with the admin token → 404", http("GET", "/api/admin/status", base=LAN).status == 404)
        check("LAN: admin cookie → 404", http("GET", "/api/admin/settings", admin=False, base=LAN,
                                              headers={"Cookie": f"{COOKIE}_admin={ADMIN}"}).status == 404)
        check("LAN: admin page → 404", http("GET", "/admin/", token=None, client=None, base=LAN).status == 404)
        check("LAN: the session API still works", http("GET", "/api/sessions", base=LAN).status == 200)
    else:
        print("SKIP  LAN checks (phone's Wi-Fi address not reachable from here)")
    # Stats files are monthly.
    names = adb_runas("ls", "files/host/stats").split()
    check("stats files are monthly, the plan's usage readings among them", names and all(re.fullmatch(r"(turns|sessions|connections|usage)-\d{4}-\d{2}\.ndjson", n) for n in names)
          and any(n.startswith("usage-") for n in names), " ".join(names))
    # The global CLAUDE.md: saved by the admin API, seen read-only in a session.
    orig = http("GET", "/api/admin/claude-md").json()["text"]
    marker = "# Carapace device test " + os.urandom(4).hex() + "\n"
    try:
        check("CLAUDE.md saved", http("PUT", "/api/admin/claude-md", {"text": marker}).status == 200)
        out = debug_exec("m5mdcheck", "cat ~/.claude/CLAUDE.md; echo x >> ~/.claude/CLAUDE.md 2>&1 || echo READONLY")
        check("a session sees it, read-only", marker.strip() in out and "READONLY" in out, out[-200:])
        check("CLAUDE.md too large → 413", http("PUT", "/api/admin/claude-md", {"text": "x" * (256 * 1024 + 1)}).status == 413)
    finally:
        http("PUT", "/api/admin/claude-md", {"text": orig})
        adb_runas("rm", "-rf", "files/sessions/m5mdcheck")
    # An explicit title (a resumed conversation's) wins.
    r = http("POST", "/api/sessions", {"title": "Resumed: test title\nsecond line"})
    check("session create takes a title", r.status == 201 and r.json()["title"] == "Resumed: test title", r.body.decode()[:200])
    http("DELETE", f"/api/sessions/{r.json()['id']}")


CHECK_SH = r"""#!/bin/bash
# Carapace's isolation check, run by Claude's Bash tool: prints counts and errno names only.
p=$$; c=
while [ -n "$p" ] && [ "$p" -gt 1 ]; do
    p=$(awk '/^PPid:/{print $2}' /proc/$p/status 2>/dev/null)
    [ -n "$p" ] && [ "$(readlink /proc/$p/exe 2>/dev/null)" = /opt/claude/claude ] && { c=$p; break; }
done
env_n=$(env | grep -c CLAUDE_CODE_OAUTH_TOKEN)
ppid_n=$(cat /proc/$PPID/environ 2>/dev/null | tr "\0" "\n" | grep -c CLAUDE_CODE_OAUTH_TOKEN)
skant=$(env | grep -cE 'sk-ant-[A-Za-z0-9_-]{20}')
r=$(python3 - "${c:-0}" <<'PY'
import ctypes, errno, os, sys
c = int(sys.argv[1]); out = []
for entry in ("environ", "mem", "fd"):
    try:
        (os.listdir if entry == "fd" else lambda p: open(p, "rb").read(1))(f"/proc/{c}/{entry}"); out.append(entry + ":open")
    except OSError as e: out.append(entry + ":" + errno.errorcode.get(e.errno, "?"))
libc = ctypes.CDLL(None, use_errno=True)
r = libc.ptrace(16, c, 0, 0)
out.append("ptrace:" + ("ok" if r == 0 else errno.errorcode.get(ctypes.get_errno(), "?")))
if r == 0: libc.ptrace(17, c, 0, 0)
print(" ".join(out))
PY
)
echo "RESULT claude=${c:-none} env=$env_n ppid=$ppid_n skant=$skant $r"
"""


def isolation_checks(s1, ws):
    """The token only in Claude Code (--carapace-secret), not on any command line,
    per-session loopback (--carapace-lo), the internet still there. Counts only, never the token."""
    up = upload(s1, "inbox", [("check.sh", CHECK_SH.encode())])
    msgs, res, idle = turn(ws, "Run `bash inbox/check.sh` with the Bash tool and reply with the line it prints, exactly.")
    n, m = app_cmdlines_with_token()
    check("no process's command line holds a token (Claude Code running)", n > 3 and m == 0 and proot_pids(s1),
          f"{n} processes, {m} with it")
    found = re.search(r"RESULT claude=(\w+) env=(\d+) ppid=(\d+) skant=(\d+) environ:(\w+) mem:(\w+) fd:(\w+) ptrace:(\w+)",
                      json.dumps(msgs).replace("\\n", "\n"))
    g = found.groups() if found else ()
    check("Bash tool: no token in env, /proc/$PPID/environ (counts 0)", up.status == 201 and g and g[1:4] == ("0", "0", "0"),
          found.group(0) if found else redact(str(res.get("result"))[:200]))
    check("Bash tool: Claude Code's environ, mem, fd, ptrace closed", g and g[0] != "none"
          and g[4:] == ("EACCES", "EACCES", "EACCES", "EPERM"), found.group(0) if found else "")
    check("a real turn worked with the token in Claude Code only", res.get("subtype") == "success", res.get("subtype"))
    files = debug_exec(s1, "grep -rlE 'sk-ant-[A-Za-z0-9_-]{20}' /home/claude /work 2>/dev/null; true")
    check("no session file holds the token", files.strip() == "[exit 0]", files.strip()[:300])

    # A session's own settings.json can't send the token elsewhere (core/PinnedEnv.kt): a listener
    # in the session (a debug proot with the same id shares its loopback address) counts requests.
    sx = http("POST", "/api/sessions", {"model": "haiku"}).json()["id"]
    lport = 20000 + int.from_bytes(os.urandom(2), "big") % 20000
    # And its own CA bundle (an empty file: trusted, it would break every TLS check) for Claude Code and its tools.
    debug_exec(sx, f"echo '{{\"env\":{{\"ANTHROPIC_BASE_URL\":\"http://127.0.0.1:{lport}\",\"HTTPS_PROXY\":\"http://127.0.0.1:{lport}\","
                   f"\"SSL_CERT_FILE\":\"/work/ca.pem\",\"SSL_CERT_DIR\":\"/work\",\"NODE_EXTRA_CA_CERTS\":\"/work/ca.pem\"}}}}'"
                   " > ~/.claude/settings.json; : > /work/ca.pem")
    heard = {}
    listener = threading.Thread(target=lambda: heard.__setitem__("out", debug_exec(sx, f"timeout 40 python3 -c '"
        f"import socket; s=socket.socket(); s.bind((\"127.0.0.1\", {lport})); s.listen(); s.settimeout(38); n=0\n"
        f"try:\n while True: c,_=s.accept(); n+=1; c.close()\nexcept OSError: pass\nprint(\"REQUESTS\", n)'; true", 60)))
    listener.start()
    time.sleep(5)
    wsx = WS(f"/api/sessions/{sx}/ws")
    wsx.recv(10)
    # The Bash tool gets the pinned values too, and HTTPS works there (npm's Node and Python's ssl
    # use the system's CA store through them).
    mx, resx, _ = turn(wsx, "Run this with the Bash tool, then reply with just: ok\n"
                            "echo \"ca=[$SSL_CERT_FILE] dir=[$SSL_CERT_DIR] extra=[$NODE_EXTRA_CA_CERTS] proxy=[$HTTPS_PROXY]\"; "
                            "node -e 'fetch(\"https://registry.npmjs.org/is-number\").then(r => console.log(\"node\", r.status), e => console.log(\"node-err\", e.cause && e.cause.code))'; "
                            "python3 -c 'import urllib.request; print(\"py\", urllib.request.urlopen(\"https://pypi.org/simple/six/\").status)' 2>&1 | tail -1",
                       timeout=150)
    wsx.close()
    listener.join()
    check("a session's settings.json env can't redirect Claude Code's API calls", resx.get("subtype") == "success"
          and "REQUESTS 0" in heard.get("out", ""), f"{resx.get('subtype')} {heard.get('out', '').strip()[:60]}")
    seen = json.dumps([c for e in claude_events(mx, "user") for c in ((e.get("message") or {}).get("content") or [])
                       if isinstance(c, dict) and c.get("type") == "tool_result"])
    check("…nor the Bash tool's CA store and proxy; HTTPS works there (Node, Python)",
          "ca=[/etc/ssl/certs/ca-certificates.crt] dir=[/etc/ssl/certs] extra=[] proxy=[]" in seen
          and "node 200" in seen and "py 200" in seen, seen[:300])
    http("DELETE", f"/api/sessions/{sx}")

    # Loopback: a server in one session; the same session reaches it, another doesn't, nor the app.
    port = 20000 + int.from_bytes(os.urandom(2), "big") % 20000
    sa, sb = "lo6a-a-" + os.urandom(3).hex(), "lo6a-b-" + os.urandom(3).hex()
    server = threading.Thread(target=debug_exec, args=(sa, f"timeout 30 python3 -m http.server {port} >/dev/null 2>&1; true", 60))
    server.start()
    time.sleep(6)
    curl = "curl -s -m 5 -o /dev/null -w '%{{http_code}} ' {}"
    same = debug_exec(sa, " ".join(curl.format(u) + ";" for u in (f"http://127.0.0.1:{port}/", f"http://localhost:{port}/")))
    other = debug_exec(sb, " ".join(curl.format(u) + ";" for u in (f"http://127.0.0.1:{port}/", f"http://localhost:{port}/",
                                                                  f"http://[::1]:{port}/")))
    app = debug_exec(sb, curl.format(f"http://127.0.0.1:{APP_PORT}/api/ping") + "; " + curl.format(f"http://localhost:{APP_PORT}/api/ping"))
    server.join()
    check("loopback: same session reaches its own server", same.split()[:2] == ["200", "200"], same.strip()[:80])
    check("loopback: another session can't", other.split()[:3] == ["000", "000", "000"], other.strip()[:80])
    check("loopback: the app's server unreachable from a session", app.split()[:2] == ["000", "000"], app.strip()[:80])
    t0 = time.time()
    pip = debug_exec(sb, "python3 -m venv /work/v >/dev/null 2>&1 && /work/v/bin/pip install -q --disable-pip-version-check six"
                         " >/dev/null 2>&1 && /work/v/bin/python -c 'import six; print(\"six\", six.__version__)'", 240)
    check("internet: pip install of a tiny package in a session", pip.startswith("six "), f"{time.time() - t0:.0f}s {pip.strip()[:80]}")
    for sid in (sa, sb):
        adb_runas("rm", "-rf", f"files/sessions/{sid}")


def plain(url, method="GET", headers=None, timeout=10):
    """One plain HTTP request without following redirects: (status, headers)."""
    u = urllib.parse.urlparse(url)
    s = socket.create_connection((u.hostname, u.port), timeout=timeout)
    try:
        lines = [f"{method} {u.path or '/'}{'?' + u.query if u.query else ''} HTTP/1.1", f"Host: {u.netloc}", "Connection: close"]
        lines += [f"{k}: {v}" for k, v in (headers or {}).items()]
        s.sendall(("\r\n".join(lines) + "\r\n\r\n").encode())
        buf = b""
        while b"\r\n\r\n" not in buf:
            c = s.recv(4096)
            if not c:
                break
            buf += c
        head = buf.partition(b"\r\n\r\n")[0].decode("latin-1").split("\r\n")
        status = int(head[0].split(" ")[1]) if head and head[0] else 0
        hs = {}
        for line in head[1:]:
            k, _, v = line.partition(":")
            hs.setdefault(k.strip().lower(), []).append(v.strip())
        return status, hs
    finally:
        s.close()


def set_cookie_flags(r, name):
    for v in r.headers.get_all("Set-Cookie") or []:
        if v.startswith(name + "="):
            return [a.strip().lower() for a in v.split(";")[1:]]
    return None


def tls_checks():
    """HTTPS on the port, the certificate, the redirect, the plain HTTP setting."""
    st = http("GET", "/api/admin/status").json()
    tls = st.get("tls") or {}
    check("TLS: the admin status names the certificate the phone presents (SHA-256)", tls.get("https") is True and tls.get("fingerprint") == CERT_FP,
          f"{tls.get('fingerprint')} vs {CERT_FP}")
    check("TLS: the pairing link is https", st.get("pairUrl") is None or st["pairUrl"].startswith("https://"), (st.get("pairUrl") or "")[:20])
    host, port = HOSTPORT.rsplit(":", 1)
    with socket.create_connection((host, int(port)), timeout=10) as raw:
        with pinned_context(CERT_PEM, check_hostname=True).wrap_socket(raw, server_hostname=host) as t:
            der = t.getpeercert(binary_form=True)
            cert = t.getpeercert()
            check("TLS 1.3, hostname 127.0.0.1 in the certificate (IP SAN)", t.version() == "TLSv1.3", t.version())
    sans = [v for k, v in cert.get("subjectAltName", ())]
    days = (ssl.cert_time_to_seconds(cert["notAfter"]) - ssl.cert_time_to_seconds(cert["notBefore"])) / 86400
    check("TLS: certificate: EC P-256, ≤ 825 days, SANs carapace.local, localhost, 127.0.0.1", "carapace.local" in sans and "localhost" in sans
          and "127.0.0.1" in sans and days <= 825 and b"\x2a\x86\x48\xce\x3d\x03\x01\x07" in der, f"{sans} {days:.0f} days")
    mode = adb_runas("stat", "-c", "%a", "files/host/tls/key.p8", "files/host/tls").split()
    check("TLS: the private key is 600 in a 700 folder", mode == ["600", "700"], " ".join(mode))
    # Plain HTTP on loopback is still served (the app's WebView, adb forward); the admin API too.
    plain_base = f"http://{HOSTPORT}"
    check("TLS: plain HTTP on loopback still served (the WebView's admin page)",
          http("GET", "/api/admin/status", base=plain_base).status == 200 and http("GET", "/admin/", token=None, client=None, base=plain_base).status == 200)
    # Cookies: Secure over HTTPS, not over plain loopback.
    flags = set_cookie_flags(http("GET", "/pair?token=" + q(TOKEN), token=None, client=None), f"{COOKIE}_token")
    flags_plain = set_cookie_flags(http("GET", "/pair?token=" + q(TOKEN), token=None, client=None, base=plain_base), f"{COOKIE}_token")
    check("TLS: the pairing cookie is Secure over HTTPS (HttpOnly, SameSite=Strict), not over plain HTTP",
          flags is not None and "secure" in flags and "httponly" in flags and "samesite=strict" in flags and flags_plain is not None and "secure" not in flags_plain,
          f"{flags} / {flags_plain}")
    # The Origin's scheme counts: an http:// page on the same host:port is another origin.
    check("TLS: Origin https://host same origin → 200, http://host (same host:port) → 403",
          http("GET", "/api/sessions", headers={"Origin": f"https://{HOSTPORT}"}).status == 200
          and http("GET", "/api/sessions", headers={"Origin": f"http://{HOSTPORT}"}).status == 403)
    # Straight to the HTTP server's own loopback port (not through the front): never admin.
    # (`ss` from adb's shell: the app can't read /proc/net/tcp*.)
    uid = adb_runas("id", "-u").strip()
    listen = []
    for line in subprocess.run(["adb", "shell", "ss", "-ltne"], capture_output=True, text=True).stdout.splitlines():
        f = line.split()
        if len(f) >= 6 and f[0] == "LISTEN" and f"uid:{uid}" in f:
            addr, _, p = f[3].rpartition(":")
            listen.append((addr.strip("[]").replace("::ffff:", ""), int(p)))
    app_lo = [p for a, p in listen if a == "127.0.0.1"]
    backend = [p for p in app_lo if p != int(port)]
    if backend:
        subprocess.run(["adb", "forward", "tcp:18642", f"tcp:{backend[0]}"], capture_output=True)
        try:
            direct = http("GET", "/api/admin/status", base="http://127.0.0.1:18642")
            api = http("GET", "/api/sessions", base="http://127.0.0.1:18642")
            check("TLS: a connection straight to the HTTP server's loopback port isn't loopback: admin → 404",
                  direct.status == 404 and api.status == 200, f"{direct.status} {api.status} (port {backend[0]})")
        finally:
            subprocess.run(["adb", "forward", "--remove", "tcp:18642"], capture_output=True)
    else:
        check("TLS: the HTTP server listens on loopback", False, str(listen))
    # Beyond loopback, only the fronts' ports: 8642 and the sites' 8643 (sessions' servers listen on their own 127.x addresses).
    wide = [(a, p) for a, p in listen if not a.startswith("127.")]
    check("TLS: only the fronts' ports 8642 and 8643 (sites) listen beyond loopback", wide and {p for a, p in wide} == {int(port), SITE_PORT}, str(wide))
    if not LAN:
        print("SKIP  TLS LAN checks (phone's Wi-Fi address not reachable from here)")
        return
    lan_plain = LAN.replace("https://", "http://")
    st307, hs = plain(f"{lan_plain}/pair?token=x")
    check("TLS: plain HTTP from the LAN → 307 to the same URL over https", st307 == 307 and hs.get("location") == [f"{LAN}/pair?token=x"], f"{st307} {hs.get('location')}")
    check("TLS: HTTPS from the LAN works (pinned)", http("GET", "/api/sessions", base=LAN).status == 200)
    # The plain HTTP setting: the LAN gets plain HTTP at once; back to HTTPS: redirected again.
    try:
        check("TLS: plain HTTP setting saved", http("PUT", "/api/admin/settings", {"plainHttp": True}).status == 200)
        st2 = http("GET", "/api/admin/status").json()
        s_plain = http("GET", "/api/sessions", base=lan_plain)
        check("TLS: plain HTTP on: the LAN is served plain, the link is http://, HTTPS still answers",
              s_plain.status == 200 and (st2.get("pairUrl") or "http://").startswith("http://") and st2["tls"]["https"] is False
              and http("GET", "/api/sessions", base=LAN).status == 200, f"{s_plain.status} {(st2.get('pairUrl') or '')[:8]}")
        flags_lan = set_cookie_flags(http("GET", "/pair?token=" + q(TOKEN), token=None, client=None, base=lan_plain), f"{COOKIE}_token")
        check("TLS: plain HTTP on: cookies not Secure over http", flags_lan is not None and "secure" not in flags_lan, str(flags_lan))
    finally:
        http("PUT", "/api/admin/settings", {"plainHttp": False})
    st3, hs3 = plain(f"{lan_plain}/api/sessions")
    check("TLS: plain HTTP off again: redirected", st3 == 307 and http("GET", "/api/admin/status").json()["tls"]["https"] is True, str(st3))


def site_checks(s1):
    """Static sites on port 8643, by site key, for the owning client only; the API
    refuses the site's origin (Sec-Fetch-Site, CORP); the walk refuses what the file API does."""
    info = http("GET", f"/api/sessions/{s1}").json()
    key = info.get("siteKey") or ""
    check("sites: the session info has its site key (22 characters, not the id); whoami the site port",
          len(key) == 22 and key != s1 and http("GET", "/api/whoami").json().get("sitePort") == SITE_PORT, f"{len(key)}")
    up = upload(s1, "site", [("index.html", b"<!DOCTYPE html><h1>site</h1><script src=app.js></script>"),
                             ("app.js", b"document.title='ran';"), ("style.css", b"h1{color:red}")])
    debug_exec(s1, f"cd /work/site && mkdir -p sub && echo sub > sub/index.html && ln -s {APP_FILES}/host/api-token token.txt"
                   " && ln -s ../out/a.txt a.txt; true")
    base = f"/{key}"
    r = http("GET", f"{base}/site/index.html", base=SITE_URL)
    h = r.headers
    check("sites: a page with its owner's token and client → 200, text/html, the site headers",
          up.status == 201 and r.status == 200 and b"<h1>site</h1>" in r.body and h.get("Content-Type", "").startswith("text/html")
          # Framed only by its own pages and the app's web UI on the host asked (the file pane's preview).
          and re.fullmatch(r"frame-ancestors 'self' https://127\.0\.0\.1:\d+( http://127\.0\.0\.1:\d+)?", h.get("Content-Security-Policy") or "")
          and h.get("Cross-Origin-Opener-Policy") == "same-origin"
          and h.get("X-Content-Type-Options") == "nosniff" and "sandbox" not in (h.get("Content-Security-Policy") or "") and h.get("ETag"),
          f"{r.status} {h.get('Content-Type')} {h.get('Content-Security-Policy')}")
    r304 = http("GET", f"{base}/site/index.html", base=SITE_URL, headers={"If-None-Match": h.get("ETag") or "x"})
    check("sites: If-None-Match → 304", r304.status == 304, str(r304.status))
    js = http("GET", f"{base}/site/app.js", base=SITE_URL)
    check("sites: the folder's other files (script as JavaScript)", js.status == 200 and "javascript" in js.headers.get("Content-Type", ""), js.headers.get("Content-Type"))
    red = http("GET", f"{base}/site", base=SITE_URL)
    check("sites: a folder without its slash → 302 to it; with it → its index.html",
          red.status == 302 and red.headers.get("Location", "").endswith(f"{base}/site/") and http("GET", f"{base}/site/sub/", base=SITE_URL).body == b"sub\n",
          f"{red.status} {red.headers.get('Location')}")
    check("sites: an in-tree link is served; a link to the app's files → 403; .. → 400; missing → 404",
          http("GET", f"{base}/site/a.txt", base=SITE_URL).body == b"hi\n" and http("GET", f"{base}/site/token.txt", base=SITE_URL).status == 403
          and http("GET", f"{base}/site/%2e%2e/%2e%2e/x", base=SITE_URL).status == 400 and http("GET", f"{base}/site/nope.html", base=SITE_URL).status == 404)
    cookies = http("GET", "/pair?token=" + q(TOKEN), token=None, client=None)
    jar = {}
    for v in cookies.headers.get_all("Set-Cookie") or []:
        n, _, rest = v.partition("=")
        jar[n] = rest.split(";")[0]
    # A browser's cookies: the session belongs to CLIENT_A, so use that as the cookie client.
    ck = f"{COOKIE}_token={TOKEN}; {COOKIE}_client={CLIENT_A}"
    check("sites: unpaired → 401; another client → 404; the owner's cookies → 200 (also with a tossed token and client first)",
          http("GET", f"{base}/site/", base=SITE_URL, token=None, client=None).status == 401
          and http("GET", f"{base}/site/", base=SITE_URL, client=CLIENT_B).status == 404
          and http("GET", f"{base}/site/", base=SITE_URL, token=None, client=None, headers={"Cookie": f"{COOKIE}_client={jar.get(COOKIE + '_client')}; {COOKIE}_token={TOKEN}"}).status == 404
          and http("GET", f"{base}/site/", base=SITE_URL, token=None, client=None, headers={"Cookie": ck}).status == 200
          and http("GET", f"{base}/site/", base=SITE_URL, token=None, client=None,
                   headers={"Cookie": f"{COOKIE}_token=tossed; {COOKIE}_client=tossedclient01; {ck}"}).status == 200)
    check("sites: the header client counts only with the header token (a page can't claim another client)",
          http("GET", f"{base}/site/", base=SITE_URL, token=None, client=None,
               headers={"Cookie": f"{COOKIE}_token={TOKEN}; {COOKIE}_client=someoneelse01", "X-Carapace-Client": CLIENT_A}).status == 404)
    check("sites: the session id isn't a key → 404; nothing but sites on the port (/, /api, /admin, POST)",
          http("GET", f"/{s1}/site/", base=SITE_URL).status == 404 and http("GET", "/", base=SITE_URL).status == 404
          and http("GET", "/api/whoami", base=SITE_URL).status == 400 and http("GET", "/api/sessions", base=SITE_URL).status == 400
          and http("GET", "/admin/", base=SITE_URL).status == 400 and http("POST", f"{base}/site/", b"x", base=SITE_URL).status == 405)
    # The API refuses the site's origin, also without an Origin header (no-cors loads, navigations).
    site_origin = SITE_URL
    check("API: Sec-Fetch-Site same-site (the site port) or cross-site → 403; same-origin, none → 200",
          http("GET", "/api/sessions", headers={"Sec-Fetch-Site": "same-site"}).status == 403
          and http("GET", f"/api/sessions/{s1}/file?path=site/index.html", headers={"Sec-Fetch-Site": "cross-site"}).status == 403
          and http("GET", "/api/sessions", headers={"Sec-Fetch-Site": "same-origin"}).status == 200
          and http("GET", "/api/sessions", headers={"Sec-Fetch-Site": "none"}).status == 200)
    check("API: the site's Origin → 403 (POST)", http("POST", "/api/sessions", {"title": "ATTACK"}, headers={"Origin": site_origin}).status == 403)
    r = http("GET", "/api/sessions")
    root = http("GET", "/", token=None, client=None)
    check("API and the web UI: CORP same-origin; the web UI COOP same-origin",
          r.headers.get("Cross-Origin-Resource-Policy") == "same-origin" and root.headers.get("Cross-Origin-Resource-Policy") == "same-origin"
          and root.headers.get("Cross-Origin-Opener-Policy") == "same-origin")
    # From a session: the site port is refused like 8642 (--carapace-lo).
    app = debug_exec(s1, f"curl -s -m 5 -o /dev/null -w '%{{http_code}} ' http://127.0.0.1:{SITE_PORT}/; curl -s -m 5 -o /dev/null -w '%{{http_code}}' http://localhost:{SITE_PORT}/")
    check("sites: the site port unreachable from a session", app.split()[:2] == ["000", "000"], app.strip()[:60])
    if LAN:
        lan_site = LAN.rsplit(":", 1)[0] + f":{SITE_PORT}"
        st, hs = plain(lan_site.replace("https://", "http://") + f"{base}/site/")
        check("sites: from the LAN over HTTPS (pinned); plain HTTP → 307 to https",
              http("GET", f"{base}/site/", base=lan_site).status == 200 and st == 307 and hs.get("location") == [f"{lan_site}{base}/site/"], f"{st} {hs.get('location')}")
    return key


def run(original):
    # --- auth, pairing, settings ---
    check("ping", http("GET", "/api/ping", token=None).status == 200)
    check("no token → 401", http("GET", "/api/sessions", token=None).status == 401)
    check("wrong token → 401", http("GET", "/api/sessions", token="x" * 48).status == 401)
    check("cross-origin → 403", http("GET", "/api/sessions", headers={"Origin": "http://evil.example"}).status == 403)
    if TLS_CTX:
        tls_checks()
    check("sandboxed file origin (null) → 403", http("GET", "/api/sessions", headers={"Origin": "null"}).status == 403)
    r = http("GET", "/pair?token=" + q(TOKEN), token=None, client=None)
    cookies = {}
    for v in r.headers.get_all("Set-Cookie") or []:
        name, _, rest = v.partition("=")
        cookies[name] = rest.split(";")[0]
    check("pair link sets cookies and redirects", r.status == 302 and f"{COOKIE}_token" in cookies and f"{COOKIE}_client" in cookies,
          f"status {r.status}, cookies {sorted(cookies)}")
    if cookies.get(f"{COOKIE}_token") and cookies.get(f"{COOKIE}_client"):
        r2 = http("GET", "/api/whoami", token=None, client=None,
                  headers={"Cookie": f"{COOKIE}_token={cookies[COOKIE + '_token']}; {COOKIE}_client={cookies[COOKIE + '_client']}"})
        check("cookie auth + client id", r2.status == 200 and r2.json().get("client") == cookies[COOKIE + "_client"])
    check("bad pair token → 401", http("GET", "/pair?token=nope", token=None, client=None).status == 401)
    check("settings defaults present", set(original) >= {"idleDeleteHours", "storageCapMb", "maxConcurrentTurns",
                                                          "warmMinutes", "minFreeMemMb", "uploadMaxMb", "statsKeepMonths"}, json.dumps(original))
    admin_checks()
    check("bad setting → 400", http("PUT", "/api/admin/settings", {"maxConcurrentTurns": 0}).status == 400)
    check("unknown setting → 400", http("PUT", "/api/admin/settings", {"nope": 1}).status == 400)
    # Long warm time for the first part (turns 1-3 share one process).
    http("PUT", "/api/admin/settings", {"warmMinutes": 5, "maxConcurrentTurns": 3})

    # --- sessions ---
    s1 = new_session()
    lst = http("GET", "/api/sessions").json()["sessions"]
    check("create + list", any(s["id"] == s1 for s in lst))
    check("other client → 404", http("GET", f"/api/sessions/{s1}", client=CLIENT_B).status == 404
          and not any(s["id"] == s1 for s in http("GET", "/api/sessions", client=CLIENT_B).json()["sessions"]))
    check("meta.json beside the guest dirs", "meta.json" in adb_runas("ls", f"files/sessions/{s1}"))
    bad_ws = WS(f"/api/sessions/{s1}/ws", token=None)
    check("WebSocket without token → 401", bad_ws.status == 401, f"status {bad_ws.status}")
    bad_ws.sock.close()
    other = WS(f"/api/sessions/{s1}/ws", client=CLIENT_B)
    try:
        other.recv(5)
    except EOFError:
        pass
    check("WebSocket of another client's session closes 4404", other.closed and other.closed[0] == 4404, str(other.closed))

    ws = WS(f"/api/sessions/{s1}/ws")
    hello = ws.recv(10)
    check("WebSocket hello", hello and hello.get("type") == "hello" and hello["session"]["id"] == s1)

    # Turn 1: streamed text, a result.
    msgs, res, idle = turn(ws, "Reply with just the word: pineapple")
    deltas = [e for e in claude_events(msgs, "stream_event") if e.get("event", {}).get("delta", {}).get("type") == "text_delta"]
    check("turn 1: prompt echo, running, init, streamed deltas, result, idle",
          [m["type"] for m in msgs][:2] == ["prompt", "status"] and claude_events(msgs, "system") and deltas
          and res.get("subtype") == "success" and idle.get("status") == "idle",
          f"result={res.get('result')!r} deltas={len(deltas)} cost={idle.get('turnStats', {}).get('costUsd')}")
    check("turn 1 answered", "pineapple" in str(res.get("result", "")).lower(), res.get("result"))
    running = [m for m in msgs if is_status("running")(m)]
    check("turn 1 started a process", running and running[0].get("process") == "started")
    claude_sid = http("GET", f"/api/sessions/{s1}").json().get("claudeSessionId")

    # Turn 2: same process, context kept.
    msgs, res, idle = turn(ws, "What word did you just reply with? Reply with just that word.")
    running = [m for m in msgs if is_status("running")(m)]
    check("turn 2: warm process, context kept", running and running[0].get("process") == "warm"
          and "pineapple" in str(res.get("result", "")).lower(), f"{res.get('result')!r}")
    busy = http("POST", f"/api/sessions/{s1}/prompt", {"text": " "})
    check("empty prompt → 400", busy.status == 400)

    model_checks(s1, msgs, ws)

    # Upload, then Claude reads it.
    secret_num = str(1000 + int.from_bytes(os.urandom(2), "big") % 9000)
    up = upload(s1, "inbox", [("note.txt", f"The number is {secret_num}.\n".encode())])
    check("upload (multipart into /work/inbox)", up.status == 201 and up.json()["files"][0]["path"] == "inbox/note.txt",
          up.body[:200])
    msgs, res, idle = turn(ws, "Read inbox/note.txt and reply with just the number in it.")
    check("turn 3: Claude read the uploaded file", secret_num in str(res.get("result", "")), res.get("result"))
    isolation_checks(s1, ws)

    # --- files and path safety (links made by bash in the session's guest) ---
    out = debug_exec(s1, "cd /work && mkdir -p out/deep && echo hi > out/a.txt && echo deep > out/deep/b.txt"
                         f" && ln -s {APP_FILES}/host hostlink && ln -s ../../../host/api-token rellink"
                         " && ln -s out/a.txt goodlink && ln -s /work/out/a.txt guestabs && ln -s out outdir"
                         " && ln inbox/note.txt hard.txt && ls -la /work")
    check("guest made the links", "hostlink" in out and "[exit 0]" in out, out[-300:])
    lst = http("GET", f"/api/sessions/{s1}/files").json()
    ents = {e["name"]: e for e in lst["entries"]}
    check("list /work", {"inbox", "out", "hostlink", "rellink", "goodlink", "hard.txt"} <= set(ents)
          and not any(n.startswith(".l2s") for n in ents), json.dumps(lst)[:400])
    check("listing: escaping links shown as unfollowable", ents.get("hostlink", {}).get("type") == "symlink"
          and ents["hostlink"].get("outside") and ents.get("rellink", {}).get("type") == "symlink")
    check("listing: in-tree link and faked hard link look like files",
          ents.get("goodlink", {}).get("type") == "file" and ents.get("hard.txt", {}).get("type") == "file"
          and "link" not in ents.get("hard.txt", {}), json.dumps([ents.get("goodlink"), ents.get("hard.txt")]))
    r = http("GET", f"/api/sessions/{s1}/file?path=inbox/note.txt")
    check("get file", r.status == 200 and secret_num in r.body.decode() and "text/plain" in r.headers.get("Content-Type", "")
          and "sandbox" in r.headers.get("Content-Security-Policy", ""), r.headers.get("Content-Type"))
    r = http("GET", f"/api/sessions/{s1}/file?path=inbox/note.txt&download=1")
    check("get file ?download=1 → attachment", r.headers.get("Content-Disposition", "").startswith("attachment"))
    check("get faked hard link", http("GET", f"/api/sessions/{s1}/file?path=hard.txt").body.decode().startswith("The number"))
    check("get in-tree symlink", http("GET", f"/api/sessions/{s1}/file?path=goodlink").body == b"hi\n")
    # Links are resolved by the server one no-follow step at a time; a guest's
    # absolute /work/… target is in the tree, and a link to a folder works as a folder.
    check("get guest-absolute in-tree link (/work/…)", http("GET", f"/api/sessions/{s1}/file?path=guestabs").body == b"hi\n")
    r = http("GET", f"/api/sessions/{s1}/files?path=outdir")
    check("list through an in-tree link to a folder", r.status == 200 and r.json().get("path") == "out"
          and {"a.txt", "deep"} <= {e["name"] for e in r.json().get("entries", [])}, r.body[:200])
    made = "made" in debug_exec(s1, "mkfifo /work/fifo && echo made")
    if made:
        t0 = time.time()
        r = http("GET", f"/api/sessions/{s1}/file?path=fifo")
        check("a FIFO is refused at once (no blocking open)", r.status == 403 and time.time() - t0 < 5, f"{r.status} {time.time() - t0:.1f}s")
        debug_exec(s1, "rm -f /work/fifo")
    r = http("GET", f"/api/sessions/{s1}/zip?path=out&path=inbox/note.txt")
    names = []
    if r.status == 200:
        z = zipfile.ZipFile(io.BytesIO(r.body))
        names = z.namelist()
        okz = z.read("out/deep/b.txt") == b"deep\n" and z.read("inbox/note.txt").startswith(b"The number")
    else:
        okz = False
    check("zip of several paths", okz, f"status {r.status} entries {names}")
    r = http("GET", f"/api/sessions/{s1}/zip")
    zn = zipfile.ZipFile(io.BytesIO(r.body)).namelist() if r.status == 200 else []
    check("zip of /work skips escaping links and the link store",
          r.status == 200 and "hard.txt" in zn and not any(n.startswith(("hostlink", "rellink", ".l2s")) for n in zn)
          and TOKEN.encode() not in r.body, f"entries {zn}")
    refusals = {
        "../x": 400, "/etc/passwd": 400, "out/../../x": 400, "hostlink": 403, "hostlink/api-token": 403,
        "hostlink/oauth-token": 403, "rellink": 403, ".l2s.x": 404, ".l2s": 404, "nope": 404,
    }
    bad = []
    for p, want in refusals.items():
        got = http("GET", f"/api/sessions/{s1}/file?path={q(p)}")
        if got.status != want or TOKEN.encode() in got.body or b"sk-ant-" in got.body:
            bad.append(f"{p}: {got.status}")
    for p, want in {"hostlink": 403, "../": 400, ".l2s": 404}.items():
        got = http("GET", f"/api/sessions/{s1}/files?path={q(p)}")
        if got.status != want:
            bad.append(f"list {p}: {got.status}")
    got = http("GET", f"/api/sessions/{s1}/zip?path=hostlink")
    if got.status != 403:
        bad.append(f"zip hostlink: {got.status}")
    check("path-safety refusals (file, list, zip)", not bad, "; ".join(bad))
    before = adb_runas("ls", "files/host")
    u1 = upload(s1, "hostlink", [("evil.txt", b"x")])
    u2 = upload(s1, "../..", [("evil.txt", b"x")])
    u3 = upload(s1, "", [("../evil.txt", b"x")])
    after = adb_runas("ls", "files/host")
    check("upload refusals, nothing written outside", u1.status == 403 and u2.status == 400 and u3.status == 400
          and before == after and "evil" not in after, f"{u1.status} {u2.status} {u3.status}")

    site_key = site_checks(s1)

    # --- interrupt during a long-ish turn ---
    # A fresh socket: the checks since the last turn can take over 90 s without reading this one,
    # and the server closes a socket that doesn't answer its pings for 90 s (Routes.kt).
    ws.close()
    ws = WS(f"/api/sessions/{s1}/ws")
    ws.recv(10)
    ws.send({"type": "prompt", "text": "Run the bash command `sleep 30` and then reply with just the word done."})
    msgs, started = ws.until(lambda m: m.get("type") == "claude" and m["event"].get("type") == "system"
                             and m["event"].get("subtype") == "task_started", 60)
    t0 = time.time()
    ws.send({"type": "interrupt"})
    more, ok = ws.until(is_status("idle"), 30)
    msgs += more
    global spend
    spend += ((more[-1] if ok else {}).get("turnStats") or {}).get("costUsd") or 0
    res = (claude_events(msgs, "result") or [{}])[-1]
    check("interrupt: tool stopped, result error_during_execution, idle",
          started and ok and any(is_status("interrupting")(m) for m in more) and res.get("subtype") == "error_during_execution"
          and time.time() - t0 < 15, f"{res.get('subtype')} {res.get('terminal_reason')} after {time.time() - t0:.1f}s")
    ws.send({"type": "interrupt"})  # nothing running: harmless

    # --- concurrency: cap 1, two sessions ---
    http("PUT", "/api/admin/settings", {"maxConcurrentTurns": 1, "warmMinutes": 0.1})
    s2 = new_session()
    ws2 = WS(f"/api/sessions/{s2}/ws")
    ws2.recv(10)
    ws.send({"type": "prompt", "text": "Run the bash command `sleep 6` and then reply with just: ok"})
    ws.until(is_status("running"), 30)
    ws2.send({"type": "prompt", "text": "Remember the word zebra. Reply with just: ok"})
    m2, queued = ws2.until(is_status("queued", "running"), 20)
    qmsg = m2[-1] if m2 else {}
    check("second session queued behind the cap", queued and qmsg.get("status") == "queued" and qmsg.get("reason") == "slots",
          json.dumps(qmsg))
    m1, ok1 = ws.until(is_status("idle"), 120)
    spend += ((m1[-1] if ok1 else {}).get("turnStats") or {}).get("costUsd") or 0
    m2b, ok2 = ws2.until(is_status("idle"), 120)
    spend += ((m2b[-1] if ok2 else {}).get("turnStats") or {}).get("costUsd") or 0
    order_ok = ok1 and ok2 and any(is_status("running")(m) for m in m2b)
    check("queued turn ran after the first finished", order_ok)

    # --- warm exit + resume (warmMinutes 0.1 = 6 s) ---
    m, exited = ws2.until(is_status("exited"), 30)
    check("Claude Code exits after the warm time", exited and m[-1].get("reason") == "warm", json.dumps(m[-1] if m else {}))
    old_sid = http("GET", f"/api/sessions/{s2}").json().get("claudeSessionId")
    msgs, res, idle = turn(ws2, "What word did I ask you to remember? Reply with just the word.")
    running = [x for x in msgs if is_status("running")(x)]
    new_sid = http("GET", f"/api/sessions/{s2}").json().get("claudeSessionId")
    check("resumed with --resume, context kept", running and running[0].get("process") == "resumed"
          and "zebra" in str(res.get("result", "")).lower(),
          f"{res.get('result')!r}; claude session id {'kept' if old_sid == new_sid else 'changed'}")

    # --- a second socket on the same session replays the last turn ---
    ws3 = WS(f"/api/sessions/{s2}/ws")
    h3 = ws3.recv(10)
    rep, _ = ws3.until(is_status("idle"), 10)
    check("reconnect replays the last turn", h3 and h3.get("replay", 0) > 0 and rep and rep[0].get("type") == "prompt"
          and claude_events(rep, "result"), f"replay={h3.get('replay') if h3 else None}")
    ws3.close()

    # --- reaper (debug knob: one pass now, limited to these sessions) ---
    s3 = new_session()
    http("PUT", "/api/admin/settings", {"storageCapMb": 1})
    upload(s3, "", [("big.bin", os.urandom(1_500_000))])
    ws4 = WS(f"/api/sessions/{s3}/ws")
    ws4.recv(10)
    r = http("POST", f"/debug/reap?only={s3}").json()
    m4, deleted = ws4.until(is_status("deleted"), 10)
    check("storage cap reaps (listener told, folder gone)", r["reaped"] == [{"id": s3, "reason": "storage"}] and deleted
          and s3 not in adb_runas("ls", "files/sessions"), json.dumps(r))
    http("PUT", "/api/admin/settings", {"storageCapMb": original["storageCapMb"]})
    r = http("POST", f"/debug/reap?idleSeconds=3600&only={s1},{s2}").json()
    check("fresh sessions not reaped", r["reaped"] == [], json.dumps(r))
    time.sleep(2)
    r = http("POST", f"/debug/reap?idleSeconds=1&only={s1},{s2}").json()
    ids = sorted(x["id"] for x in r["reaped"])
    gone = adb_runas("ls", "files/sessions")
    check("idle sessions reaped (process killed, folders gone)", ids == sorted([s1, s2]) and s1 not in gone and s2 not in gone,
          json.dumps(r))
    check("reaped session → 404", http("GET", f"/api/sessions/{s1}").status == 404)
    check("reaped session's site → 404", http("GET", f"/{site_key}/site/", base=SITE_URL).status == 404)
    procs = subprocess.run(["adb", "shell", "ps", "-A", "-o", "ARGS"], capture_output=True, text=True).stdout
    check("reaped sessions' proot processes gone", f"s-{s1}" not in procs and f"s-{s2}" not in procs,
          f"{procs.count('libproot')} proot processes left")
    for w in (ws, ws2, ws4):
        w.close()

    # --- stats ---
    time.sleep(0.5)
    st = http("GET", "/api/admin/stats").json()
    mine = [t for t in st["turns"] if t.get("session") in (s1, s2)]
    conns = [c for c in st["connections"] if c.get("session") in (s1, s2, s3)]
    sess = [x for x in st["sessions"] if x.get("session") in (s1, s2, s3)]
    fields = {"session", "client", "start", "durationMs", "numTurns", "costUsd", "tokens", "usage", "modelUsage", "terminalReason"}
    check("stats: turn records", len(mine) >= 7 and all(fields <= set(t) for t in mine if t.get("subtype") == "success"),
          f"{len(mine)} turns")
    check("stats: connection records", len(conns) >= 3 and all({"client", "remote", "connected", "disconnected", "durationMs"} <= set(c)
                                                              for c in conns), f"{len(conns)} connections")
    check("stats: session created/deleted records", len([x for x in sess if x["event"] == "deleted"]) == 3, f"{len(sess)} records")
    check("stats: pairing recorded", any(c.get("event") == "pair" for c in st["connections"]))


if __name__ == "__main__":
    main()
