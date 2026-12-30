#!/usr/bin/env bash
# The web UI against the real app on the phone (tests/web/phone-e2e.mjs): starts the app, forwards
# port 8642, reads the API token into an environment variable (never printed) and runs the
# browser test. Real Claude turns: about $0.2–0.4 a run.
#
#   PW_DIR=<dir with node_modules/playwright> PLAYWRIGHT_BROWSERS_PATH=<browsers> \
#     tests/web/phone-e2e.sh [--flavor=…] [--install] [--shots <dir>]
#
# Needs: adb with the phone attached (the Carapace debug app installed, rootfs built, signed in).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
. "$repo/tests/device/flavor.sh" "$@"
set -- ${flavor_args[@]+"${flavor_args[@]}"}
args=()
for a in "$@"; do
    case $a in
        --install) adb install -r "$apk" >/dev/null ;;
        *) args+=("$a") ;;
    esac
done
adb shell am force-stop "$pkg"
adb shell am start -n "$activity" --ez start_server true >/dev/null
adb forward tcp:$port tcp:$port >/dev/null
cleanup() {
    adb shell am force-stop "$pkg" || true
    adb forward --remove tcp:$port 2>/dev/null || true
}
trap cleanup EXIT
for _ in $(seq 1 30); do
    curl -sf http://127.0.0.1:$port/api/ping >/dev/null && break
    sleep 0.5
done
CARAPACE_TOKEN=$(adb shell run-as "$pkg" cat files/host/api-token | tr -d '\r\n')
CARAPACE_ADMIN_TOKEN=$(adb shell run-as "$pkg" cat files/host/admin-token | tr -d '\r\n')
export CARAPACE_TOKEN CARAPACE_ADMIN_TOKEN CARAPACE_URL=${CARAPACE_SCHEME:-https}://127.0.0.1:$port
node "$here/phone-e2e.mjs" "${args[@]}" 2>&1 | sed -uE 's/sk-ant-[A-Za-z0-9_-]*/[redacted]/g'
exit "${PIPESTATUS[0]}"
