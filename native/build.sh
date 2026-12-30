#!/usr/bin/env bash
# Build proot (Termux fork) + its loader for Android arm64-v8a.
#
#   native/build.sh            # build into native/out/
#   native/build.sh clean      # remove native/build/ and native/out/
#   native/build.sh fetch      # only download and verify the pinned tarballs (no NDK needed)
#
# Outputs (the contract with android/, see native/README.md):
#   native/out/jniLibs/arm64-v8a/libproot.so         proot executable
#   native/out/jniLibs/arm64-v8a/libproot_loader.so  proot's loader (PROOT_LOADER)
#   native/out/licenses/                             license texts of what's linked in
#
# The proot submodule is never built in place: its committed HEAD is exported
# to native/build/, native/patches/proot/*.patch are applied in order, and the
# build runs there. Downloads are cached in ${RATBOX_CACHE:-~/.cache/ratbox}/dl.
set -euo pipefail

NATIVE_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO_DIR=$(dirname "$NATIVE_DIR")
# RATBOX_NATIVE_BUILD / RATBOX_NATIVE_OUT: alternative build and output dirs,
# e.g. for experimental builds that must not land where android/ picks them up.
BUILD_DIR="${RATBOX_NATIVE_BUILD:-$NATIVE_DIR/build}"
OUT_DIR="${RATBOX_NATIVE_OUT:-$NATIVE_DIR/out}"
ABI_OUT="$OUT_DIR/jniLibs/arm64-v8a"
CACHE_DIR="${RATBOX_CACHE:-$HOME/.cache/ratbox}/dl"

# --- Pinned inputs ------------------------------------------------------------
# proot: pinned by the submodule commit (native/proot), see native/README.md.
# talloc: same version and SHA-256 as Termux's libtalloc package.
TALLOC_VERSION=2.5.0
TALLOC_SHA256=912afa237510ae542a7733998eb18a12bcda35ab6729c8e2ddb43e8d0ebab007
TALLOC_URL="https://www.samba.org/ftp/talloc/talloc-$TALLOC_VERSION.tar.gz"
# libandroid-shmem: same version and SHA-256 as Termux's package; proot's --sysvipc
# shm helper uses it, so guest SysV segments can be attached by the X server (MIT-SHM).
SHMEM_VERSION=0.7
SHMEM_SHA256=1e5ff8459bc0a8c229dd8a94b27d119987e09ef3414331c2b5ebfff20b98e867
SHMEM_URL="https://github.com/termux/libandroid-shmem/archive/refs/tags/v$SHMEM_VERSION.tar.gz"

API=24          # minSdk the binaries are linked against (Termux uses 24 too)
JOBS=${JOBS:-$(nproc 2>/dev/null || echo 4)}

if [ "${1:-}" = clean ]; then
    rm -rf "$BUILD_DIR" "$OUT_DIR"
    exit 0
fi

fetch() { # name url sha256 -> $CACHE_DIR/name, verified
    local f="$CACHE_DIR/$1"
    mkdir -p "$CACHE_DIR"
    if ! echo "$3  $f" | sha256sum -c --status 2>/dev/null; then
        echo "==> downloading $1"
        curl -fL --retry 3 -o "$f.part" "$2"
        mv "$f.part" "$f"
    fi
    echo "$3  $f" | sha256sum -c --quiet
}
fetch_all() {
    fetch "talloc-$TALLOC_VERSION.tar.gz" "$TALLOC_URL" "$TALLOC_SHA256"
    fetch "libandroid-shmem-$SHMEM_VERSION.tar.gz" "$SHMEM_URL" "$SHMEM_SHA256"
}
if [ "${1:-}" = fetch ]; then # tools/source-archive.sh --tarballs
    fetch_all
    exit 0
fi

# proot's GNUmakefile runs plain `awk` on loader/loader-info.awk, which needs
# GNU awk (strtonum). Debian's default awk is mawk: install gawk.
if ! awk 'BEGIN { exit !(strtonum("0x10") == 16) }' 2>/dev/null; then
    echo "native/build.sh: 'awk' is not GNU awk (proot needs strtonum); install gawk" >&2
    exit 1
fi

# shellcheck source=../tools/env.sh
source "$REPO_DIR/tools/env.sh"
CC="$ANDROID_NDK_BIN/aarch64-linux-android$API-clang"
AR="$ANDROID_NDK_BIN/llvm-ar"
STRIP="$ANDROID_NDK_BIN/llvm-strip"
OBJCOPY="$ANDROID_NDK_BIN/llvm-objcopy"
OBJDUMP="$ANDROID_NDK_BIN/llvm-objdump"
READELF="$ANDROID_NDK_BIN/llvm-readelf"
[ -x "$CC" ] || { echo "build.sh: NDK compiler not found: $CC" >&2; exit 1; }

# Reproducibility: no absolute build paths in the output.
COMMON_CFLAGS="-O2 -fPIC -ffile-prefix-map=$BUILD_DIR=. -fdebug-prefix-map=$BUILD_DIR=."
PAGE_LDFLAGS="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"

rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR" "$CACHE_DIR"

# --- talloc (static) ----------------------------------------------------------
fetch_all
tar -xzf "$CACHE_DIR/talloc-$TALLOC_VERSION.tar.gz" -C "$BUILD_DIR"
TALLOC_SRC="$BUILD_DIR/talloc-$TALLOC_VERSION"

echo "==> configuring talloc (waf, cross)"
# waf is only used to generate config.h for the target. Answers as in Termux's
# libtalloc recipe; nothing is run on the build host.
cat > "$TALLOC_SRC/cross-answers.txt" <<'EOF'
Checking uname sysname type: "Linux"
Checking uname machine type: "dontcare"
Checking uname release type: "dontcare"
Checking uname version type: "dontcare"
Checking simple C program: OK
building library support: OK
Checking for large file support: OK
Checking for -D_FILE_OFFSET_BITS=64: OK
Checking for WORDS_BIGENDIAN: OK
Checking for C99 vsnprintf: OK
Checking for HAVE_SECURE_MKSTEMP: OK
rpath library support: OK
-Wl,--version-script support: FAIL
Checking correct behavior of strtoll: OK
Checking correct behavior of strptime: OK
Checking for HAVE_IFACE_GETIFADDRS: OK
Checking for HAVE_IFACE_IFCONF: OK
Checking for HAVE_IFACE_IFREQ: OK
Checking getconf LFS_CFLAGS: OK
Checking for large file support without additional flags: OK
Checking for working strptime: OK
Checking for HAVE_SHARED_MMAP: OK
Checking for HAVE_MREMAP: OK
Checking for HAVE_INCOHERENT_MMAP: OK
Checking getconf large file support flags work: OK
EOF
(
    cd "$TALLOC_SRC"
    CC="$CC" AR="$AR" CFLAGS="$COMMON_CFLAGS" \
        ./configure --prefix=/usr --disable-rpath --disable-python \
                    --cross-compile --cross-answers=cross-answers.txt \
        > configure.log 2>&1 || { tail -30 configure.log >&2; exit 1; }
)

echo "==> building libtalloc.a"
TALLOC_LIB="$BUILD_DIR/talloc-lib"
mkdir -p "$TALLOC_LIB"
for src in talloc.c lib/replace/replace.c; do
    "$CC" $COMMON_CFLAGS -D_GNU_SOURCE=1 -D_XOPEN_SOURCE_EXTENDED=1 -D__STDC_WANT_LIB_EXT1__=1 \
        -I"$TALLOC_SRC/bin/default" -I"$TALLOC_SRC" -I"$TALLOC_SRC/lib/replace" \
        -c "$TALLOC_SRC/$src" -o "$TALLOC_LIB/$(basename "$src" .c).o"
done
"$AR" rcsD "$TALLOC_LIB/libtalloc.a" "$TALLOC_LIB/talloc.o" "$TALLOC_LIB/replace.o"
cp "$TALLOC_SRC/talloc.h" "$TALLOC_LIB/"

# --- libandroid-shmem (static) ---------------------------------------------------
tar -xzf "$CACHE_DIR/libandroid-shmem-$SHMEM_VERSION.tar.gz" -C "$BUILD_DIR"
SHMEM_SRC="$BUILD_DIR/libandroid-shmem-$SHMEM_VERSION"
nshm=0
for p in "$NATIVE_DIR"/patches/libandroid-shmem/*.patch; do
    [ -f "$p" ] || continue
    echo "==> applying libandroid-shmem/$(basename "$p")"
    patch -d "$SHMEM_SRC" -p1 --batch --forward --no-backup-if-mismatch < "$p"
    nshm=$((nshm + 1))
done
echo "==> building libandroid-shmem.a"
SHMEM_LIB="$BUILD_DIR/shmem-lib"
mkdir -p "$SHMEM_LIB/sys"
# API 24 < 26: the /dev/ashmem path (a targetSdk-28 app may open it), which the X
# server's own copy of this library (Termux:X11's lorie) can size with ASHMEM_GET_SIZE.
"$CC" $COMMON_CFLAGS -std=c11 -D_GNU_SOURCE -Wall -c "$SHMEM_SRC/shmem.c" -o "$SHMEM_LIB/shmem.o"
"$AR" rcsD "$SHMEM_LIB/libandroid-shmem.a" "$SHMEM_LIB/shmem.o"
cp "$SHMEM_SRC/shm.h" "$SHMEM_LIB/sys/shm.h"

# --- proot ----------------------------------------------------------------------
[ -e "$NATIVE_DIR/proot/src/GNUmakefile" ] || {
    echo "build.sh: native/proot is empty; run: git submodule update --init native/proot" >&2
    exit 1
}
PROOT_SRC="$BUILD_DIR/proot"
mkdir -p "$PROOT_SRC"
if git -C "$NATIVE_DIR/proot" rev-parse --git-dir > /dev/null 2>&1; then
    git -C "$NATIVE_DIR/proot" archive --format=tar HEAD | tar -x -C "$PROOT_SRC"
    PROOT_VERSION="$(git -C "$NATIVE_DIR/proot" describe --tags --always --abbrev=8 HEAD)"
else
    # A release source archive (tools/source-archive.sh): no git, the tag was recorded there.
    cp -a "$NATIVE_DIR/proot/." "$PROOT_SRC/"
    PROOT_VERSION=$(sed -n 's/^PROOT_DESCRIBE=//p' "$REPO_DIR/.source-info" 2>/dev/null || true)
    [ -n "$PROOT_VERSION" ] || { echo "build.sh: native/proot is no git checkout and .source-info has no PROOT_DESCRIBE" >&2; exit 1; }
fi

npatches=0
shopt -s nullglob
for p in "$NATIVE_DIR"/patches/proot/*.patch; do
    echo "==> applying $(basename "$p")"
    patch -d "$PROOT_SRC" -p1 --batch --forward --no-backup-if-mismatch < "$p"
    npatches=$((npatches + 1))
done
shopt -u nullglob
# The Ratbox extensions (native/ext/): new sources only, hooked in by a patch.
cp -r "$NATIVE_DIR/ext" "$PROOT_SRC/src/ext"
VERSION_STRING="${PROOT_VERSION#v}-ratbox$((npatches + nshm))"

echo "==> building proot $VERSION_STRING"
# Variables passed in the environment are appended to by the GNUmakefile's +=;
# variables on the make command line replace the makefile's own values.
#  - PROOT_UNBUNDLE_LOADER: don't embed the loader; proot uses $PROOT_LOADER.
#    The compiled-in fallback is a deliberately bogus path, so a missing
#    PROOT_LOADER fails loudly instead of picking up some other loader.
#  - HAS_LOADER_32BIT= : skip the 32-bit (armv7) loader, arm64 guests only.
#  - GIT=false: don't let build.h take a version from the Ratbox repo.
#  - PROOT_WITH_LIBANDROID_SHMEM (as Termux builds it): the guest's SysV shm
#    segments are libandroid-shmem segments, which the X server can attach too
#    (MIT-SHM; native/README.md). PROOT_DONT_SHARE_LIBANDROID_SHMEM=1 in the
#    environment turns it off at run time (proot's own emulation then).
env \
    CPPFLAGS="-DARG_MAX=131072 -DVERSION=\\\"$VERSION_STRING\\\" -I$SHMEM_LIB -I$TALLOC_LIB" \
    CFLAGS="$COMMON_CFLAGS" \
    LDFLAGS="-L$TALLOC_LIB -L$SHMEM_LIB $PAGE_LDFLAGS" \
    LOADER_LDFLAGS="$PAGE_LDFLAGS" \
    make -C "$PROOT_SRC/src" -j"$JOBS" \
        CC="$CC" STRIP="$STRIP" OBJCOPY="$OBJCOPY" OBJDUMP="$OBJDUMP" \
        GIT=false HAS_LOADER_32BIT= PROOT_WITH_LIBANDROID_SHMEM=1 \
        PROOT_UNBUNDLE_LOADER=/PROOT_LOADER-is-not-set \
        proot loader/loader

# --- install ---------------------------------------------------------------------
rm -rf "$OUT_DIR"
mkdir -p "$ABI_OUT" "$OUT_DIR/licenses"
"$STRIP" --strip-all -o "$ABI_OUT/libproot.so"        "$PROOT_SRC/src/proot"
"$STRIP" --strip-all -o "$ABI_OUT/libproot_loader.so" "$PROOT_SRC/src/loader/loader"
chmod 755 "$ABI_OUT"/*.so
cp "$NATIVE_DIR/proot/COPYING" "$OUT_DIR/licenses/proot-COPYING"
cp "$TALLOC_SRC/LICENSE"       "$OUT_DIR/licenses/talloc-LICENSE"
cp "$SHMEM_SRC/LICENSE"        "$OUT_DIR/licenses/libandroid-shmem-LICENSE"
echo "$VERSION_STRING" > "$OUT_DIR/VERSION"

# --- checks ----------------------------------------------------------------------
fail=0
for so in "$ABI_OUT"/*.so; do
    bad=$("$READELF" -lW "$so" | awk '$1 == "LOAD" && $NF != "0x4000" { print }')
    if [ -n "$bad" ]; then echo "build.sh: $so has LOAD segments not 16 KB aligned:" >&2; echo "$bad" >&2; fail=1; fi
done
if "$READELF" -dW "$ABI_OUT/libproot.so" | grep -q 'NEEDED.*\(talloc\|shmem\)'; then
    echo "build.sh: libproot.so links talloc or libandroid-shmem dynamically" >&2; fail=1
fi
[ "$fail" = 0 ] || exit 1

echo "==> done: $VERSION_STRING"
( cd "$OUT_DIR" && ls -l jniLibs/arm64-v8a && sha256sum jniLibs/arm64-v8a/*.so )
