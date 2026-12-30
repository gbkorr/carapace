/* Carapace's session isolation: --carapace-rw and --carapace-pids (here),
 * --carapace-secret (secret.c: the login token only in Claude Code) and
 * --carapace-lo (loopback.c: a loopback address per session).
 *
 * Carapace runs one proot per Claude Code session, every one of them (and
 * the app) as the same Android uid, and Android apps can't create user
 * namespaces or (on most kernels) use Landlock.  So the kernel would let
 * a session write anywhere the app can and reach the other sessions'
 * processes.  These two options close that inside proot, which already
 * sees every path and pid syscall of its guest.
 *
 * --carapace-rw=DIR[:DIR...]  Writes outside the host directories DIR fail
 *     with EROFS, as on a read-only mount: open() for writing, creating,
 *     truncating; mkdir, mknod, symlink, link, unlink, rmdir, rename;
 *     chmod, chown, utimes, truncate, the xattr writes; their *at, fd and
 *     AT_EMPTY_PATH forms.  As on a read-only mount, creating a name that
 *     exists answers EEXIST and changing one that doesn't answers ENOENT
 *     (mkdir -p, os.makedirs(exist_ok=True) rely on it), and an
 *     open(O_CREAT) without write access of an existing file just opens
 *     it.  A hard link whose source is read-only fails with EXDEV, so cp,
 *     git and friends copy instead.  The check is on the translated host
 *     path, so a read-only file bound inside a writable directory (the
 *     global CLAUDE.md in a session's home) stays read-only: its host
 *     path is outside every DIR.  /dev and /proc stay writable (the
 *     curated device nodes; /proc/<pid> is --carapace-pids' business), and
 *     so do the sockets proot moved to shorter names (proot_socket()).
 *     The paths are checked at SYSCALL_ENTER_END, once translated (a
 *     created name is then joined to its translated parent), so this
 *     extension must be notified before link2symlink, which changes the
 *     host there: hence the option order below.  fd-only syscalls are
 *     checked at SYSCALL_ENTER_START.
 *
 * --carapace-pids  A session only sees and reaches its own processes (this
 *     proot's tracees): /proc/<pid> of any other process is ENOENT and
 *     left out of /proc's listing, and kill, tkill, tgkill,
 *     rt_(tg)sigqueueinfo, pidfd_open, process_vm_readv/writev, ptrace
 *     attach/seize, prlimit64, kcmp, get_robust_list, move_pages,
 *     migrate_pages, perf_event_open, the sched_set* calls, setpriority
 *     and ioprio_set fail with ESRCH for another pid (EPERM for a whole
 *     process group or user, which would take in other sessions and the
 *     app).  kill(0), kill(-pgrp) and kill(-1) stay with --ratbox-ids'
 *     guest-only signals (the session is its own process group and -1
 *     covers this proot only).  Ratbox's own rule lets a guest signal the
 *     tracees of another proot instance; Carapace's sessions must not.
 *
 * Not a security boundary against a guest that sets out to escape: proot
 * resolves a path before the kernel does, so a guest racing a symlink
 * swap against a syscall can still reach a host path (docs: README.md →
 * Isolation).  It keeps sessions apart from Claude's mistakes and from
 * ordinary programs.
 *
 * Give these options (and --carapace-secret, --carapace-lo) after the others:
 * extensions are notified in the reverse order of their options, and these
 * must decide first.
 *
 * GPL-2.0-or-later, like proot.  */

#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/stat.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "path/path.h"
#include "path/temp.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "syscall/chain.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
#include "tracee/abi.h"
#include "cli/note.h"

#ifndef AT_EMPTY_PATH
#define AT_EMPTY_PATH 0x1000
#endif
#ifndef O_TMPFILE
#define O_TMPFILE (020000000 | O_DIRECTORY)
#endif
#define PRIO_PROCESS_ 0
#define IOPRIO_WHO_PROCESS_ 1
#define PRIO_USER_ 2
#define IOPRIO_WHO_USER_ 3
#define PTRACE_ATTACH_ 16
#define PTRACE_SEIZE_ 0x4206

#define MAX_RW 16
static char rw_dirs[MAX_RW][PATH_MAX];	/* host paths */
static int n_rw;
static bool rw_on, pids_on;

static FilteredSysnum filtered_sysnums[] = {
	/* --carapace-rw: path syscalls (checked at TRANSLATED_PATH) */
	{ PR_open,		0 },
	{ PR_openat,		0 },
	{ PR_openat2,		0 },
	{ PR_creat,		0 },
	{ PR_mkdir,		0 },
	{ PR_mkdirat,		0 },
	{ PR_mknod,		0 },
	{ PR_mknodat,		0 },
	{ PR_rmdir,		0 },
	{ PR_unlink,		0 },
	{ PR_unlinkat,		0 },
	{ PR_rename,		0 },
	{ PR_renameat,		0 },
	{ PR_renameat2,		0 },
	{ PR_link,		0 },
	{ PR_linkat,		0 },
	{ PR_symlink,		0 },
	{ PR_symlinkat,		0 },
	{ PR_chmod,		0 },
	{ PR_fchmodat,		0 },
	{ PR_fchmodat2,		0 },
	{ PR_chown,		0 },
	{ PR_lchown,		0 },
	{ PR_fchownat,		0 },
	{ PR_truncate,		0 },
	{ PR_utime,		0 },
	{ PR_utimes,		0 },
	{ PR_utimensat,		0 },
	{ PR_futimesat,		0 },
	{ PR_setxattr,		0 },
	{ PR_lsetxattr,		0 },
	{ PR_removexattr,	0 },
	{ PR_lremovexattr,	0 },
	/* --carapace-rw: fd syscalls (checked at SYSCALL_ENTER_START) */
	{ PR_fchmod,		0 },
	{ PR_fchown,		0 },
	{ PR_fsetxattr,		0 },
	{ PR_fremovexattr,	0 },
	/* --carapace-pids */
	{ PR_getdents,		FILTER_SYSEXIT },
	{ PR_getdents64,	FILTER_SYSEXIT },
	{ PR_kill,		0 },
	{ PR_tkill,		0 },
	{ PR_tgkill,		0 },
	{ PR_rt_sigqueueinfo,	0 },
	{ PR_rt_tgsigqueueinfo,	0 },
	{ PR_pidfd_open,	0 },
	{ PR_process_vm_readv,	0 },
	{ PR_process_vm_writev,	0 },
	{ PR_ptrace,		0 },
	{ PR_prlimit64,		0 },
	{ PR_kcmp,		0 },
	{ PR_get_robust_list,	0 },
	{ PR_move_pages,	0 },
	{ PR_migrate_pages,	0 },
	{ PR_perf_event_open,	0 },
	{ PR_sched_setaffinity,	0 },
	{ PR_sched_setscheduler, 0 },
	{ PR_sched_setparam,	0 },
	{ PR_sched_setattr,	0 },
	{ PR_setpriority,	0 },
	{ PR_ioprio_set,	0 },
	FILTERED_SYSNUM_END,
};

/* ---- --carapace-rw ------------------------------------------------------ */

static bool under(const char *dir, const char *path)
{
	Comparison c = compare_paths(dir, path);
	return c == PATHS_ARE_EQUAL || c == PATH1_IS_PREFIX;
}

/* proot binds a Unix socket whose translated path is too long for
 * sun_path (108 bytes; a session's /tmp is deep in app storage) to a
 * shorter name in its temporary directory, <tmp>/proot-<pid>-XXXXXX
 * (translate_socketcall_enter), and the guest path leads there through a
 * binding for the rest of this proot's life.  That socket is the guest's
 * own and only that binding reaches it: removing it must work, else the
 * name can never be bound again (LibreOffice's single-instance pipe,
 * /tmp/OSL_PIPE_<uid>_SingleOfficeIPC_<hash>: every soffice after the
 * first exited 1).  Only a socket, only directly in that directory.  */
static bool proot_socket(const char *host_path)
{
	const char *tmp = get_temp_directory();
	size_t n = strlen(tmp);
	struct stat st;

	if (strncmp(host_path, tmp, n) != 0 || strncmp(host_path + n, "/proot-", 7) != 0
	    || strchr(host_path + n + 1, '/') != NULL)
		return false;
	return lstat(host_path, &st) == 0 && S_ISSOCK(st.st_mode);
}

static bool writable(const char *host_path)
{
	int i;

	if (under("/dev", host_path) || under("/proc", host_path) || proot_socket(host_path))
		return true;
	for (i = 0; i < n_rw; i++)
		if (under(rw_dirs[i], host_path))
			return true;
	return false;
}

static bool exists(const char *host_path)
{
	struct stat st;
	return lstat(host_path, &st) == 0;
}

/* The open flags of an open/openat/openat2/creat, or -1 if unreadable.  */
static long open_flags(const Tracee *tracee, Sysnum sysnum)
{
	uint64_t how_flags;

	switch (sysnum) {
	case PR_open:
		return (long) peek_reg(tracee, ORIGINAL, SYSARG_2);
	case PR_openat:
		return (long) peek_reg(tracee, ORIGINAL, SYSARG_3);
	case PR_openat2:
		if (read_data(tracee, &how_flags, peek_reg(tracee, ORIGINAL, SYSARG_3), sizeof(how_flags)) < 0)
			return -1;
		return (long) how_flags;
	case PR_creat:
		return O_CREAT | O_WRONLY | O_TRUNC;
	default:
		return 0;
	}
}

/* How a syscall uses a path argument.  */
enum { OPEN, CREATE, CHANGE, LINK_SOURCE, RENAME_TARGET };

typedef struct { Reg reg; int kind; } PathArg;

/* The path arguments of @sysnum that it writes through.  */
static int path_args(Sysnum sysnum, PathArg args[2])
{
	int n = 0;
#define A(r, k) do { args[n].reg = (r); args[n].kind = (k); n++; } while (0)
	switch (sysnum) {
	case PR_open: case PR_creat:		A(SYSARG_1, OPEN); break;
	case PR_openat: case PR_openat2:	A(SYSARG_2, OPEN); break;
	case PR_mkdir: case PR_mknod:		A(SYSARG_1, CREATE); break;
	case PR_mkdirat: case PR_mknodat:	A(SYSARG_2, CREATE); break;
	case PR_symlink:			A(SYSARG_2, CREATE); break;
	case PR_symlinkat:			A(SYSARG_3, CREATE); break;
	case PR_link:		A(SYSARG_1, LINK_SOURCE); A(SYSARG_2, CREATE); break;
	case PR_linkat:		A(SYSARG_2, LINK_SOURCE); A(SYSARG_4, CREATE); break;
	case PR_rename:		A(SYSARG_1, CHANGE); A(SYSARG_2, RENAME_TARGET); break;
	case PR_renameat:
	case PR_renameat2:	A(SYSARG_2, CHANGE); A(SYSARG_4, RENAME_TARGET); break;
	case PR_rmdir: case PR_unlink: case PR_chmod: case PR_chown: case PR_lchown:
	case PR_truncate: case PR_utime: case PR_utimes:
	case PR_setxattr: case PR_lsetxattr: case PR_removexattr: case PR_lremovexattr:
						A(SYSARG_1, CHANGE); break;
	case PR_unlinkat: case PR_fchmodat: case PR_fchmodat2: case PR_fchownat:
	case PR_utimensat: case PR_futimesat:	A(SYSARG_2, CHANGE); break;
	default: break;
	}
#undef A
	return n;
}

/* What a read-only mount answers for a @kind use of @host_path by
 * @sysnum, or 0 to let it through.  */
static int check_write(const Tracee *tracee, Sysnum sysnum, int kind, const char *host_path)
{
	long flags;

	if (writable(host_path))
		return 0;

	switch (kind) {
	case OPEN:
		flags = open_flags(tracee, sysnum);
		if (flags == -1)
			return -EROFS;
		if ((flags & O_ACCMODE) == O_RDONLY && (flags & (O_TRUNC | O_CREAT)) == 0
		    && (flags & O_TMPFILE) != O_TMPFILE)
			return 0;		/* a plain read */
		if ((flags & O_TMPFILE) != O_TMPFILE && (flags & O_CREAT) != 0 && exists(host_path)) {
			if ((flags & O_EXCL) != 0)
				return -EEXIST;
			if ((flags & O_ACCMODE) == O_RDONLY && (flags & O_TRUNC) == 0)
				return 0;	/* opens the existing file to read */
		}
		return -EROFS;
	case CREATE:
		return exists(host_path) ? -EEXIST : -EROFS;
	case LINK_SOURCE:		/* copy it instead */
		return exists(host_path) ? -EXDEV : -ENOENT;
	case RENAME_TARGET:
		return -EROFS;
	default:			/* CHANGE: an existing name */
		return exists(host_path) ? -EROFS : -ENOENT;
	}
}

/* At SYSCALL_ENTER_END the path arguments are translated: absolute host
 * paths, a created name joined to its translated parent.  Empty ones
 * (NULL, or AT_EMPTY_PATH's "") act on a descriptor: check_fd_write().  */
static int check_paths(Tracee *tracee)
{
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
	char host_path[PATH_MAX];
	PathArg args[2];
	int n, i, status;

	n = path_args(sysnum, args);
	for (i = 0; i < n; i++) {
		if (peek_reg(tracee, CURRENT, args[i].reg) == 0
		    || get_sysarg_path(tracee, host_path, args[i].reg) < 0 || host_path[0] != '/')
			continue;
		status = check_write(tracee, sysnum, args[i].kind, host_path);
		if (status < 0)
			return status;
	}
	return 0;
}

/* fd-only forms: fchmod, fchown, f*xattr, and the *at forms acting on
 * their dirfd (a NULL or, with AT_EMPTY_PATH, empty path), which are
 * never translated.  */
static int check_fd_write(Tracee *tracee, Sysnum sysnum)
{
	char path[PATH_MAX];
	char host_path[PATH_MAX];
	word_t flags = 0;
	Reg path_reg = SYSARG_2;
	int fd = (int) peek_reg(tracee, ORIGINAL, SYSARG_1);

	switch (sysnum) {
	case PR_fchmod:
	case PR_fchown:
	case PR_fsetxattr:
	case PR_fremovexattr:
		break;
	case PR_utimensat:		/* (dirfd, path, times, flags): NULL path = dirfd */
		if (peek_reg(tracee, ORIGINAL, SYSARG_2) != 0)
			return 0;
		break;
	case PR_fchownat:		/* (dirfd, path, uid, gid, flags) */
		flags = peek_reg(tracee, ORIGINAL, SYSARG_5);
		goto empty_path;
	case PR_fchmodat2:		/* (dirfd, path, mode, flags) */
		flags = peek_reg(tracee, ORIGINAL, SYSARG_4);
	empty_path:
		if ((flags & AT_EMPTY_PATH) == 0 || fd == AT_FDCWD)
			return 0;
		if (get_sysarg_path(tracee, path, path_reg) < 0 || path[0] != '\0')
			return 0;
		break;
	default:
		return 0;
	}

	if (fd < 0 || readlink_proc_pid_fd(tracee->pid, fd, host_path) < 0)
		return 0;		/* the kernel answers EBADF */
	if (host_path[0] != '/')
		return 0;		/* pipe:, socket:, anon_inode: */
	return writable(host_path) ? 0 : -EROFS;
}

/* ---- --carapace-pids ---------------------------------------------------- */

static bool own(const Tracee *tracee, long pid)
{
	return pid == tracee->pid || (pid > 0 && get_tracee(tracee, (pid_t) pid, false) != NULL);
}

/* "/proc/<digits>" or "/proc/<digits>/...": the pid, else 0.  */
static long proc_pid(const char *host_path)
{
	const char *p;
	long pid = 0;

	if (strncmp(host_path, "/proc/", 6) != 0)
		return 0;
	for (p = host_path + 6; *p >= '0' && *p <= '9'; p++)
		pid = pid * 10 + (*p - '0');
	if (p == host_path + 6 || (*p != '\0' && *p != '/'))
		return 0;
	return pid;
}

static int check_pid_syscall(Tracee *tracee, Sysnum sysnum)
{
	long a1 = (long) peek_reg(tracee, ORIGINAL, SYSARG_1);
	long a2 = (long) peek_reg(tracee, ORIGINAL, SYSARG_2);

	switch (sysnum) {
	case PR_kill:
	case PR_rt_sigqueueinfo:
		/* <= 0: process groups and -1, --ratbox-ids' rule.  */
		return a1 <= 0 || own(tracee, a1) ? 0 : -ESRCH;

	case PR_tkill:
	case PR_pidfd_open:
	case PR_process_vm_readv:
	case PR_process_vm_writev:
	case PR_get_robust_list:
	case PR_move_pages:
	case PR_migrate_pages:
	case PR_prlimit64:
	case PR_sched_setaffinity:
	case PR_sched_setscheduler:
	case PR_sched_setparam:
	case PR_sched_setattr:
		return a1 == 0 || own(tracee, a1) ? 0 : -ESRCH;

	case PR_tgkill:
	case PR_rt_tgsigqueueinfo:
		return own(tracee, a1) && own(tracee, a2) ? 0 : -ESRCH;

	case PR_kcmp:
		return own(tracee, a1) && own(tracee, a2) ? 0 : -ESRCH;

	case PR_perf_event_open:	/* (attr, pid, cpu, group_fd, flags); -1: every process */
		if (a2 == -1)
			return -EPERM;
		return a2 == 0 || own(tracee, a2) ? 0 : -ESRCH;

	case PR_ptrace:			/* proot emulates the rest for its own tracees */
		if (a1 == PTRACE_ATTACH_ || a1 == PTRACE_SEIZE_)
			return own(tracee, a2) ? 0 : -ESRCH;
		return 0;

	case PR_setpriority:		/* (which, who, prio) */
	case PR_ioprio_set:		/* (which, who, ioprio) */
		if (a1 == (sysnum == PR_setpriority ? PRIO_PROCESS_ : IOPRIO_WHO_PROCESS_))
			return a2 == 0 || own(tracee, a2) ? 0 : -ESRCH;
		if (a1 == (sysnum == PR_setpriority ? PRIO_USER_ : IOPRIO_WHO_USER_))
			return -EPERM;		/* every process of the app's uid */
		return a2 == 0 ? 0 : -EPERM;	/* a process group: only its own */

	default:
		return 0;
	}
}

/* Leave other processes' entries out of a listing of /proc.  */
static int filter_proc_listing(Tracee *tracee)
{
	int result = (int) peek_reg(tracee, CURRENT, SYSARG_RESULT);
	int fd = (int) peek_reg(tracee, ORIGINAL, SYSARG_1);
	word_t address = peek_reg(tracee, ORIGINAL, SYSARG_2);
	word_t count = peek_reg(tracee, ORIGINAL, SYSARG_3);
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
	bool dirent64 = (sysnum == PR_getdents64);
	size_t reclen_offset = dirent64 ? 16 : 2 * sizeof_word(tracee);
	size_t name_offset = dirent64 ? 19 : reclen_offset + 2;
	char directory[PATH_MAX];
	char *in, *out;
	size_t offset, kept = 0;
	unsigned short reclen;

	if (result <= 0)
		return 0;
	if (readlink_proc_pid_fd(tracee->pid, fd, directory) < 0 || strcmp(directory, "/proc") != 0)
		return 0;
	in = talloc_size(tracee->ctx, result);
	out = talloc_size(tracee->ctx, result);
	if (in == NULL || out == NULL || read_data(tracee, in, address, result) < 0)
		return 0;

	for (offset = 0; offset + name_offset < (size_t) result; offset += reclen) {
		const char *name = in + offset + name_offset;
		char *end;
		long pid;

		memcpy(&reclen, in + offset + reclen_offset, sizeof(reclen));
		if (reclen <= name_offset || reclen > (size_t) result - offset)
			return 0;	/* malformed: leave it */
		pid = strtol(name, &end, 10);
		if (end != name && *end == '\0' && !own(tracee, pid))
			continue;
		memcpy(out + kept, in + offset, reclen);
		kept += reclen;
	}
	if (kept == (size_t) result)
		return 0;
	if (kept == 0) {
		/* An empty result would end the listing: read on.  */
		register_chained_syscall(tracee, sysnum, fd, address, count, 0, 0, 0);
		return 0;
	}
	if (write_data(tracee, address, out, kept) < 0)
		return 0;
	poke_reg(tracee, SYSARG_RESULT, kept);
	return 0;
}

/* ---- options and callback --------------------------------------------- */

static int init_once(Tracee *tracee)
{
	if (get_extension(tracee, carapace_callback) != NULL)
		return 0;
	return initialize_extension(tracee, carapace_callback, NULL);
}

int carapace_option_rw(Tracee *tracee, const Cli *cli UNUSED, const char *value)
{
	char copy[PATH_MAX * 4];
	char *dir, *save = NULL;

	if (strlen(value) >= sizeof(copy)) {
		note(tracee, ERROR, USER, "--carapace-rw: too long");
		return -1;
	}
	strcpy(copy, value);
	for (dir = strtok_r(copy, ":", &save); dir != NULL; dir = strtok_r(NULL, ":", &save)) {
		if (n_rw == MAX_RW) {
			note(tracee, ERROR, USER, "--carapace-rw: at most %d directories", MAX_RW);
			return -1;
		}
		if (realpath(dir, rw_dirs[n_rw]) == NULL) {
			note(tracee, ERROR, SYSTEM, "--carapace-rw: %s", dir);
			return -1;
		}
		n_rw++;
	}
	rw_on = true;
	return init_once(tracee);
}

int carapace_option_pids(Tracee *tracee, const Cli *cli UNUSED, const char *value UNUSED)
{
	pids_on = true;
	return init_once(tracee);
}

int carapace_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
		extension->filtered_sysnums = filtered_sysnums;
		return 0;

	case INHERIT_PARENT:	/* the configuration is global */
		return 0;

	case SYSCALL_ENTER_START: {
		Tracee *tracee = TRACEE(extension);
		Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
		int status;

		if (pids_on) {
			status = check_pid_syscall(tracee, sysnum);
			if (status < 0)
				return status;
		}
		return rw_on ? check_fd_write(tracee, sysnum) : 0;
	}

	case TRANSLATED_PATH: {
		const char *host_path = (const char *) data1;

		if (pids_on) {
			long pid = proc_pid(host_path);
			if (pid > 0 && !own(TRACEE(extension), pid))
				return -ENOENT;
		}
		return 0;
	}

	case SYSCALL_ENTER_END:
		/* Nothing to check for a syscall already refused.  */
		if ((int) data1 < 0 || !rw_on)
			return 0;
		return check_paths(TRACEE(extension));

	case SYSCALL_EXIT_END:
	case SYSCALL_CHAINED_EXIT: {
		Tracee *tracee = TRACEE(extension);
		Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
		if (pids_on && (sysnum == PR_getdents || sysnum == PR_getdents64)
		    && (event == SYSCALL_EXIT_END || get_sysnum(tracee, CURRENT) == sysnum))
			return filter_proc_listing(tracee);
		return 0;
	}

	default:
		return 0;
	}
}
