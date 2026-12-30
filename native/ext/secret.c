/* Carapace's secret environment variable: --carapace-secret=NAME:PATH.
 *
 * Carapace gives each session's Claude Code its login token in the
 * environment (CLAUDE_CODE_OAUTH_TOKEN), and Claude Code passes its
 * environment on to every command it runs: the Bash tool could read the
 * token with `env`.  Claude Code's own scrub (CLAUDE_CODE_SUBPROCESS_
 * ENV_SCRUB) needs its bubblewrap sandbox, which can't run in an Android
 * app.  This extension keeps NAME in the session's first process only:
 *
 *  - The first tracee (the program on proot's command line) keeps NAME
 *    through its own execve chain up to and including its exec of PATH
 *    (a guest path, compared by device and inode with the executed file,
 *    so /opt/claude/bin/claude -> ../claude counts).  Every other execve
 *    or execveat, by any tracee, and the first tracee's own execs after
 *    PATH (Claude Code re-executing itself) get NAME removed from envp:
 *    a new pointer array is written below the tracee's stack pointer (as
 *    proot itself does for the loader's arguments) and SYSARG_3 points at
 *    it; the caller's strings and its own environ are left alone.  Every
 *    "NAME=..." entry goes, duplicates included.
 *
 *  - The first tracee is the protected process.  Other tracees can't read
 *    its environment or memory: /proc/<pid>/ and /proc/<pid>/task/<tid>/
 *    environ, mem, pagemap, map_files, fd, fdinfo, syscall and stack are
 *    EACCES (fd/ would let a guest reopen its stdin/stdout, the app's
 *    pipes); process_vm_readv/writev, ptrace attach/seize,
 *    perf_event_open, pidfd_getfd on a pidfd of it, and prlimit64 setting
 *    its limits (RLIMIT_CORE, for a core dump) are EPERM.  pidfd_open
 *    stays allowed (signals and waiting only), cmdline, stat, status, maps
 *    and the rest of /proc/<pid> too (no secrets: maps gives addresses
 *    only, and mem is closed).  Its threads count as it (by Tgid), and so
 *    does every child it forks until that child's first successful execve:
 *    a vfork()ed child (posix_spawn) shares its memory, and a fork()ed one
 *    holds a copy, until then.  The protected process reads its own
 *    /proc/self as usual.
 *
 * What's left: the secret is also in proot's own environment and
 * /proc/<proot>/environ, which only processes outside the session can
 * read (--carapace-pids hides proot from the guest); a guest that rewrites
 * a file the protected process later reads (Claude Code's settings.json
 * `env`) can change where it sends the secret (docs: README.md).  Not a
 * security boundary against a guest that sets out to escape (see
 * carapace.c).
 *
 * GPL-2.0-or-later, like proot.  */

#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sched.h>
#include <sys/stat.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "path/path.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
#include "tracee/abi.h"
#include "execve/execve.h"
#include "cli/note.h"

#define PTRACE_ATTACH_ 16
#define PTRACE_SEIZE_ 0x4206
#define MAX_NAME 128
#define MAX_TAINTED 1024
#define MAX_ENVP 65536

static char secret_name[MAX_NAME];
static size_t secret_len;
static char secret_path[PATH_MAX];	/* guest path */
static pid_t root_pid;			/* the first tracee: the protected process */
static bool done;			/* it has executed PATH */
/* Children of the protected process that haven't executed anything yet.  */
static pid_t tainted[MAX_TAINTED];
static int n_tainted;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_execve,		FILTER_SYSEXIT },
	{ PR_execveat,		FILTER_SYSEXIT },
	{ PR_process_vm_readv,	0 },
	{ PR_process_vm_writev,	0 },
	{ PR_ptrace,		0 },
	{ PR_perf_event_open,	0 },
	{ PR_pidfd_getfd,	0 },
	{ PR_prlimit64,		0 },
	FILTERED_SYSNUM_END,
};

/* ---- who is protected ------------------------------------------------- */

/* The thread group and parent of @pid (0 if unknown).  */
static void ids_of(pid_t pid, pid_t *tgid, pid_t *ppid)
{
	char path[64], line[128];
	FILE *status;
	int found = 0;

	*tgid = *ppid = 0;
	snprintf(path, sizeof(path), "/proc/%d/status", pid);
	status = fopen(path, "re");
	if (status == NULL)
		return;
	while (found < 2 && fgets(line, sizeof(line), status) != NULL)
		if (sscanf(line, "Tgid: %d", tgid) == 1 || sscanf(line, "PPid: %d", ppid) == 1)
			found++;
	fclose(status);
}

static pid_t tgid_of(pid_t pid)
{
	pid_t tgid, ppid;
	ids_of(pid, &tgid, &ppid);
	return tgid;
}

static int tainted_index(pid_t pid)
{
	int i;
	for (i = 0; i < n_tainted; i++)
		if (tainted[i] == pid)
			return i;
	return -1;
}

static void untaint(pid_t pid)
{
	int i = tainted_index(pid);
	if (i >= 0)
		tainted[i] = tainted[--n_tainted];
}

static void taint(pid_t pid)
{
	int i;

	if (pid <= 0 || tainted_index(pid) >= 0)
		return;
	if (n_tainted == MAX_TAINTED) {
		/* Forget the ones that are gone.  */
		for (i = 0; i < n_tainted; )
			if (kill(tainted[i], 0) < 0 && errno == ESRCH)
				tainted[i] = tainted[--n_tainted];
			else
				i++;
	}
	if (n_tainted < MAX_TAINTED)
		tainted[n_tainted++] = pid;
}

/* The protection group of @pid (the protected process's tgid, or a
 * tainted child's pid), or 0 if it isn't protected.  @tracee: any
 * tracee, to look up proot's own.  */
static pid_t group_of(const Tracee *tracee, pid_t pid)
{
	pid_t tgid, ppid;

	if (pid <= 0 || root_pid == 0)
		return 0;
	if (pid == root_pid)
		return root_pid;
	if (tainted_index(pid) >= 0)
		return pid;
	ids_of(pid, &tgid, &ppid);
	if (tgid == root_pid)
		return root_pid;	/* one of its threads */
	if (tgid > 0 && tgid != pid && tainted_index(tgid) >= 0)
		return tgid;
	/* A child proot hasn't registered yet (its fork event is still
	 * on the way): protected if its parent is.  */
	if (tgid == pid && ppid > 0 && get_tracee(tracee, pid, false) == NULL
	    && (ppid == root_pid || tainted_index(ppid) >= 0))
		return pid;
	return 0;
}

/* Whether @tracee may read or control the memory of @target.  */
static bool may_reach(const Tracee *tracee, pid_t target)
{
	pid_t group, caller;

	if (target == tracee->pid)
		return true;		/* itself (/proc/self) */
	group = group_of(tracee, target);
	if (group == 0)
		return true;
	caller = tracee->pid == root_pid || tracee->pid == group ? tracee->pid : tgid_of(tracee->pid);
	if (caller <= 0)
		caller = tracee->pid;
	return caller == group || caller == root_pid;
}

/* ---- /proc ------------------------------------------------------------ */

static const char *const closed_entries[] = {
	"environ", "mem", "pagemap", "map_files", "fd", "fdinfo", "syscall", "stack", NULL,
};

/* Parses "/proc/<pid>[/task/<tid>]/<entry>[/...]": the pid (the tid if
 * given) and whether <entry> is closed.  */
static pid_t proc_target(const char *host_path, bool *closed)
{
	const char *p = host_path;
	pid_t pid = 0;
	size_t length;
	int i;

	*closed = false;
	if (strncmp(p, "/proc/", 6) != 0)
		return 0;
	for (p += 6; *p >= '0' && *p <= '9'; p++)
		pid = pid * 10 + (*p - '0');
	if (pid == 0 || *p != '/')
		return 0;
	p++;
	if (strncmp(p, "task/", 5) == 0) {
		pid_t tid = 0;
		const char *q;
		for (q = p + 5; *q >= '0' && *q <= '9'; q++)
			tid = tid * 10 + (*q - '0');
		if (tid == 0 || *q != '/')
			return pid;	/* task/ itself: a listing */
		pid = tid;
		p = q + 1;
	}
	length = strcspn(p, "/");
	for (i = 0; closed_entries[i] != NULL; i++)
		if (strlen(closed_entries[i]) == length && strncmp(p, closed_entries[i], length) == 0)
			*closed = true;
	return pid;
}

/* ---- syscalls --------------------------------------------------------- */

/* The pid a pidfd of @tracee refers to (its fdinfo's "Pid:"), or 0.  */
static pid_t pidfd_target(const Tracee *tracee, int fd)
{
	char path[64], line[128];
	FILE *file;
	pid_t pid = 0;

	if (fd < 0)
		return 0;
	snprintf(path, sizeof(path), "/proc/%d/fdinfo/%d", tracee->pid, fd);
	file = fopen(path, "re");
	if (file == NULL)
		return 0;
	while (fgets(line, sizeof(line), file) != NULL)
		if (sscanf(line, "Pid: %d", &pid) == 1)
			break;
	fclose(file);
	return pid;
}

static int check_syscall(Tracee *tracee, Sysnum sysnum)
{
	long a1 = (long) peek_reg(tracee, ORIGINAL, SYSARG_1);
	long a2 = (long) peek_reg(tracee, ORIGINAL, SYSARG_2);

	switch (sysnum) {
	case PR_process_vm_readv:
	case PR_process_vm_writev:
		return may_reach(tracee, (pid_t) a1) ? 0 : -EPERM;
	case PR_ptrace:
		if (a1 == PTRACE_ATTACH_ || a1 == PTRACE_SEIZE_)
			return may_reach(tracee, (pid_t) a2) ? 0 : -EPERM;
		return 0;
	case PR_perf_event_open:	/* (attr, pid, cpu, group_fd, flags) */
		return a2 <= 0 || may_reach(tracee, (pid_t) a2) ? 0 : -EPERM;
	case PR_pidfd_getfd:		/* (pidfd, targetfd, flags) */
		return may_reach(tracee, pidfd_target(tracee, (int) a1)) ? 0 : -EPERM;
	case PR_prlimit64:		/* (pid, resource, new_limit, old_limit) */
		if (a1 == 0 || peek_reg(tracee, ORIGINAL, SYSARG_3) == 0)
			return 0;
		return may_reach(tracee, (pid_t) a1) ? 0 : -EPERM;
	default:
		return 0;
	}
}

/* Whether the program being executed is PATH: the path the tracee gave
 * (a script's, before proot puts its #! interpreter in its place), or
 * else the translated one.  */
static bool executing_path(Tracee *tracee)
{
	char host_path[PATH_MAX];
	const char *exe = tracee->host_exe;
	char raw_host[PATH_MAX];
	struct stat a, b;

	if (tracee->load_info != NULL && tracee->load_info->raw_path != NULL
	    && translate_path(tracee, raw_host, AT_FDCWD, tracee->load_info->raw_path, true) >= 0)
		exe = raw_host;
	if (exe == NULL)
		return false;
	if (translate_path(tracee, host_path, AT_FDCWD, secret_path, true) < 0)
		return false;
	if (stat(host_path, &a) < 0 || stat(exe, &b) < 0)
		return false;
	return a.st_dev == b.st_dev && a.st_ino == b.st_ino;
}

/* Remove every NAME= entry from the envp (SYSARG_3) of the execve being
 * entered: a new pointer array below the stack pointer.  */
static int strip_secret(Tracee *tracee)
{
	word_t envp = peek_reg(tracee, CURRENT, SYSARG_3);
	size_t word = sizeof_word(tracee);
	char prefix[MAX_NAME + 2];
	word_t *kept;
	size_t n = 0, removed = 0, i;
	word_t address;
	uint8_t *raw;
	int status;

	if (envp == 0)
		return 0;
	kept = talloc_array(tracee->ctx, word_t, 64);
	if (kept == NULL)
		return -ENOMEM;
	for (i = 0; ; i++) {
		word_t pointer;

		if (i == MAX_ENVP)
			return -E2BIG;
		errno = 0;
		pointer = peek_word(tracee, envp + i * word);
		if (errno != 0)
			return -EFAULT;
		if (pointer == 0)
			break;
		memset(prefix, 0, sizeof(prefix));
		status = read_string(tracee, prefix, pointer, secret_len + 1);
		if (status >= 0 && strncmp(prefix, secret_name, secret_len) == 0 && prefix[secret_len] == '=') {
			removed++;
			continue;
		}
		if (n == talloc_array_length(kept)) {
			kept = talloc_realloc(tracee->ctx, kept, word_t, 2 * n);
			if (kept == NULL)
				return -ENOMEM;
		}
		kept[n++] = pointer;
	}
	if (removed == 0)
		return 0;

	raw = talloc_zero_size(tracee->ctx, (n + 1) * word);
	if (raw == NULL)
		return -ENOMEM;
	for (i = 0; i < n; i++) {
		if (word == 4) {
			uint32_t v = (uint32_t) kept[i];
			memcpy(raw + i * 4, &v, 4);
		} else
			memcpy(raw + i * word, &kept[i], word);
	}
	address = alloc_mem(tracee, (n + 1) * word);
	if (address == 0)
		return -E2BIG;
	status = write_data(tracee, address, raw, (n + 1) * word);
	if (status < 0)
		return status;
	poke_reg(tracee, SYSARG_3, address);
	VERBOSE(tracee, 1, "carapace-secret: removed %s from pid %d's execve", secret_name, tracee->pid);
	return 0;
}

static int handle_execve(Tracee *tracee)
{
	if (root_pid == 0)
		root_pid = tracee->pid;	/* the first execve: proot's own child */
	if (!done && tracee->pid == root_pid) {
		if (executing_path(tracee))
			done = true;
		return 0;		/* the protected chain keeps it */
	}
	return strip_secret(tracee);
}

/* ---- options and callback --------------------------------------------- */

int carapace_option_secret(Tracee *tracee, const Cli *cli UNUSED, const char *value)
{
	const char *colon = value != NULL ? strchr(value, ':') : NULL;
	size_t i;

	if (colon == NULL || colon == value || (size_t) (colon - value) >= MAX_NAME
	    || colon[1] != '/' || strlen(colon + 1) >= PATH_MAX) {
		note(tracee, ERROR, USER, "--carapace-secret=NAME:PATH (PATH absolute, in the guest)");
		return -1;
	}
	secret_len = colon - value;
	memcpy(secret_name, value, secret_len);
	secret_name[secret_len] = '\0';
	for (i = 0; i < secret_len; i++) {
		char c = secret_name[i];
		if (!(c == '_' || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (i > 0 && c >= '0' && c <= '9'))) {
			note(tracee, ERROR, USER, "--carapace-secret: bad variable name");
			return -1;
		}
	}
	strcpy(secret_path, colon + 1);
	return initialize_extension(tracee, carapace_secret_callback, NULL);
}

int carapace_secret_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2)
{
	switch (event) {
	case INITIALIZATION:
		extension->filtered_sysnums = filtered_sysnums;
		return 0;

	case INHERIT_PARENT: {	/* the configuration is global */
		Tracee *parent = TRACEE(extension);
		Tracee *child = (Tracee *) data1;
		word_t flags = (word_t) data2;

		/* A new process (not a thread) of the protected process, or
		 * of one of its children that hasn't executed anything yet:
		 * protected until it does.  */
		if (child != NULL && flags != CLONE_RECONF && (flags & CLONE_THREAD) == 0
		    && group_of(parent, parent->pid) != 0)
			taint(child->pid);
		return 0;
	}

	case SYSCALL_ENTER_START: {
		Tracee *tracee = TRACEE(extension);
		return check_syscall(tracee, get_sysnum(tracee, ORIGINAL));
	}

	case TRANSLATED_PATH: {
		bool closed;
		pid_t pid = proc_target((const char *) data1, &closed);
		if (pid > 0 && closed && !may_reach(TRACEE(extension), pid))
			return -EACCES;
		return 0;
	}

	case SYSCALL_ENTER_END: {
		Tracee *tracee = TRACEE(extension);
		if ((int) data1 < 0 || get_sysnum(tracee, CURRENT) != PR_execve)
			return 0;
		return handle_execve(tracee);
	}

	case SYSCALL_EXIT_END: {
		Tracee *tracee = TRACEE(extension);
		Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
		/* A child's own program now runs: its memory is its own.  */
		if ((sysnum == PR_execve || sysnum == PR_execveat) && n_tainted > 0
		    && (int) peek_reg(tracee, CURRENT, SYSARG_RESULT) == 0)
			untaint(tracee->pid);
		return 0;
	}

	default:
		return 0;
	}
}
