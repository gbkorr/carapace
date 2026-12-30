#!/bin/sh
# Build Carapace's rootfs on the host: Debian 13 (trixie) arm64, the same package list, hooks and
# files as the system the app builds on the phone, as a .tar.xz for testing (rootfs/README.md).
# Rootless: mmdebstrap --mode=unshare; arm64 maintainer scripts run through the host's
# qemu-aarch64 binfmt handler (or natively on an arm64 host). Claude Code
# itself is NOT in the image: the app downloads it from downloads.claude.ai (docs/design.md, Architecture).
# Adapted from Ratbox's guest/rootfs/build.sh.
#
# Usage: rootfs/build.sh [--version V] [--snapshot TS|none] [--out DIR] [--dry-run]
#        rootfs/build.sh --bump-snapshot [TS]
#   --packages  the package list (default: rootfs/packages.txt)
#   --version   image version in the file name (default: <UTC date of SOURCE_DATE_EPOCH>, YYYYMMDD)
#   --snapshot  build from snapshot.debian.org at TS (YYYYMMDDTHHMMSSZ): the same package versions
#               every time; also sets SOURCE_DATE_EPOCH to it. Default: the time pinned in
#               rootfs/snapshot. `none`: today's packages from deb.debian.org (not reproducible)
#   --out       output directory (default: rootfs/out)
#   --dry-run   mmdebstrap --simulate: apt resolves the package set from the mirror (downloads the
#               indices only; checks the mirror and apt options), builds nothing
#   --bump-snapshot  write TS (default: 12 hours ago, to the hour) into rootfs/snapshot after
#               checking snapshot.debian.org has it, then exit
# Env: SOURCE_DATE_EPOCH (default: snapshot time, else now), MIRROR, SECURITY_MIRROR,
#      CARAPACE_CACHE (default ~/.cache/carapace), XZ_OPT_LEVEL (default 6)
# Output: carapace-rootfs-<version>-arm64.tar.xz, .tar.xz.sha256, .packages (name<TAB>version)
set -eu

HERE=$(cd "$(dirname "$0")" && pwd)
OUT=$HERE/out
VERSION=
PACKAGES=$HERE/packages.txt
SNAPSHOT=
DRY_RUN=
BUMP=
SUITE=trixie
ARCH=arm64
SNAPSHOT_FILE=$HERE/snapshot

while [ $# -gt 0 ]; do
	case $1 in
	--version) VERSION=$2; shift 2 ;;
	--version=*) VERSION=${1#*=}; shift ;;
	--packages) PACKAGES=$2; shift 2 ;;
	--packages=*) PACKAGES=${1#*=}; shift ;;
	--snapshot) SNAPSHOT=$2; shift 2 ;;
	--snapshot=*) SNAPSHOT=${1#*=}; shift ;;
	--out) OUT=$2; shift 2 ;;
	--out=*) OUT=${1#*=}; shift ;;
	--dry-run) DRY_RUN=1; shift ;;
	--bump-snapshot) BUMP=now; shift; case ${1:-} in [0-9]*) BUMP=$1; shift ;; esac ;;
	--bump-snapshot=*) BUMP=${1#*=}; shift ;;
	-h|--help) sed -n '2,23p' "$0"; exit 0 ;;
	*) echo "unknown argument: $1" >&2; exit 2 ;;
	esac
done

die() { echo "build.sh: $*" >&2; exit 1; }

# snapshot.debian.org serves the latest snapshot at or before a given time.
SNAPSHOT_BASE=http://snapshot.debian.org/archive
valid_ts() { echo "$1" | grep -Eqx '[0-9]{8}T[0-9]{6}Z'; }
ts_epoch() {
	date -u -d "$(echo "$1" | sed -E 's/^([0-9]{4})([0-9]{2})([0-9]{2})T([0-9]{2})([0-9]{2})([0-9]{2})Z$/\1-\2-\3 \4:\5:\6 UTC/')" +%s
}
# Checks snapshot.debian.org has the suite at $1 (InRelease of trixie and trixie-security); prints its Date.
check_snapshot() {
	command -v curl >/dev/null || { echo "(curl not found: snapshot not checked)"; return 0; }
	for path in "debian/$1/dists/$SUITE" "debian-security/$1/dists/$SUITE-security"; do
		date_line=$(curl -fsSL --retry 3 --max-time 60 "$SNAPSHOT_BASE/$path/InRelease" | sed -n 's/^Date: //p' | head -n 1) \
			|| die "snapshot.debian.org has no $path/InRelease"
		[ -n "$date_line" ] || die "snapshot.debian.org: no Date in $path/InRelease"
		echo "  $path: $date_line"
	done
}

if [ -n "$BUMP" ]; then
	[ "$BUMP" = now ] && BUMP=$(date -u -d '12 hours ago' +%Y%m%dT%H0000Z)
	valid_ts "$BUMP" || die "bad snapshot time: $BUMP (want YYYYMMDDTHHMMSSZ)"
	[ "$(ts_epoch "$BUMP")" -le "$(date +%s)" ] || die "snapshot time $BUMP is in the future"
	echo "== checking snapshot.debian.org at $BUMP"
	check_snapshot "$BUMP"
	tmp=$SNAPSHOT_FILE.tmp
	grep '^#' "$SNAPSHOT_FILE" > "$tmp" 2>/dev/null || true
	echo "$BUMP" >> "$tmp"
	mv "$tmp" "$SNAPSHOT_FILE"
	echo "rootfs/snapshot: $BUMP (commit it with the image built from it)"
	exit 0
fi

# The pinned snapshot unless --snapshot says otherwise.
if [ -z "$SNAPSHOT" ]; then
	SNAPSHOT=$(sed -e 's/#.*//' "$SNAPSHOT_FILE" | tr -d ' \t' | grep . | head -n 1) || die "no snapshot time in $SNAPSHOT_FILE"
fi
[ "$SNAPSHOT" = none ] && SNAPSHOT=
[ -z "$SNAPSHOT" ] || valid_ts "$SNAPSHOT" || die "bad --snapshot: $SNAPSHOT (want YYYYMMDDTHHMMSSZ or none)"

# --- mmdebstrap: packaged (Debian/Ubuntu) or fetched by fetch-mmdebstrap.sh (Arch)
CACHE=${CARAPACE_CACHE:-$HOME/.cache/carapace}
if command -v mmdebstrap >/dev/null; then
	MMDEBSTRAP=mmdebstrap
elif [ -x "$CACHE/mmdebstrap/usr/bin/mmdebstrap" ]; then
	MMDEBSTRAP=$CACHE/mmdebstrap/usr/bin/mmdebstrap
	[ -d "$CACHE/mmdebstrap/perl" ] && export PERL5LIB="$CACHE/mmdebstrap/perl${PERL5LIB:+:$PERL5LIB}"
else
	die "mmdebstrap not found; install it (apt install mmdebstrap) or run $HERE/fetch-mmdebstrap.sh"
fi
for t in apt-get dpkg-query dpkg-deb xz sha256sum tar python3; do
	[ -n "$DRY_RUN" ] && case $t in xz|sha256sum|tar) continue ;; esac
	command -v "$t" >/dev/null || die "missing host tool: $t"
done

# --- Foreign-arch emulation. mmdebstrap checks it with arch-test; Arch Linux doesn't package
# that, so check the binfmt handler ourselves. Without binfmt's F flag the kernel opens the
# interpreter at exec time inside the chroot, so it's copied in for the build and removed after.
SKIP=output/dev
QEMU_HOOKS=
if [ "$(uname -m)" != aarch64 ]; then
	BINFMT=/proc/sys/fs/binfmt_misc/qemu-aarch64
	grep -qx enabled "$BINFMT" 2>/dev/null || die "no qemu-aarch64 binfmt handler (install qemu-user-static + its binfmt package)"
	command -v arch-test >/dev/null || SKIP=$SKIP,check/qemu
	if ! grep -q '^flags:.*F' "$BINFMT"; then
		QEMU=$(sed -n 's/^interpreter //p' "$BINFMT")
		[ -r "$QEMU" ] || die "binfmt interpreter $QEMU not readable"
		echo "== binfmt qemu-aarch64 has no F flag: copying $QEMU into the chroot for the build"
		QEMU_HOOKS=$QEMU
	fi
fi

# --- Mirrors and reproducibility knobs
if [ -n "$SNAPSHOT" ]; then
	MIRROR=${MIRROR:-$SNAPSHOT_BASE/debian/$SNAPSHOT}
	SECURITY_MIRROR=${SECURITY_MIRROR:-$SNAPSHOT_BASE/debian-security/$SNAPSHOT}
	SOURCE_DATE_EPOCH=${SOURCE_DATE_EPOCH:-$(ts_epoch "$SNAPSHOT")} || die "bad --snapshot: $SNAPSHOT"
	# A snapshot's Release files are past their Valid-Until; snapshot.debian.org is slow at times.
	set -- --aptopt='Acquire::Check-Valid-Until "false"' --aptopt='Acquire::Retries "5"'
else
	MIRROR=${MIRROR:-http://deb.debian.org/debian}
	SECURITY_MIRROR=${SECURITY_MIRROR:-http://deb.debian.org/debian-security}
	set --
fi
SOURCE_DATE_EPOCH=${SOURCE_DATE_EPOCH:-$(date +%s)}
export SOURCE_DATE_EPOCH
VERSION=${VERSION:-$(date -u -d "@$SOURCE_DATE_EPOCH" +%Y%m%d)}
case $VERSION in *[!A-Za-z0-9._-]*|'') die "bad --version: $VERSION" ;; esac

NAME=carapace-rootfs-$VERSION-$ARCH
[ -r "$PACKAGES" ] || die "no package list: $PACKAGES"
INCLUDE=$(sed -e 's/#.*//' "$PACKAGES" | tr -s ' \t\n' ',' | sed 's/^,//; s/,$//')
[ -n "$INCLUDE" ] || die "no packages in $PACKAGES"

mkdir -p "$OUT"
TAR=$OUT/$NAME.tar
# In unshare mode the namespace's root is a subordinate uid, which can't read a private home
# directory: stage the hooks and the files they copy world-readable.
STAGE=$(mktemp -d "${TMPDIR:-/tmp}/carapace-rootfs.XXXXXX")
trap 'rm -rf "$TAR" "$STAGE"' EXIT INT TERM
mkdir "$STAGE/hooks" "$STAGE/files"
cp "$HERE"/hooks/* "$STAGE/hooks/"
cp "$HERE/managed-settings.json" "$STAGE/files/"
cp -R "$HERE/files" "$STAGE/files/tree"
python3 -c 'import json,sys; json.load(open(sys.argv[1]))' "$STAGE/files/managed-settings.json" || die "managed-settings.json isn't JSON"
python3 -c 'import json, sys; k = ["name", "version", "built", "suite", "arch", "snapshot", "mirror"]
v = dict(zip(k, sys.argv[1:])); v["snapshot"] = v["snapshot"] or None; print(json.dumps(v))' \
	carapace-rootfs "$VERSION" "$(date -u -d "@$SOURCE_DATE_EPOCH" +%Y-%m-%dT%H:%M:%SZ)" "$SUITE" "$ARCH" "$SNAPSHOT" "$MIRROR" \
	> "$STAGE/files/carapace-rootfs.json"
[ -n "$QEMU_HOOKS" ] && cp "$QEMU_HOOKS" "$STAGE/files/qemu-aarch64-static"
# mmtarfilter (applies the dpkg path-excludes while extracting) runs as the namespace's root too.
if ! command -v mmtarfilter >/dev/null; then
	mkdir "$STAGE/bin"
	cp "$CACHE/mmdebstrap/usr/bin/mmtarfilter" "$STAGE/bin/"
	PATH=$STAGE/bin:$PATH
fi
chmod -R a+rX "$STAGE"
chmod 755 "$STAGE"/hooks/*

QEMU_ARGS=
if [ -n "$QEMU_HOOKS" ]; then
	QEMU_ARGS="--setup-hook=mkdir -p \"\$1$(dirname "$QEMU_HOOKS")\" && cp $STAGE/files/qemu-aarch64-static \"\$1$QEMU_HOOKS\""
fi

echo "== ${DRY_RUN:+simulating }$NAME (SOURCE_DATE_EPOCH=$SOURCE_DATE_EPOCH, mirror $MIRROR)"
start=$(date +%s)
# The dpkg excludes keep docs, man pages and translations out (copyright files stay). Build-only
# options land in 99mmdebstrap files, which hooks/customize90-cleanup.sh removes; the excludes are
# kept for later installs by hooks/customize50-carapace.sh.
# shellcheck disable=SC2086
"$MMDEBSTRAP" \
	--mode=unshare \
	--arch="$ARCH" \
	--variant=apt \
	--format=tar \
	--include="$INCLUDE" \
	--aptopt='Acquire::Languages "none"' \
	--aptopt='APT::Install-Recommends "false"' \
	--dpkgopt='path-exclude=/usr/share/man/*' \
	--dpkgopt='path-exclude=/usr/share/info/*' \
	--dpkgopt='path-exclude=/usr/share/locale/*' \
	--dpkgopt='path-include=/usr/share/locale/locale.alias' \
	--dpkgopt='path-exclude=/usr/share/doc/*' \
	--dpkgopt='path-include=/usr/share/doc/*/copyright' \
	--dpkgopt='path-exclude=/usr/share/lintian/*' \
	"$@" \
	${QEMU_ARGS:+"$QEMU_ARGS"} \
	--hook-dir="$STAGE/hooks" \
	${QEMU_HOOKS:+"--customize-hook=rm -f \"\$1$QEMU_HOOKS\""} \
	--skip="$SKIP" \
	${DRY_RUN:+--simulate} \
	"$SUITE" "$TAR" \
	"deb $MIRROR $SUITE main" \
	"deb $MIRROR $SUITE-updates main" \
	"deb $SECURITY_MIRROR $SUITE-security main"

if [ -n "$DRY_RUN" ]; then
	echo "== dry run: the package set resolves from $MIRROR; nothing built"
	exit 0
fi

echo "== compressing"
# Explicit block size: multi-threaded xz output then doesn't depend on the host's core count.
xz -"${XZ_OPT_LEVEL:-6}" -T0 --block-size=$((24 * 1024 * 1024)) -c "$TAR" > "$OUT/$NAME.tar.xz.part"
mv "$OUT/$NAME.tar.xz.part" "$OUT/$NAME.tar.xz"
(cd "$OUT" && sha256sum "$NAME.tar.xz" > "$NAME.tar.xz.sha256")

# --- Package list and numbers
adm=$(mktemp -d)
tar -xf "$TAR" -C "$adm" ./var/lib/dpkg/status
dpkg-query --admindir="$adm/var/lib/dpkg" -W -f='${db:Status-Abbrev}${Package}\t${Version}\n' \
	| awk -F'\t' '/^ii /{sub(/^ii +/,""); print $1"\t"$2}' > "$OUT/$NAME.packages"
rm -rf "$adm"

mib() { echo "$(( ($1 + 524288) / 1048576 )) MiB"; }
tar_bytes=$(stat -c %s "$TAR")
xz_bytes=$(stat -c %s "$OUT/$NAME.tar.xz")
echo "== done in $(( $(date +%s) - start )) s"
echo "image:        $OUT/$NAME.tar.xz"
echo "sha256:       $(cut -d' ' -f1 "$OUT/$NAME.tar.xz.sha256")"
echo "uncompressed: $(mib "$tar_bytes") (tar, $tar_bytes bytes)"
echo "compressed:   $(mib "$xz_bytes") ($xz_bytes bytes)"
echo "packages:     $(wc -l < "$OUT/$NAME.packages") (list: $OUT/$NAME.packages)"
