#!/bin/sh
# Carapace's Linux system, built and updated on the phone (rootfs/README.md → Built
# on the phone). Runs inside the tree under the app's fake-root proot (Proot.setupCommand), with
# the APK's files staged at /mnt/stage (this script, packages.txt, hooks/, files/ as build.sh
# stages them) and logs in /mnt/out. What mmdebstrap's apt variant does after Essential (the seed
# is that part), then build.sh's customize hooks with R=/.
#
#   guest.sh build     the seed → the full system: apt-get install of packages.txt
#   guest.sh check     apt-get update, then what an upgrade would install (carapace:inst lines)
#   guest.sh upgrade   in place: dist-upgrade, packages.txt's new names, autoremove, the hooks
#   guest.sh refresh   only the hooks (the APK's managed files changed)
#
# Every step first finishes an interrupted dpkg run (dpkg --configure -a, apt-get -f install), so
# a killed build or upgrade resumes by running the same step again; apt keeps finished downloads.
# stdout is for the app (core/AptStatus.kt): "carapace:phase NAME", apt's APT::Status-Fd lines
# (dlstatus:, pmstatus:, pmerror:, pmconffile:), "carapace:inst PKG OLD NEW", "carapace:log LINE"
# (the end of a failed command's log). apt's own output goes to /mnt/out/<step>.log.
set -eu
STEP=${1:?step}
S=/mnt/stage
O=/mnt/out
LOG=$O/$STEP.log
export DEBIAN_FRONTEND=noninteractive DEBCONF_NONINTERACTIVE_SEEN=true LC_ALL=C.UTF-8
: > "$LOG"

phase() { echo "carapace:phase $1"; echo "== $1 $(date -u +%H:%M:%S)" >> "$LOG"; }
fail() {
	tail -n 25 "$LOG" | sed 's/^/carapace:log /'
	echo "carapace:error $1"
	exit 1
}
PKGS=$(sed -e 's/#.*//' "$S/packages.txt" | tr -s ' \t\n' ' ')
[ -n "$(echo "$PKGS" | tr -d ' ')" ] || fail "no packages in packages.txt"

# Build-only settings, gone again when the step ends: retries for the mirror, and no services
# start from maintainer scripts (mmdebstrap does the same).
cleanup() { rm -f /etc/apt/apt.conf.d/98carapace-build /usr/sbin/policy-rc.d; }
trap cleanup EXIT
printf 'Acquire::Retries "5";\nDpkg::Use-Pty "false";\n' > /etc/apt/apt.conf.d/98carapace-build
printf '#!/bin/sh\nexit 101\n' > /usr/sbin/policy-rc.d
chmod 755 /usr/sbin/policy-rc.d

apt_status() { # apt-get with its status lines on stdout, the rest in the log
	apt-get -o APT::Status-Fd=3 "$@" 3>&1 >> "$LOG" 2>&1
}
DPKG_OPTS="-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold"

recover() {
	if [ -n "$(ls -A /var/lib/dpkg/updates 2>/dev/null)" ] || [ -n "$(dpkg --audit 2>/dev/null)" ]; then
		phase recovering
		dpkg --configure -a >> "$LOG" 2>&1 || echo "(dpkg --configure -a failed; apt-get -f install next)" >> "$LOG"
		# shellcheck disable=SC2086
		apt-get -y $DPKG_OPTS -f install >> "$LOG" 2>&1 || fail "couldn't repair an interrupted install (apt-get -f install)"
	fi
}

update() {
	phase updating
	apt-get update >> "$LOG" 2>&1 || fail "apt-get update failed (no network, or Debian's mirror didn't answer)"
}

hooks() {
	phase configuring
	sh "$S/hooks/customize50-carapace.sh" / >> "$LOG" 2>&1 || fail "the Carapace hook failed"
	sh "$S/hooks/customize90-cleanup.sh" / >> "$LOG" 2>&1 || fail "the cleanup hook failed"
}

tidy() { # what mmdebstrap's own cleanup removes; the downloaded .debs too
	apt-get clean
	rm -rf /var/lib/apt/lists/* /var/cache/apt/*.bin /var/cache/ldconfig/aux-cache
	mkdir -p /var/lib/apt/lists/partial
	rm -f /var/log/dpkg.log /var/log/alternatives.log /var/log/apt/*
}

case $STEP in
build)
	recover
	update
	phase downloading
	# shellcheck disable=SC2086
	apt_status install -y --download-only $PKGS || fail "downloading the packages failed"
	phase installing
	# shellcheck disable=SC2086
	apt_status install -y $DPKG_OPTS $PKGS || fail "installing the packages failed"
	hooks
	phase finishing
	tidy
	rm -rf /tmp/* /var/tmp/* /root/.cache /var/cache/debconf/tmp.ci
	# /run as mmdebstrap leaves it (maintainer scripts made systemd's and others' folders there).
	rm -rf /run/* && mkdir -p /run/lock/subsys
	: > /etc/machine-id
	;;
check)
	recover
	update
	phase checking
	# What dist-upgrade would install or upgrade, and packages.txt's names not installed yet.
	{ apt-get -s dist-upgrade 2>>"$LOG"
	  # shellcheck disable=SC2086
	  apt-get -s install $PKGS 2>>"$LOG"; } \
		| sed -n 's/^Inst \([^ ]*\) \[\([^]]*\)\] (\([^ ]*\) .*/carapace:inst \1 \2 \3/p; s/^Inst \([^ ]*\) (\([^ ]*\) .*/carapace:inst \1 - \2/p' \
		| sort -u
	tidy
	;;
upgrade)
	recover
	update
	phase downloading
	apt_status -y --download-only dist-upgrade || fail "downloading the updates failed"
	# shellcheck disable=SC2086
	apt_status -y --download-only install $PKGS || fail "downloading the updates failed"
	phase installing
	# shellcheck disable=SC2086
	apt_status -y $DPKG_OPTS dist-upgrade || fail "installing the updates failed"
	# shellcheck disable=SC2086
	apt_status -y $DPKG_OPTS install $PKGS || fail "installing new packages failed"
	# shellcheck disable=SC2086
	apt-get -y $DPKG_OPTS autoremove >> "$LOG" 2>&1 || fail "apt-get autoremove failed"
	hooks
	phase finishing
	tidy
	;;
refresh)
	recover
	hooks
	;;
*) echo "carapace:error unknown step $STEP"; exit 2 ;;
esac
echo "carapace:done"
