# Carapace: design

Carapace is an Android app that runs Claude Code in proot and serves a website on the LAN to drive it. OpenCarapace is a second APK built from the same code that runs OpenCode instead. This document describes the design as built: what's in scope, the architecture, how sessions are isolated, the web UI, the app's own screen and the Linux system. The component READMEs ([android/](../android/README.md), [the web UI](../android/app/src/main/assets/web/README.md), [native/](../native/README.md), [rootfs/](../rootfs/README.md), [tests/](../tests/README.md)) have the details.

Carapace was called *brachy* until it was renamed; a few identifiers from Ratbox, the project its proot layer comes from, keep a `ratbox` prefix (`--ratbox-*` options).

## 1. Scope

- **One user:** the owner, from their own devices around the house. One Claude subscription, signed in once with `claude setup-token`. No multi-user or API-key flows.
- **Proper isolation anyway**, as good sandboxing practice: sessions can't change global settings, touch files outside their folder, or reach each other.
- **Auto-approve:** sessions run in `bypassPermissions`; the isolation is the boundary, not prompts.
- **No `!` shell prompts** from the web UI.
- **No slash commands:** any prompt that would run a Claude Code command or skill (`/loop`, `/goal`, `/model`, …) is refused by the server ("Slash commands are disabled."), since some could spend a lot by accident and `/model`/`/effort` would get around the model policy.
- **Model and effort per conversation:** picked in the web UI before the first message, from the models and effort levels the owner allows on the admin page.
- **Sessions are disposable:** deleted after an idle time (setting, default 36 h) and under a storage cap (setting). The website keeps conversations in the browser's localStorage, so an old conversation can be resumed by resending it; its files are gone.
- **Node/npm and Python (pip, numpy) both** in the Linux system. Packages a session installs go into its own folder (venv, local `node_modules`); the system stays read-only.
- **Forked from Ratbox** (an earlier Debian-on-Android app by the same author): proot, its patches and extensions, the build environment. GPL.
- **OpenCarapace:** a second APK from the same code that runs OpenCode instead of Claude Code, purple, with its own app id, ports and cookies, so both can run on one phone. No Claude account: OpenCode's free models, plus the owner's allowlist of OpenRouter's free models once signed in to OpenRouter (one pool of models); token counts instead of plan usage. The repo stays mainly Carapace's: OpenCarapace's code is in its own flavor source set.
- **Test phone:** BLU B1661V (MT6835, Mali-G57, 3.56 GiB, 720p, Android 16, kernel 5.15 GKI).

## 2. Architecture

```
Android app (Kotlin, targetSdk 28, sideloaded)
├─ foreground service (ongoing notification; Wi-Fi + CPU wake locks while serving)
│   ├─ HTTPS on the LAN (a self-signed certificate; TLS front → Ktor on loopback):
│   │   static web UI from the APK, REST + WebSocket API
│   │   ├─ prompts → the session's Claude Code over stream-json (OpenCarapace: OpenCode, adapted to it)
│   │   ├─ file tree, preview, upload, download: straight from app storage (no proot)
│   │   ├─ static sites: a session's /work on port 8643, for the browser that owns it
│   │   └─ admin API (loopback + admin token: the app's WebView only): sign in/out, pairing,
│   │      global CLAUDE.md, models, stats, settings
│   └─ session manager: one proot per session, Claude Code started per turn or kept warm,
│      idle reaping, deletion after the idle time, storage cap
├─ main Activity: a WebView on the admin page, its files from the APK (+ a JS bridge for Android-only
│   actions: open the sign-in URL in the browser, share/copy, battery and developer settings,
│   start/stop); while the server is stopped the app answers the page's status itself
└─ app storage (files/)
    ├─ rootfs/                   Debian trixie arm64 (built on the phone from the APK's seed) + Claude Code; read-only to sessions
    ├─ host/CLAUDE.md, tokens    the owner's; never writable (or, but for CLAUDE.md, visible) from a session
    └─ sessions/<id>/{work,home,tmp,shm}
```

- **Binaries from app storage** need targetSdk 28 (Termux's and Ratbox's approach): proot ships as `jniLibs` with legacy packaging so it's a real file in `nativeLibraryDir`.
- **Permissions:** INTERNET, FOREGROUND_SERVICE, WAKE_LOCK, ACCESS_WIFI_STATE / ACCESS_NETWORK_STATE (to show the LAN address). All granted at install. POST_NOTIFICATIONS is asked by Android 13+ for the service's notification (optional).
- **Android 12+ child-process limit:** setup points at Developer options → "Disable child process restrictions" (Android 14+), as Ratbox's setup does.
- **Claude Code:** the native `linux-arm64` binary, downloaded by the app from `downloads.claude.ai/claude-code-releases/<version>/` (the `latest` or `stable` channel; `claude.zst` when it can, 130 MB instead of 350) and checked against that version's manifest (size and SHA-256), never redistributed in the APK or the Linux system. One install in the rootfs at `/opt/claude/claude` (`claude.new`, tested with `--version`, renamed over it); auto-updater off; the app updates it by itself at server start and daily ([android/README.md](../android/README.md#claude-code-download-and-updates)).
- **The rootfs** is built on the phone: the APK carries a 16.5 MB seed (Debian's Essential + apt from a pinned snapshot), the app unpacks it and runs apt under its fake-root proot to install `rootfs/packages.txt` from deb.debian.org with `rootfs/build.sh`'s hooks; it updates itself in place with apt (with Claude Code's check, Debian first). Reinstall is crash recovery: the tree is deleted and built again in place from the seed (Claude Code kept aside), as the first install ([android/README.md](../android/README.md#the-linux-system-built-on-the-phone)). No image is imported or hosted.
- **Driving it:** `claude -p --input-format stream-json --output-format stream-json --verbose` in the session's proot, spoken to directly by the Kotlin server (the protocol the Agent SDKs use). `result` messages carry `usage` and `total_cost_usd` for the stats.
- **OpenCarapace:** the same app as a second Gradle flavor (`io.github.gbkorr.opencarapace`, purple, ports 8644/8645, `opencarapace_*` cookies) whose sessions run **OpenCode**. `AgentBackend` (`Backends.kt`) holds what differs (install, sign-in, models, usage, the sandbox's binds, env and secret, and a few hooks for the rest). OpenCarapace's code is only in its flavor's source set (`android/app/src/opencarapace`: Kotlin package `opencode`, its web overlay), so Carapace's APK has none of it. `OpenCodeBackend` downloads OpenCode from GitHub's releases to `/opt/opencode/opencode`, runs one `opencode serve --stdio` per session (warm 1 min) and turns its HTTP + SSE events into stream-json, so the session manager, web UI and stats are shared. Models: one pool, OpenCode's free models (no sign-in), plus the admin's allowlist of OpenRouter's free models while the owner is signed in to OpenRouter (OAuth PKCE with a localhost callback; the key in `host/openrouter-key`). `WebBrand` rewrites the pages' names as served ([android/README.md → OpenCarapace](../android/README.md#opencarapace-opencode)).
- **Login:** `claude setup-token` once, in a throwaway session under a pty (`script`), its input from a FIFO: the admin page shows the URL (and opens it in the browser), the owner pastes the code back, the app writes it, then Enter separately. The one-year token is stored in `host/oauth-token` and passed to each session as `CLAUDE_CODE_OAUTH_TOKEN`. Sign out deletes it (and the owner can revoke it at claude.ai/settings/claude-code).

## 3. Isolation

Android apps can't create user namespaces, so Claude Code's own sandbox (bubblewrap) can't run, and the test phone's kernel has no Landlock (`# CONFIG_SECURITY_LANDLOCK is not set`; it could be used where a kernel has it). The layers:

| Need | How | Checked |
|---|---|---|
| Nothing writable outside the session | One proot per session with its own `/work`, `/home/claude`, `/tmp`, `/dev/shm`; **`--carapace-rw`** (native/ext/carapace.c): writes outside those host directories fail with EROFS, as on a read-only mount | host test, on the phone |
| Global settings unchangeable | Per-session `CLAUDE_CONFIG_DIR` in the session's home; the global CLAUDE.md bound read-only into it; `/etc/claude-code/managed-settings.json` in the read-only rootfs (`bypassPermissions`, auto-updater off) | on the phone |
| Sessions can't reach each other | **`--carapace-pids`**: only the session's own processes are visible in `/proc` and reachable by signals, ptrace, process_vm, pidfd, scheduling and limit calls. (Ratbox's guest-only signals don't do this: they let a guest signal another proot's guest.) Ratbox's `--ratbox-abstract` gives each session its own abstract socket names. | host test |
| Not root | `-i 1000:1000`: Claude Code runs as user `claude` | on the phone |
| The app's own server, and sessions' servers | See [below](#the-servers). **`--carapace-lo`** (native/ext/loopback.c) gives each session its own loopback address | host test, on the phone |
| The file API vs the guest's links | The server reads and writes `/work` from app storage while the guest can swap folders for links: every lookup goes one no-follow open at a time from the work dir's descriptor (`/proc/self/fd/<n>/<name>`, as `android.system.Os` has no `openat`), each descriptor `fstat`ed; links are followed only inside `/work`, resolved step by step ([android/README.md](../android/README.md#files-in-work)) | JVM race test, device test |
| The login token | See [below](#the-login-token): **`--carapace-secret`** | host test, on the phone |
| OpenCarapace's agent config and key | See [below](#opencarapaces-agent-config-and-key) | on the phone |

### The servers

- **HTTPS on the LAN:** a self-signed EC P-256 certificate made on the phone once (`files/host/tls/`, the key 600, never in a session), its fingerprint on the admin page. Plain HTTP from the network is redirected (307), or served with the owner's Plain HTTP switch. The HTTP server itself listens on loopback only, behind the TLS front, which tells it each connection's real address (one it didn't pass on is never loopback) ([android/README.md → HTTPS](../android/README.md#https)).
- **Every API call** needs a token (header or pairing cookie, `Secure` over HTTPS) and a same-origin `Origin` (scheme included). Session files are served sandboxed (CSP `sandbox`) so a page Claude writes can't call the API ([android/README.md](../android/README.md)).
- **Static sites:** a session's `/work` served whole on a second port, **8643** (a second TLS front, same certificate, redirect and Plain HTTP setting), at `/<site key>/<path>`, scripts and `localStorage` working. Only the browser that owns the session gets anything: the pairing cookies reach 8643 (cookies being per host), and the site key, a per-session random capability kept in `meta.json`, must be one of that client's sessions; unpaired 401, another browser 404, a deleted session 404. Nothing but sites answers on 8643.
- **The sites' origin isn't the app's, and the API refuses it:** `Origin` not this origin → 403; `Sec-Fetch-Site` other than `same-origin`/`none` → 403 (no-cors loads and navigations, which carry no `Origin`); CORP `same-origin` on everything of the app's origin, COOP `same-origin` and `frame-ancestors 'none'` on the web UI. A site page may be framed only by its own pages and the app's web UI on the same host (`frame-ancestors 'self' https://<host>:8642`, plus `http://` with Plain HTTP on), which previews it in the file pane; the frame's sandbox (`allow-scripts allow-same-origin allow-forms allow-modals allow-downloads`) keeps the site's own origin, so it can't reach into the app's page around it, navigate it or open popups. A cookie a page sets for the host can't hide the real token or client (any matching token, the last client cookie). Checked adversarially in Chromium and Firefox against the mock server and the phone ([android/README.md → Static sites](../android/README.md#static-sites-port-8643)).
- **Accepted:** all sites share one origin (their `localStorage` too); a page that knew another session's key could read it; a cookie flood from a page is a nuisance, not access.
- **`--carapace-lo`** gives each session its own loopback address (127.x.y.z from its id): its binds to loopback or `0.0.0.0`/`::` use it, its connects to any local address go to it, and the app's ports 8642 and 8643 (sites) are refused. A session's servers answer only that session (not other sessions, not the LAN). Ratbox's `--ratbox-net` port map didn't fit: it shifts ports by fixed offsets, and sessions all want the same ones (8000, 3000…).
- A bind to `::1` fails with EADDRNOTAVAIL (no IPv6 loopback in a session), so servers binding "localhost" as both `::1` and `127.0.0.1` go on with IPv4. Limits: UDP sockets bound to `0.0.0.0:0` (clients) and `IPV6_V6ONLY` `::` binds are left alone; the kernel shows `127.0.0.1` as a loopback client's source.

### The login token

`CLAUDE_CODE_SUBPROCESS_ENV_SCRUB=1` turns on Claude Code's whole sandbox (bubblewrap + socat), which can't run here. Instead **`--carapace-secret=CLAUDE_CODE_OAUTH_TOKEN:/opt/claude/claude`** (native/ext/secret.c): the token stays only in the session's first process (Claude Code), every later execve loses it (a new envp array, the caller's own strings untouched), and that process's `/proc` entries (environ, mem, fd…) and memory (ptrace, process_vm, pidfd_getfd, perf) are closed to the rest of the session, also its threads and its children until they exec. The token isn't on proot's command line: the guest's environment is proot's own.

A session's settings files can set Claude Code's `env` (`ANTHROPIC_BASE_URL` would send the token to a session's listener), so every start pins the base URL, proxies and CA settings in `--settings` (core/PinnedEnv.kt). The CA settings name the system's read-only store, not empty values, because Claude Code's tools inherit them.

Limits: proot's own `environ` holds the token (app uid only); variables beyond the pinned ones that Claude Code might read from a settings file aren't covered (managed settings in the Linux system could pin more); the usual proot race caveat below.

### OpenCarapace's agent config and key

OpenCode reads config from many places, and its plugins and providers run in its own process, where the key is. `OPENCODE_CONFIG_DIR` is the read-only `/usr/local/lib/carapace/opencode-config` (the owner's AGENTS.md bound in), so a session can't add plugins, tools or providers there; `/etc/opencode/opencode.json` in the read-only rootfs is merged last and wins: the `opencode`/`openrouter` providers' `baseURL`s pinned, permissions allowed (but `question`), and `policies` that deny every other provider and every plugin but the execution gate. The OpenRouter key is in every session while the owner is signed in, through **`--carapace-secret=OPENROUTER_API_KEY:/opt/opencode/opencode`** (as Claude's token above); discovery and check sessions never get it. Checked on the phone: a hostile `~/.config/opencode` with two plugins, a provider and allow policies is ignored, and the key is only in `opencode serve`'s and proot's environment.

### Not a security boundary

Not a security boundary against a guest that sets out to escape: proot resolves paths before the kernel, so a guest racing symlink swaps against a syscall can reach host paths, and everything runs as one Android uid. The layers keep sessions apart from Claude's mistakes and from ordinary programs, which is the threat model here. See also [SECURITY.md](../SECURITY.md).

## 4. Web UI (client)

- A prompt pane with file uploads (into `/work`); streaming output (assistant text, tool calls and results, collapsed).
- A file tree of the session's `/work`, a viewer for Markdown, code (highlighted), images and plain text; select and download (several as a zip, one file as itself). The open file takes the tree's place on every screen (a back button), with a spinner while a preview loads. HTML and Markdown files open as their preview, with **Show source** in the viewer's head; the HTML preview and the source fill the pane. An HTML file previews as its page of the session's static site in a frame (port 8643: its CSS, images, scripts and `localStorage` work; only this browser), and **Open in new tab** opens that page whole. Firefox keeps a certificate exception per host and port, so until 8643's certificate is accepted the pane shows a card with a button that opens the site port and Try again (a no-cors `fetch` of 8643 tells: it rejects on a refused certificate).
- Paths the agent mentions (inline code or a Markdown link, relative or under `/work`) link to the file or folder when it exists in the session's `/work`, matched against one directory listing per folder and looked up again when a turn ends; code blocks, URLs and paths outside `/work` never link.
- A session starts with the first prompt. Conversations are saved in localStorage; an expired session's conversation can be resent to a new one.
- Prompts typed during a turn queue in the page (edit, remove, "interrupt and send now"); Stop/Esc interrupts. A Stop before any output puts the prompt back in the composer (on a first turn: back to the new-conversation screen, the session deleted).
- Access: anyone on the LAN who has the pairing token (QR code in the app). Each browser's sessions are its own. The pairing screen says to accept the certificate if its fingerprint is the one under the QR code.
- Questions (delete a conversation, stop background sub-agents) are in-page dialogs, not the browser's `confirm` (the admin page's too).
- Model and effort pickers in a new conversation (the allowed ones, older versions in the picker's "Older models" submenu; the browser's last pick); fixed once it starts, shown in the top bar. Slash commands are refused in the page and by the server.

## 5. Host UI (admin page in the app)

The app's own screen: a WebView on the admin page, its files from the APK, so it shows with the server stopped too ([the UI's README](../android/app/src/main/assets/web/README.md#the-admin-page-admin), [android/README.md](../android/README.md) → Admin). The server starts **stopped**. Cards, one column on a phone and tiled in landscape:

- **Get started** (first run only): install the Linux system (it starts by itself; progress, Stop, Retry, Start over), the agent's download (by itself), sign-in.
- **Server:** the address, browsers connected, turns now, Carapace's 5-hour and weekly plan usage (OpenCarapace: tokens in and out of the last 24 h), running for; Start/Stop. The versions (app, Claude Code or OpenCode, Debian's last update) are in the header.
- **Setup:** the checklist (Linux system, the agent, signed in, notifications, battery unrestricted, Android 12+'s child process limit) and "Reinstall the Linux system…".
- **Pair a device:** the QR code and link, copy/share, the certificate's SHA-256 fingerprint, the "Plain HTTP (not encrypted)" switch behind a warning, "Unpair all devices".
- **Account:** Claude's sign-in (the setup-token flow) and sign-out, a refused token shown; OpenCarapace: OpenRouter's sign-in (OAuth PKCE) and sign-out.
- **Instructions for every session:** the global CLAUDE.md (OpenCarapace: AGENTS.md).
- **Models:** a list with a switch per family (OpenCarapace: per model, in an OpenCode group and an OpenRouter group with a search to add OpenRouter's free models), default and max effort where a family has levels, the default model, "Allow older models" (Carapace); every change saved at once.
- **Settings:** idle deletion (36 h), storage cap, largest upload; Carapace's autocompaction window, the sub-agents' 1-hour cache, a fixed usage share per device. The rest (concurrency, the memory guard, keep-warm, stats retention) stays in settings.json and the API.
- **Statistics** (24 h / 7 d / 30 d / all): a timeline of connections, turns and cost (OpenCarapace: tokens) per bucket, the plan's usage readings and cost by model (Carapace), a per-session table.

While the server is stopped, what needs it is greyed out; the statistics stay usable and the settings show read-only (the app reads their files itself). Questions are in-page dialogs. The footer opens the open-source licenses.

## 6. Rootfs

Debian trixie arm64, mmdebstrap's `apt` variant, no Recommends, user `claude` (1000), the managed settings and a managed CLAUDE.md, `/opt/claude/bin/claude → ../claude` without the binary, no docs/man/locales, Python bytecode kept. **Built on the phone** from a seed in the APK (mmdebstrap's `apt` variant, built on the host from a pinned snapshot.debian.org time, reproducible) with apt from deb.debian.org, then updated in place ([rootfs/README.md → Built on the phone](../rootfs/README.md#built-on-the-phone)). The same package list and hooks still make a host image (`rootfs/build.sh`, mmdebstrap in unshare mode, no root), for testing; the app doesn't import images. Debian's Node is kept: its 340 `node-*` packages take 144 MB, the official Node 22 tarball 185 MB (128 without headers), and Debian's get security updates without separate pinning.

**One package list** (`rootfs/packages.txt`; [rootfs/README.md → Package groups](../rootfs/README.md#package-groups)): ca-certificates curl git less procps ripgrep xz-utils unzip, Python 3 with pip, venv and numpy, Node and npm, `script`; small CLI tools (jq file tree zip wget sqlite3 bc patch xxd), native builds (build-essential python3-dev pkgconf), the Python data stack (matplotlib pillow pandas scipy, sympy through fonttools; requests bs4 lxml yaml), fonts (DejaVu, Liberation, Noto, Noto Color Emoji), poppler-utils, ImageMagick, **Chromium's headless shell** as `chromium` and the full Chromium, pandoc, ffmpeg, LibreOffice (nogui), Go, Rust, Java 21; `/etc/gitconfig` (Claude, claude@carapace.local), `/etc/claude-code/CLAUDE.md`.

**Per flavor:** one package list; `rootfs/files` for both and `rootfs/files-opencarapace` over it for OpenCarapace (`/etc/opencode/{opencode.json,AGENTS.md}`, the read-only OpenCode config dir, the gate plugin, `/etc/gitconfig` as OpenCode), staged per flavor by `linuxAssets<Flavor>` ([rootfs/README.md](../rootfs/README.md#contents)). About 1010 packages, 3.8 GB on the phone (as `.tar.xz` images: the base set 402 MiB, 773 packages; everything 884 MiB, 1012 packages).
