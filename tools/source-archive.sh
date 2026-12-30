#!/bin/sh
# The complete sources of a commit as one reproducible .tar.xz, for a release (docs/licensing.md →
# Source for the APK): the repository plus the native/proot submodule at its pinned commit, which
# GitHub's own "Source code" archives leave out. Modelled on Ratbox's tools/source-archive.sh.
#
#   tools/source-archive.sh [--tarballs] OUT.tar.xz [PREFIX]
#     PREFIX:     the archive's top directory (default carapace-<git describe>)
#     --tarballs: also the third-party tarballs native/build.sh downloads (talloc,
#                 libandroid-shmem), fetched by its `fetch` mode and checked against their pinned
#                 SHA-256s, in PREFIX/third-party/ with SHA256SUMS (copy them to
#                 $RATBOX_CACHE/dl/ to build offline)
#
# Needs a checkout with the submodule initialised (git submodule update --init) and its tags (a
# full clone, not --depth 1: native/build.sh names proot's version after its tag). Sources come
# from the committed trees (git archive), not the working tree, so build outputs and uncommitted
# files stay out. Entries are sorted, owned by 0/0 and dated at the commit time
# (SOURCE_DATE_EPOCH if set), so the same commit gives the same bytes. .source-info at the top
# records what native/build.sh otherwise asks git for (proot's tag), so the archive builds the
# same proot without a .git. The seed's Debian sources are a separate file
# (rootfs/bootstrap/seed-sources.sh); the seed itself is rebuilt from the pinned snapshot
# (rootfs/bootstrap/seed.sh, checked against the committed seed.sha256).
set -eu

TARBALLS=
[ "${1:-}" != --tarballs ] || { TARBALLS=1; shift; }
[ $# -ge 1 ] || { sed -n '2,24p' "$0" >&2; exit 2; }
OUT=$1
ROOT=$(cd "$(dirname "$0")/.." && pwd)
PREFIX=${2:-carapace-$(git -C "$ROOT" describe --tags --always)}
: "${SOURCE_DATE_EPOCH:=$(git -C "$ROOT" log -1 --format=%ct HEAD)}"
case $PREFIX in */*|.*|'') echo "source-archive.sh: bad PREFIX: $PREFIX" >&2; exit 2 ;; esac
[ -n "$(git -C "$ROOT" status --porcelain --untracked-files=no)" ] &&
	echo "source-archive.sh: note: uncommitted changes are not in the archive (it's HEAD's tree)" >&2

TMP=$(mktemp -d "${TMPDIR:-/tmp}/carapace-src.XXXXXX")
trap 'rm -rf "$TMP"' EXIT INT TERM
mkdir -p "$TMP/$PREFIX"
git -C "$ROOT" archive --format=tar HEAD | tar -x -C "$TMP/$PREFIX"
# Every submodule, recursively, at the commit HEAD pins (not whatever is checked out).
git -C "$ROOT" ls-tree -r HEAD | awk '$2 == "commit" { print $3, $4 }' | while read -r sha path; do
	[ -e "$ROOT/$path/.git" ] || { echo "source-archive.sh: submodule $path not initialised (git submodule update --init)" >&2; exit 1; }
	git -C "$ROOT/$path" cat-file -e "$sha^{commit}" 2>/dev/null ||
		{ echo "source-archive.sh: submodule $path lacks commit $sha (git submodule update)" >&2; exit 1; }
	mkdir -p "$TMP/$PREFIX/$path"
	git -C "$ROOT/$path" archive --format=tar "$sha" | tar -x -C "$TMP/$PREFIX/$path"
done
PROOT_SHA=$(git -C "$ROOT" ls-tree HEAD native/proot | awk '{ print $3 }')
PROOT_DESCRIBE=$(git -C "$ROOT/native/proot" describe --tags --always --abbrev=8 "$PROOT_SHA")
case $PROOT_DESCRIBE in v*|[0-9]*) ;; *) echo "source-archive.sh: native/proot has no tags (a shallow clone?): version $PROOT_DESCRIBE" >&2; exit 1 ;; esac

# What native/build.sh would ask git for (keep in sync with it), so the archive builds the same.
{
	echo "COMMIT=$(git -C "$ROOT" rev-parse HEAD)"
	echo "PROOT_DESCRIBE=$PROOT_DESCRIBE"
} > "$TMP/$PREFIX/.source-info"

if [ -n "$TARBALLS" ]; then
	# A cache of its own, so only what native/build.sh pins (and verifies) goes in.
	RATBOX_CACHE=$TMP/cache "$TMP/$PREFIX/native/build.sh" fetch > "$TMP/fetch.log" 2>&1 || { cat "$TMP/fetch.log" >&2; exit 1; }
	mkdir -p "$TMP/$PREFIX/third-party"
	cp "$TMP"/cache/dl/* "$TMP/$PREFIX/third-party/"
	(cd "$TMP/cache/dl" && LC_ALL=C sha256sum ./* | sed 's|  \./|  |') > "$TMP/$PREFIX/third-party/SHA256SUMS"
fi

LC_ALL=C tar -C "$TMP" --sort=name --format=pax --mtime="@$SOURCE_DATE_EPOCH" \
	--owner=0 --group=0 --numeric-owner --mode='u+rw,go=rX' \
	--pax-option='exthdr.name=%d/PaxHeaders/%f,delete=atime,delete=ctime' \
	-cf - "$PREFIX" | xz -6 -T1 > "$OUT.part"
mv "$OUT.part" "$OUT"
echo "source-archive.sh: $OUT ($(stat -c %s "$OUT") bytes, $PREFIX, proot $PROOT_DESCRIBE)"
