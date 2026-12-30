#!/bin/sh
# Remove build-time leftovers mmdebstrap's own cleanup doesn't cover (it already removes apt
# lists and caches, dpkg/apt logs, /run, /tmp, and empties /etc/machine-id). Python's bytecode
# stays: the rootfs is read-only to sessions, so Python couldn't write it later and would
# recompile numpy & co. on every import.
set -eu
R=$1
rm -f "$R"/var/cache/debconf/*-old "$R"/var/lib/dpkg/*-old
rm -rf "$R"/var/log/apt/* "$R"/var/cache/apt/archives/partial/* "$R"/var/cache/apt/*.bin
find "$R/var/log" -type f -name '*.log' -delete
# Whatever slipped past the dpkg excludes (files from maintainer scripts).
find "$R/usr/share/doc" -mindepth 2 ! -type d ! -name copyright -delete
find "$R/usr/share/doc" -mindepth 2 -type d -empty -delete
rm -rf "$R"/usr/share/man/* "$R"/usr/share/info/*
# npm's cache from the build, if any.
rm -rf "$R/root/.npm" "$R/root/.cache"
# Build-only apt/dpkg options passed on mmdebstrap's command line.
rm -f "$R/etc/apt/apt.conf.d/99mmdebstrap" "$R/etc/dpkg/dpkg.cfg.d/99mmdebstrap"
