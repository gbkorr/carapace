# Tests

Every suite runs for either app; the flavor is `carapace` (Claude Code) or `opencarapace` (OpenCode). Build first: `source tools/env.sh; cd android; ./gradlew assembleDebug` (both APKs).

## On the computer

| Suite | Command | Per flavor |
|---|---|---|
| JVM (the server, the backends, WebBrand's audit) | `cd android; ./gradlew testDebugUnitTest` | runs both; one: `testCarapaceDebugUnitTest`, `testOpencarapaceDebugUnitTest`. `src/test` runs in both; OpenCarapace's own (`OpenCodeTest`, `OpenRouterTest`, `WebBrandAuditTest`, with their resources) are in `src/testOpencarapace` |
| The pages' modules | `node --test tests/web/` | shared; `opencarapace.test.mjs` tests OpenCarapace's overlay and the shared modules under its flavor hooks (`helpers.mjs` `flavorWeb`: main's modules with the overlay copied over them, as the APK has them) |
| Browser E2E against the mock | `PW_DIR=<dir> PLAYWRIGHT_BROWSERS_PATH=<browsers> BROWSER=chromium\|firefox [FLAVOR=opencarapace] node tests/web/e2e.mjs [--shots <dir>]` | `FLAVOR` picks the pages and branding the mock serves (`mock_server.py --flavor`) |
| The mock by hand | `python3 -I tests/web/mock_server.py [--flavor opencarapace] [--oc-models] [--first-run]`, then `http://127.0.0.1:8643/pair?token=mock` | `--oc-models`: OpenCarapace's model pool and a fake OpenRouter sign-in; OpenCarapace's parts of the mock are `mock_opencarapace.py` |

`PW_DIR` is a directory where `npm i playwright` ran, `PLAYWRIGHT_BROWSERS_PATH` where `npx playwright install chromium firefox` put the browsers (`tests/web/pw.mjs`). E2E exits 0 if all passed, 1 for a failed check, 2 for a broken setup. The mock's prompts and fixtures (recorded on the phone) are listed at the top of `mock_server.py`. OpenCarapace's run skips Carapace's plan usage, Claude sign-in and Claude admin checks, and adds its own (`e2e-opencarapace.mjs`): the model pool (OpenCode's, then OpenRouter's once signed in; no toggle), the OpenRouter sign-in, the Models list's two groups (OpenRouter's search, Add and Remove, all saved at once), sign-out's in-page dialog, tokens, the AGENTS.md editor, settings, the free limit and a retry, a busy model's prompt put back, and a first run with two steps. Static sites run in both apps' runs: the HTML preview frames the site page (its CSS, image, script and `localStorage`), the attack page (`tests/web/site-attack.html`) in its own tab and in the preview frame (the API, the app's page around it, top navigation, popups), framing from another origin (a made-up `https://evil.test` page), and the certificate card, simulated by refusing the site port in one page (Playwright's `route`). No check answers a native dialog: `answer()` in `e2e.mjs` clicks the page's own (`js/dialog.js`), and a native one fails the run. Both apps' runs check that a Stop before any output puts the prompt back (a first turn: the new-conversation screen; a later one: just that turn) and that a Stop after output keeps "Interrupted." (mock prompt "quiet").

## Device tests (on the phone)

Over adb, against the installed debug app: each script installs the flavor's APK with `adb install -r` (never uninstall: that wipes the Linux system and the sign-in), starts the server, forwards its port, reads the tokens into environment variables without printing them, and filters the output for keys. Pick the app with `--flavor=opencarapace` or `CARAPACE_FLAVOR` (default `carapace`; `tests/device/flavor.sh`). With several phones attached set `ANDROID_SERIAL`.

| Script | Carapace | OpenCarapace |
|---|---|---|
| `session-api-test.sh` | the session and admin APIs, real Claude turns (~$0.03–0.15) | not adapted (Claude's catalog and sign-in) |
| `rootfs-test.sh [--only=…] [--no-turn]` | the Linux system's contents, one Haiku turn with a headless screenshot (~$0.01–0.03) | the same with OpenCode's files and its free default model (`OC_MODEL`) |
| `concurrency-test.sh` | slots, background jobs, the memory guard; Haiku turns (~$0.05–0.15) | not adapted (Claude's tools: `run_in_background`, Monitor) |
| `opencode-test.sh` | — | OpenCode sessions on free models: tools, interrupts, sub-agents, the warm exit, the sandbox; `OC_ONLY=openrouter`: the sign-in's checks with a fake key |
| `tests/web/phone-e2e.sh` | the web UI against the phone, real turns (~$0.2–0.4) | takes `--flavor`; not run for OpenCarapace yet |

`ws_close_test.py` checks the scripts' WebSocket helper on the host.
