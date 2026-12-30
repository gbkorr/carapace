#!/usr/bin/env bash
# On-device test of OpenCarapace's OpenCode sessions: installs the debug APK with `adb install -r`
# (never uninstall: that would wipe the rootfs and the login), starts the app, forwards
# port 8642 and runs opencode_test.py against it. Free OpenCode models only.
#
#   [OC_ONLY=openrouter] tests/device/opencode-test.sh [--no-install] [--keep-running]   (the opencarapace flavor)
#
# Needs: adb with the phone attached (the Carapace debug app installed, rootfs built, signed in),
# python3 (stdlib only), the APK built (source tools/env.sh; cd android; ./gradlew assembleDebug).
# The API and admin tokens are read from the app into environment variables and never printed; output is
# filtered for anything shaped like an Anthropic token.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
export CARAPACE_FLAVOR=${CARAPACE_FLAVOR:-opencarapace}
CARAPACE_FLAVOR=${CARAPACE_FLAVOR:-opencarapace}  # OpenCode runs only in OpenCarapace
. "$here/flavor.sh" "$@"
set -- ${flavor_args[@]+"${flavor_args[@]}"}
install=1 keep=0
for a in "$@"; do
    case $a in
        --no-install) install=0 ;;
        --keep-running) keep=1 ;;
        *) echo "usage: $0 [--flavor=carapace|opencarapace] [--no-install] [--keep-running]" >&2; exit 2 ;;
    esac
done

if [ "$install" = 1 ]; then
    [ -f "$apk" ] || { echo "no APK at $apk (build it first)" >&2; exit 1; }
    adb install -r "$apk" >/dev/null
fi
adb shell am force-stop "$pkg"
adb shell am start -n "$activity" --ez start_server true >/dev/null
adb forward tcp:$port tcp:$port >/dev/null
adb forward tcp:$site_port tcp:$site_port >/dev/null # static sites
cleanup() {
    if [ "$keep" = 0 ]; then
        adb shell am force-stop "$pkg" || true
        adb forward --remove tcp:$port 2>/dev/null || true
        adb forward --remove tcp:$site_port 2>/dev/null || true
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
python3 -I -u "$here/opencode_test.py" 2>&1 | sed -uE 's/sk-(ant|or)-[A-Za-z0-9_-]*/[redacted]/g'
exit "${PIPESTATUS[0]}"
