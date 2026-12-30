"""A mock Carapace server for working on the web UI without the phone (Python stdlib only).

    python3 -I tests/web/mock_server.py [--port 8643] [--speed 1.0] [--token mock] [--flavor opencarapace]

Serves android/app/src/main/assets/web/ with the app's headers and fakes the API of
android/README.md: pairing cookies, sessions, the session WebSocket (hello + replay + seq, the
real event shapes: turns are replayed from fixtures/*.jsonl recorded on the phone, re-numbered),
interrupt, files (list, get, upload, zip) in a temporary directory per session.

Open http://127.0.0.1:8643/pair?token=mock to pair. What a prompt does depends on its words:
  "edit"            the recorded Read + Edit turn (a diff card)
  "sleep" / "long"  a Bash call that runs 30 s (interrupt it), then a text answer
  "subagent"        a background sub-agent (recorded on the BLU): its card works in
                    the background, then its report is a turn of its own (held 6 s before its end)
  "three agents"    three background sub-agents running `sleep 30` (Stop them from the status line)
  "markdown"        streams a long Markdown answer, writes notes/report.md, notes/chart.png,
                    page.html, data.json, a link inside /work and one leading outside
  "think"           a thinking block, then text
  "error"           Claude Code dies mid-turn (an `error` event)
  "revoked"         Claude Code with a revoked sign-in (recorded): a 401 error; the admin page then shows it
  "free limit"      OpenCode retrying (the status line's "Retrying (attempt 2) in 3 s: …"), then its
                    free models' `provider.free-limit` failure (fixtures/oc-free-limit.jsonl)
  "overloaded"      (or "busy" on a GLM model) an OpenRouter free model whose upstream is busy: two retries with OpenRouter's own
                    words, then the app gives up: "<model> is busy right now. …" (terminal reason
                    provider.busy; the retry from fixtures/oc-openrouter-overloaded.jsonl, a BLU capture)
  "quiet"           nothing for 30 s, then a short answer (Stop it before any output: the page puts
                    the prompt back in the composer)
  "slots"           waits in the server's turn queue (status queued, positions 2, 1) first
  "exec"            waits for an execution slot (exec waiting, positions 2, 1, then running), then
                    the recorded Bash turn
  "memory"          a Bash call the memory guard pauses (memory frozen, 2.5 s, thawed) and then
                    kills (memory killed, with the note Claude gets), then a text answer
  anything else     the recorded Bash turn (writes hello.py)
Mock-only: POST /mock/expire?id=<session> deletes a session as the reaper would (reason idle).
POST /mock/server?running=0 (or 1): the admin API answers as the app's WebView does while the server
is stopped (MainActivity: the status from the app itself with "server": "stopped"; now the
statistics, the settings and no sessions; every other admin call 503 "server_stopped").
POST /mock/maintenance?on=1 (or 0): prompts are refused as during a Reinstall of the Linux system
(503, code "maintenance"; socket `rejected`) until it's turned off; with &unreachable=1 a prompt gets
no answer at all (the app restarting mid-reinstall).

Plan usage (core/Usage.kt): the mock plan starts at 23 % of the 5-hour window
(resetting in 2 hours) and 31 % of the week; every turn's cost moves it at $0.17 a point and
counts for its browser; each turn's rate_limit_event carries the mock's numbers. GET /api/usage
answers as the app does; prompts over a browser's share (adaptive: 100 % split among the browsers
with a turn in the past 5 hours, or the settings' fixed share; 2 points kept back) get 429
`usage_limit`, and 429 `plan_limit` while the plan is "rejected". POST
/mock/usage?five=95&rejected=1&reset_in=20 (seconds)&clear=1 (forgets the browsers' turns) sets it;
&window=seven_day makes the refusal the weekly limit's (&seven=100&week_reset_in=5: until the week resets).

The admin page (assets/web/admin/, android/README.md → Admin): GET /mock/admin sets the admin
cookie (the app's WebView gets it from Android's CookieManager) and redirects to /admin/. The admin
API is faked with a month of generated statistics plus the mock's own turns and sockets; the sign-in
flow is simulated (the code "mock-code" succeeds, anything else fails); settings are checked like
core/Settings.kt. Admin calls need the cookie (or X-Carapace-Admin) and a loopback client.

Models (core/Models.kt): the catalog is Claude Code 2.1.357's list; the policy lives in the mock's
settings (models, defaultModel, olderModels, disableSkills); sessions take model/effort; prompts starting with a
slash command are refused ("Slash commands are disabled.").

The Linux system and Claude Code (android/README.md → The Linux system, Claude Code): simulated jobs
with progress. A build (the first install or a Reinstall: the same) takes about 10 s; while it's
unfinished prompts are refused with maintenance and running turns are interrupted when it starts.
`--first-run` starts with the server stopped, no rootfs, no Claude Code and not signed in; starting
the server (POST /mock/server?running=1) starts the build, as the app's server start does; that
first build fails half-way through the download (Retry resumes it). Claude Code's latest/stable are 2.1.358/2.1.352.
"""
import argparse
import base64
import email.parser
import email.policy
import hashlib
import http.server
import io
import json
import mimetypes
import os
import queue
import random
import re
import secrets
import shutil
import socket
import struct
import sys
import tempfile
import threading
import time
import urllib.parse
import zipfile
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
WEB = os.path.normpath(os.path.join(HERE, "..", "..", "android", "app", "src", "main", "assets", "web"))
# The notices the Gradle build makes (android/app/notices.gradle: admin/licenses/), if it ran.
# The flavors' branding (android/app/build.gradle → brand, core/StaticAssets.kt → WebBrand):
# --flavor serves src/<flavor>/assets/web over main's and puts the name, port and theme colours in.
FLAVORS = {  # name, port, theme colours, the agent's name in the pages (WebBrand.agent; None: as written)
    "carapace": ("Carapace", 8642, "#faf8f6", "#171513", None),
    "opencarapace": ("OpenCarapace", 8644, "#f8f7fb", "#15141a", "OpenCode"),
}
# OpenCarapace's own parts (as its source set has them): mock_opencarapace.py, bound in main().
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import mock_opencarapace as OC  # noqa: E402


def brand(rel, data):
    """What WebBrand.apply does to a page as the app serves it."""
    name, port, light, dark, agent = FLAVORS[ARGS.flavor]
    ext = os.path.splitext(rel)[1].lower()
    if ARGS.flavor == "carapace" or ext not in (".html", ".js", ".json"):
        return data
    word = lambda w: r"(?<![\w-])" + w + r"(?![\w-])"  # WebBrand.word: not in `X-Carapace-…`
    t = re.sub(word("Carapace"), name, data.decode("utf-8"))
    if agent:  # the agent's name (WebBrand.agent)
        t = re.sub(word("Claude"), agent, re.sub(word("Claude Code"), agent, t))
    if ext == ".html":
        meta = '<meta name="theme-color" content="{}" media="(prefers-color-scheme: {})">'
        t = (t.replace(":8642/", f":{port}/").replace(meta.format("#faf8f6", "light"), meta.format(light, "light"))
             .replace(meta.format("#171513", "dark"), meta.format(dark, "dark")))
    return t.encode("utf-8")


GEN_WEB = os.path.normpath(os.path.join(HERE, "..", "..", "android", "app", "build", "generated", "notices", "web"))
# Without a build: a small stand-in.
MOCK_NOTICES = {"app": "Carapace", "entries": [
    {"name": "Carapace", "license": "GPL-3.0-or-later", "url": "https://github.com/gbkorr/carapace", "note": "This app (mock).", "text": "mock-license.txt"},
    {"name": "marked", "license": "MIT", "url": "https://marked.js.org/", "note": None, "text": None}]}
FIX = os.path.join(HERE, "fixtures")
CSP = ("default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data: blob:; "
       "connect-src 'self'; frame-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; "
       "frame-ancestors 'none'")
FILE_CSP = "sandbox; default-src 'none'; img-src 'self' data:; style-src 'unsafe-inline'; media-src 'self'; frame-ancestors 'self'"
# Static sites (the app's core/Sites.kt): every answer on the site port.
SITE_HEADERS = {"Cross-Origin-Opener-Policy": "same-origin",
                "Referrer-Policy": "same-origin", "X-Content-Type-Options": "nosniff", "Cache-Control": "private, no-cache"}
SITE_KEY_RE = re.compile(r"^[A-Za-z0-9_-]{16,64}$")
HOST_RE = re.compile(r"^(\[[0-9A-Fa-f:.]+\]|[A-Za-z0-9.-]{1,253})$")


def host_of(host_header):
    """Sites.hostOf: the Host header's host without its port, None unless plain."""
    h = (host_header or "").strip()
    host = (h.split("]")[0] + "]" if "]" in h else None) if h.startswith("[") else h.split(":")[0]
    return host if host and HOST_RE.match(host) else None


def site_origin(host_header):
    """The static sites' origin on the host the browser used (the UI's CSP allows framing it)."""
    host = host_of(host_header)
    return f"{'https' if ARGS.tls_cert else 'http'}://{host}:{ARGS.site_port}" if host and ARGS.site_port else None


def ui_csp(host_header):
    site = site_origin(host_header)
    return CSP if not site else CSP.replace("connect-src 'self'", f"connect-src 'self' {site}").replace("frame-src 'self'", f"frame-src 'self' {site}")
CLIENT_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
TYPES = {".html": "text/html; charset=utf-8", ".css": "text/css; charset=utf-8", ".js": "text/javascript; charset=utf-8",
         ".mjs": "text/javascript; charset=utf-8", ".json": "application/json", ".svg": "image/svg+xml",
         ".png": "image/png", ".ico": "image/x-icon", ".txt": "text/plain; charset=utf-8",
         ".md": "text/plain; charset=utf-8", ".webmanifest": "application/manifest+json"}

ARGS = None
SESSIONS = {}
LOCK = threading.RLock()
MAINTENANCE = {"on": False}
MAINTENANCE_MESSAGE = "Carapace is reinstalling its Linux system (about 20 minutes): try again later."
H_MS = 3_600_000
USAGE = {"five": 23.0, "five_reset": int(time.time() * 1000) + 2 * H_MS, "seven": 31.0,
         "seven_reset": int(time.time() * 1000) + 50 * H_MS, "rejected": False, "at": int(time.time() * 1000),
         "rate": 0.17, "turns": []}  # turns: (client, end ms, cost)
MARGIN = 2.0


def usage_window_start(now):
    r = USAGE["five_reset"]
    return max(now - 5 * H_MS, r - 5 * H_MS if r > now else r)


def usage_roll(now):
    """The 5-hour window reset: its use starts again (the mock's next window ends 5 hours later)."""
    if USAGE.get("plan_window") == "seven_day" and USAGE["seven_reset"] <= now:
        USAGE["seven"] = 0.0
        USAGE["rejected"] = False
        USAGE["plan_window"] = None
        USAGE["seven_reset"] = now + 7 * 24 * H_MS
    if USAGE["five_reset"] <= now:
        USAGE["five"] = 0.0
        if USAGE.get("plan_window") != "seven_day":
            USAGE["rejected"] = False
        USAGE["five_reset"] = now + 5 * H_MS
        USAGE["window_start"] = now


def usage_browser(client, now):
    start = max(usage_window_start(now), USAGE.get("window_start", 0))
    mine = [t for t in USAGE["turns"] if t[0] == client and t[1] >= start]
    cost = sum(t[2] for t in mine)
    active = {t[0] for t in USAGE["turns"] if t[1] >= now - 5 * H_MS} | {client}
    st = ADMIN["settings"]
    share = float(st["usageSharePercent"]) if st["usageShareFixed"] else 100.0 / len(active)
    pct = min(cost / USAGE["rate"], USAGE["five"])
    return {"percent": pct, "costUsd": cost, "turns": len(mine), "share": share, "limit": share - MARGIN,
            "fixed": bool(st["usageShareFixed"]), "browsers": len(active), "windowStart": start, "blocked": pct >= share - MARGIN}


def usage_json(client=None):
    now = now_ms()
    with LOCK:
        usage_roll(now)
        out = {"fiveHour": {"percent": USAGE["five"], "resetsAt": USAGE["five_reset"], "status": "rejected" if USAGE["rejected"] else "allowed", "over": False},
               "sevenDay": {"percent": USAGE["seven"], "resetsAt": USAGE["seven_reset"], "status": "allowed", "over": False},
               "at": USAGE["at"], "source": "turn", "stale": False, "ratePerPercent": USAGE["rate"], "now": now,
               "plan": ({"window": "seven_day", "resetsAt": USAGE["seven_reset"]} if USAGE.get("plan_window") == "seven_day"
                        else {"window": "five_hour", "resetsAt": USAGE["five_reset"]}) if USAGE["rejected"] else None}
        if client is not None:
            out["you"] = usage_browser(client, now)
        else:
            clients = []
            for t in USAGE["turns"]:
                if t[0] not in clients:
                    clients.append(t[0])
            rows = []
            for cl in clients:
                b = usage_browser(cl, now)
                rows.append({"client": cl, "remote": "127.0.0.1", "percent": b["percent"], "costUsd": b["costUsd"], "turns": b["turns"],
                             "share": b["share"], "limit": b["limit"], "blocked": b["blocked"], "lastTurn": None})
            out.update(browsers=sorted(rows, key=lambda r: -r["costUsd"]), samples=0, fixed=bool(ADMIN["settings"]["usageShareFixed"]),
                       windowStart=usage_window_start(now))
        return out


def usage_check(client):
    now = now_ms()
    with LOCK:
        usage_roll(now)
        if USAGE["rejected"]:
            return "plan_limit"
        return "usage_limit" if usage_browser(client, now)["blocked"] else None


def usage_turn(client, cost):
    with LOCK:
        now = now_ms()
        USAGE["turns"].append((client, now, cost or 0.0))
        USAGE["five"] = min(100.0, USAGE["five"] + (cost or 0.0) / USAGE["rate"])
        USAGE["at"] = now
        usage_record(now)


def usage_record(now):
    """core/Usage.kt's recordReading: a stats `usage` record when a window's (whole) percent or reset changes."""
    rec = {"five": round(USAGE["five"]), "fiveResetsAt": USAGE["five_reset"], "week": round(USAGE["seven"]), "weekResetsAt": USAGE["seven_reset"]}
    if USAGE.get("recorded") != rec:
        USAGE["recorded"] = rec
        RECORDED["usage"].append(dict(rec, time=now, source="turn"))


def usage_info():
    """A rate_limit_event's rate_limit_info with the mock's numbers."""
    with LOCK:
        st = "rejected" if USAGE["rejected"] else "allowed"
        return {"status": st, "resetsAt": USAGE["five_reset"] // 1000, "rateLimitType": "five_hour", "overageStatus": "rejected",
                "unifiedWindows": {"five_hour": {"utilization": round(USAGE["five"]) / 100, "resetsAt": USAGE["five_reset"] // 1000, "status": st},
                                   "seven_day": {"utilization": round(USAGE["seven"]) / 100, "resetsAt": USAGE["seven_reset"] // 1000, "status": "allowed"}}}


def fmt_in(ms):
    m = -(-ms // 60000)
    if m <= 0:
        return "under a minute"
    if m < 60:
        return f"{m}m"
    if m < 48 * 60:
        return f"{m // 60}h {m % 60:02d}m"
    return f"{m // 1440}d {(m // 60) % 24}h"


def usage_message(code, u):
    """Api.kt's usageMessage: the plan at its limit reads like this device being out of usage."""
    now = u.get("now") or now_ms()
    at = (u.get("plan") or {}).get("resetsAt") if code == "plan_limit" else (u.get("fiveHour") or {}).get("resetsAt")
    why = ""
    if code == "plan_limit":
        why = f" (the Claude plan's {'weekly' if (u.get('plan') or {}).get('window') == 'seven_day' else '5-hour'} limit is reached)"
    return f"This device has used up its usage{why}; " + (f"it resets in {fmt_in(at - now)}." if at and at > now else "it resets when the plan's window does.")
ROOT = tempfile.mkdtemp(prefix="carapace-mock-")


def load_fixture(name):
    with open(os.path.join(FIX, name + ".jsonl")) as f:
        return [json.loads(l) for l in f if l.strip()]


# ---- sessions ---------------------------------------------------------------------------------

class Session:
    def __init__(self, owner):
        self.id = secrets.token_urlsafe(12)
        self.site_key = secrets.token_urlsafe(16)  # the site URL's capability
        self.owner = owner
        self.dir = os.path.join(ROOT, self.id, "work")
        os.makedirs(self.dir)
        now = int(time.time() * 1000)
        self.created = self.last = now
        self.title = None
        self.turns = 0
        self.cost = 0.0
        self.state = "idle"
        self.seq = 0
        self.buffer = []
        self.listeners = []
        self.deleted = False
        self.interrupt = threading.Event()
        self.claude_sid = None
        self.model = None
        self.effort = None
        self.background = []  # sub-agents working in the background (from background_tasks_changed)
        self.unprompted = False
        self.context = None  # the last main message's input + cache tokens

    def info(self):
        return {"id": self.id, "siteKey": self.site_key, "created": self.created, "lastActivity": self.last, "status": self.state,
                "title": self.title, "turns": self.turns, "costUsd": self.cost,
                "tokens": {"input": 0, "output": 0, "cacheRead": 0, "cacheCreation": 0},
                "claudeSessionId": self.claude_sid, "processAlive": self.turns > 0, "lastError": None,
                "model": self.model, "effort": self.effort,
                "modelAllowed": self.model is None or policy_model(self.model)["enabled"],
                "background": list(self.background), "unprompted": self.state == "running" and self.unprompted,
                "context": {"tokens": self.context, "window": HAIKU_COMPACT_WINDOW if self.model == "haiku" else ADMIN["settings"]["autoCompactWindow"]}}

    def emit(self, msg, buffered=True):
        with LOCK:
            if self.deleted and msg.get("status") != "deleted":
                return
            self.seq += 1
            msg = dict(msg, seq=self.seq, turn=self.turns)
            ev = msg.get("event") if msg.get("type") == "claude" else None
            if ev and ev.get("subtype") == "init" and self.model:
                msg["event"] = dict(ev, model=catalog_model(self.model)["resolvedModel"])
            if ev and ev.get("type") == "rate_limit_event":
                msg["event"] = dict(ev, rate_limit_info=usage_info())
            if ev and ev.get("type") == "assistant" and not ev.get("parent_tool_use_id"):
                u = (ev.get("message") or {}).get("usage") or {}
                n = u.get("input_tokens", 0) + u.get("cache_read_input_tokens", 0) + u.get("cache_creation_input_tokens", 0)
                if n:
                    self.context = n
            text = json.dumps(msg)
            if buffered:
                self.buffer.append(text)
            for q in list(self.listeners):
                q.put(text)

    def subscribe(self):
        q = queue.Queue()
        with LOCK:
            q.put(json.dumps({"type": "hello", "session": self.info(), "replay": len(self.buffer),
                              "truncated": False, "seq": self.seq}))
            for t in self.buffer:
                q.put(t)
            self.listeners.append(q)
        return q

    def prompt(self, text, client):
        with LOCK:
            if self.deleted:
                return "gone"
            if not text.strip():
                return "empty"
            if SLASH_RE.match(text):
                return "slash_command"
            if self.state != "idle":
                return "busy"
            if MAINTENANCE["on"]:
                return "maintenance"
            if self.model and not policy_model(self.model)["enabled"]:
                return "model_disabled"
            blocked = usage_check(client)
            if blocked:
                return blocked
            self.turns += 1
            self.buffer = []
            self.state = "queued"
            self.unprompted = False
            self.last = int(time.time() * 1000)
            if self.title is None:
                self.title = title_from_prompt(text)
            self.interrupt.clear()
            self.emit({"type": "prompt", "text": text, "client": client})
        threading.Thread(target=run_turn, args=(self, text), daemon=True).start()
        return "started"

    def delete(self, reason):
        with LOCK:
            if self.deleted:
                return
            self.emit({"type": "status", "status": "deleted", "reason": reason})
            self.deleted = True
            for q in self.listeners:
                q.put(None)  # close with 4410
            self.listeners = []
            SESSIONS.pop(self.id, None)
        self.interrupt.set()
        shutil.rmtree(os.path.dirname(self.dir), ignore_errors=True)


def sleep(ms, s):
    """Waits [ms] (scaled); True if interrupted meanwhile."""
    return s.interrupt.wait(ms / 1000.0 / ARGS.speed)


def replay_fixture(s, frames, stop_after=None):
    """Emits a fixture's claude/status events (not prompt/idle) with its timing; returns the result."""
    last_ms = 0
    for f in frames:
        m = f["msg"]
        if m.get("type") in ("prompt",) or (m.get("type") == "status" and m.get("status") in ("idle", "interrupting")):
            continue
        sleep(max(0, f["ms"] - last_ms), s)
        last_ms = f["ms"]
        m = {k: v for k, v in m.items() if k not in ("seq", "turn")}
        if m.get("type") == "claude":
            ev = m["event"]
            if ev.get("type") == "system" and ev.get("subtype") == "init":
                s.claude_sid = ev.get("session_id")
            s.emit(m, buffered=ev.get("type") != "stream_event")
        else:
            s.emit(m)
        if stop_after and stop_after(m):
            return m
    return None


def replay_subagent(s, frames, start, report_hold_ms=0):
    """
    A fixture recorded on the BLU with background sub-agents: the prompt's turn, then
    Claude Code's own turns (`unprompted`, a new turn number, prompts refused as busy meanwhile;
    each held [report_hold_ms] before its result, so a test can queue a message), with their timing.
    The session's `background` follows background_tasks_changed. Returns when the last turn ends.
    """
    last_ms = 0
    first_idle = True
    for f in frames:
        m = f["msg"]
        typ = m.get("type")
        if typ in ("hello", "prompt", "rejected") or (typ == "status" and m.get("status") in ("interrupting", "exited", "queued")):
            continue
        if typ == "status" and m.get("status") == "running" and first_idle:
            continue  # run_turn sent the prompt turn's
        if sleep(max(0, f["ms"] - last_ms), s):
            if s.state != "idle":  # Stop during Claude Code's own turn
                s.emit({"type": "status", "status": "interrupting"})
                result_event(s, "", 0.0, "error_during_execution", "aborted_tools", True)
                finish(s, stats(s, 0, start, "aborted_tools", "error_during_execution", True))
            return  # (between turns: Stop ended the sub-agents, stop_background said so)
        last_ms = f["ms"]
        m = {k: v for k, v in m.items() if k not in ("seq", "turn")}
        if typ == "unprompted":
            with LOCK:
                s.turns += 1
                s.buffer = []
                s.state = "running"
                s.unprompted = True
            s.emit(m)
            continue
        if typ == "status" and m.get("status") == "idle":
            if first_idle:
                first_idle = False
                finish(s, stats(s, 0.0036, start))
            else:
                st = dict(m.get("turnStats") or {}, session=s.id, turn=s.turns, model=s.model, effort=s.effort)
                s.cost += st.get("costUsd") or 0
                finish(s, st)
            continue
        if typ == "claude":
            ev = m["event"]
            if ev.get("type") == "system" and ev.get("subtype") == "background_tasks_changed":
                s.background = [{"taskId": t.get("task_id"), "description": t.get("description")}
                                for t in ev.get("tasks") or [] if t.get("task_type") == "local_agent"]
            if ev.get("type") == "result" and s.unprompted and report_hold_ms and sleep(report_hold_ms, s):
                s.emit({"type": "status", "status": "interrupting"})
                result_event(s, "", 0.0, "error_during_execution", "aborted_tools", True)
                finish(s, stats(s, 0, start, "aborted_tools", "error_during_execution", True))
                return
            s.emit(m, buffered=ev.get("type") != "stream_event")
        else:
            s.emit(m)


def stop_background(s):
    """Stop between turns with sub-agents in the background: Claude Code ends, and they with it."""
    if s.state != "idle" or not s.background:
        return False
    s.background = []
    s.interrupt.set()
    s.emit({"type": "status", "status": "exited", "code": 0, "reason": "stopped"})
    return True


def stats(s, cost, start, reason="completed", subtype="success", is_error=False):
    s.cost += cost
    return {"session": s.id, "turn": s.turns, "model": s.model, "effort": s.effort, "start": start, "durationMs": int(time.time() * 1000) - start,
            "numTurns": 2, "costUsd": cost, "tokens": {"input": 4, "output": 120, "cacheRead": 33000, "cacheCreation": 4000},
            "terminalReason": reason, "subtype": subtype, "isError": is_error}


def c(ev):
    return {"type": "claude", "event": ev}


def stream_text(s, text, msg_id, index=0, kind="text", chunk=18, delay=25):
    s.emit(c({"type": "stream_event", "event": {"type": "message_start", "message": {"id": msg_id, "content": []}}}), False)
    start = {"type": kind, kind: ""} if kind == "thinking" else {"type": "text", "text": ""}
    s.emit(c({"type": "stream_event", "event": {"type": "content_block_start", "index": index, "content_block": start}}), False)
    for i in range(0, len(text), chunk):
        if sleep(delay, s):
            return False
        d = {"type": "thinking_delta", "thinking": text[i:i + chunk]} if kind == "thinking" else {"type": "text_delta", "text": text[i:i + chunk]}
        s.emit(c({"type": "stream_event", "event": {"type": "content_block_delta", "index": index, "delta": d}}), False)
    block = {"type": "thinking", "thinking": text, "signature": "x"} if kind == "thinking" else {"type": "text", "text": text}
    s.emit(c({"type": "assistant", "message": {"id": msg_id, "role": "assistant", "content": [block]}, "parent_tool_use_id": None}))
    s.emit(c({"type": "stream_event", "event": {"type": "content_block_stop", "index": index}}), False)
    return True


def tool_call(s, name, inp, result, tur=None, is_error=False):
    tid = "toolu_" + secrets.token_hex(8)
    s.emit(c({"type": "assistant", "message": {"id": "msg_" + secrets.token_hex(6), "role": "assistant",
              "content": [{"type": "tool_use", "id": tid, "name": name, "input": inp}]}, "parent_tool_use_id": None}))
    sleep(300, s)
    ev = {"type": "user", "message": {"role": "user", "content": [{"tool_use_id": tid, "type": "tool_result", "content": result, "is_error": is_error}]},
          "parent_tool_use_id": None}
    if tur is not None:
        ev["tool_use_result"] = tur
    s.emit(c(ev))


def result_event(s, text, cost, subtype="success", reason="completed", is_error=False):
    s.emit(c({"type": "result", "subtype": subtype, "is_error": is_error, "result": text, "num_turns": 2,
              "duration_ms": 2000, "total_cost_usd": cost, "terminal_reason": reason, "session_id": s.claude_sid}))


def png(w=120, h=80):
    rows = b""
    for y in range(h):
        rows += b"\x00" + b"".join(bytes(((220 - x) % 256, (90 + y) % 256, 70)) for x in range(w))
    def chunk(t, d):
        return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xffffffff)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))


MARKDOWN = """# Coral report

Here's what I made in `/work`:

| File | What |
|---|---|
| `notes/report.md` | this report |
| `notes/chart.png` | a gradient |
| `page.html` | a small page with a script (its preview, the site page, runs it) |

```python
def crab(n: int) -> str:
    return "🦀" * n  # sideways
```

Paths that link to the file: `/work/data.json` (absolute), [the chart](notes/chart.png) and the
`notes/` folder; not `notes/missing.txt`, `https://example.com/page.html` or `/etc/hosts`:

```sh
cat page.html
```

1. Sanitised: <img src=x onerror="alert(1)"> and <script>alert(2)</script> must not run.
2. [A link](https://example.com) opens in a new tab.

> Brachyura: the true crabs.
"""


def run_turn(s, text):
    start = int(time.time() * 1000)
    # A resumed conversation's transcript doesn't choose the scenario, the new message does.
    low = text.split("</previous_conversation>")[-1].lower()
    try:
        if "slots" in low:
            for pos in (2, 1):
                s.emit({"type": "status", "status": "queued", "reason": "slots", "position": pos})
                if sleep(1500, s):
                    with LOCK:
                        s.state = "idle"
                    s.emit({"type": "status", "status": "idle", "interrupted": True})
                    return
        with LOCK:
            s.state = "running"
        s.emit({"type": "status", "status": "running", "process": "started" if s.turns == 1 else "warm"})
        if "exec" in low:
            s.emit({"type": "exec", "state": "waiting", "position": 2})
            if sleep(1500, s):
                return interrupted(s, start)
            s.emit({"type": "exec", "state": "waiting", "position": 1}, buffered=False)
            if sleep(1500, s):
                return interrupted(s, start)
            s.emit({"type": "exec", "state": "running", "position": 0})
        if "memory" in low:
            tid = "toolu_" + secrets.token_hex(8)
            s.emit(c({"type": "assistant", "message": {"id": "msg_" + secrets.token_hex(6), "role": "assistant",
                      "content": [{"type": "tool_use", "id": tid, "name": "Bash", "input": {"command": "python3 big.py", "description": "Run the big job"}}]},
                      "parent_tool_use_id": None}))
            sleep(500, s)
            s.emit({"type": "memory", "state": "frozen", "reason": "memory 120 MiB above lmkd's floor; grew 300 MiB", "ms": 14})
            if sleep(2500, s):
                return interrupted(s, start)
            s.emit({"type": "memory", "state": "thawed", "reason": "memory recovered (450 MiB above the floor)", "pausedMs": int(2500 / ARGS.speed)})
            sleep(800, s)
            s.emit({"type": "memory", "state": "killed", "process": "python3", "rssMb": 812, "reason": "memory -110 MiB above lmkd's floor",
                    "message": KILL_NOTE.format(name="python3", mb=812)})
            s.emit(c({"type": "user", "message": {"role": "user", "content": [{"tool_use_id": tid, "type": "tool_result",
                      "content": "Killed\n\n" + KILL_NOTE.format(name="python3", mb=812), "is_error": True}]}, "parent_tool_use_id": None}))
            stream_text(s, "The job was stopped because the phone ran low on memory; I'll process the file in chunks next.", "msg_" + secrets.token_hex(6))
            result_event(s, "stopped", 0.003)
            finish(s, stats(s, 0.003, start))
            return
        if "error" in low:
            sleep(800, s)
            s.emit({"type": "error", "message": "Claude Code exited (code 1) during the turn", "stderr": "Error: mock failure\n    at main"})
            st = dict(stats(s, 0, start, "carapace_process_exited", None, True), costUsd=0)
            finish(s, st)
            s.emit({"type": "status", "status": "exited", "code": 1, "reason": "died"})
            return
        if "sleep" in low or "long" in low:
            frames = load_fixture("turn-interrupt")
            replay_fixture(s, frames, stop_after=lambda m: m.get("type") == "claude" and m["event"].get("type") == "assistant")
            if sleep(30000, s):
                s.emit({"type": "status", "status": "interrupting"})
                time.sleep(0.4 / ARGS.speed)
                tail = [f for f in frames if f["msg"].get("type") == "claude" and f["msg"]["event"].get("type") in ("user", "result")]
                for f in tail:
                    s.emit({"type": "claude", "event": f["msg"]["event"]})
                finish(s, stats(s, 0.0028, start, "aborted_tools", "error_during_execution", True))
                return
            tid = frames[[i for i, f in enumerate(frames) if f["msg"].get("type") == "claude" and f["msg"]["event"].get("type") == "assistant"][0]]["msg"]["event"]["message"]["content"][0]["id"]
            s.emit(c({"type": "user", "message": {"role": "user", "content": [{"tool_use_id": tid, "type": "tool_result", "content": "", "is_error": False}]}, "parent_tool_use_id": None}))
            stream_text(s, "done", "msg_" + secrets.token_hex(6))
            result_event(s, "done", 0.004)
            finish(s, stats(s, 0.004, start))
            return
        if "website" in low:
            write_site(s.dir)
            tool_call(s, "Write", {"file_path": "/work/site/index.html", "content": SITE["index.html"]}, "File created successfully at: /work/site/index.html")
            tool_call(s, "Bash", {"command": "ls site", "description": "List the site"}, "\n".join(sorted(SITE)))
            msg = "I built a small website in `/work/site/`. Open `site/index.html` in the file view and use **Open in new tab** to run it. Download the `site` folder (as a zip) to keep it: this session is deleted after it sits idle."
            stream_text(s, msg, "msg_" + secrets.token_hex(6))
            result_event(s, msg, 0.006)
            finish(s, stats(s, 0.006, start))
            return
        if "markdown" in low:
            write_markdown_files(s.dir)
            tool_call(s, "Write", {"file_path": "/work/notes/report.md", "content": MARKDOWN}, "File created successfully at: /work/notes/report.md")
            tool_call(s, "Bash", {"command": "python3 make_chart.py && ls notes", "description": "Make the chart"}, "chart.png\nreport.md")
            stream_text(s, MARKDOWN, "msg_" + secrets.token_hex(6))
            result_event(s, MARKDOWN, 0.012)
            finish(s, stats(s, 0.012, start))
            return
        if "think" in low:
            stream_text(s, "The user wants a short answer. Let me think about crabs: ten legs, sideways walk…", "msg_t", kind="thinking")
            stream_text(s, "Crabs walk **sideways** because their legs bend that way.", "msg_u", index=1)
            result_event(s, "Crabs walk sideways.", 0.003)
            finish(s, stats(s, 0.003, start))
            return
        if "three agents" in low:
            # Three background sub-agents, each running `sleep 30` (recorded): Stop ends them.
            replay_subagent(s, load_fixture("subagent-bg-three"), start)
            return
        if "subagent" in low:
            # A background sub-agent (recorded on the BLU): its card works in
            # the background after the turn, then its report comes as a turn of its own.
            replay_subagent(s, load_fixture("subagent-bg-report"), start, report_hold_ms=6000)
            return
        if "quiet" in low:
            # Nothing from the agent for 30 s (a model slow to start): Stop before any output (
            # the page puts the prompt back), as Claude Code ends an interrupted turn.
            if sleep(30000, s):
                return interrupted(s, start)
            stream_text(s, "Finally awake.", "msg_" + secrets.token_hex(6))
            result_event(s, "Finally awake.", 0.002)
            finish(s, stats(s, 0.002, start))
            return
        if ARGS.flavor == "opencarapace" and OC.turn(s, low, start):  # OpenCode's own turns (mock_opencarapace.py)
            return
        if "revoked" in low:
            # Claude Code with a revoked token (recorded on the BLU): 401, nothing spent.
            replay_fixture(s, load_fixture("turn-revoked"))
            if ADMIN["signed_in"]:
                ADMIN["auth"].update(rejected=True, at=now_ms(), source="turn",
                                     message="Failed to authenticate: OAuth token revoked. Set CLAUDE_CODE_OAUTH_TOKEN to a new token from `claude setup-token`, or unset it and run `claude auth login`.")
            finish(s, stats(s, 0, start, "api_error", "success", True))
            return
        if "edit" in low:
            path = os.path.join(s.dir, "hello.py")
            if not os.path.exists(path):
                with open(path, "w") as f:
                    f.write("print('hi from carapace')\n")
            frames = load_fixture("turn-edit")
            replay_fixture(s, frames)
            with open(path, "w") as f:
                f.write("print('hello, crab')\n")
            finish(s, stats(s, 0.0085, start))
            return
        # OpenCarapace: the same prompt's turn recorded through OpenCode (big-pickle).
        frames = load_fixture("oc-turn-tools" if ARGS.flavor == "opencarapace" else "turn-tools")
        def wrote(m):
            if m.get("type") == "claude" and m["event"].get("type") == "user":
                with open(os.path.join(s.dir, "hello.py"), "w") as f:
                    f.write("print('hi from carapace')\n")
            return False
        replay_fixture(s, frames, stop_after=wrote)
        finish(s, stats(s, 0.0214, start))
    except Exception as e:  # keep the mock alive
        print("turn failed:", e)
        finish(s, stats(s, 0, start, "mock_error", None, True))


KILL_NOTE = ("Carapace (the app running this session) stopped `{name}` ({mb} MB) because the phone was about to run out of memory "
             "while other sessions were working. Running it again later may work; if it needs that much memory, consider making it use less.")


def interrupted(s, start):
    """An interrupt while waiting for an execution slot: the turn ends (Claude Code's result)."""
    s.emit({"type": "status", "status": "interrupting"})
    result_event(s, "", 0.001, "error_during_execution", "aborted_tools", True)
    finish(s, stats(s, 0.001, start, "aborted_tools", "error_during_execution", True))


def finish(s, st):
    with LOCK:
        if st:
            RECORDED["turns"].append(dict(st, client=s.owner))
            usage_turn(s.owner, st.get("costUsd", 0.0))
        s.state = "idle"
        s.last = int(time.time() * 1000)
    s.emit({"type": "status", "status": "idle", "turnStats": st})


# The mock's website: relative links, a script with localStorage and fetch(), an
# image, a second page. "photo-slow.png" is served slowly by the file API (the viewer's spinner).
SITE = {
    "index.html": ('<!DOCTYPE html>\n<html><head><meta charset="utf-8"><title>Crab site</title>'
                   '<link rel="stylesheet" href="style.css"></head>\n<body><h1>Crabs</h1>\n'
                   '<img id="crab" src="img/crab.png" alt="a crab">\n<p><a id="next" href="page2.html">Page two</a></p>\n'
                   '<p>Visits: <span id="visits">?</span> · Legs: <span id="legs">?</span></p>\n'
                   '<script src="app.js"></script>\n</body></html>\n'),
    "style.css": "body { font-family: sans-serif; background: rgb(255, 240, 230); }\nh1 { color: rgb(192, 67, 43); }\n",
    "app.js": ("const n = Number(localStorage.getItem('visits') || 0) + 1;\nlocalStorage.setItem('visits', String(n));\n"
               "document.getElementById('visits').textContent = n;\n"
               "fetch('data.json').then((r) => r.json()).then((d) => { document.getElementById('legs').textContent = d.legs; });\n"),
    "data.json": '{"legs": 10}\n',
    "page2.html": ('<!DOCTYPE html>\n<html><head><meta charset="utf-8"><link rel="stylesheet" href="style.css"></head>'
                   '<body><h1 id="two">Page two</h1><p><a href="./">Home</a></p></body></html>\n'),
}


def write_site(d):
    os.makedirs(os.path.join(d, "site", "img"), exist_ok=True)
    for name, text in SITE.items():
        with open(os.path.join(d, "site", name), "w") as f:
            f.write(text)
    with open(os.path.join(d, "site", "img", "crab.png"), "wb") as f:
        f.write(png())
    with open(os.path.join(d, "photo-slow.png"), "wb") as f:
        f.write(png(400, 300))


def write_markdown_files(d):
    os.makedirs(os.path.join(d, "notes"), exist_ok=True)
    with open(os.path.join(d, "notes", "report.md"), "w") as f:
        f.write(MARKDOWN + "\n![chart](chart.png)\n")
    with open(os.path.join(d, "notes", "chart.png"), "wb") as f:
        f.write(png())
    with open(os.path.join(d, "page.html"), "w") as f:
        f.write("<!DOCTYPE html>\n<html><body><h1>Hello</h1>\n<script>document.body.append('scripts ran!')</script>\n</body></html>\n")
    with open(os.path.join(d, "data.json"), "w") as f:
        json.dump({"crabs": ["dungeness", "king", "hermit (not a true crab)"], "legs": 10}, f, indent=2)
    with open(os.path.join(d, "make_chart.py"), "w") as f:
        f.write("import zlib, struct\n# writes notes/chart.png\nprint('chart')\n")
    with open(os.path.join(d, "blob.bin"), "wb") as f:
        f.write(bytes(range(256)) * 4)
    for name, target in (("escape", "/etc"), ("report-link.md", "notes/report.md")):
        p = os.path.join(d, name)
        if not os.path.lexists(p):
            os.symlink(target, p)


# ---- files ------------------------------------------------------------------------------------

class PathErr(Exception):
    def __init__(self, status, msg):
        super().__init__(msg)
        self.status = status


def resolve(s, rel, must_exist=True):
    if rel.startswith("/") or any(seg in (".", "..") for seg in rel.split("/") if rel):
        raise PathErr(400, "bad path")
    p = os.path.join(s.dir, rel) if rel else s.dir
    if must_exist and not os.path.lexists(p):
        raise PathErr(404, "not found")
    real = os.path.realpath(p)
    if must_exist and not (real == os.path.realpath(s.dir) or real.startswith(os.path.realpath(s.dir) + os.sep)):
        raise PathErr(403, "outside /work")
    return p


def entry(s, d, name):
    p = os.path.join(d, name)
    st = os.lstat(p)
    e = {"name": name}
    if os.path.islink(p):
        real = os.path.realpath(p)
        root = os.path.realpath(s.dir)
        if os.path.exists(p) and (real.startswith(root + os.sep)):
            rs = os.stat(p)
            e.update(type="dir" if os.path.isdir(p) else "file", size=rs.st_size, mtime=int(rs.st_mtime * 1000), link=os.readlink(p))
        else:
            e.update(type="symlink", link=os.readlink(p), mtime=int(st.st_mtime * 1000))
            e["broken" if not os.path.exists(p) else "outside"] = True
    else:
        e.update(type="dir" if os.path.isdir(p) else "file", size=st.st_size, mtime=int(st.st_mtime * 1000))
    return e


# ---- HTTP -------------------------------------------------------------------------------------

# ---- admin ------------------------------------------------------------------------------------

def now_ms():
    return int(time.time() * 1000)


MOCK_STARTED = now_ms()
SETTING_RANGES = {  # key: (default, min, max, integer) as core/Settings.kt
    "idleDeleteHours": (36.0, 0.0001, 24 * 3650, False),
    "storageCapMb": (4096, 1, 2 ** 30, True),
    "maxConcurrentTurns": ("auto", 1, 64, True),  # or "auto"
    "warmMinutes": (5.0, 0, 24 * 60, False),
    "minFreeMemMb": (300, 0, 2 ** 20, True),
    "uploadMaxMb": (512, 1, 2 ** 20, True),
    "statsKeepMonths": (12, 1, 120, True),
    "maxConcurrentExec": ("auto", 1, 16, True),  # or "auto"
    "guardFreezeMb": (150, -4096, 2 ** 16, True),
    "guardThawMb": (400, -4096, 2 ** 16, True),
    "guardKillMb": (-100, -4096, 2 ** 16, True),
    "maxConcurrentSubagents": ("auto", 1, 64, True),  # or "auto"
    "usageSharePercent": (30, 1, 100, True),
}
AUTO_KEYS = {"maxConcurrentTurns", "maxConcurrentExec", "maxConcurrentSubagents"}
# The autocompaction windows offered (core/Settings.kt); Haiku always 100k.
COMPACT_WINDOWS = [200_000, 400_000, 600_000, 800_000, 1_000_000]
HAIKU_COMPACT_WINDOW = 100_000
DEFAULT_RULE = {"enabled": True, "defaultEffort": "medium", "maxEffort": "high"}  # max effort high by default
# The mock phone: the BLU's numbers (core/AutoLimits.kt).
PHONE = {"memTotalMb": 3648, "swapTotalMb": 2507, "floorPct": 15, "floorMb": 376}
AUTO_EXEC, AUTO_TURNS_EXEC, AUTO_TURNS_TURNS = 2, 8, 2
LEVELS = ["low", "medium", "high", "xhigh", "max"]
SLASH_RE = re.compile(r"^\s*/[A-Za-z][A-Za-z0-9_.:-]*(?=\s|$)")
SLASH_MESSAGE = "Slash commands are disabled."
MODEL_NAME = r"[A-Za-z0-9][A-Za-z0-9._\[\]-]{0,63}"  # core/Models.kt; OpenCarapace's adds OC.MODEL_NAMES
CATALOG = {"source": "builtin", "claudeVersion": "2.1.357", "fetched": 0, "claudeDefault": "sonnet",
           "refreshing": False, "lastError": None,
           "models": [dict(value=v, resolvedModel=r, displayName=n, description=d, supportsEffort=True, effortLevels=LEVELS)
                      for v, r, n, d in [("sonnet", "claude-sonnet-5-6", "Sonnet", "Sonnet 5.6 · Most efficient for simpler tasks"),
                                         ("fable", "claude-fable-5-2", "Fable", "Fable 5.2 · For your toughest challenges"),
                                         ("opus", "claude-opus-5-6", "Opus", "Opus 5.6 · For complex work and everyday tasks"),
                                         ("haiku", "claude-haiku-5-5", "Haiku", "Haiku 5.5 · Fastest for quick answers")]]}
ADMIN = {
    "settings": dict({k: v[0] for k, v in SETTING_RANGES.items()}, defaultModel=None, models={}, disableSkills=False, olderModels=True, claudeChannel="latest",
                     concurrencyStrategy="exec", memoryGuard=True, plainHttp=False,
                     autoCompactWindow=400_000, subagentCache1h=True,
                     usageShareFixed=False, usageSharePercent=30),
    "claude_md": "# For every session\n\n- Answer briefly.\n- Use Python 3 for scripts; put them in /work.\n",
    "signed_in": True,
    # core/AuthState.kt: whether Anthropic still accepts the token ("revoked" prompts set it, sign-in clears it).
    "auth": {"rejected": False, "message": None, "at": 0, "source": None, "checkedAt": 0, "checkResult": None},
}


TLS = {"fingerprint": None, "notAfter": None}

def auth_clear():
    ADMIN["auth"] = {"rejected": False, "message": None, "at": 0, "source": None, "checkedAt": 0, "checkResult": None}


def login_json(**kw):
    return dict(LOGIN, signedIn=ADMIN["signed_in"], auth=dict(ADMIN["auth"]), **kw)
LOGIN = {"state": "idle", "attempt": 0, "url": None, "message": None, "since": 0}
CHANNELS = {"latest": "2.1.358", "stable": "2.1.352"}


def idle_job():
    return {"phase": "idle", "running": False, "detail": None, "done": 0, "total": -1, "message": None, "startedAt": 0, "finishedAt": 0}


PHONE_INFO = {"name": "carapace-rootfs", "version": "20261225", "built": "2026-12-25T09:15:21Z", "builder": "phone",
              "suite": "trixie", "arch": "arm64", "mirror": "http://deb.debian.org/debian", "snapshot": None,
              "seed": {"snapshot": "20261224T000000Z", "built": "2026-12-24T00:00:00Z"}, "upgraded": "2026-12-27T08:00:00Z"}

SYSTEM = {
    "rootfs": {"present": True, "info": dict(PHONE_INFO),
               "freeBytes": 27 * 2 ** 30, "job": dict(idle_job(), stored=None, resumable=False),
               "update": {"checkedAt": MOCK_STARTED, "result": "up_to_date", "packages": 0, "names": [], "message": None, "checkProblem": None,
                          "upgradedAt": MOCK_STARTED - 86_400_000, "upgradedPackages": 14, "nextAt": MOCK_STARTED + 86_400_000, "job": idle_job()}},
    "claude": {"installed": True, "version": "2.1.357", "latest": None, "checkedAt": 0, "checkError": None, "job": idle_job()},
}


def system_state():
    with LOCK:
        c = dict(SYSTEM["claude"], channel=ADMIN["settings"]["claudeChannel"])
        lat, ver = c["latest"], c["version"]
        c["updateAvailable"] = None if not (lat and ver and c["installed"]) else tuple(map(int, lat.split("."))) > tuple(map(int, ver.split(".")))
        c["auto"] = dict(AUTO)
        r = SYSTEM["rootfs"]
        st = (r["job"].get("stored") or {}).get("status")
        ready = r["present"] and not r["job"]["running"] and st in (None, "done")
        return json.loads(json.dumps({"rootfs": dict(r, ready=ready), "claude": c, "maintenance": MAINTENANCE["on"]}))


SERVER = {"running": True}


def offline_status():
    """MainActivity.offlineStatus: what the app knows without the server."""
    sysst = system_state()
    return {"server": "stopped", "version": "0.0.1-mock", "debug": True, "lanUrl": None,
            "rootfsPresent": sysst["rootfs"]["present"], "claudeInstalled": sysst["claude"]["installed"],
            "signedIn": ADMIN["signed_in"], "auth": dict(ADMIN["auth"]),
            "stats": {"months": ["2026-11", "2026-12"], "bytes": 48213, "keepMonths": ADMIN["settings"]["statsKeepMonths"]},
            "system": {"rootfs": {"present": sysst["rootfs"]["present"], "info": sysst["rootfs"]["info"], "job": idle_job(),
                                  "update": {k: v for k, v in sysst["rootfs"]["update"].items() if k not in ("job", "nextAt")}},
                       # The version as last probed (files/host/claude-version.json).
                       "claude": {"installed": sysst["claude"]["installed"], "version": sysst["claude"]["version"], "job": idle_job(), "auto": None}}}


def run_job(kind, steps, on_done, message):
    """steps: [(phase, detail, total, seconds)] with a progress bar when total > 0."""
    job = dict(idle_job(), phase=steps[0][0], running=True, startedAt=now_ms())
    with LOCK:
        SYSTEM[kind]["job"] = job

    def go():
        for phase, detail, total, secs in steps:
            with LOCK:
                if job.get("cancel"):
                    break
                job.update(phase=phase, detail=None if isinstance(detail, Exception) else detail, total=total, done=0)
            n = max(1, int(secs * 10))
            for i in range(n):
                time.sleep(secs / n / ARGS.speed)
                with LOCK:
                    if job.get("cancel"):
                        break
                    if total > 0:
                        job["done"] = int(total * (i + 1) / n)
            if isinstance(detail, Exception):
                with LOCK:
                    job.update(phase="failed", running=False, message=str(detail), finishedAt=now_ms())
                return
        with LOCK:
            if job.pop("cancel", False):
                job.update(phase="cancelled", running=False, message="Cancelled.", finishedAt=now_ms())
                return
            on_done()
            job.update(phase="done", running=False, message=message, finishedAt=now_ms())
    threading.Thread(target=go, daemon=True).start()


# core/LinuxBuild.kt, in place: Claude Code stopped (prompts refused, running turns interrupted), the old
# tree deleted, the seed, guest.sh's phases (download and install percents, the package dpkg is on), the
# check; prompts are accepted again once it's done. In --first-run mode the first build fails while
# downloading (a lost network), so the page's Retry is exercised; Retry resumes without the seed.
BUILD = {"failOnce": False}


def rootfs_build(start_over):
    r = SYSTEM["rootfs"]
    if r["job"]["running"]:
        return "the Linux system is already being built"
    if r["update"]["job"]["running"]:
        return "the Linux system is being updated: try again in a few minutes"
    before = r["job"].get("stored")
    resume = bool(before and before["status"] != "done" and not start_over)
    kind = before["kind"] if resume else ("reinstall" if r["present"] else "install")
    stored = dict(before) if resume else {"kind": kind, "startedAt": now_ms(), "seeded": False}
    stored.update(status="running", message=None)
    job = dict(idle_job(), phase="preparing", running=True, startedAt=now_ms(), buildStartedAt=stored["startedAt"],
               kind=kind, resumed=resume, stored=stored, resumable=False)
    with LOCK:
        r["job"] = job
    fail = BUILD["failOnce"]
    BUILD["failOnce"] = False
    MAINTENANCE["on"] = True
    for sess in list(SESSIONS.values()):
        if sess.state != "idle":
            sess.interrupt.set()

    def go():
        steps = [("stopping", 0.3)] + ([] if stored.get("seeded") else ([("deleting", 0.5)] if r["present"] else []) + [("unpacking", 0.6)])
        steps += [("updating", 0.4), ("downloading", 45.0 if fail else 3.0), ("installing", 5.0), ("configuring", 0.4), ("checking", 0.6)]
        for phase, secs in steps:
            with LOCK:
                job.update(phase=phase, detail=None, done=job["done"], total=1000 if phase != "unpacking" else 16_552_208)
                if phase == "unpacking":
                    job["done"] = 0
            n = max(1, int(secs * 10))
            for i in range(n):
                time.sleep(secs / n / ARGS.speed)
                with LOCK:
                    if job.get("cancel"):
                        job.update(phase="cancelled", running=False, message="Stopped. Retry carries on where it stopped.", finishedAt=now_ms(), resumable=True)
                        stored.update(status="stopped", message="Stopped.")
                        job.pop("cancel", None)
                        return
                    f = (i + 1) / n
                    if phase == "unpacking":
                        job["done"] = int(16_552_208 * f)
                    elif phase == "downloading":
                        job.update(download=int(100 * f), done=int(250 * f))
                        if fail and f >= 0.5:
                            msg = "downloading the packages failed: E: Failed to fetch http://deb.debian.org/debian/pool/main/g/golang-1.24/golang-1.24-src_1.24.4-1_all.deb  Temporary failure resolving 'deb.debian.org'"
                            job.update(phase="failed", running=False, message=msg, finishedAt=now_ms(), resumable=True)
                            stored.update(status="failed", message=msg, seeded=True)
                            return
                    elif phase == "installing":
                        job.update(install=int(100 * f), done=250 + int(730 * f), current=f"Unpacking {['libc6', 'python3.13', 'golang-1.24-src', 'chromium'][min(3, int(4 * f))]}")
                    else:
                        job["done"] = max(job["done"], 980)
            if phase == "unpacking":
                stored["seeded"] = True
        with LOCK:
            r.update(present=True, info=dict(PHONE_INFO, upgraded=None, built="2026-12-28T10:00:00Z", version="20261228"))
            stored.update(status="done", message="Reinstalled." if kind == "reinstall" else "Installed.")
            job.update(phase="done", running=False, message=stored["message"], finishedAt=now_ms(), resumable=False)
            r["update"].update(checkedAt=now_ms(), result="up_to_date", packages=0, checkProblem=None, message=None)
            MAINTENANCE["on"] = False
            if not SYSTEM["claude"]["installed"]:  # Claude Code's install follows a new system by itself
                threading.Timer(0.3 / ARGS.speed, claude_install).start()
    threading.Thread(target=go, daemon=True).start()
    return None


def rootfs_update_now():
    u = SYSTEM["rootfs"]["update"]
    if u["job"]["running"] or SYSTEM["rootfs"]["job"]["running"]:
        return "an update is running"

    def go():
        with LOCK:
            u["job"] = dict(idle_job(), phase="updating", running=True, startedAt=now_ms())
        time.sleep(0.8 / ARGS.speed)
        with LOCK:
            u["job"].update(phase="done", running=False, message="up_to_date", finishedAt=now_ms())
            u.update(checkedAt=now_ms(), result="up_to_date", message=None, packages=0)
    threading.Thread(target=go, daemon=True).start()
    return None


# core/ClaudeAutoUpdate.kt's last check: installed and up to date at start; after a first build with no
# Claude Code it installs by itself.
AUTO = {"checkedAt": MOCK_STARTED, "result": "up_to_date", "version": None, "message": None, "nextAt": 0}


def claude_install():
    if not SYSTEM["rootfs"]["present"]:
        return "install the Linux system first"
    if SYSTEM["claude"]["job"]["running"]:
        return "an install is already running"
    v = CHANNELS[ADMIN["settings"]["claudeChannel"]]
    steps = [("checking", None, -1, 0.3), ("downloading", f"claude {v} (compressed)", 129_634_243, 6.0),
             ("verifying", "SHA-256", 129_634_243, 0.5), ("unpacking", "zstd", 350_676_552, 1.0),
             ("testing", "claude --version", -1, 0.4), ("installing", None, -1, 0.2)]

    had = SYSTEM["claude"]["installed"]

    def done():
        SYSTEM["claude"].update(installed=True, version=v, latest=v, checkedAt=now_ms())
        CATALOG.update(claudeVersion=v)
        AUTO.update(checkedAt=now_ms(), result="updated" if had else "installed", version=v, message=None, nextAt=now_ms() + 86_400_000)
    run_job("claude", steps, done, f"Claude Code {v} installed.")
    with LOCK:
        SYSTEM["claude"]["job"]["version"] = v
    return None
RECORDED = {"turns": [], "sessions": [], "connections": [], "usage": []}
OPEN_CONNS = {}
DEMO = None


def demo_stats():
    """A month of plausible history: four devices, a few sessions a day."""
    rnd = random.Random(7)
    now = MOCK_STARTED
    day = 86400e3
    devices = [("192.168.1.23", "phoneAAAAAAAAAAAAAAAAAA"), ("192.168.1.40", "laptopBBBBBBBBBBBBBBBBB"),
               ("192.168.1.41", "tabletCCCCCCCCCCCCCCCCC"), ("192.168.1.77", "desktopDDDDDDDDDDDDDDDD")]
    turns, sessions, conns = [], [], []
    for d in range(30, -1, -1):
        base = now - d * day
        for _ in range(rnd.choice([0, 1, 1, 2, 3, 4])):
            ip, client = rnd.choice(devices[:3] if d > 7 else devices)
            start = int(base - rnd.uniform(0, 0.9) * day)
            if start > now - 60e3:
                continue
            sid = f"demo{len(sessions):04d}" + "x" * 8
            dm, de = [("sonnet", "medium"), ("opus", "high"), ("haiku", "low"), ("sonnet", "medium")][len(sessions) % 4]
            sessions.append({"event": "created", "session": sid, "client": client, "time": start, "model": dm, "effort": de})
            t = start
            for n in range(rnd.randint(1, 6)):
                dur = int(rnd.uniform(4e3, 90e3))
                cost = round(rnd.uniform(0.01, 0.12), 4)
                full = {"sonnet": "claude-sonnet-5-6", "opus": "claude-opus-5-6", "haiku": "claude-haiku-5-5"}[dm]
                mu = {full: {"costUSD": cost}}
                if dm == "opus" and n % 2:  # a sub-agent on Haiku now and then
                    mu = {full: {"costUSD": round(cost * 0.8, 4)}, "claude-haiku-5-5": {"costUSD": round(cost * 0.2, 4)}}
                turns.append({"session": sid, "client": client, "turn": n + 1, "start": t, "durationMs": dur, "modelUsage": mu,
                              "costUsd": cost, "tokens": {"input": rnd.randint(5, 40), "output": rnd.randint(80, 2500),
                                                          "cacheRead": rnd.randint(20000, 90000), "cacheCreation": rnd.randint(500, 8000)},
                              "terminalReason": "completed", "subtype": "success", "isError": False, "model": dm, "effort": de})
                t += dur + int(rnd.uniform(20e3, 600e3))
            end = min(t + int(rnd.uniform(60e3, 1800e3)), now - 30e3)
            conns.append({"client": client, "remote": ip, "session": sid, "connected": start - 5000,
                          "disconnected": end, "durationMs": end - start + 5000})
            if d > 3:
                sessions.append({"event": "deleted", "session": sid, "client": client, "time": end + 36 * 3600e3,
                                 "reason": "idle", "totals": {}})
    for ip, client in devices:
        conns.append({"event": "pair", "client": client, "remote": ip, "time": int(now - 31 * day)})
    # The plan's usage readings for the last 10 days (recorded): the
    # 5-hour window climbing while used and resetting every 5 hours, the week climbing to its reset.
    usage = []
    h = 3600e3
    week_reset = int(USAGE["seven_reset"] - 7 * day)
    t = int(now - 10 * day)
    five, week, five_reset = 0, 2, t + 5 * h
    while t < now - 30 * 60e3:
        if t >= week_reset:
            week, week_reset = 0, week_reset + int(7 * day)
        if t >= five_reset:
            five, five_reset = 0, five_reset + 5 * h
            if rnd.random() < 0.6:  # quiet periods: the next window starts with the next turn
                t = int(five_reset - 5 * h + rnd.uniform(1, 9) * h)
                five_reset = int(t + 5 * h)
                continue
        five += rnd.choice([1, 1, 2, 3])
        week += rnd.choice([0, 0, 1])
        usage.append({"time": t, "source": "turn", "five": min(five, 100), "fiveResetsAt": int(five_reset),
                      "week": min(week, 100), "weekResetsAt": int(week_reset)})
        t += int(rnd.uniform(4, 30) * 60e3)
    return {"turns": turns, "sessions": sessions, "connections": conns, "usage": usage}


def tls_status():
    """ServerService's Tls.json: the certificate given with --tls-cert (the mock serves only what it was started with)."""
    plain = ADMIN["settings"].get("plainHttp", False)
    return {"https": bool(TLS["fingerprint"]) and not plain, "plainHttp": plain, "fingerprint": TLS["fingerprint"],
            "notAfter": TLS["notAfter"], "error": None}


def admin_status(handler):
    scheme = "https" if tls_status()["https"] else "http"
    lan = f"{scheme}://{handler.headers.get('Host') or '127.0.0.1'}/"
    with LOCK:
        live = [x for x in SESSIONS.values() if not x.deleted]
        counts = {"sessions": len(live), "running": sum(1 for x in live if x.state == "running"),
                  "queued": sum(1 for x in live if x.state == "queued"), "processes": sum(1 for x in live if x.turns)}
    sysst = system_state()
    return {"version": "0.0.1-mock", "debug": True, "lanUrl": lan, "rootfsPresent": sysst["rootfs"]["present"],
            "claudeInstalled": sysst["claude"]["installed"], "system": sysst,
            "startedAt": MOCK_STARTED, "uptimeMs": now_ms() - MOCK_STARTED, "now": now_ms(),
            "pairUrl": f"{lan}pair?token={ARGS.token}", "tls": tls_status(), "counts": counts, "openConnections": len(OPEN_CONNS),
            "server": "running", "signedIn": ADMIN["signed_in"], "auth": dict(ADMIN["auth"]), "login": dict(LOGIN), "concurrency": concurrency_status(live),
            "stats": {"months": ["2026-11", "2026-12"], "bytes": 48213, "keepMonths": ADMIN["settings"]["statsKeepMonths"]},
            "usage": usage_json() if ARGS.flavor == "carapace" else None,
            **(OC.status() if ARGS.flavor == "opencarapace" else {})}


def concurrency_status(live):
    """Concurrency.statusJson's shape: the mock's sessions in a turn hold the slots (the first max)."""
    st = ADMIN["settings"]
    auto_turns = AUTO_TURNS_EXEC if st["concurrencyStrategy"] == "exec" else AUTO_TURNS_TURNS
    mx = AUTO_EXEC if st["maxConcurrentExec"] == "auto" else st["maxConcurrentExec"]
    running = [x.id for x in live if x.state == "running"]
    return {"strategy": st["concurrencyStrategy"], "phone": PHONE,
            "exec": {"max": mx, "used": min(len(running), mx), "holders": running[:mx], "waiting": running[mx:], "background": [],
                     "auto": st["maxConcurrentExec"] == "auto", "autoValue": AUTO_EXEC},
            "turns": {"max": auto_turns if st["maxConcurrentTurns"] == "auto" else st["maxConcurrentTurns"],
                      "auto": st["maxConcurrentTurns"] == "auto", "autoValue": auto_turns},
            "guard": {"on": st["memoryGuard"], "levelMb": 912 if st["memoryGuard"] else None, "floorMb": PHONE["floorMb"],
                      "freezeMb": st["guardFreezeMb"], "thawMb": st["guardThawMb"], "killMb": st["guardKillMb"], "frozen": [], "kills": 0}}


def login_set(state, **kw):
    LOGIN.update(kw, state=state, since=now_ms())


def login_start():
    with LOCK:
        if LOGIN["state"] in ("starting", "waiting_code", "submitting"):
            return
        LOGIN["attempt"] += 1
        n = LOGIN["attempt"]
        login_set("starting", url=None, message=None)

    def later():
        time.sleep(0.8 / ARGS.speed)
        with LOCK:
            if LOGIN["attempt"] == n and LOGIN["state"] == "starting":
                login_set("waiting_code", url="https://claude.ai/oauth/authorize?code=true&client_id=mock&state=" + secrets.token_urlsafe(8))
    threading.Thread(target=later, daemon=True).start()


def login_code(code):
    with LOCK:
        if LOGIN["state"] != "waiting_code":
            return 409
        if not code or len(code) > 1024 or re.search(r"[^\x21-\x7e]", code):
            return 400
        n = LOGIN["attempt"]
        login_set("submitting")

    def later():
        time.sleep(1.0 / ARGS.speed)
        with LOCK:
            if LOGIN["attempt"] != n or LOGIN["state"] != "submitting":
                return
            if code == "mock-code":
                ADMIN["signed_in"] = True
                auth_clear()
                login_set("success", url=None, message=None)
            else:
                login_set("failed", url=None, message="setup-token exited without a token (wrong or expired code?): OAuth error: Invalid code")
    threading.Thread(target=later, daemon=True).start()
    return 200


NO_X = ["low", "medium", "high", "max"]
# core/Models.kt's ModelCatalog.LEGACY: older versions Claude Code doesn't list, by full id.
LEGACY = [dict(value=i, resolvedModel=i, displayName=n, description=f"Claude {n} · older version", supportsEffort=bool(l), effortLevels=l, legacy=True)
          for i, n, l in [("claude-fable-5-1", "Fable 5.1", LEVELS), ("claude-fable-5", "Fable 5", LEVELS),
                          ("claude-opus-5-5", "Opus 5.5", LEVELS), ("claude-opus-5", "Opus 5", LEVELS), ("claude-opus-4-8", "Opus 4.8", LEVELS),
                          ("claude-opus-4-7", "Opus 4.7", LEVELS), ("claude-opus-4-6", "Opus 4.6", NO_X),
                          ("claude-sonnet-5-5", "Sonnet 5.5", LEVELS), ("claude-sonnet-5", "Sonnet 5", LEVELS), ("claude-sonnet-4-6", "Sonnet 4.6", NO_X),
                          ("claude-haiku-4-5-20251001", "Haiku 4.5", [])]]


def family(m):
    if m.get("family"):  # OpenCarapace's models: each its own
        return m["family"]
    i = (m.get("resolvedModel") or m["value"]).lower()
    if i.startswith("claude-"):
        for part in i[7:].split("-"):
            if part.isalpha():
                return part
    return re.match(r"[a-z]*", m["value"].lower()).group(0) or m["value"]


ORDER = ["fable", "opus", "sonnet", "haiku"]  # core/Models.kt's ModelFamily.ORDER


def unavailable_reason(m):
    """ModelCatalog.unavailableReason: Claude Code's description says the plan doesn't include it."""
    return "Requires usage credits" if re.search(r"requires usage credits", m.get("description", ""), re.I) else None


def catalog_all():
    """ModelCatalog.all: the usable current models, then older versions of their families; in the owner's family order."""
    if ARGS.oc_models:  # OpenCodeBackend.catalogFor: the pool (mock_opencarapace.py)
        return OC.models()
    known = {x for m in CATALOG["models"] for x in (m["value"], m.get("resolvedModel")) if x}
    cur = [dict(m, legacy=False) for m in CATALOG["models"] if not unavailable_reason(m)]
    fams = {family(m) for m in cur}
    ms = [dict(m, family=family(m)) for m in cur + [l for l in LEGACY if l["value"] not in known and family(l) in fams]]
    rank = lambda f: ORDER.index(f) if f in ORDER else len(ORDER)
    return sorted(ms, key=lambda m: (rank(m["family"]), m["legacy"]))


def all_models():
    """ModelPolicy.models: older versions only if the owner allows them."""
    return [m for m in catalog_all() if ADMIN["settings"].get("olderModels", True) or not m["legacy"]]


def catalog_unavailable():
    fams = {family(m) for m in CATALOG["models"] if not unavailable_reason(m)}
    return [{"name": family(m).capitalize(), "reason": unavailable_reason(m)} for m in CATALOG["models"]
            if unavailable_reason(m) and family(m) not in fams]


def catalog_model(value):
    return next((m for m in all_models() if m["value"] == value), None)


def rule_of(key):
    r = ADMIN["settings"]["models"].get(key)
    return None if r is None else dict(DEFAULT_RULE, **r)


def policy_model(value):
    """One catalog model under the policy, as core/Models.kt's PolicyModel (family rule, then a rule for the model itself)."""
    m = catalog_model(value)
    if m is None:
        return {"value": value, "enabled": False}
    fam = rule_of(m["family"]) or dict(DEFAULT_RULE)
    own = rule_of(value) if value != m["family"] else None
    rule = own or fam
    enabled = fam["enabled"] and (own["enabled"] if own else True)
    mx, d = rule["maxEffort"], rule["defaultEffort"]
    efforts = [] if not enabled or not m["supportsEffort"] else ([l for l in m["effortLevels"] if LEVELS.index(l) <= LEVELS.index(mx)] or m["effortLevels"][:1])
    de = (d if d in efforts else ([l for l in efforts if LEVELS.index(l) <= LEVELS.index(d)] or efforts or [None])[-1]) if efforts else None
    return dict(m, enabled=enabled, efforts=efforts, defaultEffort=de, maxEffort=mx, ruleDefaultEffort=d)


def policy_default():
    ok = [m["value"] for m in all_models() if policy_model(m["value"])["enabled"]]
    for d in (ADMIN["settings"]["defaultModel"], CATALOG["claudeDefault"]):
        if d in ok:
            return d
    return ok[0] if ok else None


def public_models():
    keys = ("value", "displayName", "description", "resolvedModel", "family", "legacy", "supportsEffort", "efforts", "defaultEffort")
    return {"defaultModel": policy_default(),
            "models": [{k: pm[k] for k in keys} for pm in (policy_model(m["value"]) for m in all_models()) if pm["enabled"]]}


def admin_families():
    ms = all_models()
    out = []
    for f in dict.fromkeys(m["family"] for m in ms):
        r = rule_of(f) or dict(DEFAULT_RULE)
        members = [m for m in ms if m["family"] == f]
        levels = sorted({l for m in members for l in m["effortLevels"]}, key=LEVELS.index)
        own = members[0].get("family") == f and len(members) == 1
        out.append({"family": f, "displayName": members[0]["displayName"] if own else f.capitalize(), "enabled": r["enabled"], "defaultEffort": r["defaultEffort"],
                    "maxEffort": r["maxEffort"], "effortLevels": levels,
                    "current": next((m["value"] for m in members if not m["legacy"]), None), "models": [m["value"] for m in members]})
    return out


def admin_models():
    return {"models": [policy_model(m["value"]) for m in all_models()], "families": admin_families(), "defaultModel": policy_default(),
            "olderModels": ADMIN["settings"].get("olderModels", True), "olderCount": sum(1 for m in catalog_all() if m["legacy"]),
            "unavailable": catalog_unavailable(),
            "catalog": dict({k: CATALOG[k] for k in ("source", "claudeVersion", "fetched", "claudeDefault", "refreshing", "lastError")}, olderSource="api"),
            "policy": {"defaultModel": ADMIN["settings"]["defaultModel"], "models": ADMIN["settings"]["models"]}}


def choose_model(model, effort):
    """(model, effort) for a new session, or raises ValueError with the server's kind of message."""
    model = model or policy_default()
    if model is None:
        raise ValueError("No model is enabled: the owner can enable one on the Carapace app's admin page (Models).")
    pm = policy_model(model)
    if not pm["enabled"]:
        raise ValueError(f"{pm.get('displayName', model)} is turned off for Carapace sessions." if catalog_model(model) else f"Unknown model: {model}")
    if effort is None:
        return model, pm["defaultEffort"]
    if effort not in pm["efforts"]:
        raise ValueError(f"{pm['displayName']} allows effort up to {pm['efforts'][-1]} here.")
    return model, effort


def check_settings(patch):
    out = dict(ADMIN["settings"])
    for k, v in patch.items():
        if ARGS.flavor == "opencarapace" and (ov := OC.check_setting(k, v)) is not None:  # the backend's own (SettingKey)
            out[k] = ov
            continue
        if k == "defaultModel":
            if v is not None and not (isinstance(v, str) and re.fullmatch(MODEL_NAME, v)):
                raise ValueError("defaultModel: a model name or null")
            out[k] = v
            continue
        if k == "claudeChannel":
            if v not in CHANNELS:
                raise ValueError("claudeChannel: one of latest, stable")
            out[k] = v
            continue
        if k == "autoCompactWindow":
            allowed = COMPACT_WINDOWS
            if isinstance(v, bool) or v not in allowed:
                raise ValueError(f"{k}: one of {', '.join(map(str, allowed))}")
            out[k] = int(v)
            continue
        if k in ("disableSkills", "olderModels", "memoryGuard", "plainHttp", "subagentCache1h", "usageShareFixed"):
            if not isinstance(v, bool):
                raise ValueError(f"{k}: true or false")
            out[k] = v
            continue
        if k == "concurrencyStrategy":
            if v not in ("exec", "turns"):
                raise ValueError("concurrencyStrategy: one of exec, turns")
            out[k] = v
            continue
        if k in AUTO_KEYS and v == "auto":
            out[k] = v
            continue
        if k in AUTO_KEYS and not isinstance(v, (int, float)):
            raise ValueError(f'{k}: "auto" or an integer from 1 to {SETTING_RANGES[k][2]}')
        if k == "models":
            if not isinstance(v, dict):
                raise ValueError("models: an object of model → {defaultEffort, maxEffort}")
            rules = {}
            for name, r in v.items():
                d, mx, en = r.get("defaultEffort", "medium"), r.get("maxEffort", "high"), r.get("enabled", True)
                if d not in LEVELS or (mx not in LEVELS and mx != "none") or not isinstance(en, bool) or set(r) - {"defaultEffort", "maxEffort", "enabled"}:
                    raise ValueError(f"models.{name}: bad rule")
                if mx == "none":
                    mx, en = ("high" if LEVELS.index(d) <= 2 else d), False
                elif LEVELS.index(d) > LEVELS.index(mx):
                    raise ValueError(f"models.{name}: defaultEffort is above maxEffort")
                rules[name] = {"enabled": en, "defaultEffort": d, "maxEffort": mx}
            out[k] = rules
            continue
        if k not in SETTING_RANGES:
            raise ValueError(f"unknown setting: {k}")
        _, lo, hi, integer = SETTING_RANGES[k]
        if isinstance(v, bool) or not isinstance(v, (int, float)):
            raise ValueError(f"{k}: a number")
        if integer and v != int(v):
            raise ValueError(f"{k}: an integer")
        if v < lo or v > hi:
            raise ValueError(f"{k}: between {lo} and {hi}")
        out[k] = int(v) if integer else float(v)
    return out


def is_loopback(addr):
    return addr in ("127.0.0.1", "::1", "::ffff:127.0.0.1") or addr.startswith("127.")


def title_from_prompt(text):
    rest = re.sub(r"^\s*<previous_conversation>.*?</previous_conversation>\s*", "", text, count=1, flags=re.S)
    line = next((ln.strip() for ln in rest.split("\n") if ln.strip()), None)
    if line:
        return line[:80]
    return "Resumed conversation" if rest != text else None


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *a):
        if ARGS.verbose:
            super().log_message(fmt, *a)

    def cookies(self):
        out = {}
        for part in (self.headers.get("Cookie") or "").split(";"):
            if "=" in part:
                k, v = part.strip().split("=", 1)
                out[k] = v
        return out

    def cookie_values(self, name):
        """Every value of cookie [name], in the order sent (a page on the site port can add more for longer paths)."""
        out = []
        for h in self.headers.get_all("Cookie") or []:
            for part in h.split(";"):
                if "=" in part:
                    k, v = part.split("=", 1)
                    if k.strip() == name:
                        out.append(v.strip())
        return out

    def cookie_client(self):
        """The last valid client cookie (the app's own, Path=/, comes after any a page added for a longer path)."""
        valid = [v for v in self.cookie_values("carapace_client") if CLIENT_RE.match(v)]
        return valid[-1] if valid else None

    def paired(self):
        """The pairing token from the header, or any carapace_token cookie that matches."""
        h = self.headers.get("X-Carapace-Token")
        if h is not None:
            return h == ARGS.token
        return ARGS.token in self.cookie_values("carapace_token")

    def end_headers(self):
        # Everything of the app's origin is for its own pages only (CORP).
        if not getattr(self, "site_port", False):
            self.send_header("Cross-Origin-Resource-Policy", "same-origin")
        super().end_headers()

    def send(self, status, body=b"", ctype="application/json", headers=None):
        if isinstance(body, (dict, list)):
            body = json.dumps(body).encode()
        elif isinstance(body, str):
            body = body.encode()
        self.send_response(status)
        if self.close_connection:
            # Say so (err() below): a browser that reuses the connection the mock then closes may fail
            # the next request without sending it; Chromium cancelled downloads that way (a former flake).
            self.send_header("Connection", "close")
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def send_file(self, p, headers):
        """A file with its type and an ETag of its size and mtime (If-None-Match → 304), as the app does."""
        st = os.stat(p)
        etag = f'"{st.st_size:x}-{int(st.st_mtime * 1000):x}"'
        if etag in [t.strip().removeprefix("W/") for t in (self.headers.get("If-None-Match") or "").split(",")]:
            self.send_response(304)
            self.send_header("ETag", etag)
            for k, v in headers.items():
                self.send_header(k, v)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        with open(p, "rb") as f:
            data = f.read()
        ctype = mimetypes.guess_type(p)[0] or ("text/plain" if b"\0" not in data[:8192] else "application/octet-stream")
        if ctype.startswith("text/") or ctype in ("application/json", "application/javascript", "text/javascript"):
            ctype += "; charset=utf-8"
        self.send(200, data, ctype, dict(headers, ETag=etag))

    def usage_refusal(self, code, client):
        u = usage_json(client)
        return self.send(429, {"error": usage_message(code, u), "code": code, "usage": u})

    def err(self, status, msg, code=None):
        # A refused request's body may be unread: close rather than parse it as the next request
        # (a site page's refused POST shares the browser's connection with the app's own calls).
        # Not for GET/HEAD (no body): OpenCarapace's GET /api/usage is a 404 after every turn, and
        # each closed connection made Chromium open a new one for the next download, which
        # Playwright's ignoreHTTPSErrors doesn't seem to cover: the download was cancelled unsent
        # ("one selected file downloads as itself" named "file").
        if self.command not in ("GET", "HEAD") or int(self.headers.get("Content-Length") or 0) > 0:
            self.close_connection = True
        self.send(status, {"error": msg, **({"code": code} if code else {})})

    def auth(self):
        if not self.paired():
            self.err(401, "token")
            return None
        origin = self.headers.get("Origin")
        if origin and urllib.parse.urlparse(origin).netloc != self.headers.get("Host"):
            self.err(403, "cross-origin request")
            return None
        if self.headers.get("Sec-Fetch-Site") not in (None, "same-origin", "none"):
            self.err(403, "cross-site request")
            return None
        return self.headers.get("X-Carapace-Client") or self.cookie_client() or "anon-client"

    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n else b""

    def session(self, client, sid):
        s = SESSIONS.get(sid)
        if not s or s.owner != client:
            self.err(404, "no such session")
            return None
        return s

    def do_GET(self):
        self.route("GET")

    def do_POST(self):
        self.route("POST")

    def do_DELETE(self):
        self.route("DELETE")

    def do_PUT(self):
        self.route("PUT")

    def route(self, method):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        parts = u.path.strip("/").split("/")
        try:
            if u.path == "/pair":
                if q.get("token", [""])[0] != ARGS.token:
                    return self.send(401, "Wrong or missing pairing token.", "text/plain")
                client = self.cookies().get("carapace_client") or secrets.token_urlsafe(18)
                ck = "; Max-Age=34560000; Path=/; HttpOnly; SameSite=Strict"
                self.send_response(302)
                self.send_header("Set-Cookie", f"carapace_token={ARGS.token}{ck}")
                self.send_header("Set-Cookie", f"carapace_client={client}{ck}")
                self.send_header("Location", "/")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            # The backend's own pages (OpenCarapace: a fake OpenRouter sign-in page, then the loopback callback).
            if ARGS.flavor == "opencarapace" and OC.page(self, parts, q):
                return
            if u.path == "/api/ping":
                return self.send(200, "carapace mock", "text/plain")
            if u.path == "/mock/admin":
                self.send_response(302)
                self.send_header("Set-Cookie", f"carapace_admin={ARGS.admin_token}; Path=/; HttpOnly; SameSite=Strict")
                self.send_header("Location", "/admin/")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            if u.path == "/admin" or u.path.startswith("/admin/") or u.path.startswith("/api/admin"):
                if not is_loopback(self.client_address[0]):
                    return self.send(404, {"error": "not found"})
            if u.path == "/admin":
                self.send_response(302)
                self.send_header("Location", "/admin/")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            if parts[:2] == ["api", "admin"]:
                tok = self.headers.get("X-Carapace-Admin") or self.cookies().get("carapace_admin")
                if tok != ARGS.admin_token:
                    return self.send(403, {"error": "admin token"})
                if not SERVER["running"]:
                    if parts[2:] == ["status"]:
                        return self.send(200, offline_status())
                    # MainActivity.offlineRead: the statistics and settings from their files, no live sessions.
                    if method == "GET" and parts[2:] in (["stats"], ["settings"]):
                        return self.admin(method, parts[2:], q)
                    if method == "GET" and parts[2:] == ["sessions"]:
                        return self.send(200, {"sessions": []})
                    return self.send(503, {"error": "The server is stopped.", "code": "server_stopped"})
                return self.admin(method, parts[2:], q)
            if parts == ["mock", "auto-fail"] and method == "POST":
                AUTO.update(checkedAt=now_ms(), result="failed", message="HTTP 503 from downloads.claude.ai", nextAt=now_ms() + 3_600_000)
                return self.send(200, AUTO)
            if parts == ["mock", "plan"] and method == "POST":
                # ?pro=1: Claude Code's answer for a Pro account (Fable "Requires usage credits"); 0: as before.
                pro = q.get("pro", ["1"])[0] == "1"
                for m in CATALOG["models"]:
                    if m["value"] == "fable":
                        m["description"] = "Fable 5.2 · For your toughest challenges" + (" · Requires usage credits" if pro else "")
                return self.send(200, {"pro": pro})
            if parts == ["mock", "server"] and method == "POST":
                SERVER["running"] = q.get("running", ["1"])[0] == "1"
                st = (SYSTEM["rootfs"]["job"].get("stored") or {}).get("status")
                if SERVER["running"] and not SYSTEM["rootfs"]["job"]["running"] and (not SYSTEM["rootfs"]["present"] or st in ("running", "failed")):
                    rootfs_build(False)  # SystemSetup.startup: no system, or an unfinished build
                return self.send(200, SERVER)
            if parts == ["mock", "usage"] and method == "POST":
                with LOCK:
                    if "five" in q:
                        USAGE["five"] = float(q["five"][0])
                    if "rejected" in q:
                        USAGE["rejected"] = q["rejected"][0] == "1"
                    if "reset_in" in q:
                        USAGE["five_reset"] = now_ms() + int(float(q["reset_in"][0]) * 1000)
                    if "seven" in q:
                        USAGE["seven"] = float(q["seven"][0])
                    if "week_reset_in" in q:
                        USAGE["seven_reset"] = now_ms() + int(float(q["week_reset_in"][0]) * 1000)
                    if "window" in q:
                        USAGE["plan_window"] = q["window"][0]
                    if q.get("clear", ["0"])[0] == "1":
                        USAGE["turns"] = []
                    USAGE["at"] = now_ms()
                    usage_record(USAGE["at"])
                return self.send(200, usage_json())
            if parts == ["mock", "maintenance"] and method == "POST":
                MAINTENANCE["on"] = q.get("on", ["1"])[0] == "1"
                MAINTENANCE["unreachable"] = q.get("unreachable", ["0"])[0] == "1"
                return self.send(200, {"maintenance": MAINTENANCE["on"]})
            if parts[0] == "mock" and method == "POST":
                s = SESSIONS.get(q.get("id", [""])[0])
                if s:
                    s.delete("idle")
                return self.send(200, {"ok": bool(s)})
            if parts[0] == "api":
                client = self.auth()
                if client is None:
                    return
                return self.api(method, parts[1:], q, client)
            return self.static(u.path)
        except PathErr as e:
            self.err(e.status, str(e))
        except (BrokenPipeError, ConnectionResetError):
            pass

    def static(self, path):
        rel = "index.html" if path == "/" else path.lstrip("/")
        if rel.endswith("/"):
            rel += "index.html"
        if ".." in rel or rel.startswith(".") or "/." in rel:
            return self.send(404, "Not found", "text/plain")
        p = os.path.join(WEB, rel)
        over = os.path.join(WEB, "..", "..", "..", ARGS.flavor, "assets", "web", rel)
        if os.path.isfile(over):
            p = over
        if not os.path.isfile(p) and rel.startswith("admin/licenses/"):
            p = os.path.join(GEN_WEB, rel)
            if not os.path.isdir(os.path.join(GEN_WEB, "admin", "licenses")):
                if rel == "admin/licenses/index.json":
                    return self.send(200, MOCK_NOTICES)
                if rel == "admin/licenses/mock-license.txt":
                    p = os.path.join(HERE, "..", "..", "LICENSE")
                    return self.send(200, open(p, "rb").read(), "text/plain; charset=utf-8")
        ext = os.path.splitext(p)[1].lower()
        if not os.path.isfile(p) or ext not in TYPES:
            return self.send(404, "Not found", "text/plain")
        with open(p, "rb") as f:
            data = brand(rel, f.read())
        self.send(200, data, TYPES[ext], {"Content-Security-Policy": ui_csp(self.headers.get("Host")), "X-Content-Type-Options": "nosniff",
                                           "Cache-Control": "no-cache", "Referrer-Policy": "no-referrer",
                                           "Cross-Origin-Opener-Policy": "same-origin"})

    def admin(self, method, parts, q):
        global DEMO
        p = "/".join(parts)
        b = json.loads(self.body() or b"{}") if method in ("POST", "PUT") else {}
        if p == "status":
            return self.send(200, admin_status(self))
        if p == "pairing/rotate" and method == "POST":
            ARGS.token = secrets.token_hex(24)
            return self.send(200, {"rotated": True, "pairUrl": admin_status(self)["pairUrl"]})
        if p == "sessions":
            with LOCK:
                live = sorted((x for x in SESSIONS.values() if not x.deleted), key=lambda x: -x.last)
                return self.send(200, {"sessions": [dict(x.info(), owner=x.owner) for x in live]})
        if p == "claude-md":
            if method == "PUT":
                t = b.get("text")
                if not isinstance(t, str):
                    return self.err(400, "text: a string")
                ADMIN["claude_md"] = t
                return self.send(200, {"saved": True, "mtime": now_ms()})
            return self.send(200, {"text": ADMIN["claude_md"], "mtime": MOCK_STARTED})
        if p == "login":
            return self.send(200, login_json())
        if p == "login/start" and method == "POST":
            login_start()
            return self.send(200, login_json())
        if p == "login/code" and method == "POST":
            st = login_code(str(b.get("code", "")).strip())
            if st == 400:
                return self.err(400, "the code looks wrong (paste the whole code)")
            if st == 409:
                return self.err(409, "not waiting for a code")
            return self.send(200, login_json())
        if p in ("login/cancel", "login/reset") and method == "POST":
            with LOCK:
                if p == "login/cancel" and LOGIN["state"] in ("starting", "waiting_code", "submitting"):
                    login_set("cancelled", url=None)
                elif p == "login/reset" and LOGIN["state"] not in ("starting", "waiting_code", "submitting"):
                    login_set("idle", url=None, message=None)
            return self.send(200, login_json())
        if p.startswith("openrouter/") and ARGS.flavor == "opencarapace":  # OpenRouterServer's admin routes
            return OC.admin(self, method, p[len("openrouter/"):], q)
        if p == "signout" and method == "POST":
            if ARGS.flavor == "opencarapace":
                OC.signing_out()
            ADMIN["signed_in"] = False
            auth_clear()
            return self.send(200, login_json(recycled=0))
        if p == "auth/check" and method == "POST":
            ADMIN["auth"]["checkedAt"] = now_ms()
            return self.send(200, login_json(checked=True))
        if p == "settings":
            if method == "PUT":
                try:
                    ADMIN["settings"] = check_settings(b)
                except ValueError as e:
                    return self.err(400, str(e))
            return self.send(200, ADMIN["settings"])
        if p == "models":
            return self.send(200, admin_models())
        if p == "models/refresh" and method == "POST":
            time.sleep(0.4)
            CATALOG.update(source="claude", fetched=now_ms(), lastError=None)
            return self.send(200, admin_models())
        if p == "system":
            return self.send(200, system_state())
        if p == "rootfs/install" and method == "POST":
            why = rootfs_build(bool(b.get("startOver")))
            if why:
                return self.err(409, why)
            return self.send(202, system_state())
        if p in ("rootfs/cancel", "claude/cancel", "rootfs/reset", "claude/reset") and method == "POST":
            kind, what = p.split("/")
            with LOCK:
                j = SYSTEM[kind]["job"]
                if what == "cancel" and j["running"]:
                    j["cancel"] = True
                elif what == "reset" and not j["running"]:
                    SYSTEM[kind]["job"] = dict(idle_job(), stored=j.get("stored"), resumable=j.get("resumable", False)) if kind == "rootfs" else idle_job()
            return self.send(200, system_state())
        if p == "rootfs/update" and method == "POST":
            why = rootfs_update_now()
            if why:
                return self.err(409, why)
            return self.send(202, system_state())
        if p == "claude/check" and method == "POST":
            time.sleep(0.2)
            with LOCK:
                SYSTEM["claude"].update(latest=CHANNELS[ADMIN["settings"]["claudeChannel"]], checkedAt=now_ms(), checkError=None)
            return self.send(200, system_state())
        if p == "claude/install" and method == "POST":
            with LOCK:
                why = claude_install()
            if why:
                return self.err(409, why)
            return self.send(202, system_state())
        if p == "stats":
            if DEMO is None:
                DEMO = demo_stats()
            since = int(q.get("since", ["0"])[0] or 0)
            with LOCK:
                out = {}
                for k, key in (("turns", "start"), ("sessions", "time"), ("connections", "connected")):
                    out[k] = [r for r in DEMO[k] + RECORDED[k] if (r.get(key) or r.get("time") or 0) >= since]
                # Usage readings: those in the range and the last one before it (StatsStore.read).
                us = sorted(DEMO["usage"] + RECORDED["usage"], key=lambda r: r["time"])
                before = [r for r in us if r["time"] < since]
                out["usage"] = before[-1:] + [r for r in us if r["time"] >= since]
                out["openConnections"] = list(OPEN_CONNS.values())
                out["now"] = now_ms()
            return self.send(200, out)
        return self.err(404, "no such call")

    def api(self, method, parts, q, client):
        if parts == ["whoami"]:
            return self.send(200, {"client": client, "sitePort": ARGS.site_port or None})
        if parts == ["usage"]:
            if ARGS.flavor == "opencarapace":  # no plan windows
                return self.err(404, "not available")
            return self.send(200, usage_json(client))
        if parts == ["models"]:
            return self.send(200, public_models())
        if parts == ["sessions"] and method == "GET":
            mine = sorted((s for s in SESSIONS.values() if s.owner == client), key=lambda s: -s.last)
            return self.send(200, {"sessions": [s.info() for s in mine]})
        if parts == ["sessions"] and method == "POST":
            b = json.loads(self.body() or b"{}")
            try:
                model, effort = choose_model(b.get("model"), b.get("effort"))
            except ValueError as e:
                return self.err(400, str(e), "model_not_allowed")
            if SLASH_RE.match(b.get("prompt") or ""):
                return self.err(400, SLASH_MESSAGE, "slash_command")
            s = Session(client)
            s.model, s.effort = model, effort
            title = (b.get("title") or "").strip().split("\n")[0][:80]
            s.title = title or None
            SESSIONS[s.id] = s
            RECORDED["sessions"].append({"event": "created", "session": s.id, "client": client, "time": now_ms(),
                                         "model": model, "effort": effort})
            started = bool(b.get("prompt")) and s.prompt(b["prompt"], client) == "started"
            return self.send(201, dict(s.info(), started=started))
        if len(parts) < 2 or parts[0] != "sessions":
            return self.err(404, "no such call")
        if len(parts) == 3 and parts[2] == "ws":
            return self.websocket(client, parts[1])
        s = self.session(client, parts[1])
        if not s:
            return
        rest = parts[2:]
        if not rest:
            if method == "DELETE":
                s.delete("client")
                return self.send(200, {"deleted": True})
            return self.send(200, dict(s.info(), sizeBytes=0))
        if rest == ["prompt"] and method == "POST":
            b = json.loads(self.body() or b"{}")
            if MAINTENANCE.get("unreachable"):  # the app restarting mid-reinstall: no answer at all
                self.close_connection = True
                return None
            r = s.prompt(b.get("text", ""), client)
            return {"started": lambda: self.send(202, {"turn": s.turns}), "busy": lambda: self.err(409, "busy"),
                    "empty": lambda: self.err(400, "empty prompt"), "gone": lambda: self.err(404, "no such session"),
                    "slash_command": lambda: self.err(400, SLASH_MESSAGE, "slash_command"),
                    "model_disabled": lambda: self.err(409, "This session's model has been turned off for Carapace sessions: continue in a new session.", "model_disabled"),
                    "maintenance": lambda: self.err(503, MAINTENANCE_MESSAGE, "maintenance"),
                    "usage_limit": lambda: self.usage_refusal("usage_limit", client),
                    "plan_limit": lambda: self.usage_refusal("plan_limit", client),
                    }[r]()
        if rest == ["interrupt"] and method == "POST":
            busy = s.state != "idle"
            if busy:
                s.interrupt.set()
            return self.send(200, {"interrupted": busy or stop_background(s)})
        if rest == ["files"] and method == "GET":
            rel = q.get("path", [""])[0]
            d = resolve(s, rel)
            if not os.path.isdir(d):
                return self.err(409, "not a directory")
            es = [entry(s, d, n) for n in os.listdir(d)]
            es.sort(key=lambda e: (e["type"] != "dir", e["name"]))
            return self.send(200, {"path": rel, "entries": es})
        if rest == ["files"] and method == "POST":
            return self.upload(s, q.get("path", [""])[0])
        if rest == ["file"]:
            p = resolve(s, q.get("path", [""])[0])
            if os.path.isdir(p):
                return self.err(409, "is a directory")
            disp = "attachment" if q.get("download", [""])[0] == "1" else "inline"
            if "slow" in os.path.basename(p):
                time.sleep(1.5)  # the viewer's spinner (E2E)
            return self.send_file(p, {"Content-Disposition": f'{disp}; filename="{os.path.basename(p)}"',
                                      "Content-Security-Policy": FILE_CSP, "X-Content-Type-Options": "nosniff",
                                      "Cache-Control": "private, no-cache"})
        if rest == ["zip"]:
            paths = q.get("path") or [""]
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w") as z:
                for rel in paths:
                    p = resolve(s, rel)
                    if os.path.isdir(p):
                        for dp, dns, fns in os.walk(p):
                            for fn in fns:
                                fp = os.path.join(dp, fn)
                                if os.path.islink(fp) and not os.path.realpath(fp).startswith(os.path.realpath(s.dir) + os.sep):
                                    continue
                                z.write(fp, os.path.relpath(fp, s.dir))
                    else:
                        z.write(p, rel)
            name = (os.path.basename(paths[0]) + ".zip") if len(paths) == 1 and paths[0] else f"work-{s.id}.zip"
            return self.send(200, buf.getvalue(), "application/zip", {"Content-Disposition": f'attachment; filename="{name}"'})
        return self.err(404, "no such call")

    def upload(self, s, rel):
        ctype = self.headers.get("Content-Type", "")
        data = self.body()
        msg = email.parser.BytesParser(policy=email.policy.default).parsebytes(
            b"Content-Type: " + ctype.encode() + b"\r\nMIME-Version: 1.0\r\n\r\n" + data)
        saved = []
        for part in msg.iter_parts():
            name = part.get_filename()
            if not name:
                continue
            target_rel = (rel + "/" + name) if rel else name
            p = resolve(s, target_rel, must_exist=False)
            os.makedirs(os.path.dirname(p), exist_ok=True)
            payload = part.get_payload(decode=True) or b""
            with open(p, "wb") as f:
                f.write(payload)
            saved.append({"path": target_rel, "size": len(payload)})
        time.sleep(0.3 / ARGS.speed)  # so the progress shows
        s.last = int(time.time() * 1000)
        self.send(201, {"files": saved})

    # ---- WebSocket ----
    def websocket(self, client, sid):
        key = self.headers.get("Sec-WebSocket-Key")
        if not key:
            return self.err(400, "not a websocket")
        accept = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        self.send_response(101)
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", accept)
        self.end_headers()
        sock = self.connection
        s = SESSIONS.get(sid)
        wlock = threading.Lock()

        def frame(op, payload):
            n = len(payload)
            hdr = bytes([0x80 | op]) + (bytes([n]) if n < 126 else bytes([126]) + struct.pack(">H", n) if n < 65536 else bytes([127]) + struct.pack(">Q", n))
            with wlock:
                sock.sendall(hdr + payload)

        def close(code, reason):
            try:
                frame(8, struct.pack(">H", code) + reason.encode())
            except OSError:
                pass

        if not s or s.owner != client:
            close(4404, "no such session")
            self.close_connection = True
            return
        q = s.subscribe()
        s.last = int(time.time() * 1000)
        done = threading.Event()
        conn_id = secrets.token_hex(6)
        OPEN_CONNS[conn_id] = {"client": client, "remote": self.client_address[0], "session": s.id, "connected": now_ms()}

        def reader():
            try:
                while not done.is_set():
                    h = recvn(sock, 2)
                    op, n = h[0] & 0x0F, h[1] & 0x7F
                    if n == 126:
                        n = struct.unpack(">H", recvn(sock, 2))[0]
                    elif n == 127:
                        n = struct.unpack(">Q", recvn(sock, 8))[0]
                    mask = recvn(sock, 4) if h[1] & 0x80 else b"\0\0\0\0"
                    data = bytes(b ^ mask[i % 4] for i, b in enumerate(recvn(sock, n)))
                    if op == 8:
                        break
                    if op == 9:
                        frame(10, data)
                        continue
                    if op != 1:
                        continue
                    try:
                        m = json.loads(data)
                    except ValueError:
                        frame(1, json.dumps({"type": "rejected", "code": "bad_message", "message": "not JSON"}).encode())
                        continue
                    t = m.get("type")
                    if t == "ping":
                        frame(1, b'{"type":"pong"}')
                    elif t == "interrupt":
                        if s.state != "idle":
                            s.interrupt.set()
                        else:
                            stop_background(s)
                    elif t == "prompt":
                        r = s.prompt(m.get("text", ""), client)
                        if r in ("usage_limit", "plan_limit"):
                            u = usage_json(client)
                            frame(1, json.dumps({"type": "rejected", "code": r, "message": usage_message(r, u), "usage": u}).encode())
                        elif r != "started":
                            frame(1, json.dumps({"type": "rejected", "code": r, "message": SLASH_MESSAGE if r == "slash_command" else MAINTENANCE_MESSAGE if r == "maintenance" else r}).encode())
            except (OSError, EOFError):
                pass
            done.set()
            q.put(False)

        threading.Thread(target=reader, daemon=True).start()
        try:
            while True:
                t = q.get()
                if t is None:
                    close(4410, "session deleted")
                    break
                if t is False:
                    break
                frame(1, t.encode())
        except OSError:
            pass
        finally:
            done.set()
            with LOCK:
                if q in s.listeners:
                    s.listeners.remove(q)
                rec = OPEN_CONNS.pop(conn_id, None)
                if rec:
                    t = now_ms()
                    RECORDED["connections"].append(dict(rec, disconnected=t, durationMs=t - rec["connected"]))
            self.close_connection = True


class SiteHandler(Handler):
    """The site port (the app's SiteRoutes.kt): sessions' /work by site key, for their owner only."""
    site_port = True

    def route(self, method):
        for k, v in SITE_HEADERS.items():
            self.extra.append((k, v))
        # Sites.frameAncestors: its own pages and the app's web UI on the same host.
        host = host_of(self.headers.get("Host"))
        fa = "frame-ancestors 'self'" + (f" https://{host}:{ARGS.port}" if host else "") + (f" http://{host}:{ARGS.port}" if host and not ARGS.tls_cert else "")
        self.extra.append(("Content-Security-Policy", fa))
        if method != "GET":
            return self.send(405, "Only GET here.", "text/plain", {"Allow": "GET"})
        raw = self.path.split("?", 1)
        path, query = raw[0], (raw[1] if len(raw) > 1 else None)
        if path == "/":
            return self.send(404, "Carapace serves your sessions' web pages here.", "text/plain")
        segs = path[1:].split("/")
        if not SITE_KEY_RE.match(segs[0]):
            return self.send(400, "Bad path.", "text/plain")
        if len(segs) == 1:
            return self.redirect(f"/{segs[0]}/" + (f"?{query}" if query else ""))
        rest = segs[1:]
        try:
            dec = [urllib.parse.unquote(x, errors="strict") for x in rest if x]
        except UnicodeDecodeError:
            return self.send(400, "Bad path.", "text/plain")
        if any("/" in x or "\0" in x for x in dec):
            return self.send(400, "Bad path.", "text/plain")
        rel, slash = "/".join(dec), rest[-1] == ""
        h = self.headers.get("X-Carapace-Token")
        ok = (h == ARGS.token) if h is not None else ARGS.token in self.cookie_values("carapace_token")
        client = (self.headers.get("X-Carapace-Client") if h is not None else None) or self.cookie_client()
        if not ok or not client:
            return self.send(401, "This browser isn't paired with Carapace, so it can't open this site.", "text/plain")
        s = next((x for x in SESSIONS.values() if x.site_key == segs[0] and not x.deleted), None)
        if not s or s.owner != client:
            return self.send(404, "No such site: its session has been deleted, or it belongs to another device.", "text/plain")
        try:
            if not slash and rel:
                p = resolve(s, rel)
                if os.path.isdir(p):
                    return self.redirect(f"{path}/" + (f"?{query}" if query else ""))
            else:
                p = resolve(s, (rel + "/" if rel else "") + "index.html")
            if os.path.isdir(p):
                return self.send(409, "Is a directory.", "text/plain")
            return self.send_file(p, {})
        except PathErr as e:
            return self.send(e.status, str(e), "text/plain")

    def redirect(self, location):
        self.send_response(302)
        self.send_header("Location", location)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def send_response(self, *a, **kw):
        super().send_response(*a, **kw)
        for k, v in self.extra:
            self.send_header(k, v)

    def setup(self):
        super().setup()
        self.extra = []

    def handle_one_request(self):
        self.extra = []
        super().handle_one_request()


def recvn(sock, n):
    b = b""
    while len(b) < n:
        chunk = sock.recv(n - len(b))
        if not chunk:
            raise EOFError
        b += chunk
    return b


def main():
    global ARGS
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8643)
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--speed", type=float, default=1.0, help="faster turns with > 1")
    ap.add_argument("--token", default="mock")
    ap.add_argument("--admin-token", default="mock-admin")
    ap.add_argument("--verbose", action="store_true")
    ap.add_argument("--flavor", choices=sorted(FLAVORS), default="carapace", help="the app whose branding the pages get")
    ap.add_argument("--oc-models", action="store_true", help="OpenCarapace's models and accounts (implies --flavor opencarapace); "
                    "without it the opencarapace flavor keeps the Claude catalog, for e2e.mjs's shared checks")
    ap.add_argument("--first-run", action="store_true", help="no Linux system, no Claude Code, not signed in")
    ap.add_argument("--tls-cert", help="serve HTTPS with this PEM certificate (and --tls-key)")
    ap.add_argument("--tls-key")
    ap.add_argument("--site-port", type=int, default=None, help="static sites; default --port + 1, 0: none")
    ARGS = ap.parse_args()
    if ARGS.oc_models:  # OpenCode's free models need no sign-in; the OpenRouter key isn't there yet
        ARGS.flavor = "opencarapace"
        ADMIN["signed_in"] = False
        CATALOG.update(source="claude", claudeVersion="2.6.7", claudeDefault="big-pickle", fetched=now_ms())
    if ARGS.flavor == "opencarapace":
        global MODEL_NAME
        MODEL_NAME = MODEL_NAME + "|" + OC.MODEL_NAMES
        OC.bind(sys.modules[__name__])
    if ARGS.site_port is None:
        ARGS.site_port = ARGS.port + 1
    if ARGS.first_run:
        SYSTEM["rootfs"].update(present=False, info=None)
        SYSTEM["rootfs"]["update"] = {"job": idle_job(), "nextAt": 0}
        BUILD["failOnce"] = True
        SYSTEM["claude"].update(installed=False, version=None)
        AUTO.update(result="skipped", message="no Linux system yet")
        ADMIN["signed_in"] = False
        SERVER["running"] = False  # the app opens with the server stopped; starting it starts the build
    srv = http.server.ThreadingHTTPServer((ARGS.host, ARGS.port), Handler)
    srv.daemon_threads = True
    servers = [srv]
    if ARGS.site_port:
        site = http.server.ThreadingHTTPServer((ARGS.host, ARGS.site_port), SiteHandler)
        site.daemon_threads = True
        servers.append(site)
    scheme = "http"
    if ARGS.tls_cert:
        import ssl
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(ARGS.tls_cert, ARGS.tls_key)
        for sv in servers:
            # Handshakes in the connection's thread (not in accept), so one stalled client can't block the rest.
            sv.socket = ctx.wrap_socket(sv.socket, server_side=True, do_handshake_on_connect=False)
            quiet = sv.handle_error
            # A browser checking the certificate before it's accepted ends the handshake: not a mock error.
            sv.handle_error = (lambda q: lambda req, addr: None if isinstance(sys.exc_info()[1], (ssl.SSLError, ConnectionError)) else q(req, addr))(quiet)
        with open(ARGS.tls_cert) as f:
            der = ssl.PEM_cert_to_DER_cert(f.read())
        TLS["fingerprint"] = ":".join(f"{b:02X}" for b in hashlib.sha256(der).digest())
        TLS["notAfter"] = int(ssl.cert_time_to_seconds(ssl._ssl._test_decode_cert(ARGS.tls_cert)["notAfter"]) * 1000)
        scheme = "https"
    print(f"carapace mock on {scheme}://{ARGS.host}:{ARGS.port}/pair?token={ARGS.token}  (files in {ROOT}); "
          f"admin page: {scheme}://{ARGS.host}:{ARGS.port}/mock/admin", flush=True)
    for sv in servers[1:]:
        threading.Thread(target=sv.serve_forever, daemon=True).start()
    try:
        srv.serve_forever()
    finally:
        shutil.rmtree(ROOT, ignore_errors=True)


if __name__ == "__main__":
    main()
