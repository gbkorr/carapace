#!/bin/sh
# Carapace's additions (rootfs/README.md → Contents). $1: the chroot. Files staged by build.sh
# are in ../files next to this hook.
set -eu
R=$1
F=$(cd "$(dirname "$0")/../files" && pwd)

# User claude (uid/gid 1000), the one sessions run as (proot -i 1000:1000). Its home is a mount
# point: every session binds its own folder there.
grep -q '^claude:' "$R/etc/group" || echo 'claude:x:1000:' >> "$R/etc/group"
grep -q '^claude:' "$R/etc/passwd" || echo 'claude:x:1000:1000:Claude:/home/claude:/bin/bash' >> "$R/etc/passwd"
[ -e "$R/etc/shadow" ] && { grep -q '^claude:' "$R/etc/shadow" || echo 'claude:!:20000:0:99999:7:::' >> "$R/etc/shadow"; }
[ -e "$R/etc/gshadow" ] && { grep -q '^claude:' "$R/etc/gshadow" || echo 'claude:!::' >> "$R/etc/gshadow"; }
mkdir -p "$R/home/claude" "$R/work"
chown 1000:1000 "$R/home/claude" "$R/work"
chmod 755 "$R/home/claude" "$R/work"

# Which app's system this is (files/flavor from the app's build, else Carapace).
FLAVOR=$(cat "$F/flavor" 2>/dev/null || echo carapace)

# Claude Code: the app downloads the binary to /opt/claude/claude; the image only has the
# directory and the PATH entry (/opt/claude/bin is first on the sessions' PATH).
mkdir -p "$R/opt/claude/bin"
chmod 755 "$R/opt/claude" "$R/opt/claude/bin"
ln -sfn ../claude "$R/opt/claude/bin/claude"
# OpenCarapace: the app downloads OpenCode to /opt/opencode/opencode (not on the PATH); its
# managed config and the exec-slot plugin come from rootfs/files-opencarapace (/etc/opencode,
# /usr/local/lib/carapace/opencode-gate).
if [ "$FLAVOR" = opencarapace ]; then
	mkdir -p "$R/opt/opencode"
	chmod 755 "$R/opt/opencode"
fi

# Managed settings: bypassPermissions, the auto-updater off (rootfs/managed-settings.json).
mkdir -p "$R/etc/claude-code"
chmod 755 "$R/etc/claude-code"
cp "$F/managed-settings.json" "$R/etc/claude-code/managed-settings.json"
chmod 644 "$R/etc/claude-code/managed-settings.json"

# Files from rootfs/files (rootfs/README.md → Contents): the managed CLAUDE.md, /etc/gitconfig,
# and Chromium's session defaults and wrapper. Owned by root, world-readable.
(cd "$F/tree" && find . -type d) | while read -r d; do mkdir -p -m 755 "$R/$d"; done
(cd "$F/tree" && find . -type f) | while read -r f; do
	cp "$F/tree/$f" "$R/$f"
	chown 0:0 "$R/$f"
	if [ -x "$F/tree/$f" ]; then chmod 755 "$R/$f"; else chmod 644 "$R/$f"; fi
done
if [ -x "$R/usr/lib/chromium/chromium-headless-shell" ]; then
	# `chromium` is the headless shell (files/usr/local/bin/chromium), under the names scripts look for.
	for n in chromium-headless chromium-browser google-chrome; do ln -sfn chromium "$R/usr/local/bin/$n"; done
	# Puppeteer and Playwright use it too: their own downloads have no build for this distribution
	# and arch (Chrome for Testing has no linux-arm64).
	python3 - "$R/etc/claude-code/managed-settings.json" <<'PY'
import json, sys
p = sys.argv[1]
s = json.load(open(p))
s.setdefault("env", {}).update({
    "PUPPETEER_EXECUTABLE_PATH": "/usr/local/bin/chromium",
    "PUPPETEER_SKIP_DOWNLOAD": "1",
    "PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD": "1",
    "CHROME_PATH": "/usr/local/bin/chromium",
})
open(p, "w").write(json.dumps(s, indent=2) + "\n")
PY
fi
if [ -x "$R/usr/lib/chromium/chromium" ]; then
	# The full browser: Debian's launcher sources /etc/chromium.d, where zz-carapace adds
	# --no-sandbox --disable-gpu, and --headless when there's no display. Debian's dev-shm file
	# asks findmnt for /dev/shm's free space; a session's /dev/shm is a folder in app storage,
	# like /tmp, so it makes no difference: keep it quiet.
	if [ -f "$R/etc/chromium.d/dev-shm" ]; then
		echo "# Carapace: a session's /dev/shm is a folder in app storage, like /tmp (zz-carapace)." > "$R/etc/chromium.d/dev-shm"
	fi
fi

# What this image is (the admin page shows it).
cp "$F/carapace-rootfs.json" "$R/etc/carapace-rootfs.json"
chmod 644 "$R/etc/carapace-rootfs.json"

# Networking: Android has no /etc/resolv.conf for us; public resolvers.
rm -f "$R/etc/resolv.conf" "$R/etc/hosts" "$R/etc/hostname"
printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > "$R/etc/resolv.conf"
printf '127.0.0.1 localhost\n127.0.1.1 carapace\n::1 localhost ip6-localhost ip6-loopback\n' > "$R/etc/hosts"
echo carapace > "$R/etc/hostname"
chmod 644 "$R/etc/resolv.conf" "$R/etc/hosts" "$R/etc/hostname"

# apt for later setup-mode installs: Debian's own mirrors (whatever the build used), no
# Recommends, and the same doc/man/locale excludes as the build.
rm -f "$R/etc/apt/sources.list"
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
