# proot for Carapace (`native/`)

> **Keep this document current.** If you change anything in this component, update this README in the same commit.

Carapace runs every session in its own [proot](https://proot-me.github.io/): Termux's fork ([termux/proot](https://github.com/termux/proot)), pinned as a submodule, with a set of patches and extensions, built with the Android NDK for arm64-v8a and shipped in the APK as `libproot.so`. The app runs it as an executable (no JNI).

**Credit.** This directory comes from **Ratbox** (an earlier project by the same author, not public at the time of writing: a Debian desktop on Android under proot), forked with its build, its patches and its `--ratbox-*` extensions. Ratbox wrote them for a desktop (X server, USB, gamepads, drives); Carapace uses a few of them and adds its own `--carapace-*` options for keeping sessions apart. proot itself is by the PRoot authors and Termux's maintainers (GPL-2.0-or-later).

## Layout

| Path | What |
|---|---|
| `proot/` | **git submodule**, [termux/proot](https://github.com/termux/proot), pinned (below). Kept pristine: never edit or build inside it |
| `patches/proot/NNNN-*.patch` | changes to proot, applied in order (`patch -p1`) at build time |
| `patches/libandroid-shmem/` | changes to Termux's libandroid-shmem, linked into proot |
| `ext/` | the extensions, one source file each; `ratbox.h` (callbacks and the option table), `ratbox.mk` (objects); copied into the build tree as `src/ext/` |
| `build.sh` | the reproducible build into `out/` |
| `test/` | host tests (no phone; below) |
| `build/`, `out/` | scratch tree and outputs (gitignored) |

## Pinned inputs

| Input | Pin | Why |
|---|---|---|
| proot | termux/proot tag **`v5.1.107.102`**, commit `52d65a4dc140ca554d241a1438ddd4f6b00c9813` (2026-11-01) | the release Termux's own `proot` package ships, so the one with real-world mileage |
| talloc | **2.5.0**, `https://www.samba.org/ftp/talloc/talloc-2.5.0.tar.gz`, SHA-256 `912afa237510ae542a7733998eb18a12bcda35ab6729c8e2ddb43e8d0ebab007` | the same version and hash as Termux's `libtalloc`; linked statically |
| libandroid-shmem | **0.7**, `https://github.com/termux/libandroid-shmem/archive/refs/tags/v0.7.tar.gz`, SHA-256 `1e5ff8459bc0a8c229dd8a94b27d119987e09ef3414331c2b5ebfff20b98e867` | as Termux's `proot` links it; linked statically, with the patches below |
| NDK | r29 (`tools/env.sh`), target API **24** | what Termux builds with, below any minSdk we'd pick |

## Build and test

```sh
git submodule update --init native/proot   # once; the version string needs the submodule's tags
source tools/env.sh                        # the NDK
native/build.sh          # ~25 s; output in native/out/ (JOBS=4: make -j4, default nproc)
native/build.sh clean    # remove build/ and out/
native/build.sh fetch    # only download + verify the pinned tarballs
native/test/carapace-host-test.sh   # the --carapace-* options on the build machine, ~60 s
```

Host needs: bash, curl, GNU make, `patch`, python3 (talloc's waf configure), gawk (proot's `loader-info.awk` uses `strtonum`) and a host `readelf`. Downloads are cached in `~/.cache/ratbox/dl` (`RATBOX_CACHE` moves it); `RATBOX_NATIVE_BUILD` and `RATBOX_NATIVE_OUT` build elsewhere (an experiment that mustn't land in `out/`, which the APK packages). The `ratbox` in these names and in the version string is the fork's history, kept so a Ratbox build and this one stay comparable.

What `build.sh` does:
1. Downloads talloc and libandroid-shmem and checks their SHA-256s.
2. Runs talloc's waf `configure --cross-compile --cross-answers` (answers from Termux's recipe) only to generate `config.h`, then compiles `talloc.c` and `lib/replace/replace.c` itself into `libtalloc.a`; builds the patched libandroid-shmem as a static library.
3. Exports the submodule's committed `HEAD` (`git archive`) to `build/proot`, applies `patches/proot/*.patch`, copies `ext/` to `src/ext/`, and runs proot's own GNUmakefile with the NDK toolchain: `PROOT_UNBUNDLE_LOADER` (the loader ships as its own file; the compiled-in fallback is a deliberately bogus path, so a missing `PROOT_LOADER` fails loudly), no 32-bit loader, `-DARG_MAX=131072` and `PROOT_WITH_LIBANDROID_SHMEM=1` as Termux does.
4. Strips the binaries, installs them into `out/`, and checks that every `LOAD` segment is 16 KB aligned and that neither talloc nor libandroid-shmem is a dynamic dependency.

Builds are bit-identical (`-ffile-prefix-map`, stripped), also from two checkouts at different paths. The version comes from `git describe` of `native/proot`; built from a release's source archive (no `.git`), from its `.source-info` (`PROOT_DESCRIBE`), with the same output ([docs/licensing.md → Source for the APK](../docs/licensing.md#source-for-the-apk)).

### Tests

**`test/carapace-host-test.sh`** is Carapace's: it builds proot for the build machine and checks the four `--carapace-*` options (about 80 checks: writes in and out of the session's directories, a read-only file bound into a writable one, other proot instances' and host processes hidden and unreachable, the secret's environment, `/proc` entries, memory, ptrace and descriptors, two sessions' loopback addresses, a denied port, `::1` binds; `CHROMEDRIVER=…` adds a real chromedriver). Each check also runs without the options where that tells their effect from the host's own permissions. Needs gcc, make, patch, talloc's headers and library, python3 ≥ 3.9 and curl. The app-side checks of the same isolation run on the phone (`tests/device/session-api-test.sh`, [tests/README.md](../tests/README.md)).

Ratbox's **host tests** still pass against this tree and cover the patches and extensions Carapace uses: `ids-host-test.sh` (patch 0006), `l2s-host-test.sh` (patch 0007, `--ratbox-xdev`), `netlink-host-test.sh` (0009), `maps-host-test.sh` and `sysdirs-host-test.sh` (`--ratbox-proc`, hidden entries), `abstract-host-test.sh` (`--ratbox-abstract`), `signals-host-test.sh` (`--ratbox-ids`' signals, 0012), `sysvipc-host-test.sh` (0011, libandroid-shmem), `onestop-host-test.sh [--all]` (`--ratbox-onestop`; `--all` reruns the others with it on). The rest test extensions Carapace doesn't use (`usb`, `input`, `block`, `attest`, `binfmt`, `net`, `boost`). Each takes `PROOT=… PROOT_LOADER=…` to reuse a host build.

On the phone, proot is tested through the app: `tests/device/*.sh` ([tests/README.md](../tests/README.md)). (Ratbox's own device tests, which drive Ratbox's app, aren't included.)

## Output (consumed by `android/`)

| File | What |
|---|---|
| `out/jniLibs/arm64-v8a/libproot.so` | the proot **executable** (PIE, NEEDED only `libc.so` and `libdl.so`), named `lib*.so` so the package manager installs it into `nativeLibraryDir`, where a targetSdk-28 app may exec it |
| `out/jniLibs/arm64-v8a/libproot_loader.so` | proot's loader (static, `-nostdlib`); every guest `execve` goes through it, so it too must be exec-able from `nativeLibraryDir` |
| `out/licenses/` | talloc's and libandroid-shmem's license texts, for the app's licenses page (`android/app/notices.gradle`) |
| `out/VERSION` | e.g. `5.1.107.102-ratbox16`: proot's tag plus the number of patches; also `libproot.so --version` |

The app's Gradle build uses `native/out/jniLibs` as a jniLibs source dir and must package them **uncompressed and extracted** (`packaging.jniLibs.useLegacyPackaging = true`), or the files never exist on disk to be exec'd.

## How the app runs it

Environment: `PROOT_LOADER` (required: `<nativeLibraryDir>/libproot_loader.so`) and `PROOT_TMP_DIR` (required: a private directory, created beforehand; keep its path short, ≤ ~70 characters, since `--sysvipc`'s helper binds a Unix socket in it). Debugging only: `PROOT_VERBOSE`, `RATBOX_PROC_TRACE=1` (prints each failed open/stat under `/proc`, `/sys`, `/dev`: what a program still misses), `--ratbox-stats=FILE` as the last option (ptrace stops per kind and syscall).

A session's command line (`android/…/Proot.kt`, `Proot.sessionCommand`; the guest's environment is proot's own, so no secret is on a command line):

```sh
libproot.so --kill-on-exit --link2symlink --sysvipc -L -i 1000:1000 \
  --ratbox-ids --ratbox-proc --ratbox-dev --ratbox-xdev --ratbox-onestop --ratbox-abstract=s-<id> \
  -r files/rootfs -w /work -b /proc -b /sys \
  -b <session>/tmp:/tmp -b <session>/shm:/dev/shm -b <session>/work:/work -b <session>/home:/home/claude \
  -b <the agent's read-only binds> [--ratbox-freeze] \
  --carapace-rw=<work>:<home>:<tmp>:<shm> --carapace-pids \
  --carapace-secret=CLAUDE_CODE_OAUTH_TOKEN:/opt/claude/claude \
  --carapace-lo=127.x.y.z:8642,8643 \
  /usr/bin/env -u PROOT_LOADER -u PROOT_TMP_DIR -u PROOT_NO_MOUNTINFO -u PWD <command…>
```

OpenCarapace's sessions differ only in the secret (`OPENROUTER_API_KEY:/opt/opencode/opencode`), the binds and the ports (8644, 8645). Building and updating the Linux system uses a fake-root proot instead (`Proot.setupCommand`: `-0`, no `--carapace-*`; never for a session). **Give the `--carapace-*` options last:** proot notifies extensions in the reverse order of their options, and these must decide before link2symlink and the others change a syscall.

`-i 1000:1000` runs the guest as user `claude`; `--link2symlink` fakes hard links (Android refuses `link()` in app storage); `--sysvipc` emulates SysV IPC; `-L` fixes reported symlink sizes; `--kill-on-exit` ends the whole guest when its first process exits or proot dies (patch 0012), which is how the app ends a session (SIGKILL to proot). link2symlink stores absolute host paths, so a tree must stay at the path it was built at: the app builds the Linux system in place and never moves it.

## The patches

proot (`patches/proot/`); "upstreamable" ones are general fixes, the hooks are only for the extensions:

| Patch | What |
|---|---|
| `0001-ashmem_memfd-include-string.h` | build fix for clang 21 (implicit `strcmp`/`memset`) |
| `0002-ratbox-extension-hooks` | the extensions' only hook into the build: `include ext/ratbox.mk` and their options in proot's CLI table |
| `0003-ratbox-event-loop-hook` | a call per event-loop iteration (`--ratbox-freeze` acts there: a frozen guest has no events) |
| `0004-proc-pid-root-guest-path` | `/proc/<pid>/root` reads as a guest path, not proot's host root |
| `0005-pidfd-sysnums`, `0013-pidfd-send-signal-sysnum` | `pidfd_open`, `pidfd_getfd`, `pidfd_send_signal` in proot's syscall tables |
| `0006-fake-id0-execve-saved-ids-secure` | execve sets the saved and fs IDs and `AT_SECURE` as the kernel does |
| `0007-link2symlink-tree-stores-tmpfile` | faked hard links keep their data in one store per tree (`<tree>/.l2s`, hidden), so renaming or deleting a folder with links works (git, npm, cargo); `O_TMPFILE` links copied |
| `0008-canon-name-max` | 255-byte file names (proot refused them) |
| `0009-netlink-root-flag-is-dump` | NETLINK_ROUTE emulation fixes (Firefox's WebRTC hung) |
| `0010-ratbox-onestop-hook` | lets `--ratbox-onestop` answer a syscall at its entry stop |
| `0011-sysvipc-kernel-semantics` | SysV IPC as the kernel does it (PostgreSQL, Qt); a hung shm helper is replaced after 10 s |
| `0012-kill-on-exit-exitkill` | `PTRACE_O_EXITKILL` with `--kill-on-exit`: a SIGKILLed proot takes its guest with it |
| `0014-ratbox-binfmt-hook` | lets `--ratbox-binfmt` run files through an interpreter registered with update-binfmts |

libandroid-shmem (`patches/libandroid-shmem/`): `0001` hands segments only to a peer of the app's own uid, keeps keyed segments' links in `$PROOT_TMP_DIR`, and fixes the includes; `0002` fixes a deadlock on a removed key (PostgreSQL's initdb hung proot), honours `IPC_CREAT`/`IPC_EXCL`, and uses memfds where `/dev/ashmem` is denied.

## The extensions Carapace uses

Each lives in `ext/`, works through proot's extension events, and is off unless its option is given.

| Option | File | What it does here |
|---|---|---|
| `--ratbox-ids` | `ids.c`, `uts.c`, `signals.c` | completes proot's fake ids (`/proc/<pid>/status` shows the guest's uid, `TracerPid` 0; supplementary groups emulated); the host name from the rootfs's `/etc/hostname` (`carapace`); a guest's signals reach only guest processes, never the app (ESRCH) |
| `--ratbox-proc` | `proc.c`, `denied.c` | synthesised `/proc` entries Android hides from apps (`stat`, `uptime`, `loadavg`, `version`, `cgroups`, …), the guest's own mount table, guest paths in `maps`; entries Android hides answer ENOENT instead of EACCES (what programs expect) |
| `--ratbox-dev` | `dev.c` | a small curated `/dev` (`null`, `zero`, `full`, `random`, `urandom`, `tty`, `ptmx`, `pts/`, `shm/`, `fd`, `std*`) instead of Android's |
| `--ratbox-xdev` | `xdev.c` | hard links across bindings fail with EXDEV, as across file systems (so `mv`/`cp` copy); one link store per tree |
| `--ratbox-onestop` | `onestop.c`, `noexit.c` | one ptrace stop instead of two for stat, readlink, uname and the id calls, and none at the exits nobody wants: fewer round trips through proot |
| `--ratbox-abstract=TAG` | `abstract.c` | abstract Unix socket names get a per-session prefix, so sessions can't meet or squat each other's (the execution gate's `@carapace-gate` is `@ratbox.s-<id>:carapace-gate` on the host) |
| `--ratbox-freeze` | `freeze.c` | signals 61/62 from the app (proot's parent only) stop and resume every guest thread; the memory guard's pause. Status in `$PROOT_TMP_DIR/ratbox-freeze/<pid>` |
| `--ratbox-park` | `park.c` | (debug builds' `/debug/exec?mode=park` only) a fake-root guest asks proot to page another guest process out to zram |

Compiled in but unused by Carapace (Ratbox's desktop): `--ratbox-sys` (an app-owned `/sys` tree), `--ratbox-usb`, `--ratbox-input`, `--ratbox-block` (USB devices, gamepads and drives handed over from Android), `--ratbox-attest` (vouching for a guest's uid to the app's control socket), `--ratbox-binfmt`, `--ratbox-net` (port map, DNS redirect, socket filter), `--ratbox-boost`/`--ratbox-eco` (CPU affinity), `--ratbox-stats`. Each file's header comment describes it.

### Carapace's session isolation (`--carapace-*`)

All sessions and the app run as one Android uid, without user namespaces or Landlock, so the isolation between sessions is done in proot ([docs/design.md → Isolation](../docs/design.md#3-isolation)). Each file's header comment has the details.

- **`--carapace-rw=DIR[:DIR…]`** (`carapace.c`): writes outside the session's host directories fail as on a read-only mount (EROFS; EEXIST/ENOENT where a read-only mount answers so; EXDEV for a hard link out of the read-only tree), checked on translated host paths, so a read-only file bound inside a writable directory (the owner's CLAUDE.md in the session's home) stays read-only. `/dev` and `/proc` stay writable, and so do Unix sockets proot moved to a shorter host name (a path over `sun_path`'s 108 bytes), so they can be removed and bound again (LibreOffice's single-instance pipe).
- **`--carapace-pids`** (`carapace.c`): a session sees and reaches only its own processes (this proot's tracees): another process's `/proc/<pid>` is ENOENT and left out of listings; signals, ptrace, `process_vm_*`, pidfd, scheduling, priority and limit calls on it fail with ESRCH (EPERM for a whole group or user). Ratbox's guest-only signals alone would still let one session signal another's guest.
- **`--carapace-secret=NAME:PATH`** (`secret.c`): the variable NAME (the login token, or OpenCarapace's OpenRouter key) stays only in the session's first process, through its exec chain up to its exec of the guest program PATH (matched by device and inode). Every other `execve` in the session gets an environment without it (a new envp array written below the caller's stack; its own strings untouched), and that first process is closed to the rest of the session: its `/proc` `environ`, `mem`, `pagemap`, `map_files`, `fd`, `fdinfo`, `syscall`, `stack` are EACCES; `process_vm_*`, ptrace attach, `perf_event_open`, `pidfd_getfd` on it and setting its limits are EPERM; its threads count as it, and so do its forks until their first exec. Left: proot's own `environ` holds NAME (only the app's uid can read it, and `--carapace-pids` hides proot), whatever the protected program chooses to pass on (Carapace pins Claude Code's request settings: [android/README.md → Isolation](../android/README.md#isolation-the-token-loopback)), and proot's usual race caveat below.
- **`--carapace-lo=ADDR[:PORT,…]`** (`loopback.c`): each session gets its own loopback address (127.x.y.z from its id). TCP binds to loopback or the wildcard address bind ADDR (`::ffff:ADDR` for a dual-stack socket); a bind to `::1` fails with EADDRNOTAVAIL, as on a machine without IPv6 loopback, so servers binding "localhost" twice go on with IPv4. Connects and sends to any local address (127/8, `::1`, unspecified, the phone's own addresses) go to ADDR, or fail with ECONNREFUSED for the listed PORTs (the app's server and sites); `getsockname` and friends show `127.0.0.1`. So a session's servers answer it on `localhost`, `127.0.0.1` and `[::1]`, and nobody else: not another session, not the LAN; the internet is untouched. Limits: an `IPV6_V6ONLY` socket's `::` bind is left alone; a UDP socket bound to the wildcard address with port 0 can receive from another session that guesses its port; the source of a loopback connection shows as `127.0.0.1`; io_uring isn't seen (Android denies apps `io_uring_setup`).

**Not a security boundary against a guest that sets out to escape:** proot checks paths before the kernel acts on them, so a guest racing symlink swaps against a syscall can reach host paths, and everything runs as one uid. The options keep sessions apart from an agent's mistakes and from ordinary programs, which is the threat model ([docs/design.md → Isolation](../docs/design.md#3-isolation)).

## Why it's built this way

- **Termux's proot fork:** it already handles Android's kernels and seccomp, with link2symlink, fake_id0, sysvipc and ashmem/memfd support.
- **Submodule + build-time patches, not a fork:** the pin is exact, an upstream bump is a submodule update and a re-check of the patches, and the delta stays a small, reviewable set. Building from `git archive HEAD` keeps the submodule pristine.
- **Extensions as separate sources:** one file each, hooked into proot by a small patch and proot's own extension events, each opt-in by option (a launcher can drop one to bisect a problem).
- **The loader as `libproot_loader.so`:** Android lets an app exec files only from `nativeLibraryDir`; the default build would extract the loader to app data on every start.
- **Static talloc and libandroid-shmem:** no extra shared libraries to ship and name `lib*.so`.
- **arm64 only:** no 32-bit loader.

## Licensing

proot is **GPL-2.0-or-later** ([`proot/COPYING`](https://github.com/termux/proot/blob/master/COPYING), in the submodule); the patches and extensions are under the same license, which is compatible with the app's GPL-3.0. talloc is **LGPL-3.0-or-later** (linked statically; the complete sources and this build script are published with each release), libandroid-shmem **BSD-3-Clause**. Both texts are copied to `out/licenses/` for the app's licenses page. What each release publishes: [docs/licensing.md](../docs/licensing.md).

## Open issues

- Ownership isn't recorded (fake_id0's view: `chown` changes nothing; a file's owner is whoever looks). Sessions run as one user, so nothing in Carapace needs more.
- proot stops at every `sendmsg`/`sendto`/`recvmsg`/`recvfrom` for Termux's NETLINK_ROUTE emulation (seccomp can't tell netlink sockets apart); ~0.2 ms a stop on the phone.
- `bind()` of a Unix socket isn't checked by `--carapace-rw` (a guest can create socket files in the read-only tree; harmless so far).
- dpkg is slow under proot (fake_id0's stat traffic): it's most of the ~20 minutes the phone takes to build its Linux system.
- Upstream the general fixes (0001, 0004–0009, 0011–0013) to termux/proot.
