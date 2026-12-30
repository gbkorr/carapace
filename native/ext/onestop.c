/* --ratbox-onestop: answer some syscalls at their entry stop, so that
 * they cost proot one ptrace stop instead of two.
 *
 * Under seccomp a syscall that proot (or an extension) handles only at
 * its entry stops once; one whose exit has to be looked at stops twice:
 * fake_id0 (-0) rewrites the owner of every stat(2) result, the core
 * translates readlink(2) results back to guest paths and emulates
 * statx(2)'s extensions, and so on.  An app start under proot is a
 * ping-pong of thousands of such stops;
 * stat(2) and fstat(2) with their exit stops were a fifth of a GTK
 * hello's.
 *
 * The syscalls handled here have no side effect besides what they write
 * into the caller's memory: stat(2), statx(2) and statfs(2) of a path
 * or a descriptor, readlink(2), uname(2), the get*id(2) that only return a
 * value.  At their entry stop, once proot and the extensions have
 * translated the arguments (patch 0010 calls ratbox_onestop_enter()
 * there), proot runs the syscall itself on the very same arguments: the
 * same host path, the same credentials (proot and its tracees share the
 * real uid, groups and SELinux domain, and proot never lets a tracee
 * into another namespace), a descriptor through /proc/<tid>/fd/<fd>.  It
 * writes the result into the tracee's memory as the kernel would, then
 * runs the whole exit stage on the spot (translate_syscall_exit():
 * proot's own exit work and every extension's SYSCALL_EXIT_* handler,
 * which can't tell the difference), and lets the tracee go with the
 * syscall cancelled and the final result in its result register.
 *
 * What the kernel would answer differently to proot than to the tracee
 * goes the normal way (the kernel runs the syscall, proot stops at its
 * exit):
 *   - host paths through /proc/self or /proc/thread-self: proot leaves
 *     them literal when the last component isn't followed (lstat(2),
 *     readlink(2)), or a binding can lead there; they name the reader;
 *   - uname(2) of a tracee whose personality(2) isn't proot's (linux32
 *     reports another machine, UNAME26 another release);
 *   - everything when proot itself runs as root: a tracee could then
 *     have dropped real privileges proot still has.
 * And anything unusual: an extension replaced or voided the syscall,
 * an error at the entry, a chained syscall, a guest ptracer watching
 * the tracee, a tracee that --ratbox-park wants to see at its next
 * syscall, a 32-bit tracee, flags this file doesn't know, an fd-based
 * stat(2) that fails (a tracee that made itself non-dumpable), a result
 * that can't be written with process_vm_writev(2), a kernel that won't
 * let proot cancel the syscall.  Old kernels that report seccomp before
 * the ptrace entry stop never get here.
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <sys/personality.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/utsname.h>

#include "ext/ratbox.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "syscall/chain.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
#include "tracee/abi.h"
#include "cli/note.h"

#ifndef AT_NO_AUTOMOUNT
#define AT_NO_AUTOMOUNT 0x800
#endif
#ifndef AT_STATX_SYNC_TYPE
#define AT_STATX_SYNC_TYPE 0x6000
#endif

/* The kernel's struct stat is libc's on these ABIs (asm-generic on
 * arm64: 128 bytes; x86_64: 144 bytes).  */
#if defined(__aarch64__)
_Static_assert(sizeof(struct stat) == 128, "struct stat is not the kernel's");
#elif defined(__x86_64__)
_Static_assert(sizeof(struct stat) == 144, "struct stat is not the kernel's");
#else
#error "--ratbox-onestop: unknown struct stat layout"
#endif
_Static_assert(sizeof(struct statx) == 256, "struct statx is not the kernel's");
_Static_assert(sizeof(struct statfs) == 120, "struct statfs is not the kernel's");

static bool enabled;
static unsigned long own_personality;

/* Whether the kernel lets proot cancel a syscall at its seccomp stop
 * (arm64 needs NT_ARM_SYSTEM_CALL): 0 not known yet, 1 yes, -1 no.  */
static int voiding;

/* Write @size bytes at @address in @tracee's memory, all or nothing as
 * far as the kernel's copy_to_user() is concerned: process_vm_writev(2)
 * honours the page protections (proot's ptrace fallback wouldn't).  */
static bool write_exactly(const Tracee *tracee, word_t address, const void *data, size_t size)
{
	struct iovec local = { (void *) data, size };
	struct iovec remote = { (void *) address, size };

	return process_vm_writev(tracee->pid, &local, 1, &remote, 1, 0) == (ssize_t) size;
}

/* Whether the host path @path goes through a /proc link that names its
 * reader: proot would see itself there, the tracee itself.  */
static bool names_reader(const char *path)
{
	static const char *const links[] = { "/proc/self", "/proc/thread-self" };
	size_t i, length;

	for (i = 0; i < sizeof(links) / sizeof(links[0]); i++) {
		length = strlen(links[i]);
		if (strncmp(path, links[i], length) == 0 && (path[length] == '\0' || path[length] == '/'))
			return true;
	}
	return false;
}

/* The translated path argument @reg, which must be absolute (proot
 * translates every path but the empty one into an absolute host path).
 * Returns 1 for an absolute path, 0 for the empty one, -1 otherwise.  */
static int host_path(const Tracee *tracee, Reg reg, char path[PATH_MAX])
{
	int length = read_path(tracee, path, peek_reg(tracee, CURRENT, reg));

	if (length < 0 || length >= PATH_MAX)
		return -1;
	if (path[0] == '\0')
		return 0;
	if (path[0] != '/' || names_reader(path))
		return -1;
	return 1;
}

/* "/proc/<tid>/fd/<fd>": what @tracee's descriptor @fd is open on,
 * deleted files, pipes, sockets and O_PATH symlinks included, when the
 * magic link is followed.  */
static void fd_path(const Tracee *tracee, int fd, char path[64])
{
	snprintf(path, 64, "/proc/%d/fd/%d", tracee->pid, fd);
}

/* stat(2) of @path (@flags) or, @path NULL, of @tracee's descriptor
 * @fd, into the buffer of argument @buffer.  */
static bool emulate_stat(const Tracee *tracee, const char *path, int fd, int flags, Reg buffer,
			 word_t *result)
{
	char link[64];
	struct stat st;

	if (path == NULL) {
		/* EBADF and the like are left to the kernel.  */
		fd_path(tracee, fd, link);
		if (fstatat(AT_FDCWD, link, &st, 0) < 0)
			return false;
	}
	else if (fstatat(AT_FDCWD, path, &st, flags) < 0) {
		*result = (word_t) -errno;
		return true;
	}

	if (!write_exactly(tracee, peek_reg(tracee, CURRENT, buffer), &st, sizeof(st)))
		return false;
	*result = 0;
	return true;
}

/* fstatat(dirfd, path, buffer, flags), path already translated.  */
static bool emulate_fstatat(const Tracee *tracee, word_t *result)
{
	int flags = (int) peek_reg(tracee, CURRENT, SYSARG_4);
	int fd = (int) peek_reg(tracee, CURRENT, SYSARG_1);
	char path[PATH_MAX];

	if ((flags & ~(AT_SYMLINK_NOFOLLOW | AT_NO_AUTOMOUNT | AT_EMPTY_PATH)) != 0)
		return false;

	switch (host_path(tracee, SYSARG_2, path)) {
	case 1:
		return emulate_stat(tracee, path, -1, flags & (AT_SYMLINK_NOFOLLOW | AT_NO_AUTOMOUNT),
				    SYSARG_3, result);
	case 0:
		/* fstatat(fd, "", buf, AT_EMPTY_PATH) is fstat(fd),
		 * AT_SYMLINK_NOFOLLOW or not; without AT_EMPTY_PATH it's
		 * ENOENT, the kernel's to say.  proot turned AT_FDCWD +
		 * "" into a path.  */
		if ((flags & AT_EMPTY_PATH) == 0 || fd < 0)
			return false;
		return emulate_stat(tracee, NULL, fd, 0, SYSARG_3, result);
	default:
		return false;
	}
}

static bool emulate_fstat(const Tracee *tracee, word_t *result)
{
	int fd = (int) peek_reg(tracee, CURRENT, SYSARG_1);

	if (fd < 0)
		return false;
	return emulate_stat(tracee, NULL, fd, 0, SYSARG_2, result);
}

/* statx(dirfd, path, flags, mask, buffer), path already translated.
 * proot's exit stage (tracee/statx.c) then lets the extensions rewrite
 * the buffer, as after the kernel's.  */
static bool emulate_statx(const Tracee *tracee, word_t *result)
{
	int fd = (int) peek_reg(tracee, CURRENT, SYSARG_1);
	int flags = (int) peek_reg(tracee, CURRENT, SYSARG_3);
	unsigned int mask = (unsigned int) peek_reg(tracee, CURRENT, SYSARG_4);
	char path[PATH_MAX];
	char link[64];
	struct statx stx;
	long status;

	if ((flags & ~(AT_SYMLINK_NOFOLLOW | AT_NO_AUTOMOUNT | AT_EMPTY_PATH | AT_STATX_SYNC_TYPE)) != 0)
		return false;

	switch (host_path(tracee, SYSARG_2, path)) {
	case 1:
		status = syscall(SYS_statx, AT_FDCWD, path, flags & ~AT_EMPTY_PATH, mask, &stx);
		if (status < 0) {
			*result = (word_t) -errno;
			return true;
		}
		break;
	case 0:
		/* The descriptor itself (AT_SYMLINK_NOFOLLOW doesn't apply
		 * to it): the magic link followed.  */
		if ((flags & AT_EMPTY_PATH) == 0 || fd < 0)
			return false;
		fd_path(tracee, fd, link);
		status = syscall(SYS_statx, AT_FDCWD, link,
				 flags & (AT_NO_AUTOMOUNT | AT_STATX_SYNC_TYPE), mask, &stx);
		if (status < 0)
			return false;
		break;
	default:
		return false;
	}

	if (!write_exactly(tracee, peek_reg(tracee, CURRENT, SYSARG_5), &stx, sizeof(stx)))
		return false;
	*result = 0;
	return true;
}

/* statfs(path, buffer), path already translated, or fstatfs(fd,
 * buffer) through the magic link.  The raw syscall: bionic's statfs()
 * clears ST_VALID from f_flags, which the kernel sets.  */
static bool emulate_statfs(const Tracee *tracee, bool by_fd, word_t *result)
{
	char path[PATH_MAX];
	struct statfs sf;
	int fd;

	if (by_fd) {
		fd = (int) peek_reg(tracee, CURRENT, SYSARG_1);
		if (fd < 0)
			return false;
		fd_path(tracee, fd, path);
		if (syscall(SYS_statfs, path, &sf) < 0)
			return false;
	}
	else {
		if (host_path(tracee, SYSARG_1, path) != 1)
			return false;
		if (syscall(SYS_statfs, path, &sf) < 0) {
			*result = (word_t) -errno;
			return true;
		}
	}

	if (!write_exactly(tracee, peek_reg(tracee, CURRENT, SYSARG_2), &sf, sizeof(sf)))
		return false;
	*result = 0;
	return true;
}

/* readlinkat(dirfd, path, buffer, size) or readlink(path, buffer, size)
 * (x86_64), path already translated.  */
static bool emulate_readlink(const Tracee *tracee, bool at, word_t *result)
{
	Reg path_reg = at ? SYSARG_2 : SYSARG_1;
	Reg buffer_reg = at ? SYSARG_3 : SYSARG_2;
	word_t size = peek_reg(tracee, CURRENT, at ? SYSARG_4 : SYSARG_3);
	char path[PATH_MAX];
	char target[PATH_MAX];
	ssize_t length;

	if (host_path(tracee, path_reg, path) != 1 || (int) size <= 0)
		return false;
	if (size > sizeof(target))
		size = sizeof(target);

	length = readlink(path, target, size);
	if (length < 0) {
		*result = (word_t) -errno;
		return true;
	}
	if (!write_exactly(tracee, peek_reg(tracee, CURRENT, buffer_reg), target, length))
		return false;
	*result = length;
	return true;
}

/* @tracee's personality(2), ~0 if unknown.  */
static unsigned long tracee_personality(const Tracee *tracee)
{
	char path[64];
	char text[32];
	unsigned long value = ~0UL;
	ssize_t length;
	int fd;

	snprintf(path, sizeof(path), "/proc/%d/personality", tracee->pid);
	fd = open(path, O_RDONLY | O_CLOEXEC);
	if (fd < 0)
		return value;
	length = read(fd, text, sizeof(text) - 1);
	close(fd);
	if (length <= 0)
		return value;
	text[length] = '\0';
	if (sscanf(text, "%lx", &value) != 1)
		return ~0UL;
	return value;
}

static bool emulate_uname(const Tracee *tracee, word_t *result)
{
	struct utsname names;

	if (tracee_personality(tracee) != own_personality)
		return false;
	if (uname(&names) < 0)
		return false;
	if (!write_exactly(tracee, peek_reg(tracee, CURRENT, SYSARG_1), &names, sizeof(names)))
		return false;
	*result = 0;
	return true;
}

/* Whether the syscall @tracee is entering is untouched by the
 * translation, and in a state where its exit can be run now.  */
static bool eligible(const Tracee *tracee)
{
	return tracee->status == 1			/* entry translated, no error */
		&& tracee->chain.syscalls == NULL
		&& tracee->seccomp == ENABLED
		&& !tracee->restore_original_regs_after_seccomp_event
		&& !tracee->restore_regs_at_first_stop
		&& tracee->as_ptracee.ptracer == NULL	/* a guest debugger sees every stop */
		&& !is_32on64_mode(tracee)
		&& peek_reg(tracee, CURRENT, SYSARG_NUM) == peek_reg(tracee, ORIGINAL, SYSARG_NUM)
		&& !ratbox_park_armed(tracee);
}

/* Cancel the syscall @tracee is stopped in, the first time only to
 * learn whether the kernel lets proot do it: if it doesn't, the
 * registers are left as they were and the syscall goes the normal way.  */
static bool can_void(Tracee *tracee)
{
	word_t sysnum;

	if (voiding != 0)
		return voiding > 0;

	sysnum = peek_reg(tracee, CURRENT, SYSARG_NUM);
	set_sysnum(tracee, PR_void);
	if (push_specific_regs(tracee, true) < 0) {
		poke_reg(tracee, SYSARG_NUM, sysnum);
		voiding = -1;
		note(tracee, WARNING, SYSTEM, "--ratbox-onestop: can't cancel a syscall, option disabled");
		return false;
	}
	voiding = 1;
	return true;
}

bool ratbox_onestop_enter(Tracee *tracee)
{
	unsigned long long start;
	Sysnum sysnum;
	word_t result = 0;
	bool done;
	Reg reg;

	if (!enabled)
		return false;
	if (ratbox_noexit_enter(tracee))
		return true;
	if (!eligible(tracee))
		return false;

	start = ratbox_stats_clock();
	sysnum = get_sysnum(tracee, CURRENT);
	switch (sysnum) {
	case PR_newfstatat:
	case PR_fstatat64:	/* proot's name for arm64's fstatat (79) */
		done = emulate_fstatat(tracee, &result);
		break;
	case PR_fstat:
		done = emulate_fstat(tracee, &result);
		break;
	case PR_statx:
		done = emulate_statx(tracee, &result);
		break;
	case PR_readlinkat:
		done = emulate_readlink(tracee, true, &result);
		break;
	case PR_statfs:
		done = emulate_statfs(tracee, false, &result);
		break;
	case PR_fstatfs:
		done = emulate_statfs(tracee, true, &result);
		break;
	case PR_readlink:	/* x86_64 only */
		done = emulate_readlink(tracee, false, &result);
		break;
	case PR_uname:
		done = emulate_uname(tracee, &result);
		break;
	case PR_getuid:
		result = getuid(), done = true;
		break;
	case PR_geteuid:
		result = geteuid(), done = true;
		break;
	case PR_getgid:
		result = getgid(), done = true;
		break;
	case PR_getegid:
		result = getegid(), done = true;
		break;
	default:
		return false;
	}
	if (!done || !can_void(tracee))
		return false;

	/* The exit stage, as if the kernel had just returned @result:
	 * the registers are those of the entry (MODIFIED), with the
	 * result in its register.  An exit handler that wanted the next
	 * syscall entry (PTRACE_SYSCALL) would be ignored: none of these
	 * syscalls' does, --ratbox-park's is kept out by eligible().  */
	set_sysnum(tracee, sysnum);
	poke_reg(tracee, SYSARG_RESULT, result);
	tracee->restore_original_regs = true;
	translate_syscall_exit(tracee);
	result = peek_reg(tracee, CURRENT, SYSARG_RESULT);

	/* None of the exit handlers of these syscalls chains one; if one
	 * ever did, its chain would be lost: say so.  */
	if (tracee->chain.syscalls != NULL)
		note(tracee, WARNING, INTERNAL, "--ratbox-onestop: %s chained a syscall at its exit",
		     stringify_sysnum(sysnum));

	/* Then the end of the syscall: the tracee's registers as they
	 * were at the entry, the syscall cancelled (the kernel leaves
	 * the result register alone then) and its result.  */
	for (reg = SYSARG_1; reg <= SYSARG_6; reg++)
		poke_reg(tracee, reg, peek_reg(tracee, ORIGINAL, reg));
	poke_reg(tracee, STACK_POINTER, peek_reg(tracee, ORIGINAL, STACK_POINTER));
	set_sysnum(tracee, PR_void);
	poke_reg(tracee, SYSARG_RESULT, result);
	tracee->restore_original_regs = false;
	if (push_specific_regs(tracee, true) < 0) {
		/* The cancellation already went in (can_void()), so this
		 * only fails for a tracee that is gone.  */
		VERBOSE(tracee, 1, "--ratbox-onestop: can't set the registers of %d", tracee->pid);
	}

	tracee->status = 0;
	tracee->sysexit_pending = false;
	ratbox_stats_count_onestop(sysnum, start);
	return true;
}

int ratbox_option_onestop(Tracee *tracee, const Cli *cli UNUSED, const char *value UNUSED)
{
	if (getuid() == 0 || geteuid() == 0) {
		note(tracee, WARNING, USER, "--ratbox-onestop is ignored when proot runs as root");
		return 0;
	}
	own_personality = (unsigned long) personality(0xffffffff);
	enabled = true;
	return 0;
}
