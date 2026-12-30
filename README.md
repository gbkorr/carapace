# Preface
Code and docs by Claude 5.5. See my handwritten [writeup](https://gbkorr.github.io/r-bites/carapace/carapace.html) for more details about the project.

I'm not sure why Claude stripped itself from the commits... weird.

- gbkorr, 30 Dec '26

# Carapace and OpenCarapace

**Carapace** is an Android app that runs [Claude Code](https://code.claude.com/) on your phone and lets you use it from any browser on your home network. The phone builds its own Debian Linux system, runs each conversation in an isolated session inside it, and serves a web page where you chat with Claude, upload files, and browse, preview and download what it makes in the session's folder.

**OpenCarapace** is its sibling from the same code: the same app, purple, running [OpenCode](https://github.com/anomalyco/opencode) instead of Claude Code. It needs no account: it offers OpenCode's free models, plus OpenRouter's free models once you sign in to [OpenRouter](https://openrouter.ai/) on the phone. Both apps can be installed side by side.

![Carapace's web UI in a desktop browser: a conversation on the left, the session's files with a preview on the right](docs/images/carapace-chat.png)

<p>
<img src="docs/images/carapace-admin.png" width="260" alt="The app's own screen on the phone: the server, the setup checklist">
<img src="docs/images/opencarapace-chat.png" width="560" alt="OpenCarapace's web UI in dark mode">
</p>

*(Screenshots rendered from the test mock server, `tests/web/mock_server.py`.)*

## What it does

- **One phone, many sessions.** A conversation starts a session: its own folder (`/work`), home, `/tmp` and loopback address, in a proot over a shared, read-only Debian 13 system with Python (numpy, pandas, matplotlib), Node, compilers, headless Chromium, LibreOffice, pandoc, ffmpeg, Go, Rust and Java. Sessions are deleted after they sit idle (36 hours by default); the browser keeps the conversation and can continue it in a new session.
- **The web page:** streaming answers with tool calls, a prompt queue, Stop, uploads, the session's files as a tree with previews (Markdown, code, images, HTML) and downloads (one file, or a zip), static websites Claude builds opened in their own tab, and the model and effort per conversation from what the owner allows. Conversations are stored in the browser.
- **The app's own screen** (only on the phone): start and stop the server, sign in, pair devices with a QR code, the instructions every session gets (a global `CLAUDE.md`, or `AGENTS.md` for OpenCode), which models browsers may use, settings, and statistics (connections, turns, tokens, cost, the plan's usage).
- **Made for one owner's devices around the house:** one Claude subscription (signed in once with `claude setup-token`), shared by the paired browsers. Carapace shows the plan's 5-hour and weekly usage and can split it among browsers so one device can't use it all; OpenCarapace counts tokens.
- **The phone does the upkeep:** it builds the Linux system itself from Debian's mirrors and keeps it updated, and downloads and updates Claude Code (or OpenCode) by itself. Nothing is hosted by this project.

## Install

Both APKs are on the [releases page](https://github.com/gbkorr/carapace/releases), one per app. You need:

- an **arm64 Android phone**, Android 8 or later (tested on Android 16 with 4 GB of RAM);
- **about 6 GB free** and Wi-Fi: the first start downloads about 1 GB and builds the Linux system in about 20 minutes (keep the phone charging);
- for Carapace, a **Claude subscription** (Pro or Max); OpenCarapace needs none.

The apps are sideloaded (allow installs from your browser or file manager). They target an older Android API level on purpose (28), as Termux does, because Android only lets such apps run programs from their own storage; Android may warn about that when installing.

## First run

1. **Open the app and tap Start server.** The **Get started** card builds the Linux system (about 20 minutes; it resumes if interrupted), then downloads Claude Code (or OpenCode) by itself.
2. **Sign in** (Carapace): tap Sign in, open the link in your browser, sign in to Claude, and paste the code back into the app. OpenCarapace skips this; its **Account** card can add OpenRouter's free models with "Sign in with OpenRouter".
3. **Check the Setup list:** allow notifications (the server runs as a foreground service), let the app run unrestricted in the background, and on Android 12 or later lift the limit on child processes (Android 14+: Developer options → "Disable child process restrictions"; 12 and 13 need an `adb` command, which the list gives). Otherwise Android stops the sessions' processes. The list links to each setting.
4. **Pair a browser:** scan the QR code under **Pair a device** with a phone, or open the link on a computer on the same Wi-Fi. The page is served over HTTPS with a certificate the phone made for itself, so the browser warns once: go ahead if the fingerprint it shows matches the one under the QR code. Then type a message.

Ports: Carapace serves on 8642 (static sites on 8643), OpenCarapace on 8644 (8645). A DHCP reservation for the phone in your router keeps the address, the QR code and the browsers' certificate exceptions valid.

## Security model, in brief

- **Who can use it:** browsers with the pairing link's token (a cookie), over HTTPS on the LAN. The app's own screen and its API answer only on the phone itself, with a token only the app's WebView has. "Unpair all devices" revokes every browser at once.
- **Sessions are kept apart by proot**, since Android apps can't use Linux namespaces: each session can write only its own folders (the system is read-only to it), sees and signals only its own processes, has its own loopback address (its servers are unreachable from other sessions and the LAN), and never sees the login token: it's only in the agent's own process, whose environment and memory the rest of the session can't read. A page Claude writes can't call the app's API, and a site it builds is served on another port, only to the browser that owns the session.
- **Sessions run with every permission granted** (`bypassPermissions` for Claude Code, "allow" for OpenCode): the sandbox is the boundary, not prompts. Slash commands are refused.
- **Not a boundary against a determined escape:** proot checks paths before the kernel acts, so a guest racing symlink swaps can reach the app's files, and everything runs as one Android user. The isolation protects sessions from an agent's mistakes and from ordinary programs, which is the threat model for one owner's own sessions. Don't pair devices you don't trust.

Details: [docs/design.md → Isolation](docs/design.md#3-isolation), [SECURITY.md](SECURITY.md), [android/README.md](android/README.md), [native/README.md](native/README.md).

## Building from source

Needs Linux (x86_64), JDK 17, the Android SDK (platform 34, build-tools 36.0.0) and NDK 29.0.14206865 (`tools/env.sh` looks in `~/.local/share/jdk-17` and `~/Android/Sdk`; set `JAVA_HOME`/`ANDROID_HOME` otherwise), plus, for the seed, `mmdebstrap` (or `rootfs/fetch-mmdebstrap.sh` where it isn't packaged), qemu-user's arm64 binfmt handler and a `/etc/subuid` range for your user (no root needed: [rootfs/README.md → Build](rootfs/README.md#build)).

```sh
git clone --recurse-submodules https://github.com/gbkorr/carapace
cd carapace
source tools/env.sh
native/build.sh                  # proot → native/out/jniLibs/ (native/README.md)
rootfs/bootstrap/seed.sh         # the Debian seed the APK carries → rootfs/bootstrap/out/ (rootfs/README.md)
cd android
./gradlew assembleDebug          # both apps: app/build/outputs/apk/{carapace,opencarapace}/debug/
./gradlew testDebugUnitTest      # the JVM tests, for both
```

The seed is reproducible: the build refuses one whose SHA-256 differs from `rootfs/bootstrap/seed.sha256`. Web tests: `node --test tests/web/`; the browser tests and the phone tests: [tests/README.md](tests/README.md). Signed release builds and publishing: [docs/releasing.md](docs/releasing.md).

## Repository

| Path | What |
|---|---|
| [`android/`](android/README.md) | the app (Kotlin, Ktor): the server, sessions, the HTTP/WebSocket API, the admin API; two Gradle flavors, `carapace` and `opencarapace` (OpenCarapace's own code is only in `android/app/src/opencarapace/`) |
| [`android/app/src/main/assets/web/`](android/app/src/main/assets/web/README.md) | the web UI and the app's admin page: plain HTML, CSS and ES modules, no build step |
| [`native/`](native/README.md) | proot (termux/proot as a submodule) with patches and extensions, including Carapace's session isolation |
| [`rootfs/`](rootfs/README.md) | the Linux system: the package list, hooks and files, the seed and the on-phone build script |
| [`tests/`](tests/README.md) | node tests, a mock server and browser tests for the pages, device tests over adb |
| `tools/` | `env.sh` (the build environment), `source-archive.sh` (a release's complete sources, submodule included), `public-tree.sh` (the public repository's tree), `brand/` (the logo's master SVGs and the icon generator) |
| [`docs/`](docs/) | [the design](docs/design.md) (scope, architecture, isolation, the pages, the Linux system), [licensing](docs/licensing.md), [releasing](docs/releasing.md), the README's images |

Carapace was called *brachy* (after Brachyura, the true crabs) until it was renamed; older notes use that name.

## Credits and license

The proot layer comes from **Ratbox**, an earlier Debian-on-Android project of the same author, and from [termux/proot](https://github.com/termux/proot) (PRoot by its authors and Termux's maintainers). Vendored web libraries: marked, DOMPurify, highlight.js, qrcode-generator ([their licenses](android/app/src/main/assets/web/vendor/README.md)).

Carapace is licensed **GPL-3.0-or-later** ([LICENSE](LICENSE)); proot and its patches are GPL-2.0-or-later. Claude Code and OpenCode are downloaded by the app from their publishers and aren't part of this project. The app's "Open-source licenses" page lists everything an APK contains; [docs/licensing.md](docs/licensing.md) says where each source comes from.
