/* Guest signals stay in the guest, part of --ratbox-ids.
 *
 * Every process of the app runs as one Android uid: the guest's processes,
 * but also proot itself, its --sysvipc helpers, the X server (Termux:X11's
 * "main"), the GPU host part and the app.  So the kernel lets any guest
 * process signal all of them: `pkill -x main` in a guest script killed the
 * X server, a shutdown script's `kill -1` or a `kill 0` from a shell that
 * proot started (in the app's process group) would end the app.
 *
 * Here a signal from a tracee reaches only guest processes: proot's own
 * tracees, and the tracees of the app's other proot instances (any traced
 * process: only proot traces the app's processes; guest ptracers are
 * emulated).  Otherwise:
 *  - kill(pid), tkill, tgkill, rt_sigqueueinfo, rt_tgsigqueueinfo,
 *    pidfd_open(pid) and pidfd_send_signal() fail with ESRCH, as for a
 *    process that doesn't exist (signal 0 too);
 *  - kill(0) and kill(-pgrp) go through unchanged when every member of the
 *    group is a guest process (job control in a terminal: shells put jobs
 *    in their own groups); a group with host processes in it gets the
 *    signal from proot, member by member, guest processes only;
 *  - kill(-1) is sent by proot to every process of this proot instance but
 *    the caller and the first one (what's pid 1 on a machine); the app's
 *    other proot instances are left alone (a debug shell's kill -1 doesn't
 *    end the session).
 * Signals proot sends itself have proot as their sender (si_pid).
 *
 * Not a security boundary (a guest program that escapes the tracing has
 * the app uid: docs/security.md): a robustness one.
 *
 * GPL-2.0-or-later.  */

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "syscall/seccomp.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"

#define PIDFD_SIGNAL_PROCESS_GROUP (1UL << 2)

static FilteredSysnum filtered_sysnums[] = {
	{ PR_kill,		0 },
	{ PR_tkill,		0 },
	{ PR_tgkill,		0 },
	{ PR_rt_sigqueueinfo,	0 },
	{ PR_rt_tgsigqueueinfo,	0 },
	{ PR_pidfd_open,	0 },
	{ PR_pidfd_send_signal,	0 },
	FILTERED_SYSNUM_END,
};

/* "Key:\t<number>" of /proc/<pid>/<file>; -1 if unknown.  */
static long proc_field(pid_t pid, const char *file, const char *key)
{
	char path[64], line[256];
	size_t len = strlen(key);
	long value = -1;
	FILE *f;

	snprintf(path, sizeof(path), "/proc/%d/%s", pid, file);
	f = fopen(path, "re");
	if (f == NULL)
		return -1;
	while (fgets(line, sizeof(line), f) != NULL) {
		if (strncmp(line, key, len) == 0 && line[len] == ':') {
			value = strtol(line + len + 1, NULL, 10);
			break;
		}
	}
	fclose(f);
	return value;
}

/* The ppid and process group of @pid, from /proc/<pid>/stat.  */
static bool proc_stat(pid_t pid, pid_t *ppid, pid_t *pgrp)
{
	char path[64], buffer[512];
	const char *rest;
	ssize_t n;
	int fd;

	snprintf(path, sizeof(path), "/proc/%d/stat", pid);
	fd = open(path, O_RDONLY | O_CLOEXEC);
	if (fd < 0)
		return false;
	n = read(fd, buffer, sizeof(buffer) - 1);
	close(fd);
	if (n <= 0)
		return false;
	buffer[n] = '\0';
	rest = strrchr(buffer, ')');	/* the name may hold anything */
	if (rest == NULL)
		return false;
	return sscanf(rest + 1, " %*c %d %d", ppid, pgrp) == 2;
}

/* Whether @pid (a process or a thread) belongs to the guest: one of our
 * tracees, or traced at all (another proot instance's tracee).  */
static bool is_guest(const Tracee *tracee, pid_t pid)
{
	if (pid <= 0)
		return false;
	if (get_tracee(tracee, pid, false) != NULL)
		return true;
	return proc_field(pid, "status", "TracerPid") > 0;
}

/* Signal the guest members of the process group @pgrp, from proot.
 * Returns 0 if one was signalled (or exists, for signal 0), -ESRCH
 * otherwise.  */
static int signal_guest_group(const Tracee *tracee, pid_t pgrp, int sig)
{
	DIR *proc = opendir("/proc");
	struct dirent *entry;
	int found = 0;

	if (proc == NULL)
		return -ESRCH;
	while ((entry = readdir(proc)) != NULL) {
		pid_t pid = atoi(entry->d_name), ppid, group;

		if (pid <= 0 || !proc_stat(pid, &ppid, &group) || group != pgrp)
			continue;
		if (!is_guest(tracee, pid))
			continue;
		if (sig == 0 || kill(pid, sig) == 0)
			found++;
	}
	closedir(proc);
	return found > 0 ? 0 : -ESRCH;
}

/* kill(-1): every process of this proot instance (its tracees; one kill
 * per thread group) but the caller's and the first one (what's pid 1 on a
 * machine), from proot.  Not the app's other proot instances: a debug
 * shell's kill(-1) mustn't end the session.  */
static int signal_all_guest(const Tracee *tracee, int sig, pid_t caller_tgid)
{
	Tracee *other;
	int found = 0;

	LIST_FOREACH(other, get_tracees_list_head(), link) {
		if (other->vpid == 1 || other->terminated || other->pid <= 0)
			continue;
		if (proc_field(other->pid, "status", "Tgid") != other->pid)
			continue;	/* a thread: its leader stands for the group */
		if (other->pid == caller_tgid)
			continue;
		if (sig == 0 || kill(other->pid, sig) == 0)
			found++;
	}
	(void) tracee;
	return found > 0 ? 0 : -ESRCH;
}

/* Whether the process group @pgrp has a member outside the guest.  */
static bool group_has_host_process(const Tracee *tracee, pid_t pgrp)
{
	DIR *proc = opendir("/proc");
	struct dirent *entry;
	bool found = false;

	if (proc == NULL)
		return true;
	while (!found && (entry = readdir(proc)) != NULL) {
		pid_t pid = atoi(entry->d_name), ppid, group;

		if (pid > 0 && proc_stat(pid, &ppid, &group) && group == pgrp && !is_guest(tracee, pid))
			found = true;
	}
	closedir(proc);
	return found;
}

/* The syscall is done (proot signalled): the tracee gets 0 from a
 * harmless kill(itself, 0) instead.  */
static int done(Tracee *tracee, int status)
{
	if (status < 0)
		return status;
	set_sysnum(tracee, PR_kill);
	poke_reg(tracee, SYSARG_1, tracee->pid);
	poke_reg(tracee, SYSARG_2, 0);
	return 0;
}

/* kill(2)'s targets.  */
static int handle_kill(Tracee *tracee, pid_t pid, int sig)
{
	pid_t ppid, pgrp, caller_tgid;

	if (pid > 0)
		return is_guest(tracee, pid) ? 0 : -ESRCH;

	caller_tgid = (pid_t) proc_field(tracee->pid, "status", "Tgid");
	if (caller_tgid <= 0)
		caller_tgid = tracee->pid;

	if (pid == -1)
		return done(tracee, signal_all_guest(tracee, sig, caller_tgid));

	if (pid == 0) {
		if (!proc_stat(tracee->pid, &ppid, &pgrp))
			return 0;
	} else {
		pgrp = -pid;
	}
	if (!group_has_host_process(tracee, pgrp))
		return 0;	/* the kernel does it, with the right sender */
	return done(tracee, signal_guest_group(tracee, pgrp, sig));
}

/* The process a pidfd (or a /proc/<pid> directory descriptor) of @tracee
 * stands for; 0 if unknown.  */
static pid_t pidfd_target(const Tracee *tracee, int fd)
{
	char path[64], link[64];
	long pid;
	ssize_t n;

	snprintf(path, sizeof(path), "fdinfo/%d", fd);
	pid = proc_field(tracee->pid, path, "Pid");
	if (pid > 0)
		return pid;
	snprintf(path, sizeof(path), "/proc/%d/fd/%d", tracee->pid, fd);
	n = readlink(path, link, sizeof(link) - 1);
	if (n > 6) {
		link[n] = '\0';
		if (strncmp(link, "/proc/", 6) == 0 && strspn(link + 6, "0123456789") == strlen(link + 6))
			return atoi(link + 6);
	}
	return 0;
}

static int handle_enter(Tracee *tracee)
{
	word_t sysnum = get_sysnum(tracee, ORIGINAL);
	pid_t a1 = (pid_t) peek_reg(tracee, CURRENT, SYSARG_1);
	pid_t a2 = (pid_t) peek_reg(tracee, CURRENT, SYSARG_2);

	switch (sysnum) {
	case PR_kill:
		return handle_kill(tracee, a1, (int) a2);

	case PR_tkill:
	case PR_rt_sigqueueinfo:
	case PR_pidfd_open:
		return a1 <= 0 || is_guest(tracee, a1) ? 0 : -ESRCH;

	case PR_tgkill:
	case PR_rt_tgsigqueueinfo:
		/* The thread decides (the kernel checks it's in the group).  */
		return a2 <= 0 || is_guest(tracee, a2) ? 0 : -ESRCH;

	case PR_pidfd_send_signal: {
		pid_t target = pidfd_target(tracee, a1);
		word_t flags = peek_reg(tracee, CURRENT, SYSARG_4);
		pid_t ppid, pgrp;

		if (target <= 0)
			return 0;	/* not a pidfd: the kernel says so */
		if (!is_guest(tracee, target))
			return -ESRCH;
		if ((flags & PIDFD_SIGNAL_PROCESS_GROUP) != 0 && proc_stat(target, &ppid, &pgrp)
		    && group_has_host_process(tracee, pgrp))
			return done(tracee, signal_guest_group(tracee, pgrp, (int) a2));
		return 0;
	}

	default:
		return 0;
	}
}

int ratbox_signals_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
		extension->filtered_sysnums = filtered_sysnums;
		return 0;

	case INHERIT_PARENT:
		return 1;

	case INHERIT_CHILD:
		return 0;

	case SYSCALL_ENTER_END:
		if ((int) data1 < 0)
			return 0;
		return handle_enter(TRACEE(extension));

	default:
		return 0;
	}
}

int ratbox_signals_init(Tracee *tracee)
{
	return initialize_extension(tracee, ratbox_signals_callback, NULL);
}
