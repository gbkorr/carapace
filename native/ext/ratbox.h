/* Ratbox extensions to proot: declarations shared by the native/ext/ sources and by
 * the small hook patch in native/patches/proot/ (CLI table, GNUmakefile).
 * See native/README.md ("Ratbox extensions") for what each one does.
 *
 * GPL-2.0-or-later, like proot.  */

#ifndef RATBOX_EXT_H
#define RATBOX_EXT_H

#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <sys/types.h>
#include <linux/limits.h>

#include "extension/extension.h"
#include "cli/cli.h"

/* Extension callbacks (one per source file).  */
extern int ratbox_ids_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_uts_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_proc_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_abstract_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_park_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_freeze_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_xdev_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_sys_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_usb_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_input_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_attest_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_stats_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_net_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_block_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int ratbox_boost_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
/* carapace.c (Carapace's session isolation).  */
extern int carapace_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int carapace_secret_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);
extern int carapace_lo_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);

/* CLI option handlers.  */
extern int ratbox_option_ids(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_proc(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_sys(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_dev(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_abstract(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_park(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_freeze(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_xdev(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_usb(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_input(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_attest(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_stats(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_onestop(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_binfmt(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_net(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_block(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_boost(Tracee *tracee, const Cli *cli, const char *value);
extern int ratbox_option_eco(Tracee *tracee, const Cli *cli, const char *value);
extern int carapace_option_rw(Tracee *tracee, const Cli *cli, const char *value);
extern int carapace_option_pids(Tracee *tracee, const Cli *cli, const char *value);
extern int carapace_option_secret(Tracee *tracee, const Cli *cli, const char *value);
extern int carapace_option_lo(Tracee *tracee, const Cli *cli, const char *value);

/* block.c (--ratbox-block): the drives' lines in the guest's mount table,
 * read from the app's file at each call (proc.c).  */
typedef struct {
	char source[256], point[PATH_MAX], type[32], options[512];
	unsigned major, minor;
} RatboxMount;
extern size_t ratbox_block_mounts(RatboxMount *mounts, size_t max);

/* block.c: whether the binding at guest path @guest is left out of the
 * mount table (the bind of Android's /storage).  */
extern bool ratbox_block_hidden(const char *guest);

/* binfmt.c (--ratbox-binfmt), called by extract_shebang() (patch 0014)
 * for an executable that is neither ELF nor a #! script: true if the
 * guest registered a binfmt_misc handler for it, whose interpreter (a
 * guest path) is then in @interpreter.  @user_path is the guest path
 * being executed, @head its first @size bytes.  */
extern bool ratbox_binfmt_interpreter(Tracee *tracee, const char *user_path,
		const unsigned char *head, size_t size, char interpreter[PATH_MAX]);

/* park.c: prctl(RATBOX_PRCTL_PARK, pid, flags, 0, 0) from a fake-root
 * guest process pages @pid's memory out (pid 0: probe, returns the
 * version).  Not a kernel prctl option: "RatP".  */
#define RATBOX_PRCTL_PARK 0x52617450
#define RATBOX_PARK_COLD 1	/* MADV_COLD instead of MADV_PAGEOUT */
#define RATBOX_PARK_TEXT 2	/* include file-backed code */

/* freeze.c: the app (proot's parent) sends these to proot to stop every
 * guest thread and to let them go again; progress is written to
 * $PROOT_TMP_DIR/ratbox-freeze/<proot pid>.  Real-time signals above
 * bionic's reserved ones, below SIGRTMAX (64).  */
#define RATBOX_SIG_FREEZE 61
#define RATBOX_SIG_THAW 62
/* boost.c (--ratbox-eco): the app created or removed the power-saving
 * file; counted by freeze.c's handler into ratbox_eco_requests.  */
#define RATBOX_SIG_ECO 63
extern volatile sig_atomic_t ratbox_eco_requests;

/* freeze.c, called by proot's event loop before each waitpid(2) (patch
 * 0003): true asks the loop to wake up within 50 ms even if no tracee
 * has an event (proot's shadow pipe timer).  */
extern bool ratbox_event_loop_hook(void);

/* boost.c (--ratbox-boost, --ratbox-eco), called by
 * ratbox_event_loop_hook(): applies power saving's cores when asked,
 * releases the boosts whose time is up; true while one is going on.  */
extern bool ratbox_boost_loop_hook(void);

/* stats.c (--ratbox-stats), called first by ratbox_event_loop_hook().  */
extern void ratbox_stats_loop_hook(void);

/* stats.c: a timestamp for ratbox_stats_count_onestop() (0 unless
 * --ratbox-stats is on), and a syscall --ratbox-onestop answered at
 * its entry, the work having started at @start.  */
extern unsigned long long ratbox_stats_clock(void);
extern void ratbox_stats_count_onestop(int sysnum, unsigned long long start);

/* stats.c: a syscall whose exit stop --ratbox-onestop skipped.  */
extern void ratbox_stats_count_noexit(int sysnum);

/* onestop.c (--ratbox-onestop), called by proot's event loop at the
 * seccomp stop of a syscall whose exit is wanted, after its entry
 * stage (patch 0010): true if the syscall and its exit stage were run
 * there, i.e. the tracee needs no exit stop.  */
extern bool ratbox_onestop_enter(Tracee *tracee);

/* noexit.c (part of --ratbox-onestop), called first by
 * ratbox_onestop_enter(): true if no exit handler wants this syscall's
 * exit, which is then skipped.  */
extern bool ratbox_noexit_enter(Tracee *tracee);

/* park.c: whether --ratbox-park waits for @tracee's next syscall entry
 * (it asks for it at each syscall exit then).  */
extern bool ratbox_park_armed(const Tracee *tracee);

/* ids.c: whether @tracee is privileged in fake_id0's model (fake euid 0
 * or its capabilities kept); false without -0/-i.  */
extern bool ratbox_fake_privileged(Tracee *tracee);

/* ids.c: @tracee's fake effective uid and gid (fake_id0's); false
 * without -0/-i.  */
extern bool ratbox_fake_effective_ids(Tracee *tracee, uid_t *euid, gid_t *egid);

/* ids.c: whether @tracee's fake fsuid is 0 (file access as root); true
 * without -0/-i.  */
extern bool ratbox_fake_fsroot(Tracee *tracee);

/* ids.c: whether @tracee's fake fsgid/egid or one of its emulated
 * supplementary groups is @gid; true without -0/-i.  */
extern bool ratbox_fake_in_group(Tracee *tracee, gid_t gid);

/* sysdirs.c (enabled by --ratbox-sys): listable /sys directories; @tree
 * is the --ratbox-sys directory (its entries are listed too), or NULL.  */
extern int ratbox_sysdirs_init(Tracee *tracee, const char *tree);

/* denied.c: lookups of entries the host hides below the guest's @root
 * ("/proc" or "/sys") fail with ENOENT instead of EACCES/EPERM.  */
extern void ratbox_denied_enable(Tracee *tracee, const char *root);

/* denied.c: whether @tracee's current syscall only looks its path up or
 * reads it: the stat family, access, readlink, getxattr/listxattr, chdir,
 * an open without write access, O_CREAT or O_TRUNC.  */
extern bool ratbox_is_lookup(Tracee *tracee);

/* uts.c (enabled by --ratbox-ids): initialise the host name emulation.  */
extern int ratbox_uts_init(Tracee *tracee);

/* signals.c (enabled by --ratbox-ids): guest signals reach guest processes
 * only.  */
extern int ratbox_signals_init(Tracee *tracee);
extern int ratbox_signals_callback(Extension *extension, ExtensionEvent event, intptr_t d1, intptr_t d2);

/* uts.c: the guest's host and domain names, NULL unless enabled.  */
extern const char *ratbox_hostname(Tracee *tracee);
extern const char *ratbox_domainname(Tracee *tracee);

/* Helpers, util.c.  */

/* "$PROOT_TMP_DIR/ratbox-<name>", created (0700) if missing; NULL on error.
 * The string is static storage owned by util.c.  */
extern const char *ratbox_tmp_subdir(const char *name);

/* Lexically normalise the absolute path @path in place: collapse "//",
 * drop "." and resolve ".." (no symlinks are followed).  */
extern void ratbox_normalize(char path[PATH_MAX]);

/* Join @base and @path (absolute or relative to @base), then normalise.
 * Returns -1 if the result doesn't fit.  */
extern int ratbox_join(char result[PATH_MAX], const char *base, const char *path);

/* Value of "@key:" in /proc/meminfo, in kB; -1 if unknown.  */
extern long ratbox_meminfo_kb(const char *key);

/* Create a temporary file in the per-syscall context of @tracee (removed
 * when the syscall ends, the tracee's descriptor keeps it alive), open
 * for writing.  On success *@path points to its name.  */
extern FILE *ratbox_temp_file(Tracee *tracee, const char *prefix, const char **path);

/* True for the syscalls that return a descriptor on the path they get.  */
extern bool ratbox_is_open_syscall(Tracee *tracee);

/* Option table entries, spliced into proot's CLI by the hook patch.  An
 * option name must not be a prefix of another one listed before it.  */
#define RATBOX_CLI_OPTIONS \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-ids", .separator = '\0', .value = NULL }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_ids, \
	  .description = "Complete the fake ids of -0/-i: supplementary groups, capability prctls, /proc/<pid> owners and Uid/Gid/Groups lines; the guest's host name (uname, sethostname) from its /etc/hostname.", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-proc", .separator = '\0', .value = NULL }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_proc, \
	  .description = "Synthesise the /proc entries the host denies (stat, uptime, loadavg, version, vmstat, sys/kernel/...).", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-sys", .separator = '=', .value = "dir" }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_sys, \
	  .description = "Bind each *dir*/<a>/<b> at /sys/<a>/<b> (virtual device classes kept by the app).", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-dev", .separator = '\0', .value = NULL }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_dev, \
	  .description = "Curated /dev: a skeleton plus a few host nodes, instead of -b /dev.", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-abstract", .separator = '=', .value = "tag" }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_abstract, \
	  .description = "Prefix the guest's abstract Unix socket names with *tag*.", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-park", .separator = '\0', .value = NULL }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_park, \
	  .description = "Let fake-root guest processes page other guest processes' memory out to swap (prctl RATBOX_PRCTL_PARK).", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-freeze", .separator = '\0', .value = NULL }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_freeze, \
	  .description = "Let proot's parent stop every guest thread (signal 61) and resume them (signal 62): the simulated suspend.", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-xdev", .separator = '\0', .value = NULL }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_xdev, \
	  .description = "Make link() across bindings fail with EXDEV, as across file systems (and rename() of a faked hard link out of its binding).", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-usb", .separator = '=', .value = "dir:socket" }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_usb, \
	  .description = "Device layer: bind *dir* at /dev/bus/usb; open() of a placeholder file there gets the device's fd from the control server at *socket* (usb.open), handed in with pidfd_getfd.  Also turns udev monitor sockets (NETLINK_KOBJECT_UEVENT, denied to apps) into silent ones.", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-input", .separator = '=', .value = "dir:socket" }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_input, \
	  .description = "Gamepads: bind *dir*/dev at /dev/input; open() of a placeholder eventN or jsN there gets the pad's stream from the control server at *socket* (gamepad.open), and the evdev and joydev ioctls on it are answered from *dir*/pads/.", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-attest", .separator = '=', .value = "socket" }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_attest, \
	  .description = "Vouch for guest clients of the control server at *socket*: when a guest process connects to it, proot tells the server that process's fake uid and gid (core method attest) before the process goes on.", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-onestop", .separator = '\0', .value = NULL }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_onestop, \
	  .description = "Answer stat(2), fstat(2), statx(2), statfs(2), fstatfs(2), readlink(2), uname(2) and get[e]uid/get[e]gid at their entry stop, exit stage included, and skip the exit stop of wait4(2), ioctl(2) and prctl(2) calls no exit handler wants: one ptrace stop instead of two.", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-binfmt", .separator = '\0', .value = NULL }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_binfmt, \
	  .description = "Emulate binfmt_misc: a file the kernel can't execute (not ELF, no #!) runs through the interpreter the guest registered for it with update-binfmts (/var/lib/binfmts), as the kernel would.", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-net", .separator = '=', .value = "file[:file...]" }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_net, \
	  .description = "Port mapping, destination rewrites (dnat) and an accept/receive filter for the guest's inet sockets, from the rules in the files (up to 4, joined in order; each re-read when it changes; a missing one is empty).", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-block", .separator = '=', .value = "dir:socket" }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_block, \
	  .description = "USB drives and SD cards: /dev/sdX nodes (placeholders in the /dev skeleton) as block devices whose open() gets a descriptor from the app over *socket*, the mount table lines in *dir*/mounts, and a storage-access notice for refusals below /storage.", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-boost", .separator = '=', .value = "cpus:file" }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_boost, \
	  .description = "Startup boost: while *file* exists, a new process runs on *cpus* (e.g. 6,7) with what it starts meanwhile for its first 4 s, then gets its parent's affinity back; sched_getaffinity answers that affinity meanwhile. One boost per parent at a time, at most 3 at once.", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-eco", .separator = '=', .value = "cpus:file" }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_eco, \
	  .description = "Power saving: while *file* exists, every guest thread and proot run on *cpus* (e.g. 0-5), narrowed from their own affinity, which they get back when it's gone; signal 63 from proot's parent (with --ratbox-freeze) applies a change at once. sched_getaffinity answers the own affinity; no startup boost meanwhile.", \
	  .detail = "", \
	}, \
	{ .class = "Ratbox extensions", \
	  .arguments = { \
		{ .name = "--ratbox-stats", .separator = '=', .value = "file" }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = ratbox_option_stats, \
	  .description = "Debugging: count the ptrace stops by kind and syscall, with proot's time per stop, and append the table to *file* (-: stderr) when proot exits.", \
	  .detail = "", \
	}, \
	{ .class = "carapace", \
	  .arguments = { \
		{ .name = "--carapace-rw", .separator = '=', .value = "dir[:dir...]" }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = carapace_option_rw, \
	  .description = "Read-only guest: writes outside the host directories *dir* (and /dev, /proc) fail with EROFS, as on a read-only mount. Give it after the other options.", \
	  .detail = "", \
	}, \
	{ .class = "carapace", \
	  .arguments = { \
		{ .name = "--carapace-pids", .separator = '\0', .value = NULL }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = carapace_option_pids, \
	  .description = "The guest sees and reaches only its own processes: other pids are hidden from /proc and refused by signal, ptrace, process_vm, pidfd, scheduling and limit syscalls. Give it after the other options.", \
	  .detail = "", \
	}, \
	{ .class = "carapace", \
	  .arguments = { \
		{ .name = "--carapace-secret", .separator = '=', .value = "name:path" }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = carapace_option_secret, \
	  .description = "The environment variable *name* stays only in the first guest process, through its execs up to that of the guest program *path*: every other execve loses it, and the process's environ, memory and descriptors are closed to the rest of the guest. Give it after the other options.", \
	  .detail = "", \
	}, \
	{ .class = "carapace", \
	  .arguments = { \
		{ .name = "--carapace-lo", .separator = '=', .value = "addr[:port,...]" }, \
		{ .name = NULL, .separator = '\0', .value = NULL } }, \
	  .handler = carapace_option_lo, \
	  .description = "The guest's own loopback address: binds to loopback or any address use 127.x.y.z *addr*, connects and sends to a local address go to it (so other proot guests' servers are out of reach), and local *port*s are refused. Give it after the other options.", \
	  .detail = "", \
	},

#endif /* RATBOX_EXT_H */
