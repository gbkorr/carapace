#!/bin/sh
# (Adapted from Ratbox's guest/rootfs/fetch-mmdebstrap.sh, the project Carapace was forked from.)
# Fetch mmdebstrap from Debian's own archive into a user-local cache, verified
# through Debian's signed chain: InRelease (gpgv, Debian archive keyring) ->
# Packages.xz (SHA256 from InRelease) -> mmdebstrap .deb (SHA256 from Packages).
# No root needed. Only for hosts without a packaged mmdebstrap (Arch: the AUR
# package's upstream was unreachable); on Debian/Ubuntu just `apt install mmdebstrap`.
#
# Usage: rootfs/fetch-mmdebstrap.sh
# Result: $CARAPACE_CACHE/mmdebstrap/usr/bin/mmdebstrap (rootfs/build.sh finds it there)
# Env:    CARAPACE_CACHE  (default ~/.cache/carapace)
#         MIRROR        (default https://deb.debian.org/debian)
#         SUITE         (default trixie)
#         KEYRING       (default /usr/share/keyrings/debian-archive-keyring.gpg;
#                        it must hold every key that signs InRelease, or gpgv fails)
set -eu

CACHE=${CARAPACE_CACHE:-$HOME/.cache/carapace}
MIRROR=${MIRROR:-https://deb.debian.org/debian}
SUITE=${SUITE:-trixie}
KEYRING=${KEYRING:-/usr/share/keyrings/debian-archive-keyring.gpg}
DEST=$CACHE/mmdebstrap

for t in curl gpgv xz sha256sum dpkg-deb awk; do
	command -v "$t" >/dev/null || { echo "missing host tool: $t" >&2; exit 1; }
done
[ -r "$KEYRING" ] || { echo "keyring not found: $KEYRING (install debian-archive-keyring)" >&2; exit 1; }

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT INT TERM

# 1. InRelease, signature-checked. Only gpgv's --output (the signed text) is parsed.
curl -fsSL -o "$WORK/InRelease" "$MIRROR/dists/$SUITE/InRelease"
gpgv --quiet --keyring "$KEYRING" --output "$WORK/Release" "$WORK/InRelease" 2>"$WORK/gpgv.log" || { cat "$WORK/gpgv.log" >&2; exit 1; }

# 2. Packages index for arch "all" (mmdebstrap is Architecture: all).
idx=main/binary-all/Packages.xz
want=$(awk -v f="$idx" '/^SHA256:/{s=1;next} /^[^ ]/{s=0} s && $3==f {print $1}' "$WORK/Release")
[ -n "$want" ] || { echo "no SHA256 for $idx in Release" >&2; exit 1; }
curl -fsSL -o "$WORK/Packages.xz" "$MIRROR/dists/$SUITE/$idx"
echo "$want  $WORK/Packages.xz" | sha256sum -c --quiet -
xz -d "$WORK/Packages.xz"

# 3. The .deb, checked against the Packages entry.
set -- $(awk '
	/^Package: /{p=($2=="mmdebstrap")}
	p && /^Version: /{v=$2}
	p && /^Filename: /{f=$2}
	p && /^SHA256: /{h=$2}
	/^$/{if(p && f){print v, f, h; exit} p=0}' "$WORK/Packages")
[ $# -eq 3 ] || { echo "mmdebstrap not found in $SUITE Packages" >&2; exit 1; }
ver=$1 file=$2 sha=$3
if [ -x "$DEST/usr/bin/mmdebstrap" ] && [ "$(cat "$DEST/VERSION" 2>/dev/null)" = "$ver" ]; then
	echo "mmdebstrap $ver already in $DEST"
	exit 0
fi
curl -fsSL -o "$WORK/mmdebstrap.deb" "$MIRROR/$file"
echo "$sha  $WORK/mmdebstrap.deb" | sha256sum -c --quiet -

# 4. Unpack (no install, no maintainer scripts).
rm -rf "$DEST.new"
dpkg-deb -x "$WORK/mmdebstrap.deb" "$DEST.new"
echo "$ver" > "$DEST.new/VERSION"

# 5. mmdebstrap does `require "syscall.ph"` and "sys/ioctl.ph". Debian's perl
#    ships these; Arch's doesn't. Generate them with h2ph into $DEST/perl
#    (build.sh adds it to PERL5LIB). _FORTIFY_SOURCE is dropped from the
#    prelude because it only triggers a bogus "requires -O" warning.
if ! perl -e 'require "syscall.ph"; require "sys/ioctl.ph"' 2>/dev/null; then
	H2PH=$(command -v h2ph || echo /usr/bin/core_perl/h2ph)
	[ -x "$H2PH" ] || { echo "host perl lacks syscall.ph and h2ph is missing" >&2; exit 1; }
	mkdir -p "$DEST.new/perl"
	# h2ph -a chases every #include and complains about headers this host lacks
	# (e.g. gnu/stubs-x32.h); harmless, the require check below is what counts.
	(cd /usr/include && "$H2PH" -d "$DEST.new/perl" -a syscall.h sys/ioctl.h >/dev/null 2>&1) || true
	sed -i '/_FORTIFY_SOURCE/d' "$DEST.new/perl/_h2ph_pre.ph"
	PERL5LIB="$DEST.new/perl" perl -e 'require "syscall.ph"; require "sys/ioctl.ph"; &SYS_unshare or die'
fi
rm -rf "$DEST"
mv "$DEST.new" "$DEST"
echo "mmdebstrap $ver -> $DEST/usr/bin/mmdebstrap (sha256 $sha)"
