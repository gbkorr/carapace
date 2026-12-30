#!/bin/sh
# Some maintainer scripts (OpenJDK's update-alternatives slaves) link into /usr/share/man/man1,
# which the dpkg excludes leave missing: make the folder; customize90-cleanup.sh empties it.
set -eu
mkdir -p "$1/usr/share/man/man1"
