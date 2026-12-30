/* --ratbox-stats=FILE: count proot's ptrace stops, a measuring tool.
 *
 * Every stop of a guest thread is a round trip through proot: the thread
 * stops, proot wakes up, works, restarts it.  On the phone that ping-pong
 * is most of what an app start costs,
 * so it pays to know which syscalls stop and why.  With this option
 * proot counts each stop by its kind and syscall:
 *
 *   seccomp:<syscall>  the filter's SECCOMP_RET_TRACE at the syscall's
 *                      entry (the normal entry stop under seccomp)
 *   enter:<syscall>    a PTRACE_SYSCALL entry stop (seccomp off, or a
 *                      thread restarted with PTRACE_SYSCALL)
 *   exit:<syscall>     a syscall exit stop, i.e. someone asked for it
 *   onestop:<syscall>  not a stop: an exit --ratbox-onestop ran at the
 *                      entry stop instead; its time is the onestop work
 *                      (the syscall and its exit stage), which is also
 *                      part of the seccomp stop's
 *   noexit:<syscall>   not a stop: an exit stop --ratbox-onestop skipped
 *                      since no exit handler wanted it
 *   event:<name>       fork, vfork, clone, exec, exit events
 *   signal:<number>    signal-delivery stops (and group stops)
 *
 * and how long proot worked on each (from waitpid(2)'s return to the
 * next call, i.e. proot's own time per stop, extensions included), plus
 * the time proot spent waiting in waitpid(2), and the stops per program
 * (the guest path of the stopped thread's executable).  When proot
 * exits it writes the tables to FILE (appending; "-": stderr), most
 * frequent first.  Debugging only: the counting itself costs one extra
 * PTRACE_GETREGSET per entry stop.  Put it last on the command line, so
 * it sees each stop before the other extensions do.
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ptrace.h>
#include <sys/resource.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "syscall/sysnum.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"
#include "cli/note.h"

#ifndef PTRACE_EVENT_SECCOMP
#define PTRACE_EVENT_SECCOMP 7
#endif

enum { K_SECCOMP, K_ENTER, K_EXIT, K_ONESTOP, K_NOEXIT, K_NB };
static const char *const kind_names[K_NB] = { "seccomp", "enter", "exit", "onestop", "noexit" };
static const char *const event_names[] = {
	"none", "fork", "vfork", "clone", "exec", "vfork-done", "exit", "seccomp",
};

typedef struct {
	unsigned long count;
	unsigned long long busy_ns;
} Counter;

static bool enabled;
static pid_t tracer;
static char *output;
static Counter syscalls[K_NB][PR_NB_SYSNUM];
static Counter events[8];
static Counter signals[65];
static Counter other;
/* Stops per program (tracee->exe).  */
#define NB_PROGRAMS 64
static struct { char *exe; Counter counter; } programs[NB_PROGRAMS];
static Counter *current_program;
static Counter *current;	/* the counter of the stop proot is handling */
static unsigned long long wake_ns, sleep_ns, wait_ns, busy_ns, onestop_ns, loops;

static unsigned long long now_ns(void)
{
	struct timespec ts;

	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (unsigned long long) ts.tv_sec * 1000000000ULL + ts.tv_nsec;
}

/* The syscall @tracee is stopped in, read into a copy of the tracee so
 * that proot's own register state stays as it is.  */
static Sysnum stopped_sysnum(Tracee *tracee)
{
	static Tracee copy;

	copy = *tracee;
	if (fetch_regs(&copy) < 0)
		return PR_void;
	return get_sysnum(&copy, CURRENT);
}

static Counter *program_counter(const Tracee *tracee)
{
	const char *exe = tracee->exe != NULL ? tracee->exe : "?";
	size_t i;

	for (i = 0; i < NB_PROGRAMS && programs[i].exe != NULL; i++)
		if (strcmp(programs[i].exe, exe) == 0)
			return &programs[i].counter;
	if (i == NB_PROGRAMS)
		return &programs[NB_PROGRAMS - 1].counter;	/* "the rest" */
	programs[i].exe = strdup(exe);
	return programs[i].exe != NULL ? &programs[i].counter : NULL;
}

static void count_stop(Tracee *tracee, int status)
{
	int signal, event;

	current = &other;
	current_program = program_counter(tracee);
	if (!WIFSTOPPED(status))
		return;

	signal = WSTOPSIG(status);
	event = (status >> 16) & 0xff;
	if (signal == (SIGTRAP | 0x80)) {
		/* The exit stop: the registers proot saved at the entry
		 * name the syscall (the current ones may be another).  */
		if (IS_IN_SYSENTER(tracee))
			current = &syscalls[K_ENTER][stopped_sysnum(tracee)];
		else
			current = &syscalls[K_EXIT][get_sysnum(tracee, ORIGINAL)];
	}
	else if (signal == SIGTRAP && event == PTRACE_EVENT_SECCOMP)
		current = &syscalls[K_SECCOMP][stopped_sysnum(tracee)];
	else if (signal == SIGTRAP && event > 0 && event < 8)
		current = &events[event];
	else if (signal > 0 && signal < 65)
		current = &signals[signal];
}

unsigned long long ratbox_stats_clock(void)
{
	return enabled ? now_ns() : 0;
}

void ratbox_stats_count_noexit(int sysnum)
{
	if (enabled && sysnum >= 0 && sysnum < PR_NB_SYSNUM)
		syscalls[K_NOEXIT][sysnum].count++;
}

void ratbox_stats_count_onestop(int sysnum, unsigned long long start)
{
	unsigned long long ns;

	if (!enabled || sysnum < 0 || sysnum >= PR_NB_SYSNUM)
		return;
	ns = now_ns() - start;
	syscalls[K_ONESTOP][sysnum].count++;
	syscalls[K_ONESTOP][sysnum].busy_ns += ns;
	onestop_ns += ns;
}

/* Called by freeze.c's event loop hook, before each waitpid(2).  */
void ratbox_stats_loop_hook(void)
{
	unsigned long long now;

	if (!enabled)
		return;
	now = now_ns();
	if (current != NULL) {
		current->count++;
		current->busy_ns += now - wake_ns;
		busy_ns += now - wake_ns;
		current = NULL;
	}
	if (current_program != NULL) {
		current_program->count++;
		current_program->busy_ns += now - wake_ns;
		current_program = NULL;
	}
	sleep_ns = now;
	loops++;
}

typedef struct {
	const char *kind;
	const char *name;
	const Counter *counter;
} Row;

static int by_count(const void *a, const void *b)
{
	const Row *x = a, *y = b;

	if (x->counter->count != y->counter->count)
		return x->counter->count < y->counter->count ? 1 : -1;
	return strcmp(x->name, y->name);
}

/* proot's own CPU time (user + system), in ms.  */
static double cpu_ms(void)
{
	struct rusage usage;

	if (getrusage(RUSAGE_SELF, &usage) < 0)
		return 0;
	return (usage.ru_utime.tv_sec + usage.ru_stime.tv_sec) * 1e3
		+ (usage.ru_utime.tv_usec + usage.ru_stime.tv_usec) / 1e3;
}

static void dump(void)
{
	static Row rows[K_NB * PR_NB_SYSNUM + 8 + 65 + 1 + NB_PROGRAMS];
	static char signal_names[65][4];
	unsigned long total = 0, total_syscalls[K_NB] = { 0 };
	size_t n = 0, i, k;
	FILE *out;

	if (!enabled || getpid() != tracer)
		return;
	for (k = 0; k < K_NB; k++)
		for (i = 0; i < PR_NB_SYSNUM; i++)
			if (syscalls[k][i].count > 0) {
				rows[n++] = (Row) { kind_names[k], stringify_sysnum(i), &syscalls[k][i] };
				total_syscalls[k] += syscalls[k][i].count;
			}
	for (i = 1; i < 8; i++)
		if (events[i].count > 0)
			rows[n++] = (Row) { "event", event_names[i], &events[i] };
	for (i = 1; i < 65; i++)
		if (signals[i].count > 0) {
			snprintf(signal_names[i], sizeof(signal_names[i]), "%zu", i);
			rows[n++] = (Row) { "signal", signal_names[i], &signals[i] };
		}
	if (other.count > 0)
		rows[n++] = (Row) { "other", "exited", &other };
	qsort(rows, n, sizeof(Row), by_count);
	for (i = 0; i < n; i++)
		total += rows[i].counter->count;
	total -= total_syscalls[K_ONESTOP] + total_syscalls[K_NOEXIT];

	out = strcmp(output, "-") == 0 ? stderr : fopen(output, "a");
	if (out == NULL)
		return;
	fprintf(out, "# ratbox-stats: proot %d, %lu stops (seccomp %lu, enter %lu, exit %lu), "
		"onestop %lu (%.1f ms), noexit %lu, busy %.1f ms, waiting %.1f ms, %llu loops, cpu %.1f ms\n",
		tracer, total, total_syscalls[K_SECCOMP], total_syscalls[K_ENTER], total_syscalls[K_EXIT],
		total_syscalls[K_ONESTOP], onestop_ns / 1e6, total_syscalls[K_NOEXIT],
		busy_ns / 1e6, wait_ns / 1e6, loops, cpu_ms());
	fprintf(out, "# %8s %10s %8s  %s\n", "stops", "busy_ms", "us/stop", "stop");
	for (i = 0; i < n; i++)
		fprintf(out, "  %8lu %10.1f %8.1f  %s:%s\n", rows[i].counter->count,
			rows[i].counter->busy_ns / 1e6,
			rows[i].counter->busy_ns / 1e3 / rows[i].counter->count,
			rows[i].kind, rows[i].name);

	n = 0;
	for (i = 0; i < NB_PROGRAMS && programs[i].exe != NULL; i++)
		rows[n++] = (Row) { "program", programs[i].exe, &programs[i].counter };
	qsort(rows, n, sizeof(Row), by_count);
	fprintf(out, "# %8s %10s %8s  %s\n", "stops", "busy_ms", "us/stop", "program");
	for (i = 0; i < n; i++)
		fprintf(out, "  %8lu %10.1f %8.1f  %s\n", rows[i].counter->count,
			rows[i].counter->busy_ns / 1e6,
			rows[i].counter->busy_ns / 1e3 / (rows[i].counter->count ? rows[i].counter->count : 1),
			rows[i].name);
	if (out != stderr)
		fclose(out);
}

int ratbox_option_stats(Tracee *tracee, const Cli *cli UNUSED, const char *value)
{
	if (value == NULL || value[0] == '\0') {
		note(tracee, ERROR, USER, "--ratbox-stats needs a file name (or -)");
		return -1;
	}
	if (initialize_extension(tracee, ratbox_stats_callback, value) < 0) {
		note(tracee, WARNING, INTERNAL, "--ratbox-stats not initialized");
		return 0;
	}
	return 0;
}

int ratbox_stats_callback(Extension *extension UNUSED, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
		output = strdup((const char *) data1);
		if (output == NULL)
			return -1;
		tracer = getpid();
		enabled = true;
		sleep_ns = now_ns();
		atexit(dump);
		return 0;

	case INHERIT_PARENT:
		return 0;	/* shared */

	case NEW_STATUS:
		wake_ns = now_ns();
		wait_ns += wake_ns - sleep_ns;
		count_stop(TRACEE(extension), (int) data1);
		return 0;

	default:
		return 0;
	}
}
