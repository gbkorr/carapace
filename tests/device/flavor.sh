# Sourced by the device scripts (tests/device/*.sh, tests/web/phone-e2e.sh): which app they drive.
# The flavor comes from --flavor=NAME (taken out of "$@" by flavor_args) or
# CARAPACE_FLAVOR, default carapace. Sets pkg, activity, apk, port, site_port and cookie (the cookies'
# prefix), and exports them to the Python/Node tests as CARAPACE_PKG, CARAPACE_SITE_PORT and
# CARAPACE_COOKIE (CARAPACE_URL is the script's own).
flavor=${CARAPACE_FLAVOR:-carapace}
flavor_args=()
for _a in "$@"; do
    case $_a in
        --flavor=*) flavor=${_a#--flavor=} ;;
        *) flavor_args+=("$_a") ;;
    esac
done
case $flavor in
    carapace) pkg=io.github.gbkorr.carapace port=8642 site_port=8643 ;;
    opencarapace) pkg=io.github.gbkorr.opencarapace port=8644 site_port=8645 ;;
    *) echo "unknown flavor: $flavor (carapace, opencarapace)" >&2; exit 2 ;;
esac
cookie=$flavor
# The classes keep the carapace package in both apps (the namespace), so not "$pkg/.MainActivity".
activity=$pkg/io.github.gbkorr.carapace.MainActivity
apk=$repo/android/app/build/outputs/apk/$flavor/debug/app-$flavor-debug.apk
export CARAPACE_PKG=$pkg CARAPACE_SITE_PORT=$site_port CARAPACE_COOKIE=$cookie CARAPACE_FLAVOR=$flavor
