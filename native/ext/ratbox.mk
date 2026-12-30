# Ratbox extensions, included by proot's GNUmakefile (hook patch 0002).
# native/build.sh copies native/ext/ to src/ext/ in the exported tree.
OBJECTS += \
	ext/util.o \
	ext/ids.o \
	ext/uts.o \
	ext/signals.o \
	ext/proc.o \
	ext/sys.o \
	ext/sysdirs.o \
	ext/denied.o \
	ext/dev.o \
	ext/abstract.o \
	ext/freeze.o \
	ext/park.o \
	ext/xdev.o \
	ext/usb.o \
	ext/input.o \
	ext/attest.o \
	ext/stats.o \
	ext/onestop.o \
	ext/binfmt.o \
	ext/noexit.o \
	ext/net.o \
	ext/block.o \
	ext/boost.o \
	ext/carapace.o \
	ext/secret.o \
	ext/loopback.o
