"""Device test of the rootfs contents (run by rootfs-test.sh; stdlib only).

Environment: as session_api_test.py (CARAPACE_URL, CARAPACE_TOKEN, CARAPACE_ADMIN_TOKEN, CARAPACE_PKG).
In one new session, as uid 1000 through /debug/exec (debug builds), with the environment the
agent gives its tools (Claude Code's pinned `--settings` env): HTTPS downloads (npm, pip, Node's
fetch, Python's urllib, curl, wget, git), matplotlib renders a PNG
with text, pandas, pillow, pdftotext, gcc, pip builds a C extension from source, an npm package
with a native addon builds (node-gyp), `git commit` with the image's identity, the managed
CLAUDE.md, headless Chromium (screenshot, --dump-dom, the `chromium` wrapper (the headless shell)) of a page
served by `python3 -m http.server` in the same session, Puppeteer-core, Playwright (Node and
Python) with the system Chromium, `/usr` read-only. Then one real turn (Haiku, low effort):
Claude makes a page and checks it with a headless screenshot. Network: pip and npm downloads.
A browser left running counts as a background job (a short Haiku turn). --no-turn skips both
turns; --only=a,b runs only those check groups (basics network python build chromium puppeteer
playwright more accounting turn; more: pandoc, ffmpeg, Go, Rust, Java, the full browser,
LibreOffice's docx -> pdf again and again). Chromium's output has no
D-Bus/udev/GPU noise.

OpenCarapace (CARAPACE_FLAVOR=opencarapace): the same checks with OpenCode's files
(/etc/opencode/opencode.json and AGENTS.md, the read-only config dir, Puppeteer's variables from
the sandbox, OpenCode's git identity) and its default free model (OC_MODEL, default big-pickle):
nothing is spent.
"""
import json
import os
import re
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import session_api_test as T  # noqa: E402  (its helpers: http, WS, check, upload, debug_exec)

check, http = T.check, T.http
HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "rootfs")
ARGS = sys.argv[1:]
ONLY = next((a.split("=", 1)[1].split(",") for a in ARGS if a.startswith("--only=")), None)
MADE = []
PORT = 8765
OC = os.environ.get("CARAPACE_FLAVOR") == "opencarapace"
# A new session's model: Haiku at low effort, or OpenCode's free default.
SESSION = {"model": os.environ.get("OC_MODEL", "big-pickle")} if OC else {"model": "haiku", "effort": "low"}


def sh(sid, cmd, timeout=300):
    """Runs a bash command in the session, with the environment the agent gives its tools (Claude
    Code's pinned `--settings` env); returns (output, exit code or None on timeout)."""
    out = T.debug_exec(sid, cmd, timeout, tool_env=True)
    m = re.search(r"\[exit (\d+)\]\s*$", out)
    return out, (int(m.group(1)) if m else None)


def tail(s, n=600):
    s = T.redact(s.strip())
    return s if len(s) <= n else "…" + s[-n:]


def upload_assets(sid):
    files = []
    for root, _, names in os.walk(ASSETS):
        for n in names:
            p = os.path.join(root, n)
            files.append((os.path.relpath(p, ASSETS), open(p, "rb").read()))
    r = T.upload(sid, "t", files)
    return r.status == 201


# A server in the background for the browser checks, in the same shell as the command (the debug
# shell's processes end with it). Served from /work/t/page on the session's own loopback.
SERVE = (f"cd /work/t/page && (python3 -m http.server {PORT} --bind 127.0.0.1 >/tmp/http.log 2>&1 &) && "
         f"for i in $(seq 50); do curl -sf -o /dev/null http://127.0.0.1:{PORT}/ && break; sleep 0.2; done; cd /work/t; ")
URL = f"http://127.0.0.1:{PORT}/index.html"


def png_check(sid, path, want_red=True):
    """The PNG exists, and (want_red) the page's red box is in its top-left corner."""
    out, code = sh(sid, f"""python3 - <<'EOF'
from PIL import Image
im = Image.open("{path}").convert("RGB")
print("size", im.size, "px", im.getpixel((50, 50)))
EOF""", 60)
    m = re.search(r"px \((\d+), (\d+), (\d+)\)", out)
    ok = code == 0 and m is not None
    if ok and want_red:
        r, g, b = map(int, m.groups())
        ok = r > 180 and g < 60 and b < 60
    return ok, out


def run(sid):
    def group(name):
        return ONLY is None or name in ONLY

    check("assets uploaded", upload_assets(sid))

    if group("basics"):
        tools = "jq sqlite3 file tree zip wget bc patch xxd pdftotext pdftoppm magick gcc g++ make chromium chromium-headless google-chrome".split()
        out, code = sh(sid, "id -u; cat /etc/carapace-rootfs.json; echo; python3 --version; node --version; "
                            "gcc --version | head -1; git --version; chromium --version; command -v " + " ".join(tools))
        check("session runs as uid 1000", out.splitlines()[0].strip() == "1000", tail(out, 200))
        found = [l for l in out.splitlines() if l.startswith("/usr/")]
        check(f"tools on PATH ({', '.join(tools)})", len(found) == len(tools), tail(out))
        if OC:
            # OpenCode has no managed env: the sandbox sets Puppeteer's variables (OpenCodeBackend.sandbox).
            out, code = sh(sid, "printenv PUPPETEER_EXECUTABLE_PATH PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD; echo cfg=$OPENCODE_CONFIG_DIR; "
                                "python3 -c 'import json; c=json.load(open(\"/etc/opencode/opencode.json\")); print(\"update\", c.get(\"update\"), \"share\", c.get(\"share\"))'; "
                                "touch \"$OPENCODE_CONFIG_DIR/x\" 2>&1; echo rc=$?; test -s /etc/opencode/AGENTS.md && echo agents-ok")
            check("the sandbox points Puppeteer/Playwright at the system Chromium; OpenCode's config: updates and sharing off, its config dir read-only",
                  "/usr/local/bin/chromium\n1\n" in out and "cfg=/usr/local/lib/carapace/opencode-config" in out
                  and "share disabled" in out and "rc=1" in out and "agents-ok" in out, tail(out))
        else:
            out, code = sh(sid, "cat /etc/claude-code/managed-settings.json")
            try:
                env = json.loads(out.rsplit("[exit", 1)[0])["env"]
            except (ValueError, KeyError):
                env = {}
            check("managed settings point Puppeteer/Playwright at the system Chromium",
                  env.get("PUPPETEER_EXECUTABLE_PATH") == "/usr/local/bin/chromium" and env.get("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD") == "1"
                  and env.get("DISABLE_AUTOUPDATER") == "1", tail(out))
        out, code = sh(sid, "touch /usr/carapace-test 2>&1; echo rc=$?; touch /etc/carapace-test 2>&1; echo rc=$?")
        check("/usr and /etc stay read-only", out.count("rc=1") == 2 and "Read-only" in out, tail(out, 300))
        md = "/etc/opencode/AGENTS.md" if OC else "/etc/claude-code/CLAUDE.md"
        out, code = sh(sid, f"test -s {md} && grep -c 'soffice --headless' {md}")
        check(f"managed {os.path.basename(md)} in the image (with the LibreOffice line)", code == 0, tail(out, 250))

    if group("network"):
        # Real downloads with the tools' environment, so a CA store they can't use shows here (an
        # empty SSL_CERT_FILE and SSL_CERT_DIR together leave OpenSSL with no CAs: npm and urllib fail).
        out, code = sh(sid, "printenv SSL_CERT_FILE SSL_CERT_DIR; echo extra=[$NODE_EXTRA_CA_CERTS] proxy=[$HTTPS_PROXY]")
        want = "" if OC else "/etc/ssl/certs/ca-certificates.crt\n/etc/ssl/certs\n"
        check("the tools' CA variables: the system's store (Carapace), unset (OpenCarapace)",
              out.startswith(want + "extra=[] proxy=[]"), tail(out, 200))
        out, code = sh(sid, "timeout 120 npm view --no-update-notifier is-number version 2>&1 | tail -2; "
                            "mkdir -p /tmp/netnpm && cd /tmp/netnpm && echo '{\"name\":\"n\",\"version\":\"1.0.0\"}' > package.json && "
                            "timeout 180 npm install --no-audit --no-fund is-number 2>&1 | tail -2; node -p '\"npm-ok \" + require(\"is-number\")(7)'", 400)
        check("npm view and npm install from the registry (HTTPS)", re.search(r"^\d+\.\d+\.\d+$", out, re.M) and "npm-ok true" in out, tail(out))
        out, code = sh(sid, "timeout 60 node -e 'fetch(\"https://registry.npmjs.org/is-number\").then(r => console.log(\"fetch\", r.status), "
                            "e => console.log(\"fetch-err\", e.cause && e.cause.code))'; "
                            "timeout 60 python3 -c 'import urllib.request; print(\"urllib\", urllib.request.urlopen(\"https://pypi.org/simple/six/\").status)' 2>&1 | tail -1", 200)
        check("Node's fetch and Python's urllib verify HTTPS", "fetch 200" in out and "urllib 200" in out, tail(out))
        out, code = sh(sid, "rm -rf /tmp/netvenv && python3 -m venv /tmp/netvenv && timeout 240 /tmp/netvenv/bin/pip install -q --disable-pip-version-check six 2>&1 | tail -2; "
                            "/tmp/netvenv/bin/python -c 'import six; print(\"pip-ok\", six.__version__)'", 400)
        check("pip install from PyPI into a venv", "pip-ok " in out, tail(out))
        out, code = sh(sid, "echo curl $(curl -sS -m 60 -o /dev/null -w '%{http_code}' https://pypi.org/simple/six/ 2>&1); "
                            "timeout 60 wget -q -T 50 -O /dev/null https://pypi.org/simple/six/; echo wget rc=$?; "
                            "timeout 90 git ls-remote https://github.com/git/git HEAD 2>&1 | grep -c HEAD | sed 's/^/git-heads /'", 300)
        check("curl, wget and git ls-remote over HTTPS", "curl 200" in out and "wget rc=0" in out and "git-heads 1" in out, tail(out))

    if group("python"):
        out, code = sh(sid, "cd /work/t && python3 plot.py 2>&1")
        check("matplotlib renders a PNG with text (fonts found, no warnings), pandas, pillow", code == 0 and out.count("OK ") == 3, tail(out))
        out, code = sh(sid, "pdftotext /work/t/plot.pdf - | head -5; pdftoppm -png -r 30 -f 1 -l 1 /work/t/plot.pdf /work/t/page1 && ls /work/t/page1*")
        check("poppler: pdftotext reads matplotlib's PDF, pdftoppm renders it", code == 0 and "Hello Carapace plot" in out, tail(out))
        out, code = sh(sid, "magick -size 40x20 xc:red /work/t/im.png && magick identify /work/t/im.png")
        check("ImageMagick makes and reads an image", code == 0 and "40x20" in out, tail(out))

    if group("build"):
        out, code = sh(sid, "cd /tmp && cat > h.c <<'C'\n#include <stdio.h>\nint main(void) { printf(\"gcc-ok %d\\n\", 6 * 7); return 0; }\nC\n"
                            "cat > h.cc <<'C'\n#include <iostream>\nint main() { std::cout << \"g++-ok\" << std::endl; }\nC\n"
                            "gcc -O2 -o h h.c && ./h && g++ -o hh h.cc && ./hh")
        check("gcc and g++ compile and run", "gcc-ok 42" in out and "g++-ok" in out, tail(out))
        out, code = sh(sid, "cd /work && python3 -m venv --system-site-packages venv && venv/bin/pip install -q ./t/cext 2>&1 | tail -5; "
                            "venv/bin/python -c 'import carapacehello, numpy, matplotlib; print(\"cext\", carapacehello.answer())'", 600)
        check("pip builds a C extension from source in a venv (system packages visible)", "cext 42" in out, tail(out))
        out, code = sh(sid, "mkdir -p /work/napi-app && cd /work/napi-app && echo '{\"name\":\"napi-app\",\"version\":\"1.0.0\"}' > package.json && "
                            "npm install --no-audit --no-fund ../t/napi 2>&1 | tail -5; "
                            "node -e 'console.log(\"napi\", require(\"carapace-napi-hello\").answer())'", 600)
        check("npm builds a native addon (node-gyp, Debian's Node headers)", "napi 42" in out, tail(out))
        out, code = sh(sid, "cd /work && mkdir -p repo && cd repo && git init -q && echo hi > a && git add a && "
                            "git commit -qm first && git log -1 --format='%an <%ae>' && git branch --show-current")
        ident = "OpenCode <opencode@opencarapace.local>" if OC else "Claude <claude@carapace.local>"
        check("git commit works with the image's identity", ident in out and "main" in out, tail(out))

    if group("chromium"):
        out, code = sh(sid, SERVE + f"curl -s {URL} | head -c 60; echo; "
                            f"chromium --headless --screenshot=/work/t/shot.png --window-size=800,600 {URL} 2>&1 | tail -3", 300)
        ok, pout = png_check(sid, "/work/t/shot.png")
        check("chromium --headless --screenshot of a page served in the same session", ok, tail(out + pout))
        out, code = sh(sid, SERVE + f"chromium --headless --dump-dom {URL} 2>/dev/null | grep -o 'made by js [0-9]*'", 300)
        check("chromium --dump-dom runs the page's JavaScript", "made by js 42" in out, tail(out))
        out, code = sh(sid, SERVE + f"chromium-headless --screenshot=/work/t/shot2.png {URL} 2>&1 | tail -3; "
                            f"chromium --screenshot=/work/t/shot3.png {URL} 2>&1 | tail -3", 300)
        ok2, p2 = png_check(sid, "/work/t/shot2.png")
        ok3, p3 = png_check(sid, "/work/t/shot3.png")
        check("chromium-headless, and `chromium` without --headless, screenshot too", ok2 and ok3, tail(out + p2 + p3))
        # No D-Bus/udev/GPU noise (D-Bus errors were seen), but the page's console messages stay.
        out, code = sh(sid, SERVE + f"chromium --screenshot=/work/t/shot4.png --window-size=800,600 {URL} 2>&1", 300)
        ok4, p4 = png_check(sid, "/work/t/shot4.png")
        noise = [l for l in out.splitlines() if re.search(r"dbus|udev|vaapi|InitializeSandbox", l, re.I)]
        check("chromium's output: the page's console, no D-Bus/udev/GPU noise", ok4 and not noise and "page-console-ok" in out,
              tail("\n".join(noise) or out + p4))

    if group("puppeteer"):
        out, code = sh(sid, "mkdir -p /work/pp && cd /work/pp && npm init -y >/dev/null && "
                            "npm install --no-audit --no-fund puppeteer-core 2>&1 | tail -3; " + SERVE + f"cd /work/pp && cp ../t/pptr.js . && node pptr.js {URL} 2>&1 | tail -5", 900)
        ok, pout = png_check(sid, "/work/t/pptr.png")
        check("Puppeteer-core with the system Chromium (PUPPETEER_EXECUTABLE_PATH)", "OK puppeteer" in out and "made by js 42" in out and "page-console-ok" in out and ok, tail(out + pout))

    if group("playwright"):
        out, code = sh(sid, "mkdir -p /work/pw && cd /work/pw && npm init -y >/dev/null && "
                            "npm install --no-audit --no-fund playwright-core 2>&1 | tail -3; " + SERVE + f"cd /work/pw && cp ../t/pw.js . && node pw.js {URL} 2>&1 | tail -5", 900)
        ok, pout = png_check(sid, "/work/t/pw-node.png")
        check("Playwright (Node, playwright-core) with executablePath /usr/local/bin/chromium", "OK playwright-node" in out and "made by js 42" in out and ok, tail(out + pout))
        out, code = sh(sid, "cd /work && { test -x venv/bin/python || python3 -m venv --system-site-packages venv; } && "
                            "venv/bin/pip install -q playwright 2>&1 | tail -3; " + SERVE + f"/work/venv/bin/python pw.py {URL} 2>&1 | tail -5", 900)
        ok, pout = png_check(sid, "/work/t/pw-py.png")
        check("Playwright (Python, pip) with executable_path /usr/local/bin/chromium", "OK playwright-python" in out and ok, tail(out + pout))


    # The bigger tools (the former "extras" image).
    if group("more"):
        out, code = sh(sid, "cd /tmp && printf '# Title\\n\\nsome *text*\\n' > a.md && pandoc a.md -o a.html && cat a.html")
        check("pandoc converts Markdown", "<em>text</em>" in out, tail(out))
        out, code = sh(sid, "cd /tmp && ffmpeg -loglevel error -f lavfi -i testsrc=duration=1:size=160x120:rate=10 -y t.mp4 && "
                            "ffprobe -v error -show_entries stream=codec_name,nb_frames -of csv=p=0 t.mp4", 300)
        check("ffmpeg encodes a short video", code == 0 and ("h264" in out or "mpeg4" in out), tail(out))
        out, code = sh(sid, "mkdir -p /tmp/g && cd /tmp/g && printf 'package main\\nimport \"fmt\"\\nfunc main() { fmt.Println(\"go-ok\", 6*7) }\\n' > m.go && go run m.go", 600)
        check("go run", "go-ok 42" in out, tail(out))
        out, code = sh(sid, "cd /tmp && cargo new -q --vcs none rs && cd rs && cargo run -q 2>&1", 600)
        check("cargo run", "Hello, world!" in out, tail(out))
        out, code = sh(sid, "mkdir -p /tmp/j && cd /tmp/j && printf 'class H { public static void main(String[] a) { System.out.println(\"java-ok \" + 6*7); } }\\n' > H.java && "
                            "javac H.java && java -cp . H", 600)
        check("javac and java", "java-ok 42" in out, tail(out))
        out, code = sh(sid, SERVE + f"/usr/bin/chromium --dump-dom {URL} 2>/dev/null | grep -o 'made by js [0-9]*'", 300)
        check("the full browser (/usr/bin/chromium) --dump-dom", "made by js 42" in out, tail(out))
        out, code = sh(sid, SERVE + f"/usr/bin/chromium --screenshot=/work/t/shot5.png {URL} 2>&1", 300)
        noise = [l for l in out.splitlines() if re.search(r"dbus|udev|vaapi", l, re.I)]
        check("the full browser: no D-Bus/udev/GPU noise either", "bytes written" in out and not noise, tail("\n".join(noise) or out))
        # docx -> PDF, again and again in one proot (proot moved LibreOffice's single-instance
        # socket in /tmp to a shorter host path that --carapace-rw wouldn't let it remove, so every
        # soffice after the first in a session exited 1). Five in one shell, then once more in a new one.
        conv = ("cd /work/t && printf '# Office\\n\\nhello *docx* %s\\n' > d.md && pandoc d.md -o d.docx && "
                "for i in 1 2 3 4 5; do rm -f d.pdf; soffice --headless --convert-to pdf d.docx >/dev/null 2>&1; "
                "echo \"run $i rc=$? $(pdftotext d.pdf - 2>/dev/null | grep -c 'hello docx')\"; done")
        out, code = sh(sid, conv % "one", 600)
        runs = re.findall(r"run \d rc=(\d+) (\d+)", out)
        check("LibreOffice: docx -> pdf five times in a row in one shell", runs == [("0", "1")] * 5, tail(out))
        out, code = sh(sid, conv.replace("1 2 3 4 5", "1 2") % "two", 600)
        runs = re.findall(r"run \d rc=(\d+) (\d+)", out)
        check("LibreOffice: and again in the next shell (same session)", runs == [("0", "1")] * 2, tail(out))


def accounting():
    """A browser left running counts as the session's background job (it holds a slot), and
    deleting the session ends it. Haiku, low effort."""
    r = http("POST", "/api/sessions", SESSION)
    sid = r.json()["id"]
    MADE.append(sid)
    ws = T.WS(f"/api/sessions/{sid}/ws")
    ws.until(T.is_status("idle"), 10)
    msgs, result, idle = T.turn(ws, "Use the Bash tool (not in the background) to run exactly this command, then reply OK: "
                                    "nohup chromium --remote-debugging-port=9222 about:blank > /dev/null 2>&1 &", timeout=180)
    ws.close()
    got = False
    for _ in range(30):
        st = http("GET", "/api/admin/status").json()
        if sid in st["concurrency"]["exec"]["background"]:
            got = True
            break
        time.sleep(1)
    check("a browser left running is the session's background job (holds a slot)", got,
          json.dumps(st["concurrency"]["exec"]))
    http("DELETE", f"/api/sessions/{sid}")
    st = http("GET", "/api/admin/status").json()
    check("deleting the session frees the slot", sid not in st["concurrency"]["exec"]["background"], json.dumps(st["concurrency"]["exec"]))


def real_turn():
    """Claude makes a small page and checks it with a headless screenshot (Haiku, low effort)."""
    r = http("POST", "/api/sessions", SESSION)
    sid = r.json()["id"]
    MADE.append(sid)
    ws = T.WS(f"/api/sessions/{sid}/ws")
    ws.until(T.is_status("idle"), 10)
    prompt = ("Make a small web page /work/site/index.html: a heading that says 'Hello from the phone' and a blue "
              "square below it. Serve it locally and take a headless browser screenshot of it to /work/site/shot.png "
              "to check it renders, then tell me in one sentence what the screenshot shows. Keep it quick.")
    msgs, result, idle = T.turn(ws, prompt, timeout=600 if OC else 420)
    # The managed CLAUDE.md is the only place that names the app to Claude.
    m2, r2, _ = T.turn(ws, "Without using any tools: what is the name of the app you run in, according to your "
                           "instructions? Answer with one word.", timeout=120)
    check("OpenCode loads the managed AGENTS.md (/etc/opencode/AGENTS.md)" if OC else "Claude Code loads the managed CLAUDE.md (/etc/claude-code/CLAUDE.md)",
          "carapace" in str(r2.get("result")).lower(),
          str(r2.get("result"))[:100])
    ws.close()
    cmds = []
    for e in T.claude_events(msgs, "assistant"):
        for c in (e.get("message") or {}).get("content") or []:
            if c.get("type") == "tool_use" and c.get("name") == "Bash":
                cmds.append((c.get("input") or {}).get("command", ""))
    chrome = [c for c in cmds if "chromium" in c]
    out, code = sh(sid, "ls -la /work/site; python3 -c \"from PIL import Image; im=Image.open('/work/site/shot.png'); print('shot', im.size)\"")
    detail = f"{len(cmds)} Bash calls, first chromium call: {chrome[0][:200] if chrome else None}; result: {str(result.get('result'))[:200]}"
    check("real turn: Claude used headless Chromium and wrote the screenshot", result.get("subtype") == "success" and chrome and "shot (" in out, detail)
    # Did it know how without looking around? (A guidance check, reported, not required.)
    probing = [c for c in cmds[: cmds.index(chrome[0])] if re.search(r"which|command -v|apt|find / |ls /usr", c)] if chrome else []
    print(f"INFO  Bash calls before the first chromium call that looked for a browser: {len(probing)} {probing[:3]}")
    seen = json.dumps([c for e in T.claude_events(msgs, "user") for c in ((e.get("message") or {}).get("content") or [])
                       if isinstance(c, dict) and c.get("type") == "tool_result"])
    print(f"INFO  D-Bus lines in the tool results Claude saw: {len(re.findall(r'dbus', seen, re.I))}")
    print(f"INFO  turn cost ${(idle.get('turnStats') or {}).get('costUsd')}")


def main():
    r = http("POST", "/api/sessions", SESSION)
    sid = r.json()["id"]
    MADE.append(sid)
    print(f"session {sid}")
    try:
        run(sid)
        if "--no-turn" not in ARGS and (ONLY is None or "accounting" in ONLY):
            accounting()
        if "--no-turn" not in ARGS and (ONLY is None or "turn" in ONLY):
            real_turn()
    finally:
        if "--keep-sessions" not in ARGS:
            for s in MADE:
                http("DELETE", f"/api/sessions/{s}")
    results = T.results
    passed = sum(1 for _, ok in results if ok)
    print(f"\n{passed}/{len(results)} checks passed; Claude spend in this run: ${T.spend:.4f}")
    sys.exit(0 if passed == len(results) else 1)


if __name__ == "__main__":
    main()
