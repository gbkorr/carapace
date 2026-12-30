/* --ratbox-freeze: stop every guest process on request, and let them go
 * again (Ratbox's simulated suspend; Carapace's
 * memory guard pauses sessions with it).
 *
 * There is no cgroup freezer for apps, and SIGSTOP sent from outside
 * doesn't stop a traced process for long: proot sees the stop, delivers
 * the signal and restarts the tracee at its group-stop.  But proot is the
 * tracer of every guest thread, and a tracee in a ptrace-stop doesn't run
 * until its tracer restarts it.  So:
 *
 *  1. The app (proot's parent, and only it) sends RATBOX_SIG_FREEZE to
 *     proot.  The handler only records the request; the event loop hook
 *     (patch 0003, called before each waitpid(2)) acts on it.
 *  2. Freeze: every known tracee gets a thread-directed SIGSTOP (tkill).
 *     At its signal-delivery-stop (NEW_STATUS) the signal is swallowed
 *     and the tracee is simply not restarted: it is "held".  CPU-bound
 *     threads stop too (the signal interrupts them), blocked ones at once
 *     (the signal interrupts the syscall, which the kernel restarts after
 *     the thaw).  Tracees that appear later (fork, clone) are signalled at
 *     their first event.  proot then sleeps in waitpid(2): nothing is left
 *     to report, so it uses no CPU either.
 *  3. Thaw (RATBOX_SIG_THAW): every held tracee is restarted the way it
 *     was last restarted.  A SIGSTOP still pending (sent, not yet
 *     delivered) is swallowed when it arrives.
 *
 * Progress goes to $PROOT_TMP_DIR/ratbox-freeze/<proot pid>, one line,
 * replaced by rename: "<thawed|freezing|frozen> seq=N held=H stopped=S
 * blocked=B running=R total=T ms=M".  "frozen" means no guest thread can
 * run: each is held, stopped by proot for another reason, or in an
 * uninterruptible sleep (state D, e.g. a vfork parent) with our SIGSTOP
 * pending.  Signals can get lost in a tiny window (one arriving after the
 * hook ran and before waitpid(2) blocks is only seen at the next event),
 * so the app repeats a request until the file shows it was done; a
 * repeated freeze also re-signals threads whose SIGSTOP didn't arrive
 * (e.g. swallowed by --ratbox-park, which uses SIGSTOP the same way).
 *
 * The same plumbing carries --ratbox-eco's RATBOX_SIG_ECO (boost.c): the
 * handler only counts it, boost.c's part of the hook acts on it.
 *
 * Our signals are blocked except between the hook and the next event, so
 * they interrupt only the event loop's waitpid(2) (no SA_RESTART), never
 * a slow syscall elsewhere in proot.
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ptrace.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "tracee/tracee.h"
#include "tracee/event.h"
#include "cli/note.h"

enum { F_NONE = 0, F_SIGNALLED, F_HELD };

/* A SIGSTOP not delivered after this long is sent again by the next
 * (repeated) freeze request.  */
#define RESIGNAL_MS 50
/* A SIGSTOP still not delivered after this long while thawed was taken by
 * someone else: forget it.  */
#define STALE_MS 10000

typedef struct {
	int state;
	struct timespec signalled;
} FreezeConfig;

static bool enabled;
static bool installed;
static bool frozen;
static unsigned long seq;
static struct timespec freeze_start;
static bool complete_logged;
static char status_path[PATH_MAX];

/* Set by the signal handler, read by the hook.  */
static volatile sig_atomic_t requests;	/* incremented per accepted signal */
static volatile sig_atomic_t wanted;	/* 1 freeze, 0 thaw: the last one wins */
static sig_atomic_t handled;

static sigset_t our_signals;
static bool unblocked;

static long elapsed_ms(const struct timespec *since)
{
	struct timespec now;

	clock_gettime(CLOCK_MONOTONIC, &now);
	return (now.tv_sec - since->tv_sec) * 1000 + (now.tv_nsec - since->tv_nsec) / 1000000;
}

static void on_signal(int signum, siginfo_t *info, void *ucontext UNUSED)
{
	/* Only the app, i.e. proot's parent, may freeze the guest; a guest
	 * process (same uid) can't freeze itself and everything else.  */
	if (info == NULL || info->si_pid != getppid())
		return;
	if (info->si_code != SI_USER && info->si_code != SI_TKILL && info->si_code != SI_QUEUE)
		return;
	if (signum == RATBOX_SIG_ECO) {		/* boost.c's --ratbox-eco */
		ratbox_eco_requests++;
		return;
	}
	wanted = (signum == RATBOX_SIG_FREEZE);
	requests++;
}

static void block_signals(void)
{
	if (unblocked) {
		sigprocmask(SIG_BLOCK, &our_signals, NULL);
		unblocked = false;
	}
}

static void unblock_signals(void)
{
	if (!unblocked) {
		unblocked = true;
		sigprocmask(SIG_UNBLOCK, &our_signals, NULL);	/* pending ones run here */
	}
}

/* Called at the first event, once proot's event loop has set its own
 * signal dispositions (it ignores every signal it doesn't handle).  */
static void install(void)
{
	struct sigaction sa;

	installed = true;
	sigemptyset(&our_signals);
	sigaddset(&our_signals, RATBOX_SIG_FREEZE);
	sigaddset(&our_signals, RATBOX_SIG_THAW);
	sigaddset(&our_signals, RATBOX_SIG_ECO);
	sigprocmask(SIG_BLOCK, &our_signals, NULL);

	memset(&sa, 0, sizeof(sa));
	sa.sa_sigaction = on_signal;
	sa.sa_flags = SA_SIGINFO;	/* no SA_RESTART: interrupt waitpid(2) */
	sigfillset(&sa.sa_mask);
	if (sigaction(RATBOX_SIG_FREEZE, &sa, NULL) < 0 || sigaction(RATBOX_SIG_THAW, &sa, NULL) < 0
	    || sigaction(RATBOX_SIG_ECO, &sa, NULL) < 0)
		note(NULL, WARNING, SYSTEM, "ratbox-freeze: sigaction");
}

static FreezeConfig *config_of(Tracee *tracee)
{
	Extension *extension = get_extension(tracee, ratbox_freeze_callback);

	return extension != NULL ? talloc_get_type(extension->config, FreezeConfig) : NULL;
}

static bool is_guest(const Tracee *tracee)
{
	return tracee->pid > 0 && tracee->exe != NULL && !tracee->terminated;
}

static void send_stop(Tracee *tracee, FreezeConfig *config)
{
	if (syscall(SYS_tkill, tracee->pid, SIGSTOP) < 0)
		return;		/* exiting */
	config->state = F_SIGNALLED;
	clock_gettime(CLOCK_MONOTONIC, &config->signalled);
}

/* Restart a held tracee the way it was last restarted (the same as
 * park.c does after swallowing its own SIGSTOP).  */
static void release(Tracee *tracee, FreezeConfig *config)
{
	config->state = F_NONE;
	tracee->restart_how = tracee->last_restart_how ? tracee->last_restart_how : PTRACE_SYSCALL;
	(void) restart_tracee(tracee, 0);
}

/* State letter of /proc/<tid>/stat, '?' if unreadable.  */
static char proc_state(pid_t tid)
{
	char path[64], buf[512], *p;
	ssize_t n;
	int fd;

	snprintf(path, sizeof(path), "/proc/%d/stat", tid);
	fd = open(path, O_RDONLY | O_CLOEXEC);
	if (fd < 0)
		return '?';
	n = read(fd, buf, sizeof(buf) - 1);
	close(fd);
	if (n <= 0)
		return '?';
	buf[n] = '\0';
	p = strrchr(buf, ')');
	return (p != NULL && p[1] == ' ') ? p[2] : '?';
}

static void write_status(const char *state, int held, int stopped, int blocked, int running, int total)
{
	char tmp[PATH_MAX + 8], line[256];
	int fd, n;

	static char last[256];

	if (status_path[0] == '\0')
		return;
	/* Unchanged (but for the time): don't write it again.  */
	n = snprintf(line, sizeof(line), "%s seq=%lu held=%d stopped=%d blocked=%d running=%d total=%d",
		     state, seq, held, stopped, blocked, running, total);
	if (strcmp(line, last) == 0)
		return;
	strcpy(last, line);
	n += snprintf(line + n, sizeof(line) - n, " ms=%ld\n", frozen ? elapsed_ms(&freeze_start) : 0L);
	snprintf(tmp, sizeof(tmp), "%s.tmp", status_path);
	fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
	if (fd < 0)
		return;
	if (write(fd, line, n) == n)
		(void) rename(tmp, status_path);
	close(fd);
}

/* While frozen: signal whatever isn't stopped yet, then report.  */
static void freeze_step(bool resignal)
{
	int held = 0, stopped = 0, blocked = 0, running = 0, total = 0;
	Tracee *tracee;

	LIST_FOREACH(tracee, get_tracees_list_head(), link) {
		FreezeConfig *config;

		if (!is_guest(tracee) || (config = config_of(tracee)) == NULL)
			continue;
		total++;
		if (config->state == F_HELD) {
			held++;
			continue;
		}
		if (config->state == F_NONE
		    || (resignal && elapsed_ms(&config->signalled) >= RESIGNAL_MS))
			send_stop(tracee, config);
		if (!tracee->running)
			stopped++;	/* in a ptrace-stop proot hasn't ended yet */
		else if (proc_state(tracee->pid) == 'D')
			blocked++;	/* can't run; stops when it wakes */
		else
			running++;
	}

	write_status(running == 0 ? "frozen" : "freezing", held, stopped, blocked, running, total);
	if (running == 0 && !complete_logged) {
		complete_logged = true;
		note(NULL, INFO, USER, "ratbox-freeze: %d threads frozen in %ld ms (%d stopped, %d blocked)",
		     total, elapsed_ms(&freeze_start), stopped, blocked);
	}
}

static void thaw_all(void)
{
	int released = 0, total = 0;
	Tracee *tracee;

	LIST_FOREACH(tracee, get_tracees_list_head(), link) {
		FreezeConfig *config;

		if (tracee->pid <= 0 || (config = config_of(tracee)) == NULL)
			continue;
		total++;
		if (config->state == F_HELD) {
			release(tracee, config);
			released++;
		}
	}
	note(NULL, INFO, USER, "ratbox-freeze: thawed %d threads after %ld ms", released, elapsed_ms(&freeze_start));
	write_status("thawed", 0, 0, 0, total, total);
}

static void freeze_loop_hook(void)
{
	if (!enabled || !installed)
		return;

	unblock_signals();
	if (requests != handled) {
		bool freeze = wanted;

		handled = requests;
		seq++;
		if (freeze) {
			if (!frozen) {
				frozen = true;
				complete_logged = false;
				clock_gettime(CLOCK_MONOTONIC, &freeze_start);
			}
			freeze_step(true);
			return;
		}
		if (frozen) {
			frozen = false;
			thaw_all();
		}
		else
			write_status("thawed", 0, 0, 0, 0, 0);
		return;
	}
	if (frozen)
		freeze_step(false);
}

/* The hook of every extension with work between two events.  */
bool ratbox_event_loop_hook(void)
{
	ratbox_stats_loop_hook();
	freeze_loop_hook();
	return ratbox_boost_loop_hook();
}

/* A tracee stopped: hold it if this is our SIGSTOP.  */
static int new_status(Tracee *tracee, FreezeConfig *config, int status)
{
	block_signals();
	if (!installed)
		install();

	if (config->state == F_SIGNALLED && WIFSTOPPED(status) && WSTOPSIG(status) == SIGSTOP
	    && (status >> 16) == 0 && tracee->exe != NULL && tracee->sigstop == SIGSTOP_ALLOWED) {
		if (frozen) {
			config->state = F_HELD;		/* not restarted until the thaw */
			return 1;
		}
		release(tracee, config);		/* thawed meanwhile: swallow it */
		return 1;
	}

	if (frozen && config->state == F_NONE && is_guest(tracee))
		send_stop(tracee, config);		/* new since the freeze began */
	else if (!frozen && config->state == F_SIGNALLED && elapsed_ms(&config->signalled) > STALE_MS)
		config->state = F_NONE;
	return 0;
}

static void remove_status(void)
{
	if (status_path[0] != '\0') {
		(void) unlink(status_path);
		status_path[0] = '\0';
	}
}

int ratbox_option_freeze(Tracee *tracee, const Cli *cli UNUSED, const char *value UNUSED)
{
	const char *dir;

	if (initialize_extension(tracee, ratbox_freeze_callback, NULL) < 0) {
		note(tracee, WARNING, INTERNAL, "--ratbox-freeze not initialized");
		return 0;
	}
	enabled = true;
	dir = ratbox_tmp_subdir("freeze");
	if (dir != NULL && snprintf(status_path, sizeof(status_path), "%s/%d", dir, getpid()) < (int) sizeof(status_path)) {
		write_status("thawed", 0, 0, 0, 0, 0);
		atexit(remove_status);
	}
	else
		status_path[0] = '\0';
	return 0;
}

int ratbox_freeze_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
	case INHERIT_CHILD:
		/* A new tracee starts unfrozen; its first event signals it
		 * if a freeze is going on.  */
		extension->config = talloc_zero(extension, FreezeConfig);
		return extension->config == NULL ? -1 : 0;

	case INHERIT_PARENT:
		return 1;

	case NEW_STATUS: {
		FreezeConfig *config = talloc_get_type(extension->config, FreezeConfig);

		if (config == NULL)
			return 0;
		return new_status(TRACEE(extension), config, (int) data1);
	}

	default:
		return 0;
	}
}
