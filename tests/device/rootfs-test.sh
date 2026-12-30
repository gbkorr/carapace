#!/usr/bin/env bash
# On-device test of the rootfs contents: HTTPS downloads with the agent's tool environment (npm,
# pip, curl, git), Python libraries and fonts, build tools
# (pip/npm native builds), git, headless Chromium with Puppeteer and Playwright, the managed
# CLAUDE.md, and one real turn where Claude checks a page with a headless screenshot (Haiku, low
# effort: about $0.01–0.03; OpenCarapace: OpenCode's free default model, nothing spent). Needs
# network on the phone (pip and npm downloads).
#
#   tests/device/rootfs-test.sh [--flavor=…] [--no-install] [--keep-running] [--no-turn] [--only=group,…] [--keep-sessions]
#
# Groups: basics network python build chromium puppeteer playwright more (pandoc, ffmpeg, Go, Rust, Java,
# the full browser, LibreOffice) accounting turn. Like session-api-test.sh: installs
# the debug APK with `adb install -r` (never uninstall), forwards port 8642, reads the tokens into
# environment variables without printing them, and filters the output for anything shaped like
# an Anthropic token.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
. "$here/flavor.sh" "$@"
set -- ${flavor_args[@]+"${flavor_args[@]}"}
install=1 keep=0 pass=()
for a in "$@"; do
    case $a in
        --no-install) install=0 ;;
        --keep-running) keep=1 ;;
        --no-turn|--keep-sessions|--only=*) pass+=("$a") ;;
        *) echo "usage: $0 [--flavor=carapace|opencarapace] [--no-install] [--keep-running] [--no-turn] [--only=group,…] [--keep-sessions]" >&2; exit 2 ;;
    esac
done
if [ "$install" = 1 ]; then
    [ -f "$apk" ] || { echo "no APK at $apk (build it first)" >&2; exit 1; }
    adb install -r "$apk" >/dev/null
fi
adb shell am force-stop "$pkg"
adb shell am start -n "$activity" --ez start_server true >/dev/null
adb forward tcp:$port tcp:$port >/dev/null
cleanup() {
    if [ "$keep" = 0 ]; then
        adb shell am force-stop "$pkg" || true
        adb forward --remove tcp:$port 2>/dev/null || true
    fi
}
trap cleanup EXIT

for _ in $(seq 1 30); do
    curl -sf http://127.0.0.1:$port/api/ping >/dev/null && break
    sleep 0.5
done

CARAPACE_TOKEN=$(adb shell run-as "$pkg" cat files/host/api-token | tr -d '\r\n')
CARAPACE_ADMIN_TOKEN=$(adb shell run-as "$pkg" cat files/host/admin-token | tr -d '\r\n')
# The phone's Wi-Fi address, if this computer can reach it (to check the admin API refuses the LAN).
ip=$(adb shell ip -4 addr show wlan0 2>/dev/null | sed -nE 's/.*inet ([0-9.]+)\/.*/\1/p' | head -1)
CARAPACE_LAN_URL=
# HTTPS (CARAPACE_SCHEME=http for plain): the tests pin the certificate the phone
# presents (-k only for this reachability probe).
scheme=${CARAPACE_SCHEME:-https}
if [ -n "$ip" ] && curl -skf -m 8 --retry 2 "$scheme://$ip:$port/api/ping" >/dev/null; then CARAPACE_LAN_URL=$scheme://$ip:$port; fi
export CARAPACE_TOKEN CARAPACE_ADMIN_TOKEN CARAPACE_LAN_URL CARAPACE_URL=$scheme://127.0.0.1:$port CARAPACE_PKG=$pkg
# Unbuffered, secrets filtered.
python3 -I -u "$here/rootfs_test.py" "${pass[@]}" 2>&1 | sed -uE 's/sk-(ant|or)-[A-Za-z0-9_-]*/[redacted]/g'
exit "${PIPESTATUS[0]}"
