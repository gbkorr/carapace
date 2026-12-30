/* --ratbox-park: page an idle guest process's memory out to the phone's
 * swap (zram), on request (Ratbox's "zram parking"
 * experiment).
 *
 * An app can't page out another process's memory: process_madvise(2)
 * needs CAP_SYS_NICE on Android's 5.10 kernels (EPERM, measured).  It
 * can madvise(MADV_PAGEOUT) its own memory, so proot, the tracer of
 * every guest process, makes the target process issue the madvise(2)
 * calls itself:
 *
 *  1. A fake-root guest process asks with
 *     prctl(RATBOX_PRCTL_PARK, pid, flags, 0, 0); pid 0 probes (returns
 *     the extension's version).  The request is queued and the target's
 *     main thread gets a SIGSTOP (it can't be blocked).
 *  2. At that signal-delivery-stop (NEW_STATUS) the SIGSTOP is swallowed
 *     and the thread restarted with PTRACE_SYSCALL.  An idle process was
 *     interrupted in a blocking syscall (ppoll, futex, ...), which the
 *     kernel has already rewound to be restarted.
 *  3. At the next entry into a waiting syscall (one nothing in proot
 *     translates), proot reads /proc/<pid>/maps and replaces the syscall
 *     with madvise(range, MADV_PAGEOUT) for the first range, chains one
 *     madvise per further range, and chains the original syscall last
 *     (proot's chained syscalls, syscall/chain.c).  The process goes
 *     back to sleep exactly where it was.  Other syscalls pass; the
 *     thread stays armed (stopping at every syscall) until a waiting one
 *     comes, for at most PENDING_TIMEOUT_S.
 *
 * Pages come back on the next access (page faults from zram); nothing
 * has to "unpark" a process.  Ranges: private, readable mappings except
 * file-backed code (shared library text is dropped by the kernel anyway
 * and is slow to read back) and the kernel's special mappings ([vvar]
 * would end a madvise(2) call with EINVAL).  Flags: RATBOX_PARK_COLD
 * uses MADV_COLD (deactivate only: reclaimed first, under pressure),
 * RATBOX_PARK_TEXT includes file-backed code.
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "syscall/chain.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "tracee/tracee.h"
#include "tracee/event.h"
#include "tracee/reg.h"
#include "tracee/seccomp.h"
#include "cli/note.h"

#ifndef MADV_COLD
#define MADV_COLD 20
#endif
#ifndef MADV_PAGEOUT
#define MADV_PAGEOUT 21
#endif

#define PARK_VERSION 1
#define MAX_PENDING 32
#define MAX_RANGES 4096
/* A request whose SIGSTOP never arrived (the process exited, or its main
 * thread is gone), or that found no waiting syscall, is dropped after
 * this long.  */
#define PENDING_TIMEOUT_S 10

enum { PARK_SIGNALED = 1, PARK_ARMED = 2 };

typedef struct {
	pid_t pid;
	int flags;
	int state;
	time_t since;
} Pending;

/* proot is single-threaded: one table for every tracee.  */
static Pending pending[MAX_PENDING];
static int npending;

typedef struct {
	unsigned long start, length;
} Range;

typedef struct {
	/* Result of a park prctl, poked at its syscall exit.  */
	bool result_pending;
	word_t result;
	/* Our madvise(2) chain, for the log line at its end.  */
	int chain_left;
	int chain_ranges;
	int chain_errors;
	long first_error;		/* -errno of the first failed call */
	unsigned long first_error_length;
	unsigned long chain_bytes;
	struct timespec chain_start;
} ParkConfig;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_prctl,	FILTER_SYSEXIT },
	FILTERED_SYSNUM_END,
};

static ParkConfig *park_config(Extension *extension)
{
	return talloc_get_type_abort(extension->config, ParkConfig);
}

static Pending *find_pending(pid_t pid)
{
	int i;

	for (i = 0; i < npending; i++)
		if (pending[i].pid == pid)
			return &pending[i];
	return NULL;
}

bool ratbox_park_armed(const Tracee *tracee)
{
	Pending *p;

	return npending > 0 && (p = find_pending(tracee->pid)) != NULL && p->state == PARK_ARMED;
}

static void drop_pending(Pending *p)
{
	*p = pending[--npending];
}

static void expire_pending(void)
{
	time_t now = time(NULL);
	int i = 0;

	while (i < npending) {
		if (now - pending[i].since > PENDING_TIMEOUT_S)
			drop_pending(&pending[i]);
		else
			i++;
	}
}

/* prctl(RATBOX_PRCTL_PARK, pid, flags): the syscall's result.  */
static word_t request_park(Tracee *tracee, pid_t pid, int flags)
{
	Tracee *target;

	if (pid == 0)
		return PARK_VERSION;
	if (!ratbox_fake_privileged(tracee))
		return (word_t) -EPERM;
	if (pid < 0 || pid == tracee->pid || (flags & ~(RATBOX_PARK_COLD | RATBOX_PARK_TEXT)) != 0)
		return (word_t) -EINVAL;

	target = get_tracee(NULL, pid, false);
	if (target == NULL || target->exe == NULL || target->as_ptracee.ptracer != NULL)
		return (word_t) -ESRCH;

	expire_pending();
	if (find_pending(pid) != NULL)
		return (word_t) -EALREADY;
	if (npending == MAX_PENDING)
		return (word_t) -EBUSY;

	if (syscall(SYS_tgkill, pid, pid, SIGSTOP) < 0)
		return (word_t) -errno;

	pending[npending++] = (Pending) { .pid = pid, .flags = flags, .state = PARK_SIGNALED, .since = time(NULL) };
	return 0;
}

static bool is_park_prctl(Tracee *tracee, RegVersion version)
{
	return get_sysnum(tracee, version) == PR_prctl
		&& (int) peek_reg(tracee, version, SYSARG_1) == RATBOX_PRCTL_PARK;
}

/* Syscalls an idle process sleeps in, which nothing in proot translates:
 * they can be replaced by the madvise chain and re-issued unchanged.  */
static bool is_waiting_syscall(Sysnum sysnum)
{
	switch (sysnum) {
	case PR_ppoll:
	case PR_poll:
	case PR_pselect6:
	case PR_select:
	case PR_epoll_pwait:
	case PR_epoll_wait:
	case PR_futex:
	case PR_nanosleep:
	case PR_clock_nanosleep:
	case PR_restart_syscall:
	case PR_rt_sigtimedwait:
	case PR_read:
	case PR_recvmsg:
	case PR_recvfrom:
		return true;
	default:
		return false;
	}
}

/* Is the memory of this /proc/<pid>/maps line worth paging out?  */
static bool wanted_mapping(const char *perms, unsigned long inode, const char *name, int flags)
{
	if (perms[0] != 'r' || perms[3] != 'p')
		return false;		/* no access (guard pages), or shared */
	if (name[0] == '[')
		return strcmp(name, "[heap]") == 0 || strcmp(name, "[stack]") == 0
			|| strncmp(name, "[anon:", 6) == 0;
	if (perms[2] == 'x' && inode != 0 && (flags & RATBOX_PARK_TEXT) == 0)
		return false;		/* file-backed code */
	return true;
}

/* The ranges to page out (adjacent wanted mappings merged), in a talloc
 * array owned by @context.  Returns their number, or -errno.  */
static int read_ranges(void *context, pid_t pid, int flags, Range **ranges)
{
	char path[64], line[PATH_MAX + 128];
	Range *list = NULL;
	int count = 0;
	FILE *maps;

	snprintf(path, sizeof(path), "/proc/%d/maps", pid);
	maps = fopen(path, "re");
	if (maps == NULL)
		return -errno;

	while (fgets(line, sizeof(line), maps) != NULL && count < MAX_RANGES) {
		unsigned long start, end, offset, inode;
		char perms[8], dev[16], name[PATH_MAX];
		int n = 0;

		name[0] = '\0';
		if (sscanf(line, "%lx-%lx %7s %lx %15s %lu %n", &start, &end, perms, &offset, dev, &inode, &n) < 6)
			continue;
		if (n > 0) {
			strncpy(name, line + n, sizeof(name) - 1);
			name[sizeof(name) - 1] = '\0';
			name[strcspn(name, "\n")] = '\0';
		}
		if (!wanted_mapping(perms, inode, name, flags))
			continue;
		if (count > 0 && list[count - 1].start + list[count - 1].length == start) {
			list[count - 1].length = end - list[count - 1].start;
			continue;
		}
		if (count % 64 == 0) {
			list = talloc_realloc(context, list, Range, count + 64);
			if (list == NULL) {
				fclose(maps);
				return -ENOMEM;
			}
		}
		list[count++] = (Range) { start, end - start };
	}
	fclose(maps);
	*ranges = list;
	return count;
}

/* The armed @tracee is at the entry of @sysnum: replace a waiting syscall
 * with the madvise chain.  Returns 1 if it did.  */
static int start_park(Tracee *tracee, ParkConfig *config, Pending *p)
{
	int advice = (p->flags & RATBOX_PARK_COLD) ? MADV_COLD : MADV_PAGEOUT;
	Range *ranges = NULL;
	int count, i;

	if (tracee->chain.syscalls != NULL || !is_waiting_syscall(get_sysnum(tracee, ORIGINAL)))
		return 0;	/* stay armed: the next syscall may do */

	count = read_ranges(config, tracee->pid, p->flags, &ranges);
	drop_pending(p);
	if (count <= 0) {
		note(tracee, WARNING, INTERNAL, "ratbox-park: pid %d: nothing to page out (%d)", tracee->pid, count);
		TALLOC_FREE(ranges);
		return 0;
	}

	/* Links 2..n, then the original syscall, re-issued unchanged.  */
	for (i = 1; i < count; i++)
		if (register_chained_syscall(tracee, PR_madvise, ranges[i].start, ranges[i].length,
					     advice, 0, 0, 0) < 0)
			break;
	if (restart_original_syscall(tracee) < 0) {
		TALLOC_FREE(tracee->chain.syscalls);
		TALLOC_FREE(ranges);
		return 0;
	}

	/* Link 1 takes the waiting syscall's place.  */
	set_sysnum(tracee, PR_madvise);
	poke_reg(tracee, SYSARG_1, ranges[0].start);
	poke_reg(tracee, SYSARG_2, ranges[0].length);
	poke_reg(tracee, SYSARG_3, advice);
	tracee->restart_how = PTRACE_SYSCALL;

	config->chain_left = i;
	config->chain_ranges = i;
	config->chain_errors = 0;
	config->chain_bytes = 0;
	while (--i >= 0)
		config->chain_bytes += ranges[i].length;
	clock_gettime(CLOCK_MONOTONIC, &config->chain_start);
	TALLOC_FREE(ranges);
	return 1;
}

/* Exit of a chained syscall: count ours, log the park when it's done.  */
static void chained_exit(Tracee *tracee, ParkConfig *config)
{
	struct timespec now;
	long result;

	if (config->chain_left <= 0)
		return;
	result = (long) peek_reg(tracee, CURRENT, SYSARG_RESULT);
	/* ENOMEM: a hole in the range (unmapped meanwhile), not an error.  */
	if (result < 0 && result != -ENOMEM && config->chain_errors++ == 0) {
		config->first_error = result;
		config->first_error_length = peek_reg(tracee, CURRENT, SYSARG_2);
	}
	if (--config->chain_left > 0)
		return;
	clock_gettime(CLOCK_MONOTONIC, &now);
	note(tracee, INFO, USER, "ratbox-park: pid %d: %d ranges, %lu MiB mapped, %ld ms, %d errors (first: %ld on %lu KiB)",
	     tracee->pid, config->chain_ranges, config->chain_bytes >> 20,
	     (long) ((now.tv_sec - config->chain_start.tv_sec) * 1000
		     + (now.tv_nsec - config->chain_start.tv_nsec) / 1000000),
	     config->chain_errors, config->first_error, config->first_error_length >> 10);
}

/* A stop of a tracee: swallow our SIGSTOP and arm the park for its next
 * syscall.  Returns 1 if the event was handled (and the tracee
 * restarted).  */
static int new_status(Tracee *tracee, int status)
{
	Pending *p;

	if (npending == 0 || !WIFSTOPPED(status) || WSTOPSIG(status) != SIGSTOP
	    || (status >> 16) != 0)
		return 0;
	p = find_pending(tracee->pid);
	if (p == NULL || p->state != PARK_SIGNALED)
		return 0;
	if (tracee->exe == NULL || tracee->sigstop != SIGSTOP_ALLOWED)
		return 0;	/* proot's own startup SIGSTOP, not ours */

	if (tracee->as_ptracee.ptracer != NULL || !IS_IN_SYSENTER(tracee)) {
		drop_pending(p);	/* can't park now: just swallow it */
		tracee->restart_how = tracee->last_restart_how ? tracee->last_restart_how : PTRACE_SYSCALL;
	} else {
		p->state = PARK_ARMED;
		tracee->restart_how = PTRACE_SYSCALL;	/* stop at the next syscall */
	}
	(void) restart_tracee(tracee, 0);
	return 1;
}

int ratbox_option_park(Tracee *tracee, const Cli *cli UNUSED, const char *value UNUSED)
{
	if (initialize_extension(tracee, ratbox_park_callback, NULL) < 0)
		note(tracee, WARNING, INTERNAL, "--ratbox-park not initialized");
	return 0;
}

int ratbox_park_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
		extension->config = talloc_zero(extension, ParkConfig);
		if (extension->config == NULL)
			return -1;
		extension->filtered_sysnums = filtered_sysnums;
		return 0;

	case INHERIT_PARENT:
		return 1;

	case INHERIT_CHILD:
		extension->config = talloc_zero(extension, ParkConfig);
		return extension->config == NULL ? -1 : 0;

	case NEW_STATUS:
		return new_status(TRACEE(extension), (int) data1);

	case SYSCALL_ENTER_START: {
		Tracee *tracee = TRACEE(extension);
		ParkConfig *config = park_config(extension);
		Pending *p;

		if (is_park_prctl(tracee, CURRENT)) {
			config->result = request_park(tracee, (pid_t) peek_reg(tracee, CURRENT, SYSARG_2),
						      (int) peek_reg(tracee, CURRENT, SYSARG_3));
			config->result_pending = true;
			set_sysnum(tracee, PR_void);
			return 1;
		}
		if (npending == 0 || (p = find_pending(tracee->pid)) == NULL || p->state != PARK_ARMED)
			return 0;
		return start_park(tracee, config, p);
	}

	case SYSCALL_EXIT_END: {
		Tracee *tracee = TRACEE(extension);
		ParkConfig *config = park_config(extension);
		Pending *p;

		if (config->result_pending) {
			config->result_pending = false;
			poke_reg(tracee, SYSARG_RESULT, config->result);
			return 0;
		}
		if (npending == 0 || (p = find_pending(tracee->pid)) == NULL || p->state != PARK_ARMED)
			return 0;
		if (time(NULL) - p->since > PENDING_TIMEOUT_S) {
			drop_pending(p);
			return 0;
		}
		/* Still armed: see the next syscall entry, seccomp or not.  */
		tracee->restart_how = PTRACE_SYSCALL;
		return 0;
	}

	case SYSCALL_CHAINED_EXIT:
		chained_exit(TRACEE(extension), park_config(extension));
		return 0;

	case SIGSYS_OCC: {
		/* The app's seccomp policy trapped the park prctl.  */
		Tracee *tracee = TRACEE(extension);

		if (!is_park_prctl(tracee, CURRENT))
			return 0;
		set_result_after_seccomp(tracee, request_park(tracee,
				(pid_t) peek_reg(tracee, CURRENT, SYSARG_2),
				(int) peek_reg(tracee, CURRENT, SYSARG_3)));
		return 2;
	}

	default:
		return 0;
	}
}
