# Licensing and source offer

> **Keep this document current.** When you add a dependency, vendored code, a native library or a package to the seed, or change how releases publish sources, update this doc in the same commit.

What the Carapace and OpenCarapace APKs contain, under which licenses, and where the corresponding source comes from. The two APKs are built from this one repository and carry the same third-party components (OpenCarapace's own code is GPL-3.0 like the rest); what differs is the agent each one downloads, which neither APK contains. The APK carries Debian binaries (the seed); the notices screen and the source archive cover them. Modelled on the licensing notes of Ratbox (the project Carapace was forked from), which cover the same questions for a prebuilt image. Not legal advice: it records what the license texts and the FSF's published guidance say, and the common practice.

## Summary

| Distributed | Licenses | Corresponding source | Status |
|---|---|---|---|
| The app (Kotlin, the web UI, scripts, the rootfs recipe) | GPL-3.0 (root [`LICENSE`](../LICENSE)) | this repository at the release's tag | complete |
| proot + its patches and extensions (`libproot.so`, `libproot_loader.so`) | GPL-2.0-or-later; talloc LGPL-3.0-or-later (static); libandroid-shmem BSD-3-Clause (static) | `native/proot` (submodule, pinned), `native/patches/`, `native/ext/`; talloc and libandroid-shmem tarballs pinned by SHA-256 in `native/build.sh` | complete with `tools/source-archive.sh --tarballs` attached to each release (GitHub's own archives leave the submodule out) |
| JVM libraries (Ktor, kotlinx, AndroidX, Commons Compress, XZ for Java, zstd-jni, and what they pull in: SLF4J API, Typesafe Config, Jansi, JetBrains annotations, Guava ListenableFuture) | Apache-2.0, 0BSD (XZ for Java), BSD-2-Clause (zstd-jni; zstd itself BSD-3-Clause OR GPL-2.0-only, taken under BSD), MIT (SLF4J) | none required | notices in the app (below) |
| Vendored web libraries (marked, DOMPurify, highlight.js, qrcode-generator) | MIT, Apache-2.0 (DOMPurify's choice), BSD-3-Clause, MIT | the files themselves (unminified or as published) | license files beside them in `assets/web/vendor/` |
| **The seed** (`assets/linux/seed.tar.xz`): 69 Debian 13 binary packages | DFSG-free: GPL-2.0-only parts (apt, util-linux, glibc's tools, …), GPL-2.0-or-later, GPL-3.0, LGPL, BSD, MIT, public domain, … | Debian's source packages for the 69 binaries and what they were built with (114 source packages), from snapshot.debian.org at the pinned time, **collected by `rootfs/bootstrap/seed-sources.sh` for upload beside each release** | the script exists and was run (below); attaching its output is a release step |
| The Linux system the app builds on the phone | Debian's packages under their own licenses | Debian distributes them to the user directly from deb.debian.org (and its sources from the same mirrors); Carapace doesn't convey them | nothing to do |

## What the APK contains

| Component | Where | License | How it's combined |
|---|---|---|---|
| Carapace (the app, `android/`; the admin page and web UI, `assets/web/`; `rootfs/` hooks and files, `rootfs/bootstrap/guest.sh`) | this repository | GPL-3.0 (root `LICENSE`) | the app; the shell scripts and files under `assets/linux/stage/` are data the app copies into the Linux system |
| PRoot (Termux's fork) + Ratbox's and Carapace's patches and extensions (`native/ext/`, the `--carapace-*` options) | `native/proot`, `native/patches/`, `native/ext/` | GPL-2.0-or-later | separate executable `libproot.so`, exec()ed |
| ↳ talloc 2.5.0 | samba.org tarball, SHA-256 in `native/build.sh` | LGPL-3.0-or-later | static into proot (fine under GPL-3.0; keep proot's own code GPL-2.0-or-later) |
| ↳ libandroid-shmem 0.7 | Termux's tarball, pinned | BSD-3-Clause | static into proot |
| Ktor 3.1.3, kotlinx.coroutines 1.10.2, kotlinx-io 0.7.0, kotlinx.serialization 1.8.1, Kotlin stdlib and kotlin-reflect, AndroidX core 1.13.1 (and its AndroidX dependencies) | Maven Central / Google Maven | Apache-2.0 | into the dex |
| Typesafe Config 1.4.3, Jansi 2.4.1, JetBrains annotations, Guava ListenableFuture 1.0 (pulled in by Ktor and AndroidX) | Maven Central | Apache-2.0 | into the dex (Jansi's native parts unused) |
| SLF4J API 2.0.16 (pulled in by Ktor) | Maven Central | MIT | into the dex |
| Apache Commons Compress 1.27.1 (and Commons IO 2.16.1, Lang 3.16.0, Codec 1.17.1 it pulls) | Maven Central | Apache-2.0, with NOTICE files | into the dex; unpacks the seed |
| XZ for Java 1.10 | Maven Central | 0BSD | into the dex; decompresses the seed |
| zstd-jni 1.5.7-4 (`libzstd-jni.so`) | Maven Central | BSD-2-Clause; the zstd library inside it BSD-3-Clause OR GPL-2.0-only | JNI library; unpacks Claude Code's `claude.zst` |
| marked 18.4.4, DOMPurify 3.5.2, highlight.js 11.13.0, qrcode-generator 2.0.4 | `assets/web/vendor/` (byte-identical to npm, hashes in its README) | MIT, MPL-2.0 OR Apache-2.0 (used under Apache-2.0), BSD-3-Clause, MIT | served to browsers as files |
| The Carapace mark and icons | `tools/brand/` | GPL-3.0 (the project's) | data |
| **The seed**: `assets/linux/seed.tar.xz` (16.5 MB, stored), `assets/linux/seed.json` | built by `rootfs/bootstrap/seed.sh` from snapshot.debian.org `20261224T000000Z` | each package's own (its `/usr/share/doc/<pkg>/copyright` is in the seed) | data: the app unpacks it and runs its programs under proot |

**Not in the APK:** Claude Code (Carapace downloads it from downloads.claude.ai, never redistributed: [design.md → Architecture](design.md#2-architecture)), OpenCode (OpenCarapace downloads it from the GitHub releases of `anomalyco/opencode`, never redistributed), the full Linux system (built on the phone from deb.debian.org), no fonts, no prebuilt image (there is no image import).

### The seed

mmdebstrap's `apt` variant of Debian 13 (trixie) arm64: Essential (base-files, bash, coreutils, dpkg, glibc, perl-base, util-linux, …) plus apt and its dependencies (sqv, debian-archive-keyring, libapt-pkg, gpgv-less signature checking): **69 binary packages** from **47 source packages**, with **67 more** they were statically built with (`Built-Using` / `Static-Built-Using`: rustc and the Rust crates in `sqv`). The list: `rootfs/bootstrap/out/seed.packages` (made with the seed: name, version, source, source version). Licenses per the seed's copyright files: GPL-2.0-only parts in apt, util-linux, glibc's utilities, dpkg, sed, tar and others; GPL-2.0-or-later, GPL-3.0-or-later (coreutils, bash, grep, findutils, …), LGPL-2.1+ (glibc), the Rust crates MIT OR Apache-2.0, sqv LGPL-2.0-or-later, and permissive ones.

The seed is **reproducible**: `seed.sh` builds it from the pinned snapshot with `SOURCE_DATE_EPOCH` set to the snapshot's time, hard links copied (`dehardlink.py`) and single-threaded xz, and two builds gave the same bytes (SHA-256 `da6868bb…4b1d`, committed in `rootfs/bootstrap/seed.sha256`; the APK build refuses a seed that doesn't match). So the source set for a release is exactly the seed's packages at that snapshot.

## Is the combination compatible?

Yes. The app is GPL-3.0; proot is GPL-2.0-or-later (distributable under GPL-3.0, and talloc's LGPL-3.0 needs that); Apache-2.0, BSD, MIT, 0BSD are GPL-3.0-compatible. The seed's packages are a separate work the app runs as programs (aggregation, GPL-3.0 §5's last paragraph): each keeps its own license, and Carapace has to meet each license's terms for distributing it, as Debian does.

## Source for the APK

GPL-3.0 §6(d) lets the source sit on another server with clear directions next to the binary. GitHub's tag archives don't include submodules, so each release attaches **`tools/source-archive.sh --tarballs`** (after Ratbox's): the repository at the release's commit plus `native/proot` at its pinned commit, `.source-info` (the commit and proot's `git describe`, which `native/build.sh` reads when there's no `.git`), and `third-party/` with talloc's and libandroid-shmem's tarballs (fetched by `native/build.sh fetch`, checked against their pinned SHA-256s) and `SHA256SUMS`. Reproducible: entries sorted, owned by 0/0, dated at the commit, so the same commit gives the same bytes.

**Checked:** two runs gave the same archive (1.9 MB); unpacked, with the tarballs copied to a fresh `RATBOX_CACHE`, its `native/build.sh` built a `libproot.so` and loader byte-identical to the checkout's (`5.1.107.102-ratbox16`).

## Source for the seed

### What the licenses require

The seed is a binary distribution of Debian packages, so each package's license applies to Carapace as the distributor; Debian's own distribution of the same files doesn't cover ours ([GPL FAQ: UnchangedJustBinary](https://www.gnu.org/licenses/gpl-faq.html#UnchangedJustBinary)). With **GPL-2.0-only** parts in the seed, GPL-2.0 §3 applies: the source must accompany the binary (§3(a); for a download, "offering equivalent access to copy the source code from the same place counts as distribution of the source code"), or a three-year written offer (§3(b), ruled out: upkeep). GPL-2.0 has no permission to point at a third party's server (GPL-3.0 §6(d) added that), so a link to snapshot.debian.org alone is short of the letter for those packages. Static builds (`sqv`'s Rust crates, compiled into it) need their sources too.

### What Carapace does

- **`rootfs/bootstrap/seed-sources.sh`**: reads the seed's dpkg database, lists every source package and version (from `Source:`, so binNMUs and epochs are right) and every `Built-Using` / `Static-Built-Using` entry, and fetches them with `apt-get source --download-only` from snapshot.debian.org at the seed's pinned time (deb-src for trixie, trixie-updates, trixie-security; apt checks each file against the snapshot's signed `Sources` with Debian's archive keyring). Output: `rootfs/bootstrap/out/sources/` (every `.dsc` and the files it names, `SOURCES` with why each is there, `SHA256SUMS`) and `rootfs/bootstrap/out/seed-sources-<snapshot>.tar` (one file to attach; its parts are already compressed). A run is described below.
- **A release attaches that tar** beside the APK (the same place, GPL-2.0 §3(a)), and the release notes say the seed's sources are there. It only changes when the pinned snapshot moves (`rootfs/build.sh --bump-snapshot`, then `seed.sh`, then `seed-sources.sh`). The script refuses a seed that isn't the committed `seed.sha256` (the APK's), fetches only what's missing on a rerun, drops files no source package of the current seed names (an older pin's), and makes no tar if a source package is missing. The tar's name has no app name in it: one tar serves every APK built from the same seed.
- The seed's own copyright files are in the seed (`/usr/share/doc/*/copyright` are kept by the dpkg excludes).

**Measured** (snapshot `20261224T000000Z`): 114 source packages (47 for the binaries, 67 built-using), 350 files, **381 MB** (the tar 399 MB; the largest: gcc-14 94 MB, rustc 83 MB, openssl 53 MB, db5.3 21 MB, glibc 20 MB), all found, in about 4 minutes.

### The Linux system built on the phone

After the seed, the app runs `apt-get install` of `rootfs/packages.txt` on the phone, from deb.debian.org; later updates also come from there. Those ~940 packages travel from Debian's mirrors to the user's phone: Carapace doesn't convey them (it ships the package *names*), so their source offer is Debian's own (the same mirrors carry the sources). This is the main licensing gain of building on the phone over a prebuilt image (Ratbox's gap 2: a 2–3 GB source set per image release).

## Notices

Apache-2.0 asks for the license text and the NOTICE files of Commons Compress & co. to accompany the binary, and BSD/MIT for their notices. **The admin page has "Open-source licenses"** (its footer; `assets/web/admin/notices.html`, `js/notices.js`): every component above with its license and the full text (opened on a tap). The list is `android/app/notices.gradle` (after Ratbox's), which the build turns into `assets/web/admin/licenses/` (`index.json` and one text per distinct body). Texts come from the sources where they ship one (`LICENSE`, `native/proot/COPYING`, `native/out/licenses/` from `native/build.sh` for talloc and libandroid-shmem, the vendored JS's license files); `android/app/licenses/` holds the rest: Apache-2.0 (from commons-compress's jar), the four Commons jars' NOTICE files (the APK packaging drops them), 0BSD (XZ for Java), SLF4J's MIT (its jar), zstd-jni's BSD-2-Clause and zstd's BSD-3-Clause (their `v1.5.7-4` and `v1.5.7` tags). The seed's entry lists its 69 packages (from `rootfs/bootstrap/out/seed.packages`, made with the seed) and points at their copyright files in the Linux system and the sources tar. The app's entry is named "Carapace" in the build (`carapaceName` in `android/gradle.properties`); OpenCarapace's pages show their own name (`WebBrand` rewrites it as the page is served). Add an entry there with any new dependency, in the same commit as this document.

## Checked

- `rootfs/bootstrap/seed.sh` twice → the same `seed.tar.xz` (SHA-256 `6e324f3021f48b23c805adfc9a0399a79be9f0a7795497b038b868b181b0945d`, 16,552,208 bytes, 69 packages; an earlier seed, before the rename).
- `rootfs/bootstrap/seed-sources.sh`: 114 of 114 source packages fetched and verified by apt, 381 MB (above). Again for the current seed (the same 69 packages; only `/etc/carapace-seed.json`, `90carapace` and `01-carapace-nodoc` renamed: SHA-256 `da6868bb…4b1d`, 16,560,060 bytes, two builds identical): the same 350 files, nothing dropped or missing.
