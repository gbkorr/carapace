/* Part of --ratbox-onestop: skip the exit stop of a syscall when no
 * exit handler would do anything for this call.
 *
 * proot's seccomp filter asks for the exit stop of a syscall when the
 * core or any extension has something to do there for *some* calls:
 * the filter can't look at the arguments.  At the entry stop, proot
 * knows which call it is, so for these syscalls it can tell (patch 0010
 * calls ratbox_onestop_enter(), which calls this first):
 *
 *   wait4, waitpid  the core's exit only emulates wait(2) for a guest
 *                   ptracer, and voids the syscall at the entry then;
 *   ioctl (Android) the core's exit only turns FICLONE's EACCES into
 *                   EOPNOTSUPP; the requests it rewrites at the entry
 *                   (TCSETS2 and the like) or answers itself
 *                   (SIOCGIFINDEX, SIOCGIFNAME) change the registers;
 *   prctl           fake_id0's exit mirrors PR_SET_KEEPCAPS, ids.c's
 *                   fakes success for PR_SET_KEEPCAPS, PR_SET_SECUREBITS,
 *                   PR_CAPBSET_DROP and PR_CAP_AMBIENT, the core's wants
 *                   PR_GET_AUXV and PR_SET_NO_NEW_PRIVS (it asks for the
 *                   exit at the entry), park.c's answers its own prctl
 *                   (voided at the entry); PR_SET_NAME, PR_SET_VMA,
 *                   PR_GET_DUMPABLE... need nothing.
 *
 * The tracee then goes on with PTRACE_CONT as on the fast path, which
 * is only correct when the entry left every register as it was (nothing
 * is restored after the syscall), nobody asked for the exit at the
 * entry (sysexit_pending), no guest ptracer wants to see it and
 * --ratbox-park isn't waiting for this tracee's next syscall.  brk(2)
 * isn't here: proot emulates the heap with mmap/mremap and needs every
 * exit.  When you add an exit handler for one of these syscalls, update
 * exit_wanted().
 *
 * GPL-2.0-or-later.  */

#include <sys/ioctl.h>
#include <sys/prctl.h>

#include "ext/ratbox.h"
#include "syscall/sysnum.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"
#include "tracee/abi.h"

#ifndef FICLONE
#define FICLONE _IOW(0x94, 9, int)
#endif
#ifndef PR_CAP_AMBIENT
#define PR_CAP_AMBIENT 47
#endif
#ifndef PR_GET_AUXV
#define PR_GET_AUXV 0x41555856
#endif

/* Whether some exit handler wants the exit of the syscall @sysnum
 * @tracee is entering; -1 if it isn't one of the syscalls above.  */
static int exit_wanted(const Tracee *tracee, Sysnum sysnum)
{
	word_t option;

	switch (sysnum) {
	case PR_wait4:
	case PR_waitpid:
		return 0;

	case PR_ioctl:
		return peek_reg(tracee, ORIGINAL, SYSARG_2) == (word_t) FICLONE;

	case PR_prctl:
		option = peek_reg(tracee, ORIGINAL, SYSARG_1);
		return option == PR_SET_KEEPCAPS || option == PR_SET_SECUREBITS
			|| option == PR_CAPBSET_DROP || option == PR_CAP_AMBIENT
			|| option == PR_GET_AUXV || option == PR_SET_NO_NEW_PRIVS
			|| option == RATBOX_PRCTL_PARK;

	default:
		return -1;
	}
}

/* Whether the entry stage left the syscall and its registers alone.  */
static bool untouched(const Tracee *tracee)
{
	Reg reg;

	if (peek_reg(tracee, CURRENT, SYSARG_NUM) != peek_reg(tracee, ORIGINAL, SYSARG_NUM)
	    || peek_reg(tracee, CURRENT, STACK_POINTER) != peek_reg(tracee, ORIGINAL, STACK_POINTER))
		return false;
	for (reg = SYSARG_1; reg <= SYSARG_6; reg++)
		if (peek_reg(tracee, CURRENT, reg) != peek_reg(tracee, ORIGINAL, reg))
			return false;
	return true;
}

bool ratbox_noexit_enter(Tracee *tracee)
{
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);

	if (tracee->status != 1
	    || tracee->sysexit_pending
	    || tracee->chain.syscalls != NULL
	    || tracee->seccomp != ENABLED
	    || tracee->restore_original_regs_after_seccomp_event
	    || tracee->restore_regs_at_first_stop
	    || tracee->as_ptracee.ptracer != NULL
	    || is_32on64_mode(tracee)
	    || exit_wanted(tracee, sysnum) != 0
	    || !untouched(tracee)
	    || ratbox_park_armed(tracee))
		return false;

	/* As the fast path leaves a syscall it doesn't follow.  */
	tracee->status = 0;
	tracee->sysexit_pending = false;
	ratbox_stats_count_noexit(sysnum);
	return true;
}
