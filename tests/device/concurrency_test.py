"""Device test of execution slots, background jobs and the memory guard (run by
concurrency-test.sh; stdlib only). Real turns on Haiku at low effort (about $0.05–0.15) running
synthetic numpy jobs (tests/device/job.py, uploaded into each session).

Environment: as session_api_test.py (CARAPACE_URL, CARAPACE_TOKEN, CARAPACE_ADMIN_TOKEN, CARAPACE_PKG).
Phases: the defaults and automatic limits; 3 sessions × a 300 MB job with 2 slots (they
serialise, someone waits, the app survives); a background job (run_in_background, then nohup …&)
holds a slot while it runs; hooks fire for a sub-agent's Bash and for Monitor; the guard pauses and
resumes a session (forced levels, "turns" strategy so two sessions are active); the guard kills a
command (forced kill level) and Claude is told why. Settings are restored at the end; the sessions
it made are deleted.
"""
import json
import os
import re
import subprocess
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import session_api_test as T  # noqa: E402  (its helpers: http, WS, check, redact)

check, http = T.check, T.http
PKG = T.PKG
HERE = os.path.dirname(os.path.abspath(__file__))
JOB = open(os.path.join(HERE, "job.py"), "rb").read()
MADE = []
spend = 0.0


def status():
    return http("GET", "/api/admin/status").json()


def conc():
    return status()["concurrency"]


def app_pid():
    """The app's process. Not `pidof`: a child the app forks (proot, a command) carries the app's
    name until it execs, and `pidof` then lists both; the app is the one whose parent isn't one of them."""
    ps = subprocess.run(["adb", "shell", "ps", "-A", "-o", "PID,PPID,NAME"], capture_output=True, text=True).stdout.split("\n")
    procs = [l.split() for l in ps if l.split()[-1:] == [PKG]]
    pids = {p[0] for p in procs}
    return " ".join(p[0] for p in procs if p[1] not in pids)


def device_time():
    """The phone's clock, for `logcat -T` (what the app logged since)."""
    return subprocess.run(["adb", "shell", "date '+%m-%d %H:%M:%S.000'"], capture_output=True, text=True).stdout.strip()


def guard_since(mark):
    """The memory guard's log lines since [mark] (device_time())."""
    out = subprocess.run(["adb", "logcat", "-d", "-s", "carapace:I", "-T", mark], capture_output=True, text=True).stdout
    return [T.redact(l.split(": ", 1)[-1]) for l in out.splitlines() if "guard: " in l]


SKIPPED = []


def check_or_pressure(name, ok, detail, pressure):
    """A check the memory guard can legitimately defeat when the phone is short of memory (other apps
    open: a browser with tabs takes ~450 MB of the BLU's 3.6 GB). Failed with the guard's own lines
    explaining it ([pressure]): reported as skipped, not failed; failed without them: a failure."""
    if ok or not pressure:
        return check(name, ok, detail)
    SKIPPED.append(name)
    print(f"SKIP  {name}  (memory pressure, the guard: {'; '.join(pressure[:2])}; {detail})", flush=True)
    return False


def logcat():
    return T.redact(subprocess.run(["adb", "logcat", "-d", "-s", "carapace:I"], capture_output=True, text=True).stdout)


def settings(patch):
    r = http("PUT", "/api/admin/settings", patch)
    assert r.status == 200, (r.status, r.body)
    return r.json()


class Session:
    """A session on Haiku/low with job.py in /work; its socket's events collected on a thread."""

    def __init__(self):
        r = http("POST", "/api/sessions", {"model": "haiku", "effort": "low"})
        self.id = r.json()["id"]
        MADE.append(self.id)
        up = T.upload(self.id, "", [("job.py", JOB)])
        assert up.status in (200, 201), up.status
        self.ws = T.WS(f"/api/sessions/{self.id}/ws")
        self.events = []
        self.turns_done = 0
        self.lock = threading.Lock()
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()

    def _read(self):
        global spend
        while True:
            try:
                m = self.ws.recv(timeout=600)
            except (EOFError, OSError):
                return
            if m is None:
                continue
            with self.lock:
                self.events.append(m)
                if m.get("type") == "status" and m.get("status") == "idle":
                    self.turns_done += 1
                    spend += ((m.get("turnStats") or {}).get("costUsd") or 0)

    def prompt(self, text):
        self.ws.send({"type": "prompt", "text": text})

    def wait_turns(self, n, timeout=300):
        end = time.time() + timeout
        while time.time() < end:
            with self.lock:
                if self.turns_done >= n:
                    return True
            time.sleep(0.5)
        return False

    def of(self, typ, **kw):
        with self.lock:
            return [m for m in self.events if m.get("type") == typ and all(m.get(k) == v for k, v in kw.items())]

    def reply(self):
        """The last result's text."""
        with self.lock:
            rs = [m["event"] for m in self.events if m.get("type") == "claude" and m["event"].get("type") == "result"]
        return (rs[-1].get("result") or "") if rs else ""

    def file(self, name):
        r = http("GET", f"/api/sessions/{self.id}/file?path={T.q(name)}")
        return r.body.decode(errors="replace") if r.status == 200 else ""

    def times(self):
        """(start, end) pairs from /work/t (job.py's lines)."""
        starts, ends = [], []
        for line in self.file("t").splitlines():
            k, _, v = line.partition(" ")
            (starts if k == "start" else ends if k == "end" else []).append(float(v))
        return list(zip(starts, ends)), len(starts), len(ends)

    def delete(self):
        try:
            self.ws.close(reader=self.reader)  # the reader thread gone before the DELETE's connection
        except OSError:
            pass
        http("DELETE", f"/api/sessions/{self.id}")


def run_job_prompt(mb, hold, extra=""):
    return (f"Use the Bash tool to run exactly this command, once, with a 600000 ms timeout: python3 /work/job.py {mb} {hold}\n"
            f"Then reply with just its last line of output.{extra}")


def max_overlap(intervals):
    pts = sorted([(s, 1) for s, _ in intervals] + [(e, -1) for _, e in intervals], key=lambda p: (p[0], p[1]))
    cur = best = 0
    for _, d in pts:
        cur += d
        best = max(best, cur)
    return best


def poll_status(stop, seen):
    while not stop.is_set():
        try:
            c = conc()
            seen["maxUsed"] = max(seen.get("maxUsed", 0), c["exec"]["used"])
            seen["maxHolders"] = max(seen.get("maxHolders", 0), len(c["exec"]["holders"]))
            seen["waiting"] = seen.get("waiting", 0) or len(c["exec"]["waiting"])
            seen.setdefault("bg", set()).update(c["exec"]["background"])
        except Exception:
            pass
        time.sleep(0.7)


# ---- phases ---------------------------------------------------------------------------------

def defaults():
    st = http("GET", "/api/admin/settings").json()
    check("defaults: exec strategy, guard on, automatic slots and turns",
          st["concurrencyStrategy"] == "exec" and st["memoryGuard"] is True and st["maxConcurrentExec"] == "auto"
          and st["maxConcurrentTurns"] == "auto", json.dumps({k: st[k] for k in ("concurrencyStrategy", "memoryGuard", "maxConcurrentExec", "maxConcurrentTurns")}))
    c = conc()
    p = c["phone"]
    check("automatic limits on this phone: 2 slots, 8 turns (the BLU)", c["exec"]["max"] == 2 and c["exec"]["autoValue"] == 2
          and c["turns"]["max"] == 8, json.dumps({"phone": p, "exec": c["exec"]["max"], "turns": c["turns"]["max"]}))
    check("guard running: a level above lmkd's floor", c["guard"]["on"] and isinstance(c["guard"]["levelMb"], int) and c["guard"]["floorMb"] == p["floorMb"],
          f"level {c['guard']['levelMb']} MiB, floor {c['guard']['floorMb']} MiB")


def serialise(pid0):
    mark = device_time()
    ss = [Session() for _ in range(3)]
    stop, seen = threading.Event(), {}
    th = threading.Thread(target=poll_status, args=(stop, seen), daemon=True)
    th.start()
    for s in ss:
        s.prompt(run_job_prompt(300, 12))
    done = all(s.wait_turns(1, 400) for s in ss)
    stop.set(); th.join()
    ivs, ends = [], 0
    for s in ss:
        iv, n_s, n_e = s.times()
        ivs += iv
        ends += n_e
    # The guard killing one of these jobs (memory short because of other apps) is the guard working.
    killed = [l for l in guard_since(mark) if l.startswith("guard: killed") and any(f" in {s.id}:" in l for s in ss)]
    check_or_pressure("3 × 300 MB jobs with 2 slots: all finished", done and ends == 3, f"{ends} ends; replies {[s.reply()[:30] for s in ss]}", killed)
    check("…at most 2 ran at once", ivs and max_overlap(ivs) <= 2, f"overlap {max_overlap(ivs) if ivs else '?'}; intervals {[(round(a % 1000, 1), round(b % 1000, 1)) for a, b in ivs]}")
    waits = [m for s in ss for m in s.of("exec", state="waiting")]
    runs = [m for s in ss for m in s.of("exec", state="running")]
    check("…a session waited for a slot (exec waiting with a position, then running)",
          waits and all(isinstance(m.get("position"), int) and m["position"] >= 1 for m in waits) and runs,
          f"{len(waits)} waiting, {len(runs)} running events; positions {[m.get('position') for m in waits]}")
    check("…the status never showed more than 2 slots in use", seen.get("maxUsed", 0) <= 2 and seen.get("maxHolders", 0) <= 2, json.dumps({k: v for k, v in seen.items() if k != "bg"}))
    check("…the app survived (same pid)", app_pid() == pid0, f"{pid0} → {app_pid()}")
    after = conc()["exec"]
    check("…every slot released after the turns", after["used"] == 0 and not after["holders"] and not after["waiting"], json.dumps(after))
    for s in ss:
        s.delete()


def background(pid0):
    b = Session()
    b.prompt("Use the Bash tool with run_in_background set to true to run exactly this command: python3 /work/job.py 250 30\n"
             "Don't wait for it. Reply with just: started")
    ok = b.wait_turns(1, 200)
    got = False
    end = time.time() + 25
    while time.time() < end and not got:
        got = b.id in conc()["exec"]["background"]
        time.sleep(0.5)
    _, n_s, _ = b.times()
    c = conc()["exec"]
    check("run_in_background: the job holds a slot while it runs (status: background, 1 used)", ok and got and n_s >= 1
          and c["used"] == 1 and not c["holders"], f"turn {ok}, bg {got}, starts {n_s}, {json.dumps(c)}")
    # Another session's command meanwhile: both slots in use (the background job + it). Memory
    # doesn't hold it back: it's the only command in the foreground.
    f = Session()
    stop, seen = threading.Event(), {}
    th = threading.Thread(target=poll_status, args=(stop, seen), daemon=True)
    th.start()
    f.prompt(run_job_prompt(80, 6))
    f.wait_turns(1, 200)
    stop.set(); th.join()
    check("…another session's command ran alongside it (2 slots in use)", seen.get("maxUsed", 0) == 2, json.dumps({k: (sorted(v) if isinstance(v, set) else v) for k, v in seen.items()}))
    # The job ends: the slot goes back.
    end = time.time() + 60
    while time.time() < end and b.times()[2] < 1:
        time.sleep(1)
    time.sleep(4)
    check("…and is given back when the job ends", b.times()[2] >= 1 and b.id not in conc()["exec"]["background"], f"ends {b.times()[2]}")
    # nohup … & from an ordinary (foreground) Bash call: found by the process scan.
    mark = device_time()
    b.prompt("Use the Bash tool (not in the background) to run exactly this command: nohup python3 /work/job.py 250 25 > /dev/null 2>&1 &\n"
             "Reply with just: started")
    ok2 = b.wait_turns(2, 200)
    got2 = False
    end = time.time() + 25
    while time.time() < end and not got2:
        got2 = b.id in conc()["exec"]["background"]
        time.sleep(0.5)
    # Short of memory, the guard may end the session's idle Claude Code (and with it the job) before
    # two scans have seen the job.
    ended = [l for l in guard_since(mark) if l.startswith("guard: ended") or (l.startswith("guard: killed") and f" in {b.id}:" in l)]
    check_or_pressure("nohup … &: the detached job holds a slot too (found by the process scan)", ok2 and got2, f"turn {ok2}, bg {got2}", ended)
    check("…the app survived", app_pid() == pid0)
    b.delete(); f.delete()
    time.sleep(2)
    check("deleting the session frees its background slot", b.id not in conc()["exec"]["background"] and conc()["exec"]["used"] == 0, json.dumps(conc()["exec"]))


def hook_coverage():
    h = Session()
    h.prompt("Do these two steps, then reply with just: done\n"
             "1. Use the Task tool (subagent_type general-purpose) with the prompt: \"Run `echo sub-ok` with the Bash tool and reply with its output.\"\n"
             "2. Use the Monitor tool to run the command `echo mon-ok`.")
    ok = h.wait_turns(1, 300)
    time.sleep(1)
    lines = [l for l in logcat().splitlines() if f"gate {h.id} /pre" in l]
    tools = [re.sub(r".* /pre (.*?) \d+ ms .*", r"\1", l) for l in lines]
    used = [m["event"] for m in h.events if m.get("type") == "claude" and m["event"].get("type") == "assistant"]
    names = [b.get("name") for e in used for b in (e.get("message", {}).get("content") or []) if b.get("type") == "tool_use"]
    check("hooks: a sub-agent's Bash call goes through the gate", ok and any(t.startswith("Bash") and "sub-agent" in t for t in tools),
          f"gate saw {tools}; main agent used {names}")
    check("hooks: Monitor goes through the gate", any(t.startswith("Monitor") for t in tools), f"gate saw {tools}")
    h.delete()


def guard_pause(pid0):
    settings({"concurrencyStrategy": "turns", "guardFreezeMb": 5000, "guardThawMb": 6000})
    try:
        ss = [Session() for _ in range(2)]
        for s in ss:
            s.prompt(run_job_prompt(200, 10))
        done = all(s.wait_turns(1, 400) for s in ss)
        frozen = [m for s in ss for m in s.of("memory", state="frozen")]
        thawed = [m for s in ss for m in s.of("memory", state="thawed")]
        ends = sum(s.times()[2] for s in ss)
        check("guard (forced levels): a session paused (memory frozen) and resumed (thawed, pausedMs)",
              frozen and thawed and all(isinstance(m.get("pausedMs"), int) for m in thawed),
              f"{len(frozen)} frozen, {len(thawed)} thawed; reasons {[m.get('reason') for m in frozen + thawed][:4]}; paused {[m.get('pausedMs') for m in thawed]}")
        both = any(s1.of("memory", state="frozen") and s2.of("memory", state="frozen") for s1 in ss for s2 in ss if s1 is not s2)
        # Never both at once: each freeze came while the other ran (the last active session is never frozen).
        check("…both jobs finished; never both paused at once", done and ends == 2 and conc()["guard"]["frozen"] == [],
              f"done {done}, ends {ends}, frozen now {conc()['guard']['frozen']}, both ever frozen {both}")
        check("…the app survived", app_pid() == pid0)
        for s in ss:
            s.delete()
    finally:
        settings({"concurrencyStrategy": "exec", "guardFreezeMb": 150, "guardThawMb": 400})


def guard_kill(pid0):
    k = Session()
    k.prompt(run_job_prompt(250, 40, " If the command fails, reply instead with one sentence saying why, using what you were told."))
    end = time.time() + 120
    while time.time() < end and k.times()[1] < 1:
        time.sleep(0.5)
    time.sleep(3)  # allocated
    try:
        settings({"guardKillMb": 5000})
        end = time.time() + 15
        while time.time() < end and not k.of("memory", state="killed"):
            time.sleep(0.1)
    finally:
        settings({"guardKillMb": -100})
    killed = k.of("memory", state="killed")
    ok = k.wait_turns(1, 200)
    m = killed[0] if killed else {}
    check("guard (forced kill level): the job was killed (memory killed: process, size, the note)",
          m.get("process") == "python3" and (m.get("rssMb") or 0) >= 200 and "run out of memory" in (m.get("message") or ""),
          json.dumps({x: m.get(x) for x in ("process", "rssMb", "reason")}))
    check("…Claude was told why (its reply mentions memory)", ok and re.search(r"memory", k.reply(), re.I), k.reply()[:200])
    check("…the app survived", app_pid() == pid0)
    k.delete()


def main():
    global spend
    original = http("GET", "/api/admin/settings").json()
    pid0 = app_pid()
    try:
        defaults()
        serialise(pid0)
        background(pid0)
        hook_coverage()
        guard_pause(pid0)
        guard_kill(pid0)
        lk = [l for l in subprocess.run(["adb", "logcat", "-d", "-b", "main,system,events"], capture_output=True, text=True).stdout.splitlines()
              if "lowmemorykiller" in l and PKG in l and "Kill" in l]
        check("lmkd never killed the app", not lk, "; ".join(lk[:3]))
    finally:
        http("PUT", "/api/admin/settings", {k: original[k] for k in original})
        for sid in MADE:
            http("DELETE", f"/api/sessions/{sid}")
    passed = sum(1 for _, ok in T.results if ok)
    skipped = f" ({len(SKIPPED)} skipped: memory pressure)" if SKIPPED else ""
    print(f"\n{passed}/{len(T.results)} checks passed{skipped}; Claude spend in this run: ${spend:.4f}")
    sys.exit(0 if passed == len(T.results) else 1)


if __name__ == "__main__":
    main()
