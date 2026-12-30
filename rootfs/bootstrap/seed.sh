#!/bin/sh
# Build the seed the app ships in its APK (rootfs/README.md → The seed): the
# smallest Debian tree that can build Carapace's Linux system on the phone with apt. mmdebstrap's
# `apt` variant (Essential + apt: 69 packages) as rootfs/build.sh runs it (unshare mode, the same
# dpkg excludes, qemu for arm64), from the pinned snapshot (rootfs/snapshot) so the seed is the
# same every time, plus the apt and dpkg settings of the final system. Hard links become copies
# (the app can't make them). The phone then installs packages.txt from deb.debian.org.
#
# Usage: rootfs/bootstrap/seed.sh [--snapshot TS] [--out DIR]
# Output (DIR, default rootfs/bootstrap/out/): seed.tar.xz (android/app/build.gradle packs it),
#   seed.tar.xz.sha256, seed.packages (name<TAB>version<TAB>source<TAB>source version),
#   seed.json (also in the seed as /etc/carapace-seed.json)
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
ROOTFS=$(cd "$HERE/.." && pwd)
SNAPSHOT=
OUT=$HERE/out
while [ $# -gt 0 ]; do
	case $1 in
	--snapshot) SNAPSHOT=$2; shift 2 ;;
	--snapshot=*) SNAPSHOT=${1#*=}; shift ;;
	--out) OUT=$2; shift 2 ;;
	--out=*) OUT=${1#*=}; shift ;;
	-h|--help) sed -n '2,13p' "$0"; exit 0 ;;
	*) echo "unknown argument: $1" >&2; exit 2 ;;
	esac
done
die() { echo "seed.sh: $*" >&2; exit 1; }
[ -n "$SNAPSHOT" ] || SNAPSHOT=$(sed -e 's/#.*//' "$ROOTFS/snapshot" | tr -d ' \t' | grep . | head -n 1)
echo "$SNAPSHOT" | grep -Eqx '[0-9]{8}T[0-9]{6}Z' || die "bad snapshot: $SNAPSHOT (want YYYYMMDDTHHMMSSZ)"
CACHE=${CARAPACE_CACHE:-$HOME/.cache/carapace}
if command -v mmdebstrap >/dev/null; then MMDEBSTRAP=mmdebstrap
elif [ -x "$CACHE/mmdebstrap/usr/bin/mmdebstrap" ]; then MMDEBSTRAP=$CACHE/mmdebstrap/usr/bin/mmdebstrap
else die "mmdebstrap not found; run rootfs/fetch-mmdebstrap.sh"; fi
[ -d "$CACHE/mmdebstrap/perl" ] && export PERL5LIB="$CACHE/mmdebstrap/perl${PERL5LIB:+:$PERL5LIB}"
for t in xz sha256sum python3 dpkg-query; do command -v "$t" >/dev/null || die "missing host tool: $t"; done

MIRROR=http://snapshot.debian.org/archive/debian/$SNAPSHOT
SECURITY_MIRROR=http://snapshot.debian.org/archive/debian-security/$SNAPSHOT
SOURCE_DATE_EPOCH=$(date -u -d "$(echo "$SNAPSHOT" | sed -E 's/^(....)(..)(..)T(..)(..)(..)Z$/\1-\2-\3 \4:\5:\6 UTC/')" +%s)
export SOURCE_DATE_EPOCH
mkdir -p "$OUT"

STAGE=$(mktemp -d "${TMPDIR:-/tmp}/carapace-seed.XXXXXX")
trap 'rm -rf "$STAGE"' EXIT INT TERM
mkdir "$STAGE/bin"
command -v mmtarfilter >/dev/null || cp "$CACHE/mmdebstrap/usr/bin/mmtarfilter" "$STAGE/bin/"
PATH=$STAGE/bin:$PATH
QEMU=
if [ "$(uname -m)" != aarch64 ]; then
	BINFMT=/proc/sys/fs/binfmt_misc/qemu-aarch64
	grep -qx enabled "$BINFMT" 2>/dev/null || die "no qemu-aarch64 binfmt handler (install qemu-user-static + its binfmt package)"
	if ! grep -q '^flags:.*F' "$BINFMT"; then
		QEMU=$(sed -n 's/^interpreter //p' "$BINFMT")
		cp "$QEMU" "$STAGE/qemu"
	fi
fi
python3 -c 'import json, sys; print(json.dumps({"name": "carapace-seed", "variant": "apt", "suite": "trixie", "arch": "arm64",
  "snapshot": sys.argv[1], "built": sys.argv[2], "mirror": sys.argv[3]}))' \
	"$SNAPSHOT" "$(date -u -d "@$SOURCE_DATE_EPOCH" +%Y-%m-%dT%H:%M:%SZ)" "$MIRROR" > "$STAGE/seed.json"
# The final system's apt/dpkg settings (as hooks/customize50-carapace.sh writes them), so the
# phone's apt run behaves like the host build: no Recommends, no docs/man/locales, deb.debian.org.
cat > "$STAGE/seed-hook.sh" <<'HOOK'
#!/bin/sh
set -eu
R=$1
mkdir -p "$R/usr/share/man/man1"
printf 'APT::Install-Recommends "false";\nAPT::Install-Suggests "false";\nAcquire::Languages "none";\n' > "$R/etc/apt/apt.conf.d/90carapace"
cat > "$R/etc/dpkg/dpkg.cfg.d/01-carapace-nodoc" <<'DPKG'
# Carapace: no docs, man pages or translations (copyright files stay).
path-exclude=/usr/share/man/*
path-exclude=/usr/share/info/*
path-exclude=/usr/share/locale/*
path-include=/usr/share/locale/locale.alias
path-exclude=/usr/share/doc/*
path-include=/usr/share/doc/*/copyright
path-exclude=/usr/share/lintian/*
DPKG
rm -f "$R/etc/resolv.conf" "$R/etc/apt/sources.list"
printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > "$R/etc/resolv.conf"
cat > "$R/etc/apt/sources.list.d/debian.sources" <<'SRC'
Types: deb
URIs: http://deb.debian.org/debian
Suites: trixie trixie-updates
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg

Types: deb
URIs: http://deb.debian.org/debian-security
Suites: trixie-security
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg
SRC
rm -f "$R/etc/apt/apt.conf.d/99mmdebstrap" "$R/etc/dpkg/dpkg.cfg.d/99mmdebstrap"
rm -f "$R"/var/cache/debconf/*-old "$R"/var/lib/dpkg/*-old
rm -rf "$R"/usr/share/man/man1/* "$R"/var/log/apt/*
HOOK
chmod -R a+rX "$STAGE"; chmod 755 "$STAGE/seed-hook.sh"

TAR=$STAGE/seed.tar
start=$(date +%s)
echo "== seed from $MIRROR"
# shellcheck disable=SC2046
"$MMDEBSTRAP" --mode=unshare --arch=arm64 --variant=apt --format=tar \
	--aptopt='Acquire::Languages "none"' --aptopt='APT::Install-Recommends "false"' \
	--aptopt='Acquire::Check-Valid-Until "false"' --aptopt='Acquire::Retries "5"' \
	--dpkgopt='path-exclude=/usr/share/man/*' --dpkgopt='path-exclude=/usr/share/info/*' \
	--dpkgopt='path-exclude=/usr/share/locale/*' --dpkgopt='path-include=/usr/share/locale/locale.alias' \
	--dpkgopt='path-exclude=/usr/share/doc/*' --dpkgopt='path-include=/usr/share/doc/*/copyright' \
	--dpkgopt='path-exclude=/usr/share/lintian/*' \
	${QEMU:+--setup-hook="mkdir -p \"\$1$(dirname "$QEMU")\" && cp $STAGE/qemu \"\$1$QEMU\""} \
	--customize-hook="$STAGE/seed-hook.sh \"\$1\"" \
	--customize-hook="cp $STAGE/seed.json \"\$1/etc/carapace-seed.json\" && chmod 644 \"\$1/etc/carapace-seed.json\"" \
	${QEMU:+--customize-hook="rm -f \"\$1$QEMU\""} \
	--skip=output/dev,check/qemu \
	trixie "$TAR" \
	"deb $MIRROR trixie main" "deb $MIRROR trixie-updates main" "deb $SECURITY_MIRROR trixie-security main"
python3 -I "$HERE/dehardlink.py" "$TAR" "$STAGE/seed2.tar"
# One thread and a fixed level: the same tar gives the same .xz on any host.
xz -6 -T1 -c "$STAGE/seed2.tar" > "$OUT/seed.tar.xz.part"
mv "$OUT/seed.tar.xz.part" "$OUT/seed.tar.xz"
(cd "$OUT" && sha256sum seed.tar.xz > seed.tar.xz.sha256)
cp "$STAGE/seed.json" "$OUT/seed.json"
adm=$(mktemp -d "$STAGE/adm.XXXXXX")
tar -xf "$STAGE/seed2.tar" -C "$adm" ./var/lib/dpkg/status
# name, version, source package, source version (the corresponding source: seed-sources.sh)
dpkg-query --admindir="$adm/var/lib/dpkg" -W -f='${db:Status-Abbrev}\t${Package}\t${Version}\t${source:Package}\t${source:Version}\n' \
	| awk -F'\t' '$1 ~ /^ii/ {print $2"\t"$3"\t"$4"\t"$5}' > "$OUT/seed.packages"
echo "== seed in $(( $(date +%s) - start )) s"
echo "seed:     $OUT/seed.tar.xz ($(stat -c %s "$OUT/seed.tar.xz") bytes, tar $(stat -c %s "$STAGE/seed2.tar"))"
echo "sha256:   $(cut -d' ' -f1 "$OUT/seed.tar.xz.sha256")"
echo "packages: $(wc -l < "$OUT/seed.packages")"
# The APK build checks the seed against rootfs/bootstrap/seed.sha256 (committed): the same
# snapshot gives the same seed, so a mismatch means the snapshot or the seed's recipe changed.
if [ "$OUT" = "$HERE/out" ]; then
	if cmp -s "$OUT/seed.tar.xz.sha256" "$HERE/seed.sha256"; then echo "matches rootfs/bootstrap/seed.sha256"
	else cp "$OUT/seed.tar.xz.sha256" "$HERE/seed.sha256"; echo "rootfs/bootstrap/seed.sha256 updated: commit it with the snapshot"; fi
fi
