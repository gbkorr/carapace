/* --ratbox-boost=CPUS:FILE: Ratbox's startup boost.
 *
 * A program's start under proot is a ping-pong of thousands of ptrace
 * stops between it and proot; each side looks mostly idle, so Android's
 * scheduler keeps both on the little cores at low clocks.  Running the
 * starting program on the fast cores for its first seconds makes the
 * start 15-45 % faster.  Apps can't raise uclamp, but they may set the
 * affinity of their own processes, and proot -- the tracer of every
 * guest process, same uid -- sees each one being created, without
 * polling:
 *
 *  - While FILE exists (the app creates it once the session is up), a
 *    new guest process starts a "tree": it gets the CPUS (intersected
 *    with its parent's affinity) before it runs.  Its threads and the
 *    processes it starts inherit that affinity from the kernel and join
 *    the tree.  BOOST_MS after the tree's start every thread of the tree
 *    gets its parent's affinity back.
 *  - Not every new process: one started by a member of a boosted tree
 *    joins that tree, one whose parent's last tree is still boosted
 *    isn't boosted (a build, a script or a busy daemon gets one boosted
 *    child at a time), and at most MAX_TREES trees are boosted at once,
 *    so a burst of starts isn't squeezed onto two cores.
 *  - The guest doesn't see the boost: sched_getaffinity(2) of a boosted
 *    thread answers the affinity it will get back (nproc, Go's
 *    GOMAXPROCS, make -j$(nproc) size themselves for every CPU), and a
 *    thread that sets its own affinity (taskset, sched_setaffinity(2))
 *    keeps it at the release.
 *  - The release is done by the event loop hook (patch 0003), which asks
 *    proot's loop to wake up every 50 ms while a tree is boosted, so it
 *    also happens when no tracee has an event to report.
 *
 * Not touched: the first tracee (the session's init) and every process
 * created while FILE is missing.
 *
 * --ratbox-eco=CPUS:FILE: power saving (android/README.md "Power-saving
 * mode").  While FILE exists every guest thread, and proot itself, runs on
 * CPUS (the phone's cheapest cores, which the app picks from cpu_capacity):
 *
 *  - Switching: the app creates or removes FILE and sends proot
 *    RATBOX_SIG_ECO (through --ratbox-freeze's signal plumbing, so that
 *    option is needed too); the event loop hook then moves every thread at
 *    once.  A new guest process also makes the hook look at FILE (one
 *    access(2) per process), so an instance the app doesn't signal (a
 *    task's proot) follows at its next process start.  Progress goes to
 *    $PROOT_TMP_DIR/ratbox-eco/<proot pid>: "<on|off> seq=N threads=T
 *    narrowed=K reset=R".  While on, the signal also re-asserts the
 *    narrowing: Android moves an app's processes between cpusets (on
 *    Android 16 the whole tree, guest included), which replaces their
 *    affinity; R threads had lost it.
 *  - Each thread keeps its "base": the affinity it had when the mode came
 *    on, or the one it set itself since (taskset, sched_setaffinity(2)).
 *    A proot started while FILE exists was started by a narrowed thread of
 *    the app: its own base and the init's are every CPU.
 *    While the mode is on it runs on base & CPUS, or on its base if that is
 *    empty (a program pinned to a fast core on purpose stays there); when
 *    the mode goes off it gets its base back.  New threads and processes
 *    inherit their creator's base and are narrowed as they appear (the
 *    kernel already gave them the creator's narrowed mask; setting it
 *    again closes the race with a switch).
 *  - The guest doesn't see it: sched_getaffinity(2) answers the base, so
 *    nproc and thread pools size themselves the same way whether the mode
 *    is on or not (a program started in power saving still uses every CPU
 *    once it ends).  /proc/<pid>/status's Cpus_allowed shows the truth.
 *  - The startup boost still works while it's on:
 *    a new program's tree gets base & the fast CPUs for BOOST_MS, then
 *    each of its threads goes back to its narrowed mask (not to every
 *    CPU); proot itself runs on its base while any tree is boosted, since
 *    half of a start is proot's work.  Trees boosted when the mode comes
 *    on are released at once; a tree boosted when it goes off keeps its
 *    boost until its release, which gives its threads their base.
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "syscall/sysnum.h"
#include "syscall/seccomp.h"
#include "tracee/tracee.h"
#include "tracee/event.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
#include "cli/note.h"

#define BOOST_MS 4000
#define MAX_TREES 3

typedef struct {
	unsigned gen;		/* 0: free slot */
	int members;		/* threads in the tree */
	struct timespec deadline;
	cpu_set_t orig;		/* the affinity its threads get back (their base under eco) */
	cpu_set_t boosted;	/* what its threads run on meanwhile */
} Tree;

typedef struct {
	int slot;		/* the tree it's in: index in trees[], -1: none */
	unsigned gen;		/* trees[slot].gen when it joined */
	int started_slot;	/* the last tree it started, -1: none */
	unsigned started_gen;
	bool own;		/* set its own affinity during the boost */
	bool rewrite;		/* sched_getaffinity's exit answers trees[slot].orig or base */
	bool eco;		/* narrowed by --ratbox-eco: base is its own affinity */
	bool eco_set;		/* sched_setaffinity's exit: eco_target set a new base */
	pid_t eco_target;
	cpu_set_t base;
} BoostConfig;

static bool enabled;
static cpu_set_t fast;
static char flag[PATH_MAX];
static Tree trees[MAX_TREES];
static unsigned last_gen;
static bool initialized;

/* --ratbox-eco.  */
static bool eco_enabled;
static bool eco_on;
static bool eco_check;			/* look at eco_flag in the next hook */
static bool eco_inherited;		/* FILE existed at the start: our mask is the mode's */
static cpu_set_t eco;
static cpu_set_t proot_base;
static bool proot_boosted;		/* eco on, a tree boosted: proot on its base */
static char eco_flag[PATH_MAX];
static char eco_status[PATH_MAX];
static unsigned long eco_seq;
volatile sig_atomic_t ratbox_eco_requests;	/* freeze.c's handler of RATBOX_SIG_ECO */
static sig_atomic_t eco_handled;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_sched_getaffinity,	0 },	/* exit asked for at the entry, when boosted */
	{ PR_sched_setaffinity,	0 },
	FILTERED_SYSNUM_END,
};

static BoostConfig *config_of(Tracee *tracee)
{
	Extension *extension = tracee != NULL ? get_extension(tracee, ratbox_boost_callback) : NULL;

	return extension != NULL ? talloc_get_type(extension->config, BoostConfig) : NULL;
}

/* The tree in @slot if it's still the boost of generation @gen, or NULL.  */
static Tree *live(int slot, unsigned gen)
{
	return slot >= 0 && trees[slot].gen == gen ? &trees[slot] : NULL;
}

/* The boosted tree @config is in, or NULL.  */
static Tree *live_tree(const BoostConfig *config)
{
	return config != NULL ? live(config->slot, config->gen) : NULL;
}

static bool before(const struct timespec *a, const struct timespec *b)
{
	return a->tv_sec < b->tv_sec || (a->tv_sec == b->tv_sec && a->tv_nsec < b->tv_nsec);
}

/* A new process @child (@config) of @parent (@from), which isn't in a
 * boosted tree: start one if the boost is on, @parent's last one is
 * over and a slot is free.  */
static void start_tree(Tracee *parent, BoostConfig *from, Tracee *child, BoostConfig *config)
{
	cpu_set_t boosted;
	Tree *tree = NULL;
	int i;

	if (!enabled || live(from->started_slot, from->started_gen) != NULL || access(flag, F_OK) != 0)
		return;
	for (i = 0; i < MAX_TREES && tree == NULL; i++)
		if (trees[i].gen == 0)
			tree = &trees[i];
	if (tree == NULL)
		return;

	/* Under --ratbox-eco the parent runs narrowed: what counts is its
	 * base, which is also what its threads get back (narrowed again).  */
	if (eco_on && from->eco)
		tree->orig = from->base;
	else if (sched_getaffinity(parent->pid, sizeof(tree->orig), &tree->orig) < 0)
		return;
	CPU_AND(&boosted, &tree->orig, &fast);
	if (CPU_COUNT(&boosted) == 0)	/* pinned to other cores on purpose */
		return;
	if (sched_setaffinity(child->pid, sizeof(boosted), &boosted) < 0)
		return;

	tree->gen = ++last_gen;
	tree->members = 1;
	tree->boosted = boosted;
	clock_gettime(CLOCK_MONOTONIC, &tree->deadline);
	tree->deadline.tv_sec += BOOST_MS / 1000;
	tree->deadline.tv_nsec += (BOOST_MS % 1000) * 1000000L;
	if (tree->deadline.tv_nsec >= 1000000000L) {
		tree->deadline.tv_sec++;
		tree->deadline.tv_nsec -= 1000000000L;
	}
	config->slot = from->started_slot = tree - trees;
	config->gen = from->started_gen = tree->gen;
	VERBOSE(child, 1, "ratbox-boost: pid %d starts a boost", child->pid);
}

/* --ratbox-eco: the CPUs a thread whose affinity is @base runs on.  */
static void narrowed(const cpu_set_t *base, cpu_set_t *out)
{
	CPU_AND(out, base, &eco);
	if (CPU_COUNT(out) == 0)
		*out = *base;	/* pinned elsewhere on purpose: left alone */
}

/* The tree's time is up: its threads get their affinity back (under
 * --ratbox-eco their base narrowed).  */
static void release(Tree *tree)
{
	Tracee *tracee;

	LIST_FOREACH(tracee, get_tracees_list_head(), link) {
		BoostConfig *config = config_of(tracee);

		if (live_tree(config) != tree)
			continue;
		if (config->own)
			;
		else if (eco_on && config->eco) {
			cpu_set_t want;

			narrowed(&config->base, &want);
			(void) sched_setaffinity(tracee->pid, sizeof(want), &want);
		}
		else
			(void) sched_setaffinity(tracee->pid, sizeof(tree->orig), &tree->orig);
		config->slot = -1;
	}
	tree->gen = 0;
}

/* A thread in a boosted tree that hasn't set its own affinity.  */
static Tree *boosted_tree(const BoostConfig *config)
{
	Tree *tree = live_tree(config);

	return tree != NULL && !config->own ? tree : NULL;
}

/* Narrow @pid (@config): its base is its affinity now unless it has one.  */
static bool eco_narrow(pid_t pid, BoostConfig *config)
{
	cpu_set_t want;

	if (!config->eco) {
		if (sched_getaffinity(pid, sizeof(config->base), &config->base) < 0)
			return false;
		config->eco = true;
	}
	narrowed(&config->base, &want);
	return sched_setaffinity(pid, sizeof(want), &want) == 0 && !CPU_EQUAL(&want, &config->base);
}

static void eco_widen(pid_t pid, BoostConfig *config)
{
	if (!config->eco)
		return;
	config->eco = false;
	if (boosted_tree(config) == NULL)	/* a boosted one gets its base at the release */
		(void) sched_setaffinity(pid, sizeof(config->base), &config->base);
}

static void eco_write_status(int threads, int narrowed_threads, int reset)
{
	char tmp[PATH_MAX + 8], line[128];
	int fd, n;

	if (eco_status[0] == '\0')
		return;
	n = snprintf(line, sizeof(line), "%s seq=%lu threads=%d narrowed=%d reset=%d\n",
		     eco_on ? "on" : "off", eco_seq, threads, narrowed_threads, reset);
	snprintf(tmp, sizeof(tmp), "%s.tmp", eco_status);
	fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
	if (fd < 0)
		return;
	if (write(fd, line, n) == n)
		(void) rename(tmp, eco_status);
	close(fd);
}

/* The narrowed mask again where something reset it: Android moves an
 * app's processes between cpusets (on some versions the whole tree, with
 * the guest), and a cpuset move replaces the affinity.  Returns whether
 * it had to.  */
static bool reassert(pid_t pid, const cpu_set_t *want)
{
	cpu_set_t now;

	if (sched_getaffinity(pid, sizeof(now), &now) < 0 || CPU_EQUAL(&now, want))
		return false;
	return sched_setaffinity(pid, sizeof(*want), want) == 0;
}

/* @pid (@config) narrowed again, or a boosted one on its boost.  */
static bool eco_reassert(pid_t pid, const BoostConfig *config)
{
	Tree *tree = boosted_tree(config);
	cpu_set_t want;

	if (tree != NULL)
		return reassert(pid, &tree->boosted);
	narrowed(&config->base, &want);
	return reassert(pid, &want);
}

/* proot itself: narrowed while the mode is on, on its base while a tree
 * is boosted (a start is a ping-pong between the program and proot).  */
static void proot_affinity(bool boosted)
{
	cpu_set_t want;

	proot_boosted = boosted;
	if (boosted)
		want = proot_base;
	else
		narrowed(&proot_base, &want);
	(void) sched_setaffinity(0, sizeof(want), &want);
}

/* FILE says on or off: move every thread (and proot) accordingly.
 * @asked: the app's signal, which also re-asserts the narrowing.  */
static void eco_sync(bool asked)
{
	bool on = access(eco_flag, F_OK) == 0;
	int threads = 0, narrowed_threads = 0, reset = 0, i;
	Tracee *tracee;

	eco_seq++;
	if (on != eco_on) {
		if (on && eco_inherited) {
			/* Started while the mode was on: the app's threads are narrowed,
			 * and proot and the init inherited that from the thread that
			 * started them.  Their own affinity is every CPU.  */
			long n = sysconf(_SC_NPROCESSORS_CONF);

			CPU_ZERO(&proot_base);
			for (i = 0; i < n && i < CPU_SETSIZE; i++)
				CPU_SET(i, &proot_base);
			LIST_FOREACH(tracee, get_tracees_list_head(), link) {
				BoostConfig *config = config_of(tracee);

				if (config != NULL && !config->eco) {
					config->base = proot_base;
					config->eco = true;
				}
			}
		}
		eco_inherited = false;
		if (on) {
			for (i = 0; i < MAX_TREES; i++)	/* their threads get their base back first */
				if (trees[i].gen != 0)
					release(&trees[i]);
			if (CPU_COUNT(&proot_base) > 0 || sched_getaffinity(0, sizeof(proot_base), &proot_base) == 0)
				proot_affinity(false);
		}
		else {
			(void) sched_setaffinity(0, sizeof(proot_base), &proot_base);
			CPU_ZERO(&proot_base);
			proot_boosted = false;
		}
		eco_on = on;
		LIST_FOREACH(tracee, get_tracees_list_head(), link) {
			BoostConfig *config = config_of(tracee);

			if (config == NULL || tracee->pid <= 0 || tracee->terminated)
				continue;
			threads++;
			if (!on)
				eco_widen(tracee->pid, config);
			else if (eco_narrow(tracee->pid, config))
				narrowed_threads++;
		}
		note(NULL, INFO, USER, "ratbox-eco: %s, %d threads (%d narrowed)", on ? "on" : "off", threads, narrowed_threads);
	}
	else {
		if (on && asked && CPU_COUNT(&proot_base) > 0) {
			cpu_set_t want;

			if (proot_boosted)
				want = proot_base;
			else
				narrowed(&proot_base, &want);
			if (reassert(0, &want))
				reset++;
		}
		LIST_FOREACH(tracee, get_tracees_list_head(), link) {
			BoostConfig *config = config_of(tracee);

			if (config == NULL || tracee->pid <= 0 || tracee->terminated)
				continue;
			threads++;
			if (!config->eco)
				continue;
			narrowed_threads++;
			if (on && asked && eco_reassert(tracee->pid, config))
				reset++;
		}
		if (reset > 0)
			note(NULL, INFO, USER, "ratbox-eco: %d of %d threads narrowed again (reset meanwhile)", reset, threads);
	}
	eco_write_status(threads, narrowed_threads, reset);
}

/* Called before each waitpid(2) of the event loop (patch 0003, through
 * ratbox_event_loop_hook()): acts on --ratbox-eco's signal and new
 * processes; true while a tree is boosted, so that the loop wakes up in
 * time for its release.  */
bool ratbox_boost_loop_hook(void)
{
	struct timespec now;
	bool boosted = false;
	int i;

	if (eco_enabled && (eco_check || ratbox_eco_requests != eco_handled)) {
		bool asked = ratbox_eco_requests != eco_handled;

		eco_handled = ratbox_eco_requests;
		eco_check = false;
		eco_sync(asked);
	}
	if (!enabled)
		return false;
	for (i = 0; i < MAX_TREES; i++) {
		if (trees[i].gen == 0)
			continue;
		if (!boosted)
			clock_gettime(CLOCK_MONOTONIC, &now);
		boosted = true;
		if (!before(&now, &trees[i].deadline))
			release(&trees[i]);
	}
	for (i = 0; i < MAX_TREES; i++)
		if (trees[i].gen != 0)
			break;
	boosted = i < MAX_TREES;
	if (eco_on && boosted != proot_boosted && CPU_COUNT(&proot_base) > 0)
		proot_affinity(boosted);
	return boosted;
}

/* The thread sched_*affinity(2) of @tracee is about: pid 0 is itself.  */
static Tracee *target(Tracee *tracee)
{
	pid_t pid = (pid_t) peek_reg(tracee, ORIGINAL, SYSARG_1);

	return pid == 0 ? tracee : get_tracee(tracee, pid, false);
}

static void syscall_enter(Tracee *tracee, BoostConfig *config)
{
	BoostConfig *of;

	switch (get_sysnum(tracee, ORIGINAL)) {
	case PR_sched_getaffinity:
		of = config_of(target(tracee));
		if ((live_tree(of) == NULL || of->own) && (of == NULL || !of->eco))
			return;
		config->rewrite = true;
		tracee->sysexit_pending = true;
		tracee->restart_how = PTRACE_SYSCALL;
		return;

	case PR_sched_setaffinity: {
		Tracee *t = target(tracee);

		of = config_of(t);
		if (live_tree(of) != NULL)
			of->own = true;		/* its own choice from now on */
		if (eco_on && of != NULL) {	/* its new base, narrowed at the exit */
			config->eco_set = true;
			config->eco_target = t->pid;
			tracee->sysexit_pending = true;
			tracee->restart_how = PTRACE_SYSCALL;
		}
		return;
	}

	default:
		return;
	}
}

/* sched_getaffinity(2) of a boosted thread: the CPUs it gets back; of a
 * thread narrowed by --ratbox-eco: its base.  */
static void getaffinity_exit(Tracee *tracee)
{
	BoostConfig *of = config_of(target(tracee));
	Tree *tree = live_tree(of);
	const cpu_set_t *answer = tree != NULL && !of->own ? &tree->orig : (of != NULL && of->eco ? &of->base : NULL);
	long size = (long) peek_reg(tracee, CURRENT, SYSARG_RESULT);

	if (answer == NULL || size <= 0)
		return;
	if ((size_t) size > sizeof(*answer))
		size = sizeof(*answer);
	(void) write_data(tracee, peek_reg(tracee, ORIGINAL, SYSARG_3), answer, size);
}

/* sched_setaffinity(2) succeeded while --ratbox-eco is on: what the
 * kernel applied is the target's new base, narrowed at once.  */
static void setaffinity_exit(Tracee *tracee, BoostConfig *config)
{
	Tracee *t = get_tracee(tracee, config->eco_target, false);
	BoostConfig *of = config_of(t);

	if (of == NULL || (long) peek_reg(tracee, CURRENT, SYSARG_RESULT) != 0 || !eco_on)
		return;
	of->eco = false;		/* re-read: the base is what it just set */
	(void) eco_narrow(t->pid, of);
}

/* CPUS: comma-separated CPU numbers and ranges ("6,7", "4-7").  */
static int parse_cpus(const char *list, size_t length, cpu_set_t *set)
{
	char buffer[256];
	char *token, *save = NULL;

	if (length == 0 || length >= sizeof(buffer))
		return -1;
	memcpy(buffer, list, length);
	buffer[length] = '\0';
	CPU_ZERO(set);
	for (token = strtok_r(buffer, ",", &save); token != NULL; token = strtok_r(NULL, ",", &save)) {
		char *end;
		long first = strtol(token, &end, 10), last = first;

		if (end == token)
			return -1;
		if (*end == '-')
			last = strtol(end + 1, &end, 10);
		if (*end != '\0' || first < 0 || last < first || last >= CPU_SETSIZE)
			return -1;
		for (; first <= last; first++)
			CPU_SET(first, set);
	}
	return CPU_COUNT(set) > 0 ? 0 : -1;
}

int ratbox_option_boost(Tracee *tracee, const Cli *cli UNUSED, const char *value)
{
	const char *colon = value != NULL ? strchr(value, ':') : NULL;

	if (colon == NULL || colon[1] == '\0' || strlen(colon + 1) >= sizeof(flag)
	    || parse_cpus(value, colon - value, &fast) < 0) {
		note(tracee, WARNING, USER, "--ratbox-boost=CPUS:FILE expected, startup boost off");
		return 0;
	}
	strcpy(flag, colon + 1);
	if (!initialized && initialize_extension(tracee, ratbox_boost_callback, NULL) < 0) {
		note(tracee, WARNING, INTERNAL, "--ratbox-boost not initialized");
		return 0;
	}
	initialized = true;
	enabled = true;
	return 0;
}

static void remove_eco_status(void)
{
	if (eco_status[0] != '\0')
		(void) unlink(eco_status);
}

int ratbox_option_eco(Tracee *tracee, const Cli *cli UNUSED, const char *value)
{
	const char *colon = value != NULL ? strchr(value, ':') : NULL;
	const char *dir;

	if (colon == NULL || colon[1] == '\0' || strlen(colon + 1) >= sizeof(eco_flag)
	    || parse_cpus(value, colon - value, &eco) < 0) {
		note(tracee, WARNING, USER, "--ratbox-eco=CPUS:FILE expected, power saving's cores off");
		return 0;
	}
	strcpy(eco_flag, colon + 1);
	if (!initialized && initialize_extension(tracee, ratbox_boost_callback, NULL) < 0) {
		note(tracee, WARNING, INTERNAL, "--ratbox-eco not initialized");
		return 0;
	}
	initialized = true;
	eco_enabled = true;
	eco_check = true;	/* the first hook applies FILE's state */
	eco_inherited = access(eco_flag, F_OK) == 0;
	dir = ratbox_tmp_subdir("eco");
	if (dir != NULL && snprintf(eco_status, sizeof(eco_status), "%s/%d", dir, getpid()) < (int) sizeof(eco_status))
		atexit(remove_eco_status);
	else
		eco_status[0] = '\0';
	return 0;
}

int ratbox_boost_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2)
{
	BoostConfig *config;

	switch (event) {
	case INITIALIZATION:
		config = talloc_zero(extension, BoostConfig);
		extension->config = config;
		if (config == NULL)
			return -1;
		config->slot = config->started_slot = -1;	/* the session's init: never boosted */
		extension->filtered_sysnums = filtered_sysnums;
		return 0;

	case INHERIT_PARENT:
		return 1;

	case INHERIT_CHILD: {
		Extension *parent_extension = (Extension *) data1;
		BoostConfig *from = talloc_get_type(parent_extension->config, BoostConfig);
		Tree *tree;

		config = talloc_zero(extension, BoostConfig);
		extension->config = config;
		if (config == NULL)
			return -1;
		config->slot = config->started_slot = -1;
		if (from == NULL)
			return 0;
		tree = live_tree(from);
		if (eco_on) {
			/* Its creator's base, narrowed again in case the switch came
			 * between the clone and now (a member of a boosted tree keeps
			 * the boost the kernel gave it).  A new process also makes the
			 * hook look at FILE.  */
			if (from->eco) {
				config->base = from->base;
				config->eco = true;
			}
			if (tree == NULL || from->own)
				(void) eco_narrow(((Tracee *) TRACEE(extension))->pid, config);
		}
		if (eco_enabled && ((word_t) data2 & CLONE_THREAD) == 0)
			eco_check = true;
		if (tree != NULL) {
			config->slot = from->slot;
			config->gen = from->gen;
			config->own = from->own;
			tree->members++;
		}
		else if (((word_t) data2 & CLONE_THREAD) == 0)
			start_tree(TRACEE(parent_extension), from, TRACEE(extension), config);
		return 0;
	}

	case REMOVED: {
		Tree *tree;

		config = talloc_get_type(extension->config, BoostConfig);
		tree = live_tree(config);
		if (tree != NULL && --tree->members <= 0)
			tree->gen = 0;		/* every thread gone: nothing to release */
		return 0;
	}

	case SYSCALL_ENTER_END:
		config = talloc_get_type(extension->config, BoostConfig);
		if ((int) data1 < 0 || config == NULL)
			return 0;
		config->rewrite = config->eco_set = false;
		syscall_enter(TRACEE(extension), config);
		return 0;

	case SYSCALL_EXIT_END:
		config = talloc_get_type(extension->config, BoostConfig);
		if (config == NULL || (!config->rewrite && !config->eco_set))
			return 0;
		if (config->rewrite && get_sysnum(TRACEE(extension), ORIGINAL) == PR_sched_getaffinity)
			getaffinity_exit(TRACEE(extension));
		if (config->eco_set && get_sysnum(TRACEE(extension), ORIGINAL) == PR_sched_setaffinity)
			setaffinity_exit(TRACEE(extension), config);
		config->rewrite = config->eco_set = false;
		return 0;

	default:
		return 0;
	}
}
