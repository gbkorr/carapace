/* --ratbox-proc: synthesised /proc entries.
 *
 * Android's SELinux policy denies apps most of /proc (stat, uptime,
 * loadavg, version, vmstat, sys/kernel/..., ...; measured on Android 14,
 * see native/README.md).  For each entry of the table below the guest
 * path is matched before proot canonicalises it (GUEST_PATH event):
 *
 *  - if the host lets us read the real file, nothing changes;
 *  - an open() gets a freshly generated file (in the per-syscall temp
 *    context, so it's gone once the syscall returns and lives on through
 *    the tracee's descriptor); writes to it are accepted and dropped,
 *    as sysctl -w expects them to succeed;
 *  - every other syscall (stat, access, ...) gets an empty placeholder
 *    with the right mode, like the size-0 files of the real /proc.
 *
 * The dynamic values describe "the machine" as the app sees it: CPU time
 * is the sum over the processes visible in /proc (the app's own, guest
 * included; the kernel hides the rest), memory comes from /proc/meminfo
 * (readable), uptime from CLOCK_BOOTTIME (the phone's real uptime, so
 * btime and process start times agree with /proc/<pid>/stat).
 *
 * GPL-2.0-or-later.  */

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/sysmacros.h>
#include <sys/queue.h>
#include <sys/sysinfo.h>
#include <sys/utsname.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "path/temp.h"
#include "path/binding.h"
#include "path/path.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "syscall/seccomp.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
#include "tracee/tracee.h"
#include "cli/note.h"

typedef void (*generator_t)(Tracee *tracee, FILE *out);

typedef struct {
	const char *path;	/* guest path, normalised */
	generator_t generate;
	mode_t mode;
} Entry;

/* ---- process scan --------------------------------------------------- */

typedef struct {
	pid_t pid;
	unsigned long long start;
	unsigned long long utime, stime, minflt, majflt;
	bool seen;
} Sample;

static struct {
	Sample *samples;
	size_t count, capacity;
	/* Ticks etc. of the processes that have exited since we first saw them. */
	unsigned long long dead_utime, dead_stime, dead_minflt, dead_majflt;
	unsigned long long last_idle;
	double load[3];
	double load_time;
	bool load_known;
} state;

typedef struct {
	unsigned long long utime, stime, minflt, majflt;
	int processes, threads, running, blocked;
	pid_t last_pid;
} Scan;

static Sample *find_sample(pid_t pid, unsigned long long start)
{
	size_t i;

	for (i = 0; i < state.count; i++)
		if (state.samples[i].pid == pid && state.samples[i].start == start)
			return &state.samples[i];

	if (state.count == state.capacity) {
		size_t capacity = state.capacity ? 2 * state.capacity : 64;
		Sample *samples = realloc(state.samples, capacity * sizeof(Sample));
		if (samples == NULL)
			return NULL;
		state.samples = samples;
		state.capacity = capacity;
	}
	memset(&state.samples[state.count], 0, sizeof(Sample));
	state.samples[state.count].pid = pid;
	state.samples[state.count].start = start;
	return &state.samples[state.count++];
}

static void scan_processes(Scan *scan, pid_t exclude)
{
	struct dirent *dirent;
	size_t i, j;
	DIR *dir;

	memset(scan, 0, sizeof(*scan));
	for (i = 0; i < state.count; i++)
		state.samples[i].seen = false;

	dir = opendir("/proc");
	if (dir != NULL) {
		while ((dirent = readdir(dir)) != NULL) {
			unsigned long long utime, stime, start;
			unsigned long minflt, majflt;
			char path[64], buffer[1024], *paren;
			long threads;
			char status;
			ssize_t size;
			Sample *sample;
			pid_t pid;
			int fd;

			pid = atoi(dirent->d_name);
			if (pid <= 0)
				continue;
			snprintf(path, sizeof(path), "/proc/%d/stat", pid);
			fd = open(path, O_RDONLY | O_CLOEXEC);
			if (fd < 0)
				continue;
			size = read(fd, buffer, sizeof(buffer) - 1);
			close(fd);
			if (size <= 0)
				continue;
			buffer[size] = '\0';
			paren = strrchr(buffer, ')');
			if (paren == NULL)
				continue;
			if (sscanf(paren + 1, " %c %*d %*d %*d %*d %*d %*u %lu %*u %lu %*u %llu %llu"
				   " %*d %*d %*d %*d %ld %*d %llu",
				   &status, &minflt, &majflt, &utime, &stime, &threads, &start) != 7)
				continue;

			scan->processes++;
			scan->threads += threads > 0 ? threads : 1;
			/* Neither the reader nor proot, busy answering it, count.  */
			if (status == 'R' && pid != exclude && pid != getpid())
				scan->running++;
			if (status == 'D')
				scan->blocked++;
			if (pid > scan->last_pid)
				scan->last_pid = pid;

			sample = find_sample(pid, start);
			if (sample == NULL)
				continue;
			sample->utime = utime;
			sample->stime = stime;
			sample->minflt = minflt;
			sample->majflt = majflt;
			sample->seen = true;
		}
		closedir(dir);
	}

	/* Fold the processes that went away into the dead counters.  */
	for (i = j = 0; i < state.count; i++) {
		Sample *sample = &state.samples[i];
		if (!sample->seen) {
			state.dead_utime += sample->utime;
			state.dead_stime += sample->stime;
			state.dead_minflt += sample->minflt;
			state.dead_majflt += sample->majflt;
			continue;
		}
		scan->utime += sample->utime;
		scan->stime += sample->stime;
		scan->minflt += sample->minflt;
		scan->majflt += sample->majflt;
		state.samples[j++] = *sample;
	}
	state.count = j;

	scan->utime += state.dead_utime;
	scan->stime += state.dead_stime;
	scan->minflt += state.dead_minflt;
	scan->majflt += state.dead_majflt;
}

static double uptime_seconds(void)
{
	struct timespec now;

	if (clock_gettime(CLOCK_BOOTTIME, &now) < 0)
		return 0;
	return now.tv_sec + now.tv_nsec / 1e9;
}

static long ncpus(void)
{
	long n = sysconf(_SC_NPROCESSORS_CONF);
	return n > 0 ? n : 1;
}

static long hz(void)
{
	long n = sysconf(_SC_CLK_TCK);
	return n > 0 ? n : 100;
}

/* Idle ticks summed over all CPUs, never decreasing.  */
static unsigned long long idle_ticks(const Scan *scan, double uptime)
{
	unsigned long long total = (unsigned long long) (uptime * hz()) * ncpus();
	unsigned long long busy = scan->utime + scan->stime;
	unsigned long long idle = total > busy ? total - busy : 0;

	if (idle < state.last_idle)
		idle = state.last_idle;
	state.last_idle = idle;
	return idle;
}

/* e^-x without libm: (1 - x/1024)^1024.  */
static double exp_neg(double x)
{
	double y;
	int i;

	if (x >= 1024)
		return 0;
	y = 1 - x / 1024;
	for (i = 0; i < 10; i++)
		y *= y;
	return y;
}

/* ---- generators ------------------------------------------------------ */

static void gen_stat(Tracee *tracee, FILE *out)
{
	double uptime = uptime_seconds();
	long n = ncpus(), cpu;
	unsigned long long idle;
	Scan scan;

	scan_processes(&scan, tracee->pid);
	idle = idle_ticks(&scan, uptime);

	fprintf(out, "cpu  %llu 0 %llu %llu 0 0 0 0 0 0\n", scan.utime, scan.stime, idle);
	for (cpu = 0; cpu < n; cpu++) {
		/* Spread evenly; the remainders go to the first CPUs.  */
		unsigned long long u = scan.utime / n + ((unsigned long long) cpu < scan.utime % n);
		unsigned long long s = scan.stime / n + ((unsigned long long) cpu < scan.stime % n);
		unsigned long long i = idle / n + ((unsigned long long) cpu < idle % n);
		fprintf(out, "cpu%ld %llu 0 %llu %llu 0 0 0 0 0 0\n", cpu, u, s, i);
	}
	fprintf(out, "intr %llu\n", (scan.utime + scan.stime) * 10);
	fprintf(out, "ctxt %llu\n", (scan.utime + scan.stime) * 50 + scan.minflt);
	fprintf(out, "btime %lld\n", (long long) (time(NULL) - (time_t) uptime));
	fprintf(out, "processes %d\n", scan.last_pid);
	fprintf(out, "procs_running %d\n", scan.running > 0 ? scan.running : 1);
	fprintf(out, "procs_blocked %d\n", scan.blocked);
	fprintf(out, "softirq 0 0 0 0 0 0 0 0 0 0 0\n");
}

static void gen_uptime(Tracee *tracee, FILE *out)
{
	double uptime = uptime_seconds();
	Scan scan;

	scan_processes(&scan, tracee->pid);
	fprintf(out, "%.2f %.2f\n", uptime, (double) idle_ticks(&scan, uptime) / hz());
}

static void gen_loadavg(Tracee *tracee, FILE *out)
{
	static const double windows[3] = { 60, 300, 900 };
	double now = uptime_seconds();
	Scan scan;
	int i;

	scan_processes(&scan, tracee->pid);
	for (i = 0; i < 3; i++) {
		if (!state.load_known)
			state.load[i] = scan.running;
		else {
			double decay = exp_neg((now - state.load_time) / windows[i]);
			state.load[i] = state.load[i] * decay + scan.running * (1 - decay);
		}
	}
	state.load_known = true;
	state.load_time = now;

	fprintf(out, "%.2f %.2f %.2f %d/%d %d\n", state.load[0], state.load[1], state.load[2],
		scan.running + 1, scan.threads, scan.last_pid);
}

static void gen_version(Tracee *tracee UNUSED, FILE *out)
{
	struct utsname u;

	if (uname(&u) < 0)
		return;
	fprintf(out, "%s version %s (ratbox@android) (Android clang) %s\n",
		u.sysname, u.release, u.version);
}

static void gen_vmstat(Tracee *tracee, FILE *out)
{
	static const struct { const char *name, *key; } pages[] = {
		{ "nr_free_pages", "MemFree" },
		{ "nr_inactive_anon", "Inactive(anon)" },
		{ "nr_active_anon", "Active(anon)" },
		{ "nr_inactive_file", "Inactive(file)" },
		{ "nr_active_file", "Active(file)" },
		{ "nr_unevictable", "Unevictable" },
		{ "nr_mlock", "Mlocked" },
		{ "nr_anon_pages", "AnonPages" },
		{ "nr_mapped", "Mapped" },
		{ "nr_file_pages", "Cached" },
		{ "nr_dirty", "Dirty" },
		{ "nr_writeback", "Writeback" },
		{ "nr_shmem", "Shmem" },
		{ "nr_slab_reclaimable", "KReclaimable" },
		{ "nr_slab_unreclaimable", "SUnreclaim" },
		{ "nr_page_table_pages", "PageTables" },
	};
	long page_kb = sysconf(_SC_PAGESIZE) / 1024;
	Scan scan;
	size_t i;

	if (page_kb <= 0)
		page_kb = 4;
	for (i = 0; i < sizeof(pages) / sizeof(pages[0]); i++) {
		long kb = ratbox_meminfo_kb(pages[i].key);
		fprintf(out, "%s %ld\n", pages[i].name, kb > 0 ? kb / page_kb : 0);
	}
	scan_processes(&scan, tracee->pid);
	fprintf(out, "pgpgin 0\npgpgout 0\npswpin 0\npswpout 0\n");
	fprintf(out, "pgfault %llu\npgmajfault %llu\n", scan.minflt + scan.majflt, scan.majflt);
	fprintf(out, "oom_kill 0\n");
}

static void gen_filesystems(Tracee *tracee UNUSED, FILE *out)
{
	fputs("nodev\tsysfs\nnodev\ttmpfs\nnodev\tbdev\nnodev\tproc\nnodev\tcgroup\n"
	      "nodev\tcgroup2\nnodev\tdevtmpfs\nnodev\tconfigfs\nnodev\tdebugfs\n"
	      "nodev\ttracefs\nnodev\tsockfs\nnodev\tpipefs\nnodev\tramfs\nnodev\tdevpts\n"
	      "\text4\n\tvfat\n\tf2fs\nnodev\tfuse\n\tfuseblk\nnodev\tfusectl\n"
	      "nodev\tmqueue\nnodev\tbinder\n", out);
}

static void gen_swaps(Tracee *tracee UNUSED, FILE *out)
{
	long total = ratbox_meminfo_kb("SwapTotal");
	long free_kb = ratbox_meminfo_kb("SwapFree");

	fputs("Filename\t\t\t\tType\t\tSize\t\tUsed\t\tPriority\n", out);
	if (total > 0)
		fprintf(out, "/dev/block/zram0                        partition\t%ld\t\t%ld\t\t-2\n",
			total, free_kb >= 0 ? total - free_kb : 0);
}

static void gen_meminfo(Tracee *tracee UNUSED, FILE *out)
{
	struct sysinfo info;
	unsigned long unit;

	if (sysinfo(&info) < 0)
		return;
	unit = info.mem_unit ? info.mem_unit : 1;
	fprintf(out, "MemTotal:       %8lu kB\n", info.totalram * unit / 1024);
	fprintf(out, "MemFree:        %8lu kB\n", info.freeram * unit / 1024);
	fprintf(out, "MemAvailable:   %8lu kB\n", (info.freeram + info.bufferram) * unit / 1024);
	fprintf(out, "Buffers:        %8lu kB\n", info.bufferram * unit / 1024);
	fprintf(out, "Cached:         %8lu kB\n", 0UL);
	fprintf(out, "Shmem:          %8lu kB\n", info.sharedram * unit / 1024);
	fprintf(out, "SwapTotal:      %8lu kB\n", info.totalswap * unit / 1024);
	fprintf(out, "SwapFree:       %8lu kB\n", info.freeswap * unit / 1024);
}

static void gen_cpuinfo(Tracee *tracee UNUSED, FILE *out)
{
	long cpu;

	for (cpu = 0; cpu < ncpus(); cpu++)
		fprintf(out, "processor\t: %ld\nBogoMIPS\t: 26.00\n\n", cpu);
}

static void gen_empty(Tracee *tracee UNUSED, FILE *out UNUSED)
{
}

static void gen_partitions(Tracee *tracee UNUSED, FILE *out)
{
	fputs("major minor  #blocks  name\n\n", out);
}

static void gen_cmdline(Tracee *tracee UNUSED, FILE *out)
{
	fputs("ro quiet\n", out);
}

static void gen_tty_drivers(Tracee *tracee UNUSED, FILE *out)
{
	fputs("/dev/tty             /dev/tty        5       0 system:/dev/tty\n"
	      "/dev/console         /dev/console    5       1 system:console\n"
	      "/dev/ptmx            /dev/ptmx       5       2 system\n"
	      "pty_slave            /dev/pts      136 0-1048575 pty:slave\n"
	      "pty_master           /dev/ptm      128 0-1048575 pty:master\n", out);
}

#define UNAME_FIELD(name, field)					\
	static void gen_ ## name(Tracee *tracee UNUSED, FILE *out)	\
	{								\
		struct utsname u;					\
		if (uname(&u) == 0)					\
			fprintf(out, "%s\n", u.field);			\
	}
UNAME_FIELD(ostype, sysname)
UNAME_FIELD(osrelease, release)
UNAME_FIELD(kversion, version)

/* The guest's names when --ratbox-ids emulates them (uts.c).  */
static void gen_hostname(Tracee *tracee, FILE *out)
{
	const char *name = ratbox_hostname(tracee);
	struct utsname u;

	if (name != NULL)
		fprintf(out, "%s\n", name);
	else if (uname(&u) == 0)
		fprintf(out, "%s\n", u.nodename);
}

static void gen_domainname(Tracee *tracee, FILE *out)
{
	const char *name = ratbox_domainname(tracee);
	fprintf(out, "%s\n", name != NULL ? name : "(none)");
}

static void gen_threads_max(Tracee *tracee UNUSED, FILE *out)
{
	long total = ratbox_meminfo_kb("MemTotal");
	fprintf(out, "%ld\n", total > 0 ? total / 128 : 30000);
}

static void gen_file_max(Tracee *tracee UNUSED, FILE *out)
{
	long total = ratbox_meminfo_kb("MemTotal");
	fprintf(out, "%ld\n", total > 81920 ? total / 10 : 8192);
}

static void gen_file_nr(Tracee *tracee UNUSED, FILE *out)
{
	long total = ratbox_meminfo_kb("MemTotal");
	fprintf(out, "2048\t0\t%ld\n", total > 81920 ? total / 10 : 8192);
}

#define CONSTANT(name, text)						\
	static void gen_ ## name(Tracee *tracee UNUSED, FILE *out)	\
	{								\
		fputs(text "\n", out);					\
	}
CONSTANT(pid_max, "32768")
CONSTANT(ngroups_max, "65536")
CONSTANT(cap_last_cap, "40")
CONSTANT(randomize_va_space, "2")
CONSTANT(tainted, "0")
CONSTANT(shmmax, "18446744073692774399")
CONSTANT(shmmni, "4096")
CONSTANT(sem, "32000\t1024000000\t500\t32000")
CONSTANT(msgmax, "8192")
CONSTANT(msgmnb, "16384")
CONSTANT(msgmni, "32000")
CONSTANT(nr_open, "1048576")
CONSTANT(pipe_max_size, "1048576")
CONSTANT(inotify_watches, "8192")
CONSTANT(inotify_instances, "128")
CONSTANT(inotify_events, "16384")
CONSTANT(overcommit_memory, "0")
CONSTANT(max_map_count, "65530")
CONSTANT(swappiness, "100")
CONSTANT(somaxconn, "4096")
CONSTANT(max_user_namespaces, "0")

/* The cgroup controllers, as a kernel with cgroup v2 only lists them
 * (hierarchy 0).  Android hides the file; GNOME System Monitor's
 * std::filesystem::exists() threw on the EACCES and the program aborted,
 * and with the file it reads each process's cgroup (see "cgroup" below).  */
static void gen_cgroups(Tracee *tracee UNUSED, FILE *out)
{
	static const char *const controllers[] = {
		"cpuset", "cpu", "cpuacct", "blkio", "memory", "devices", "freezer", "net_cls",
		"perf_event", "net_prio", "hugetlb", "pids", "misc", NULL };
	int i;

	fputs("#subsys_name\thierarchy\tnum_cgroups\tenabled\n", out);
	for (i = 0; controllers[i] != NULL; i++)
		fprintf(out, "%s\t0\t1\t1\n", controllers[i]);
}

/* PID 1 is Android's init, invisible to apps; libsystemd reads its cgroup
 * as the root of every other path (see "cgroup" below).  */
static void gen_init_cgroup(Tracee *tracee UNUSED, FILE *out)
{
	fputs("0::/init.scope\n", out);
}

static const Entry entries[] = {
	{ "/proc/stat",			gen_stat,		0444 },
	{ "/proc/uptime",		gen_uptime,		0444 },
	{ "/proc/loadavg",		gen_loadavg,		0444 },
	{ "/proc/version",		gen_version,		0444 },
	{ "/proc/vmstat",		gen_vmstat,		0444 },
	{ "/proc/meminfo",		gen_meminfo,		0444 },
	{ "/proc/cpuinfo",		gen_cpuinfo,		0444 },
	{ "/proc/filesystems",		gen_filesystems,	0444 },
	{ "/proc/swaps",		gen_swaps,		0444 },
	{ "/proc/partitions",		gen_partitions,		0444 },
	{ "/proc/diskstats",		gen_empty,		0444 },
	{ "/proc/modules",		gen_empty,		0444 },
	{ "/proc/cmdline",		gen_cmdline,		0444 },
	{ "/proc/cgroups",		gen_cgroups,		0444 },
	{ "/proc/tty/drivers",		gen_tty_drivers,	0444 },
	{ "/proc/sys/kernel/ostype",	gen_ostype,		0444 },
	{ "/proc/sys/kernel/osrelease",	gen_osrelease,		0444 },
	{ "/proc/sys/kernel/version",	gen_kversion,		0444 },
	{ "/proc/sys/kernel/hostname",	gen_hostname,		0644 },
	{ "/proc/sys/kernel/domainname", gen_domainname,	0644 },
	{ "/proc/sys/kernel/pid_max",	gen_pid_max,		0644 },
	{ "/proc/sys/kernel/threads-max", gen_threads_max,	0644 },
	{ "/proc/sys/kernel/ngroups_max", gen_ngroups_max,	0444 },
	{ "/proc/sys/kernel/cap_last_cap", gen_cap_last_cap,	0444 },
	{ "/proc/sys/kernel/randomize_va_space", gen_randomize_va_space, 0644 },
	{ "/proc/sys/kernel/tainted",	gen_tainted,		0644 },
	{ "/proc/sys/kernel/shmmax",	gen_shmmax,		0644 },
	{ "/proc/sys/kernel/shmall",	gen_shmmax,		0644 },
	{ "/proc/sys/kernel/shmmni",	gen_shmmni,		0644 },
	{ "/proc/sys/kernel/sem",	gen_sem,		0644 },
	{ "/proc/sys/kernel/msgmax",	gen_msgmax,		0644 },
	{ "/proc/sys/kernel/msgmnb",	gen_msgmnb,		0644 },
	{ "/proc/sys/kernel/msgmni",	gen_msgmni,		0644 },
	{ "/proc/sys/fs/file-max",	gen_file_max,		0644 },
	{ "/proc/sys/fs/file-nr",	gen_file_nr,		0444 },
	{ "/proc/sys/fs/nr_open",	gen_nr_open,		0644 },
	{ "/proc/sys/fs/pipe-max-size",	gen_pipe_max_size,	0644 },
	{ "/proc/sys/fs/inotify/max_user_watches", gen_inotify_watches, 0644 },
	{ "/proc/sys/fs/inotify/max_user_instances", gen_inotify_instances, 0644 },
	{ "/proc/sys/fs/inotify/max_queued_events", gen_inotify_events, 0644 },
	{ "/proc/sys/vm/overcommit_memory", gen_overcommit_memory, 0644 },
	{ "/proc/sys/vm/max_map_count",	gen_max_map_count,	0644 },
	{ "/proc/sys/vm/swappiness",	gen_swappiness,		0644 },
	{ "/proc/sys/net/core/somaxconn", gen_somaxconn,	0644 },
	{ "/proc/sys/user/max_user_namespaces", gen_max_user_namespaces, 0644 },
	{ "/proc/1/cgroup",		gen_init_cgroup,	0444 },
};

/* ---- mount table ----------------------------------------------------------- */

/* The host's mount table is Android's (a hundred lines of apex, loop and
 * dm devices, "/" being the read-only system image).  The guest gets one
 * describing what it actually sees: its rootfs, the usual virtual file
 * systems and proot's other bindings.  */

static const char *fs_type(const char *host_path, unsigned *major_number, unsigned *minor_number)
{
	struct statfs fs;
	struct stat statl;

	*major_number = *minor_number = 0;
	if (stat(host_path, &statl) == 0) {
		*major_number = major(statl.st_dev);
		*minor_number = minor(statl.st_dev);
	}
	if (statfs(host_path, &fs) < 0)
		return "none";
	switch ((unsigned long) fs.f_type) {
	case 0xF2F52010: return "f2fs";
	case 0xEF53:	 return "ext4";
	case 0x01021994: return "tmpfs";
	case 0x65735546: return "fuse";
	case 0x5DCA2DF5: return "sdcardfs";
	case 0xE0F5E1E2: return "erofs";
	case 0x4d44:	 return "vfat";
	case 0x2011BAB0: return "exfat";
	default:	 return "none";
	}
}

static bool is_virtual_mount(const char *guest)
{
	static const char *const prefixes[] = { "/proc", "/sys", "/dev", NULL };
	int i;

	if (strcmp(guest, "/") == 0)
		return true;
	for (i = 0; prefixes[i] != NULL; i++) {
		size_t n = strlen(prefixes[i]);
		if (strncmp(guest, prefixes[i], n) == 0 && (guest[n] == '\0' || guest[n] == '/'))
			return true;
	}
	return false;
}

static void mount_line(FILE *out, bool mountinfo, int id, const char *point, const char *type,
		       const char *source, const char *options, unsigned major_number, unsigned minor_number)
{
	if (mountinfo)
		fprintf(out, "%d %d %u:%u / %s %s - %s %s %s\n", id, id == 1 ? 0 : 1,
			major_number, minor_number, point, options, type, source, options);
	else
		fprintf(out, "%s %s %s %s 0 0\n", source, point, type, options);
}

static void generate_mounts(Tracee *target, FILE *out, bool mountinfo)
{
	static const struct { const char *point, *type, *source, *options; } virtuals[] = {
		{ "/proc", "proc", "proc", "rw,nosuid,nodev,noexec,relatime" },
		{ "/sys", "sysfs", "sysfs", "rw,nosuid,nodev,noexec,relatime" },
		{ "/dev", "devtmpfs", "udev", "rw,nosuid,relatime,mode=755" },
		{ "/dev/pts", "devpts", "devpts", "rw,nosuid,noexec,relatime,gid=5,mode=620,ptmxmode=000" },
		{ "/dev/shm", "tmpfs", "tmpfs", "rw,nosuid,nodev" },
	};
	const char *root = get_root(target);
	unsigned major_number, minor_number;
	const char *type;
	Binding *binding;
	size_t i;
	int id = 1;

	unsigned root_major, root_minor;

	type = fs_type(root != NULL ? root : "/", &root_major, &root_minor);
	mount_line(out, mountinfo, id++, "/", type, "/dev/root", "rw,relatime", root_major, root_minor);
	for (i = 0; i < sizeof(virtuals) / sizeof(virtuals[0]); i++, id++)
		mount_line(out, mountinfo, id, virtuals[i].point, virtuals[i].type,
			   virtuals[i].source, virtuals[i].options, 0, 20 + id);

	if (target->fs->bindings.guest == NULL)
		return;
	/* Shortest guest paths (parents) first, as mounts are listed.  */
	for (binding = CIRCLEQ_LAST(target->fs->bindings.guest);
	     binding != (void *) target->fs->bindings.guest;
	     binding = CIRCLEQ_PREV(binding, link.guest)) {
		if (is_virtual_mount(binding->guest.path) || ratbox_block_hidden(binding->guest.path))
			continue;
		/* Host paths stay private: a bind from the rootfs's file
		 * system is named like the root, others by their type.  */
		type = fs_type(binding->host.path, &major_number, &minor_number);
		mount_line(out, mountinfo, id++, binding->guest.path, type,
			   major_number == root_major && minor_number == root_minor ? "/dev/root" : type,
			   "rw,nosuid,nodev,relatime", major_number, minor_number);
	}

	/* USB drives and SD cards Android has mounted, as udisks would
	 * have (--ratbox-block, block.c).  */
	{
		RatboxMount mounts[32];
		size_t n = ratbox_block_mounts(mounts, 32);
		for (i = 0; i < n; i++)
			mount_line(out, mountinfo, id++, mounts[i].point, mounts[i].type, mounts[i].source,
				   mounts[i].options, mounts[i].major, mounts[i].minor);
	}
}

/* ---- cgroup ------------------------------------------------------------------ */

/* There are no cgroups for the guest: /proc/<pid>/cgroup is Android's
 * (the app's uid_<n>/pid_<n> group).  libsystemd's sd-login finds the
 * login session of a process from its cgroup path, and polkit (polkitd and
 * every authentication agent) uses that to find the caller's session.
 * ratbox-init knows which unit or session started each process and says
 * so in its environment: RATBOX_CGROUP=/user.slice/user-1000.slice/
 * session-1.scope or /system.slice/foo.service.  When that is set, the
 * guest sees a cgroup-v2 file with that path (/sys/fs/cgroup is cgroup2 on
 * Android, so systemd reads the "0::" line).  The initial environment
 * (/proc/<pid>/environ) is what a process inherited, so children of a
 * session process report the session too, as with real cgroups.  */
#define CGROUP_VAR "RATBOX_CGROUP="

static bool cgroup_of(long pid, char value[PATH_MAX])
{
	char environ_path[64], buffer[65536];
	size_t length = 0, var = strlen(CGROUP_VAR);
	ssize_t n;
	char *p, *end;
	int fd;

	snprintf(environ_path, sizeof(environ_path), "/proc/%ld/environ", pid);
	fd = open(environ_path, O_RDONLY | O_CLOEXEC);
	if (fd < 0)
		return false;
	while (length < sizeof(buffer) - 1
	       && (n = read(fd, buffer + length, sizeof(buffer) - 1 - length)) > 0)
		length += n;
	close(fd);
	buffer[length] = '\0';

	for (p = buffer, end = buffer + length; p < end; p += strlen(p) + 1) {
		if (strncmp(p, CGROUP_VAR, var) != 0 || p[var] != '/')
			continue;
		if (strlen(p + var) >= PATH_MAX || strchr(p + var, '\n') != NULL)
			return false;
		strcpy(value, p + var);
		return true;
	}
	return false;
}

/* ---- maps ---------------------------------------------------------------------- */

/* The kernel names a process's file mappings by their host paths, so
 * /proc/<pid>/maps showed ".../files/rootfs/usr/lib/...", and proot's
 * loader (still mapped: it never unmaps itself) as the first line.
 * Programs that find their own files from the mapping that holds one of
 * their functions (VLC's plugin directory next to libvlccore, others'
 * data directories) looked in the host path, which doesn't exist in the
 * guest.  Each path is translated back as the reader sees it (the kernel
 * too prints them relative to the reader's root): the rootfs prefix
 * removed, bindings applied.  Paths outside the guest (memfd and ashmem
 * names, Android files) stay as they are; the loader's lines become
 * anonymous ones (no name, device 00:00, inode 0), so the address space
 * reads as it is, without a file the guest can't open.  The file is a
 * snapshot taken at open(), read in full by proot (it's large only for
 * big programs: ~3,000 lines for Firefox).  */

static char loader_paths[2][PATH_MAX];

static void find_loader_paths(void)
{
	static bool done;
	static const char *variables[2] = { "PROOT_LOADER", "PROOT_LOADER_32" };
	size_t i;

	if (done)
		return;
	done = true;
	for (i = 0; i < 2; i++) {
		const char *value = getenv(variables[i]);
		if (value == NULL || value[0] == '\0')
			continue;
		if (realpath(value, loader_paths[i]) == NULL)
			snprintf(loader_paths[i], PATH_MAX, "%s", value);
	}
}

static bool is_loader(const char *path)
{
	return (loader_paths[0][0] != '\0' && strcmp(path, loader_paths[0]) == 0)
		|| (loader_paths[1][0] != '\0' && strcmp(path, loader_paths[1]) == 0);
}

/* Length of the "start-end perms offset dev inode " part of a maps or
 * smaps header line (up to the name, padding included), or 0 if @line
 * isn't one.  */
static size_t maps_prefix(const char *line)
{
	const char *p = line;
	int field;

	if (!((*p >= '0' && *p <= '9') || (*p >= 'a' && *p <= 'f')))
		return 0;
	while ((*p >= '0' && *p <= '9') || (*p >= 'a' && *p <= 'f'))
		p++;
	if (*p != '-')
		return 0;
	for (field = 0; field < 5; field++) {
		while (*p != ' ' && *p != '\0' && *p != '\n')
			p++;
		if (*p != ' ')
			return 0;
		while (*p == ' ')
			p++;
	}
	return p - line;
}

/* Copy @line (a line of /proc/<pid>/maps or smaps) to @out with its path
 * as @tracee sees it.  */
static void maps_line(Tracee *tracee, char *line, FILE *out)
{
	static const char deleted[] = " (deleted)";
	char path[PATH_MAX];
	size_t prefix, length;
	bool was_deleted = false;
	char *name, *newline;

	prefix = maps_prefix(line);
	name = line + prefix;
	if (prefix == 0 || *name != '/') {
		fputs(line, out);
		return;
	}
	newline = strchr(name, '\n');
	if (newline != NULL)
		*newline = '\0';
	length = strlen(name);
	if (length >= sizeof(deleted) - 1 && strcmp(name + length - (sizeof(deleted) - 1), deleted) == 0) {
		was_deleted = true;
		length -= sizeof(deleted) - 1;
	}
	if (length >= PATH_MAX)
		goto unchanged;
	memcpy(path, name, length);
	path[length] = '\0';

	if (!was_deleted && is_loader(path)) {
		/* "start-end perms " then an anonymous mapping's fields.  */
		char *p = line, *perms_end;
		perms_end = strchr(strchr(p, ' ') + 1, ' ');
		fprintf(out, "%.*s 00000000 00:00 0 \n", (int) (perms_end - p), p);
		return;
	}
	if (detranslate_path(tracee, path, NULL) <= 0)
		goto unchanged;

	fprintf(out, "%.*s%s%s\n", (int) prefix, line, path, was_deleted ? deleted : "");
	return;

unchanged:
	if (newline != NULL)
		*newline = '\n';
	fputs(line, out);
}

/* @path, the host path of /proc/<pid>/maps or smaps (or a task's),
 * becomes that of a copy with guest paths.  */
static void rewrite_maps(Tracee *tracee, char path[PATH_MAX])
{
	const char *generated;
	char *line = NULL;
	size_t size = 0;
	FILE *in, *out;

	find_loader_paths();
	in = fopen(path, "re");
	if (in == NULL)
		return;	/* the open() fails (or not) as before */
	out = ratbox_temp_file(tracee, "ratbox-maps", &generated);
	if (out == NULL) {
		fclose(in);
		return;
	}
	while (getline(&line, &size, in) > 0)
		maps_line(tracee, line, out);
	free(line);
	fclose(in);
	fclose(out);
	strcpy(path, generated);
}

/* An open() of /proc/<pid>/mountinfo or /proc/<pid>/mounts (also what
 * /proc/mounts, /proc/self/... and /etc/mtab lead to), of
 * /proc/<pid>/cgroup, or of /proc/<pid>/maps and smaps.  */
static void translated_path(Tracee *tracee, char path[PATH_MAX])
{
	const char *generated, *name;
	Tracee *target;
	char *end;
	FILE *out;
	long pid;

	if (!ratbox_is_open_syscall(tracee) || strncmp(path, "/proc/", 6) != 0)
		return;
	pid = strtol(path + 6, &end, 10);
	if (pid <= 0 || *end != '/')
		return;
	name = end + 1;
	if (strncmp(name, "task/", 5) == 0) {
		name = strchr(name + 5, '/');
		if (name == NULL)
			return;
		name++;
	}
	if (strcmp(name, "cgroup") == 0) {
		char value[PATH_MAX];

		if (!cgroup_of(pid, value))
			return;
		out = ratbox_temp_file(tracee, "ratbox-cgroup", &generated);
		if (out == NULL)
			return;
		fprintf(out, "0::%s\n", value);
		fclose(out);
		strcpy(path, generated);
		return;
	}
	if (strcmp(name, "maps") == 0 || strcmp(name, "smaps") == 0) {
		rewrite_maps(tracee, path);
		return;
	}
	if (strcmp(name, "mountinfo") != 0 && strcmp(name, "mounts") != 0)
		return;

	target = get_tracee(NULL, pid, false);
	if (target == NULL)
		target = tracee;
	out = ratbox_temp_file(tracee, "ratbox-mounts", &generated);
	if (out == NULL)
		return;
	generate_mounts(target, out, name[5] == 'i');
	fclose(out);
	strcpy(path, generated);
}

/* ---- path redirection --------------------------------------------------- */

static const Entry *lookup(const char *guest_path)
{
	size_t i;

	for (i = 0; i < sizeof(entries) / sizeof(entries[0]); i++)
		if (strcmp(entries[i].path, guest_path) == 0)
			return &entries[i];
	return NULL;
}

/* Host path of the (empty) placeholder of @entry, created on first use.  */
static int placeholder(const Entry *entry, char host_path[PATH_MAX])
{
	const char *dir = ratbox_tmp_subdir("proc");
	struct stat statl;
	char *p;
	int fd;

	if (dir == NULL)
		return -1;
	if (snprintf(host_path, PATH_MAX, "%s/%s", dir, entry->path + 1) >= PATH_MAX)
		return -1;
	for (p = host_path + strlen(dir) + 1; *p != '\0'; p++)
		if (*p == '/')
			*p = '_';

	if (lstat(host_path, &statl) == 0 && S_ISREG(statl.st_mode))
		return 0;
	fd = open(host_path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, entry->mode);
	if (fd < 0 && errno != EEXIST)
		return -1;
	if (fd >= 0)
		close(fd);
	(void) chmod(host_path, entry->mode);
	return 0;
}

static int guest_path(Tracee *tracee, char result[PATH_MAX], const char *user_path)
{
	char path[PATH_MAX];
	const Entry *entry;
	const char *generated;
	FILE *out;

	/* Cheap rejection: only paths that may lie in /proc.  */
	if (user_path[0] == '/' ? strncmp(user_path, "/proc/", 6) != 0
				: strncmp(result, "/proc", 5) != 0)
		return 0;
	if (ratbox_join(path, result, user_path) < 0)
		return 0;
	entry = lookup(path);
	if (entry == NULL)
		return 0;

	/* What the host lets us read is what we report, except for the
	 * names the guest has its own of.  */
	if (access(path, R_OK) == 0
	    && !((entry->generate == gen_hostname && ratbox_hostname(tracee) != NULL)
		 || (entry->generate == gen_domainname && ratbox_domainname(tracee) != NULL)))
		return 0;

	if (!ratbox_is_open_syscall(tracee)) {
		if (placeholder(entry, result) < 0)
			return 0;
		return 1;
	}

	out = ratbox_temp_file(tracee, "ratbox-proc", &generated);
	if (out == NULL)
		return 0;
	entry->generate(tracee, out);
	fclose(out);
	/* Left 0600 (owner-writable), so that a write open succeeds too.  */
	strcpy(result, generated);
	return 1;
}

/* RATBOX_PROC_TRACE=1: report on stderr each open/stat/access of a path
 * under /proc, /sys or /dev that fails with EACCES, EPERM or ENOENT.
 * That's how the table above was drawn up; use it to find what else a
 * program misses.  */
static bool tracing;

static FilteredSysnum trace_sysnums[] = {
	{ PR_open,		FILTER_SYSEXIT },
	{ PR_openat,		FILTER_SYSEXIT },
	{ PR_newfstatat,	FILTER_SYSEXIT },
	{ PR_fstatat64,		FILTER_SYSEXIT },	/* arm64's fstatat (79) */
	{ PR_statx,		FILTER_SYSEXIT },
	{ PR_faccessat,		FILTER_SYSEXIT },
	{ PR_faccessat2,	FILTER_SYSEXIT },
	{ PR_readlinkat,	FILTER_SYSEXIT },
	FILTERED_SYSNUM_END,
};

static void trace_exit(Tracee *tracee)
{
	int result = (int) peek_reg(tracee, CURRENT, SYSARG_RESULT);
	Reg arg = get_sysnum(tracee, ORIGINAL) == PR_open ? SYSARG_1 : SYSARG_2;
	char path[PATH_MAX];

	if (result != -EACCES && result != -EPERM && result != -ENOENT)
		return;
	if (read_string(tracee, path, peek_reg(tracee, CURRENT, arg), PATH_MAX) <= 0)
		return;
	if (strncmp(path, "/proc/", 6) != 0 && strncmp(path, "/sys/", 5) != 0
	    && strncmp(path, "/dev/", 5) != 0)
		return;
	fprintf(stderr, "ratbox-proc: %s %s: %s\n", stringify_sysnum(get_sysnum(tracee, ORIGINAL)),
		path, strerror(-result));
}

int ratbox_option_proc(Tracee *tracee, const Cli *cli UNUSED, const char *value UNUSED)
{
	if (initialize_extension(tracee, ratbox_proc_callback, NULL) < 0) {
		note(tracee, WARNING, INTERNAL, "--ratbox-proc not initialized");
		return 0;
	}
	/* proot's own mountinfo extension (enabled after the options are
	 * parsed unless this is set) would rewrite the table first.  */
	setenv("PROOT_NO_MOUNTINFO", "1", 1);
	/* ENOENT for the entries Android hides (denied.c).  */
	ratbox_denied_enable(tracee, "/proc");
	return 0;
}

int ratbox_proc_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2)
{
	switch (event) {
	case INITIALIZATION: {
		const char *trace = getenv("RATBOX_PROC_TRACE");
		tracing = trace != NULL && strcmp(trace, "1") == 0;
		if (tracing)
			extension->filtered_sysnums = trace_sysnums;
		return 0;
	}

	case INHERIT_PARENT:
		return 0;	/* shared, stateless per tracee */

	case SYSCALL_EXIT_END:
		if (tracing)
			trace_exit(TRACEE(extension));
		return 0;

	case GUEST_PATH:
		return guest_path(TRACEE(extension), (char *) data1, (const char *) data2);

	case TRANSLATED_PATH:
		translated_path(TRACEE(extension), (char *) data1);
		return 0;

	default:
		return 0;
	}
}
