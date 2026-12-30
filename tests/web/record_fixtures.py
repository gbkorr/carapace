"""Records real WebSocket event sequences from the phone into tests/web/fixtures/ for the mock
server (stdlib only; reuses the device test's HTTP/WebSocket client).

    adb forward tcp:8642 tcp:8642
    CARAPACE_URL=http://127.0.0.1:8642 CARAPACE_TOKEN=$(adb shell run-as io.github.gbkorr.carapace cat files/host/api-token) \
        python3 -I tests/web/record_fixtures.py

Real turns (tiny prompts, a few cents). Every frame is saved with its arrival time (ms since the
turn's prompt was sent); anything shaped like an Anthropic token is redacted. The session is
deleted at the end.
"""
import json
import os
import re
import sys
import time

here = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(here, "..", "device"))
import session_api_test as t  # noqa: E402

OUT = os.path.join(here, "fixtures")
SECRET = re.compile(r"sk-ant-[A-Za-z0-9_-]*")


def save(name, frames):
    with open(os.path.join(OUT, name + ".jsonl"), "w") as f:
        for ms, m in frames:
            f.write(SECRET.sub("[redacted]", json.dumps({"ms": ms, "msg": m})) + "\n")
    print(f"saved {name}: {len(frames)} frames")


def record(ws, text, interrupt_when=None, timeout=180):
    start = time.time()
    frames = []
    ws.send({"type": "prompt", "text": text})
    sent_interrupt = False
    while time.time() - start < timeout:
        m = ws.recv(timeout=timeout)
        if m is None:
            break
        frames.append((int((time.time() - start) * 1000), m))
        if interrupt_when and not sent_interrupt and interrupt_when(m):
            time.sleep(1.5)
            ws.send({"type": "interrupt"})
            sent_interrupt = True
        if m.get("type") == "status" and m.get("status") == "idle":
            t.spend += (m.get("turnStats") or {}).get("costUsd") or 0
            break
    return frames


def main():
    sid = t.new_session()
    ws = t.WS(f"/api/sessions/{sid}/ws")
    hello = ws.recv()
    save("hello", [(0, hello)])
    try:
        save("turn-tools", record(ws, "Create hello.py that prints 'hi from carapace', run it with Bash, "
                                      "then answer with one short sentence."))
        save("turn-edit", record(ws, "Use the Edit tool to change the printed text in hello.py to "
                                     "'hello, crab'. Then reply with just: ok"))

        def tool_started(m):
            ev = m.get("event") or {}
            return m.get("type") == "claude" and ev.get("type") == "assistant" and any(
                c.get("type") == "tool_use" for c in ev["message"]["content"])
        save("turn-interrupt", record(ws, "Run the shell command `sleep 60` with Bash, then reply: done",
                                      interrupt_when=tool_started))
        # Reconnect: the replay of the last turn.
        ws.close()
        ws = t.WS(f"/api/sessions/{sid}/ws")
        frames = []
        h = ws.recv()
        frames.append((0, h))
        for _ in range(h.get("replay", 0)):
            frames.append((0, ws.recv()))
        save("reconnect", frames)
        # Deletion as the socket sees it.
        t.http("DELETE", f"/api/sessions/{sid}")
        frames = []
        try:
            while True:
                m = ws.recv(timeout=10)
                if m is None:
                    break
                frames.append((0, m))
        except EOFError:
            frames.append((0, {"_close": ws.closed}))
        save("deleted", frames)
    finally:
        ws.close()
        t.http("DELETE", f"/api/sessions/{sid}")
    print(f"spend ${t.spend:.4f}")


if __name__ == "__main__":
    main()
