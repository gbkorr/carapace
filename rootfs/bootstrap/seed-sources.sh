#!/bin/sh
# The corresponding source of the seed in the APK (docs/licensing.md → The seed): Debian's source
# packages for the seed's 69 binary packages, plus what they were statically built with
# (Built-Using, Static-Built-Using: sqv's Rust crates and rustc), from snapshot.debian.org at the
# seed's pinned time, for upload beside a release (GPL-2.0 §3(a): the source "from the same place").
# apt checks every file against the snapshot's signed Sources indices (Debian's archive keyring).
#
# Usage: rootfs/bootstrap/seed-sources.sh [--out DIR]
#   reads rootfs/bootstrap/out/seed.tar.xz and seed.json (seed.sh makes them); refuses a seed that
#   isn't the committed rootfs/bootstrap/seed.sha256 (the one the APK carries). Run again, it only
#   fetches what's missing and drops files no source package of this seed names (an older pin's).
# Output (DIR, default rootfs/bootstrap/out/sources/): every .dsc and the files it names,
#   SOURCES (source package and version, why: the binary packages, or built-using),
#   SHA256SUMS, and seed-sources-<snapshot>.tar beside DIR (the files, uncompressed: they are)
# Host tools: apt-get (Arch: the apt package), tar, xz, python3, the Debian archive keyring.
set -eu
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=$HERE/out/sources
while [ $# -gt 0 ]; do
	case $1 in
	--out) OUT=$2; shift 2 ;;
	--out=*) OUT=${1#*=}; shift ;;
	-h|--help) sed -n '2,15p' "$0"; exit 0 ;;
	*) echo "unknown argument: $1" >&2; exit 2 ;;
	esac
done
die() { echo "seed-sources.sh: $*" >&2; exit 1; }
SEED=$HERE/out/seed.tar.xz
[ -r "$SEED" ] || die "no $SEED: run rootfs/bootstrap/seed.sh first"
want=$(cut -d' ' -f1 "$HERE/seed.sha256")
got=$(sha256sum "$SEED" | cut -d' ' -f1)
[ "$got" = "$want" ] || die "$SEED has SHA-256 $got, but the APK carries $want (rootfs/bootstrap/seed.sha256): rebuild the seed (seed.sh) first"
KEYRING=${KEYRING:-/usr/share/keyrings/debian-archive-keyring.gpg}
[ -r "$KEYRING" ] || die "keyring not found: $KEYRING (install debian-archive-keyring)"
command -v apt-get >/dev/null || die "apt-get not found"
TS=$(python3 -I -c 'import json, sys; print(json.load(open(sys.argv[1]))["snapshot"])' "$HERE/out/seed.json")

W=$(mktemp -d "${TMPDIR:-/tmp}/carapace-seed-src.XXXXXX")
trap 'rm -rf "$W"' EXIT INT TERM
mkdir -p "$W/lists/partial" "$W/cache/archives/partial" "$W/parts" "$W/prefs"
: > "$W/status"
cat > "$W/sources.list" <<EOF
deb-src [signed-by=$KEYRING] http://snapshot.debian.org/archive/debian/$TS trixie main
deb-src [signed-by=$KEYRING] http://snapshot.debian.org/archive/debian/$TS trixie-updates main
deb-src [signed-by=$KEYRING] http://snapshot.debian.org/archive/debian-security/$TS trixie-security main
EOF
apt() {
	apt-get -q -o Dir::Etc::SourceList="$W/sources.list" -o Dir::Etc::SourceParts="$W/parts" \
		-o Dir::Etc::Preferences=/dev/null -o Dir::Etc::PreferencesParts="$W/prefs" \
		-o Dir::State::Lists="$W/lists" -o Dir::State::status="$W/status" -o Dir::Cache="$W/cache" \
		-o Acquire::Check-Valid-Until=false -o Acquire::Retries=5 -o Acquire::Languages=none \
		-o APT::Sandbox::User="$(id -un)" -o Debug::NoLocking=1 "$@"
}

# What the seed holds: its dpkg status → source packages (and versions), with Built-Using.
tar -xOJf "$SEED" ./var/lib/dpkg/status > "$W/dpkg-status"
python3 -I - "$W/dpkg-status" > "$W/wanted" <<'PY'
import re, sys
need = {}
for para in open(sys.argv[1]).read().split("\n\n"):
    f = {}
    key = None
    for line in para.splitlines():
        if line[:1] in " \t" and key:
            f[key] += " " + line.strip()
        elif ":" in line:
            key, _, v = line.partition(":")
            f[key] = v.strip()
    if not f.get("Package") or not f.get("Status", "").endswith(" installed"):
        continue
    src, ver = f["Package"], f["Version"]
    if "Source" in f:
        m = re.match(r"(\S+)(?: \((\S+)\))?", f["Source"])
        src, ver = m.group(1), m.group(2) or ver
    need.setdefault((src, ver), set()).add(f["Package"])
    for k in ("Built-Using", "Static-Built-Using"):
        for m in re.finditer(r"([a-z0-9][a-z0-9+.-]*) \(= ([^)]+)\)", f.get(k, "")):
            need.setdefault((m.group(1), m.group(2)), set()).add("built-using:" + f["Package"])
for (src, ver), why in sorted(need.items()):
    print(f"{src}\t{ver}\t{','.join(sorted(why))}")
PY
echo "== $(wc -l < "$W/wanted") source packages for the seed (snapshot $TS)"
apt update > "$W/update.log" 2>&1 || { tail -20 "$W/update.log" >&2; die "apt-get update from snapshot.debian.org failed"; }
mkdir -p "$OUT"
cd "$OUT"
missing=0
while IFS="$(printf '\t')" read -r src ver why; do
	if ls "${src}_$(echo "$ver" | sed 's/^[0-9]*://').dsc" >/dev/null 2>&1; then continue; fi
	apt source --download-only "$src=$ver" > "$W/src.log" 2>&1 || { echo "MISSING $src $ver ($why)" >&2; tail -3 "$W/src.log" >&2; missing=$((missing + 1)); }
done < "$W/wanted"
cp "$W/wanted" SOURCES
# Only this seed's files: the .dsc of each wanted source package and the files it names.
python3 -I - "$W/wanted" <<'PY'
import os, re, sys
keep = {"SOURCES", "SHA256SUMS"}
for line in open(sys.argv[1]):
    src, ver, _ = line.rstrip("\n").split("\t")
    dsc = f"{src}_{re.sub(r'^[0-9]+:', '', ver)}.dsc"
    keep.add(dsc)
    if os.path.exists(dsc):
        files = re.search(r"^Files:\n((?: .*\n?)*)", open(dsc, encoding="utf-8", errors="replace").read(), re.M)
        keep.update(l.split()[-1] for l in (files.group(1).splitlines() if files else []) if l.strip())
for f in sorted(os.listdir(".")):
    if os.path.isfile(f) and f not in keep:
        print(f"dropped (not this seed's): {f}")
        os.remove(f)
PY
[ "$missing" = 0 ] || die "$missing source packages not found (no archive made)"
find . -maxdepth 1 -type f ! -name SHA256SUMS ! -name SOURCES -printf '%f\n' | sort | xargs sha256sum > SHA256SUMS
TAR=$(dirname "$OUT")/seed-sources-$TS.tar
tar -cf "$TAR" --sort=name --owner=0 --group=0 --numeric-owner --mtime=@0 -C "$(dirname "$OUT")" "$(basename "$OUT")"
echo "== $(wc -l < SHA256SUMS) files, $(du -sh . | cut -f1) in $OUT; archive: $TAR ($(stat -c %s "$TAR") bytes)"
