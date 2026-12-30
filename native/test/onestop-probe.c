/* onestop-probe: print what the syscalls --ratbox-onestop answers at
 * their entry return, for a list of paths and descriptors, in a form
 * that doesn't change between two runs (the probe's own pid and tid
 * are written PID and TID).  onestop-host-test.sh runs it under proot
 * with and without the option and compares.  Raw syscalls, so libc
 * can't pick another one.
 *
 *   onestop-probe ROOT     ROOT: the test tree's guest path (/t)
 *
 * GPL-2.0-or-later.  */
#define _GNU_SOURCE
#include <errno.h>
#include <stdarg.h>
#include <stdbool.h>
#include <fcntl.h>
#include <pthread.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/epoll.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <termios.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/personality.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/syscall.h>
#include <sys/utsname.h>
#include <sys/wait.h>

#ifdef __BIONIC__
/* Built with the NDK for the phone: static, bionic
 * has no strerrorname_np().  */
static const char *strerrorname_np(int err)
{
	static char text[16];
	snprintf(text, sizeof(text), "E%d", err);
	return text;
}
#endif

static char root[256];
static char pid_text[16], tid_text[16];

/* Print @text with the probe's pid and tid replaced.  */
static void put(const char *text)
{
	const char *p = text;

	while (*p != '\0') {
		size_t n = strlen(tid_text), m = strlen(pid_text);

		if (n > 0 && strncmp(p, tid_text, n) == 0 && (p[n] < '0' || p[n] > '9')
		    && (p == text || p[-1] < '0' || p[-1] > '9')) {
			fputs("TID", stdout);
			p += n;
		}
		else if (m > 0 && strncmp(p, pid_text, m) == 0 && (p[m] < '0' || p[m] > '9')
			 && (p == text || p[-1] < '0' || p[-1] > '9')) {
			fputs("PID", stdout);
			p += m;
		}
		else
			putchar(*p++);
	}
}

static void line(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void line(const char *fmt, ...)
{
	char text[8192];
	va_list ap;

	va_start(ap, fmt);
	vsnprintf(text, sizeof(text), fmt, ap);
	va_end(ap);
	put(text);
	putchar('\n');
	fflush(stdout);
}

/* Fields worth comparing; /proc and anonymous inodes change numbers
 * between runs, so only their type, owner and mode then.  */
static void show_stat(const char *what, long rc, int err, const struct stat *st, bool stable)
{
	if (rc < 0) {
		line("%s = -1 %s", what, strerrorname_np(err));
		return;
	}
	if (stable)
		line("%s = 0 mode %o nlink %lu uid %u gid %u rdev %lx size %ld blksize %ld blocks %ld ino %lu dev %lx mtime %ld.%09ld ctime %ld.%09ld",
		     what, st->st_mode, (unsigned long) st->st_nlink, st->st_uid, st->st_gid,
		     (unsigned long) st->st_rdev, (long) st->st_size, (long) st->st_blksize, (long) st->st_blocks,
		     (unsigned long) st->st_ino, (unsigned long) st->st_dev,
		     (long) st->st_mtim.tv_sec, st->st_mtim.tv_nsec, (long) st->st_ctim.tv_sec, st->st_ctim.tv_nsec);
	else
		line("%s = 0 mode %o uid %u gid %u", what, st->st_mode, st->st_uid, st->st_gid);
}

static void show_statx(const char *what, long rc, int err, const struct statx *stx, bool stable)
{
	if (rc < 0) {
		line("%s = -1 %s", what, strerrorname_np(err));
		return;
	}
	if (stable)
		line("%s = 0 mask %x mode %o nlink %u uid %u gid %u size %llu blocks %llu ino %llu dev %x:%x rdev %x:%x mtime %lld.%09u ctime %lld.%09u attr %llx/%llx",
		     what, stx->stx_mask, stx->stx_mode, stx->stx_nlink, stx->stx_uid, stx->stx_gid,
		     (unsigned long long) stx->stx_size, (unsigned long long) stx->stx_blocks,
		     (unsigned long long) stx->stx_ino, stx->stx_dev_major, stx->stx_dev_minor,
		     stx->stx_rdev_major, stx->stx_rdev_minor,
		     (long long) stx->stx_mtime.tv_sec, stx->stx_mtime.tv_nsec,
		     (long long) stx->stx_ctime.tv_sec, stx->stx_ctime.tv_nsec,
		     (unsigned long long) stx->stx_attributes, (unsigned long long) stx->stx_attributes_mask);
	else
		line("%s = 0 mask %x mode %o uid %u gid %u", what, stx->stx_mask & (STATX_TYPE | STATX_MODE | STATX_UID | STATX_GID),
		     stx->stx_mode, stx->stx_uid, stx->stx_gid);
}

#ifdef __NR_newfstatat
#define NR_FSTATAT __NR_newfstatat
#else
#define NR_FSTATAT __NR_fstatat
#endif

/* Everything about one path.  */
static void probe_path(const char *name, bool stable)
{
	char path[1024], what[1200], buffer[4096];
	struct stat st;
	struct statx stx;
	long rc;

	if (name[0] == '@')
		snprintf(path, sizeof(path), "%s/%s", root, name + 1);
	else
		snprintf(path, sizeof(path), "%s", name);

	memset(&st, 0, sizeof(st));
	rc = syscall(NR_FSTATAT, AT_FDCWD, path, &st, 0);
	snprintf(what, sizeof(what), "stat %s", path);
	show_stat(what, rc, errno, &st, stable);

	memset(&st, 0, sizeof(st));
	rc = syscall(NR_FSTATAT, AT_FDCWD, path, &st, AT_SYMLINK_NOFOLLOW);
	snprintf(what, sizeof(what), "lstat %s", path);
	show_stat(what, rc, errno, &st, stable);

	memset(&stx, 0, sizeof(stx));
	rc = syscall(__NR_statx, AT_FDCWD, path, 0, STATX_BASIC_STATS | STATX_BTIME, &stx);
	snprintf(what, sizeof(what), "statx %s", path);
	show_statx(what, rc, errno, &stx, stable);

	memset(&stx, 0, sizeof(stx));
	rc = syscall(__NR_statx, AT_FDCWD, path, AT_SYMLINK_NOFOLLOW | AT_STATX_DONT_SYNC, STATX_UID | STATX_MODE, &stx);
	snprintf(what, sizeof(what), "lstatx %s", path);
	show_statx(what, rc, errno, &stx, stable);

	memset(buffer, 'x', sizeof(buffer));
	rc = syscall(__NR_readlinkat, AT_FDCWD, path, buffer, sizeof(buffer));
	if (rc < 0)
		line("readlink %s = -1 %s", path, strerrorname_np(errno));
	else
		line("readlink %s = %ld \"%.*s\" then '%c'", path, rc, (int) rc, buffer, buffer[rc]);

	/* Truncated (a truncated pid can't be told apart).  */
	memset(buffer, 'x', sizeof(buffer));
	rc = syscall(__NR_readlinkat, AT_FDCWD, path, buffer, 5);
	if (!stable && rc == 5)
		line("readlink5 %s = 5", path);
	else if (rc < 0)
		line("readlink5 %s = -1 %s", path, strerrorname_np(errno));
	else
		line("readlink5 %s = %ld \"%.*s\" then '%c'", path, rc, (int) rc, buffer, buffer[rc]);
}

/* Everything about one descriptor.  */
static void probe_fd(const char *name, int fd, bool stable)
{
	char what[256];
	struct stat st;
	struct statx stx;
	long rc;

	memset(&st, 0, sizeof(st));
	rc = syscall(__NR_fstat, fd, &st);
	snprintf(what, sizeof(what), "fstat %s", name);
	show_stat(what, rc, errno, &st, stable);

	memset(&st, 0, sizeof(st));
	rc = syscall(NR_FSTATAT, fd, "", &st, AT_EMPTY_PATH);
	snprintf(what, sizeof(what), "fstatat-empty %s", name);
	show_stat(what, rc, errno, &st, stable);

	memset(&st, 0, sizeof(st));
	rc = syscall(NR_FSTATAT, fd, "", &st, AT_EMPTY_PATH | AT_SYMLINK_NOFOLLOW);
	snprintf(what, sizeof(what), "fstatat-empty-nofollow %s", name);
	show_stat(what, rc, errno, &st, stable);

	memset(&st, 0, sizeof(st));
	rc = syscall(NR_FSTATAT, fd, "", &st, 0);
	snprintf(what, sizeof(what), "fstatat-empty-noflag %s", name);
	show_stat(what, rc, errno, &st, stable);

	memset(&stx, 0, sizeof(stx));
	rc = syscall(__NR_statx, fd, "", AT_EMPTY_PATH, STATX_BASIC_STATS, &stx);
	snprintf(what, sizeof(what), "statx-empty %s", name);
	show_statx(what, rc, errno, &stx, stable);

	memset(&stx, 0, sizeof(stx));
	rc = syscall(__NR_statx, fd, "", AT_EMPTY_PATH | AT_SYMLINK_NOFOLLOW, STATX_BASIC_STATS, &stx);
	snprintf(what, sizeof(what), "statx-empty-nofollow %s", name);
	show_statx(what, rc, errno, &stx, stable);
}

/* statfs(2) and fstatfs(2), without the counts that change all the time.  */
static void show_statfs(const char *what, long rc, int err, const struct statfs *sf)
{
	if (rc < 0)
		line("%s = -1 %s", what, strerrorname_np(err));
	else
		line("%s = 0 type %lx bsize %ld namelen %ld frsize %ld flags %lx fsid %x:%x", what,
		     (unsigned long) sf->f_type, (long) sf->f_bsize, (long) sf->f_namelen, (long) sf->f_frsize,
		     (unsigned long) sf->f_flags, sf->f_fsid.__val[0], sf->f_fsid.__val[1]);
}

static void probe_statfs(void)
{
	static const char *const paths[] = {
		"/", "/t", "/b", "/tmp", "/dev/shm", "/dev", "/proc", "/sys", "/sys/class", "/usr", "/nonexistent",
		"/etc/passwd/x", "/proc/self/fd/0", NULL,
	};
	static const int fds[] = { 0, 9, 10, 11, 77, -1 };
	char what[128];
	struct statfs sf;
	long rc;
	int i;

	for (i = 0; paths[i] != NULL; i++) {
		memset(&sf, 0, sizeof(sf));
		rc = syscall(__NR_statfs, paths[i], &sf);
		snprintf(what, sizeof(what), "statfs %s", paths[i]);
		show_statfs(what, rc, errno, &sf);
	}
	for (i = 0; i < (int) (sizeof(fds) / sizeof(fds[0])); i++) {
		memset(&sf, 0, sizeof(sf));
		rc = syscall(__NR_fstatfs, fds[i], &sf);
		snprintf(what, sizeof(what), "fstatfs %d", fds[i]);
		show_statfs(what, rc, errno, &sf);
	}
	rc = syscall(__NR_statfs, "/", (void *) 8);
	line("statfs bad-buffer = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
	rc = syscall(__NR_fstatfs, 0, (void *) 8);
	line("fstatfs bad-buffer = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
}

static void probe_ids(const char *when)
{
	line("%s: getuid %ld geteuid %ld getgid %ld getegid %ld", when,
	     syscall(__NR_getuid), syscall(__NR_geteuid), syscall(__NR_getgid), syscall(__NR_getegid));
}

static void probe_uname(const char *when)
{
	struct utsname u;
	long rc = syscall(__NR_uname, &u);

	if (rc < 0)
		line("%s: uname = -1 %s", when, strerrorname_np(errno));
	else
		line("%s: uname = 0 %s %s %s %s %s", when, u.sysname, u.nodename, u.release, u.machine, u.domainname);
}

static void *thread_main(void *arg)
{
	(void) arg;
	snprintf(tid_text, sizeof(tid_text), "%ld", syscall(__NR_gettid));
	probe_path("/proc/thread-self", false);
	probe_path("/proc/thread-self/comm", false);
	probe_path("/proc/self/task", false);
	probe_ids("thread");
	return NULL;
}

int main(int argc, char **argv)
{
	static const char *const stable_paths[] = {
		"/etc/passwd", "/etc/passwd/x", "/nonexistent", "/t", "/usr/bin/env",
		"@file", "@dir", "@dir/inner", "@rel-link", "@abs-link",
		"@guest-link", "@dangling", "@loop", "@dir-link", "@dir-link/inner", "@long",
		"@hard1", "@hard2", "@sub/hard3", "/b", "/b/file", "/b/link-out", "/b/link-in", "/b/link-t",
		"/dev/null", "/dev/zero", "/dev/shm", "/sys/class", ".", "@dir/../file", "@file/",
		NULL,
	};
	/* And those whose times or numbers change between runs: fake_id0
	 * opens the locked directory for root by changing its mode, the
	 * probe writes in /tmp, /dev/fd is a /proc directory, on the phone
	 * something changes the app rootfs's top directory during a run.  */
	static const char *const proc_paths[] = {
		"/", "..", "@locked", "@locked/inside", "/tmp", "/dev/fd", "/dev/stdin", "/dev/pts",
		"/proc", "/proc/self", "/proc/self/exe", "/proc/self/cwd", "/proc/self/root",
		"/proc/self/fd", "/proc/self/fd/0", "/proc/self/fd/1", "/proc/self/fd/9",
		"/proc/self/fd/10", "/proc/self/fd/11", "/proc/self/fd/99", "/proc/self/status",
		"/proc/self/ns/net", "/proc/self/mounts", "/proc/mounts", "/proc/net", "/proc/thread-self",
		"/proc/1", "/proc/1/exe", "/proc/cpuinfo", "/proc/stat", "/proc/uptime", "/proc/version",
		"/proc/sys/kernel/hostname", "/proc/loadavg", "/proc/meminfo", "/proc/cgroups",
		/* Hidden on the host (lstat EACCES as a user: --ratbox-proc says ENOENT), and
		 * --ratbox-sys's listable directories.  */
		"/proc/1/fd/0", "/proc/1/fd", "/proc/1/root", "/proc/1/environ",
		"/sys/class/net", "/sys/class/power_supply", "/sys/devices/virtual", "/sys/bus/usb", "/sys/.ratbox",
		NULL,
	};
	char name[300], text[16], buffer[64];
	struct stat st;
	pthread_t thread;
	int fds[2], sv[2], fd, i, status;
	pid_t child;
	long rc;

	if (argc < 2)
		return 2;
	snprintf(root, sizeof(root), "%s", argv[1]);
	snprintf(pid_text, sizeof(pid_text), "%d", getpid());
	snprintf(tid_text, sizeof(tid_text), "%d", getpid());
	if (chdir(root) < 0)
		return 3;

	/* Descriptors the paths above name, at fixed numbers.  */
	if (pipe(fds) < 0 || dup2(fds[0], 9) < 0 || socketpair(AF_UNIX, SOCK_STREAM, 0, sv) < 0
	    || dup2(sv[0], 10) < 0 || dup2(open("file", O_RDONLY), 11) < 0)
		return 4;

	probe_ids("root");
	probe_uname("root");
	for (i = 0; stable_paths[i] != NULL; i++)
		probe_path(stable_paths[i], true);
	for (i = 0; proc_paths[i] != NULL; i++)
		probe_path(proc_paths[i], false);

	/* A name longer than NAME_MAX, and a path longer than PATH_MAX.  */
	memset(name, 'n', sizeof(name) - 1);
	name[sizeof(name) - 1] = '\0';
	probe_path(name, true);
	{
		static char huge[5000];
		memset(huge, 'a', sizeof(huge) - 1);
		for (i = 0; i < (int) sizeof(huge) - 1; i += 100)
			huge[i] = '/';
		probe_path(huge, true);
	}

	/* Buffers the kernel can't write.  */
	errno = 0;
	rc = syscall(NR_FSTATAT, AT_FDCWD, "/etc/passwd", (void *) 8, 0);
	line("stat bad-buffer = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
	rc = syscall(__NR_fstat, 0, (void *) 8);
	line("fstat bad-buffer = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
	rc = syscall(__NR_statx, AT_FDCWD, "/etc/passwd", 0, STATX_BASIC_STATS, (void *) 8);
	line("statx bad-buffer = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
	rc = syscall(__NR_readlinkat, AT_FDCWD, "rel-link", (void *) 8, 64);
	line("readlink bad-buffer = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
	rc = syscall(__NR_uname, (void *) 8);
	line("uname bad-buffer = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
	{
		/* A buffer whose end is in a page the probe can't write.  */
		char *pages = mmap(NULL, 8192, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
		if (pages != MAP_FAILED && mprotect(pages + 4096, 4096, PROT_READ) == 0) {
			rc = syscall(NR_FSTATAT, AT_FDCWD, "/etc/passwd", pages + 4096 - 16, 0);
			line("stat split-buffer = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
			rc = syscall(__NR_readlinkat, AT_FDCWD, "abs-link", pages + 4096 - 4, 64);
			line("readlink split-buffer = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
		}
	}
	rc = syscall(__NR_readlinkat, AT_FDCWD, "rel-link", buffer, 0);
	line("readlink size-0 = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
	rc = syscall(__NR_readlinkat, AT_FDCWD, "", buffer, sizeof(buffer));
	line("readlink empty = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
	rc = syscall(NR_FSTATAT, AT_FDCWD, "/etc/passwd", &st, 0x80000);
	line("stat bad-flags = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
	rc = syscall(NR_FSTATAT, AT_FDCWD, NULL, &st, AT_EMPTY_PATH);
	line("stat null-path = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");

	/* Relative to a directory descriptor.  */
	fd = open("dir", O_RDONLY | O_DIRECTORY);
	memset(&st, 0, sizeof(st));
	rc = syscall(NR_FSTATAT, fd, "inner", &st, 0);
	show_stat("stat dirfd inner", rc, errno, &st, true);
	rc = syscall(__NR_readlinkat, fd, "../rel-link", buffer, sizeof(buffer));
	line("readlink dirfd ../rel-link = %ld \"%.*s\"", rc, rc > 0 ? (int) rc : 0, buffer);
	rc = syscall(NR_FSTATAT, 12345, "inner", &st, 0);
	line("stat bad-dirfd = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");

	/* Descriptors of every kind.  */
	probe_fd("dir", fd, true);
	probe_fd("file", 11, true);
	probe_fd("pipe", 9, false);
	probe_fd("socket", 10, false);
	probe_fd("stdin", 0, false);
	probe_fd("closed", 77, true);
	probe_fd("negative", -5, true);
	probe_fd("at-fdcwd", AT_FDCWD, true);
	i = open("/tmp/gone", O_RDWR | O_CREAT | O_TRUNC, 0640);
	unlink("/tmp/gone");
	probe_fd("deleted", i, false);
	probe_fd("o-path-symlink", open("abs-link", O_PATH | O_NOFOLLOW), true);
	probe_fd("o-path-dir", open("dir", O_PATH), true);
	probe_fd("memfd", memfd_create("probe", 0), false);
	probe_fd("eventfd", eventfd(0, 0), false);
	probe_fd("epoll", epoll_create1(0), false);
	probe_fd("devnull", open("/dev/null", O_RDONLY), true);
	probe_fd("hard1", open("hard1", O_RDONLY), true);
	probe_fd("proc-status", open("/proc/self/status", O_RDONLY), false);
	probe_fd("proc-stat", open("/proc/stat", O_RDONLY), false);
	probe_statfs();

	/* prctl(2), wait4(2) and ioctl(2), whose exit stops the option skips
	 * when no exit handler wants them.  */
	{
		char comm[32] = "";
		int value = -1;
		struct termios tio;
		struct rusage usage;

		rc = syscall(__NR_prctl, PR_SET_NAME, "probe-name", 0, 0, 0);
		line("prctl SET_NAME = %ld", rc);
		rc = syscall(__NR_prctl, PR_GET_NAME, comm, 0, 0, 0);
		line("prctl GET_NAME = %ld %s", rc, comm);
		line("prctl GET_DUMPABLE = %ld", (long) syscall(__NR_prctl, PR_GET_DUMPABLE, 0, 0, 0, 0));
		line("prctl GET_KEEPCAPS = %ld", (long) syscall(__NR_prctl, PR_GET_KEEPCAPS, 0, 0, 0, 0));
		rc = syscall(__NR_prctl, PR_SET_KEEPCAPS, 1, 0, 0, 0);
		line("prctl SET_KEEPCAPS = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
		line("prctl GET_KEEPCAPS = %ld", (long) syscall(__NR_prctl, PR_GET_KEEPCAPS, 0, 0, 0, 0));
		rc = syscall(__NR_prctl, PR_CAPBSET_DROP, 39 /* CAP_BPF */, 0, 0, 0);
		line("prctl CAPBSET_DROP = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
		line("prctl CAPBSET_READ = %ld", (long) syscall(__NR_prctl, PR_CAPBSET_READ, 0, 0, 0, 0));
		line("prctl GET_NO_NEW_PRIVS = %ld", (long) syscall(__NR_prctl, PR_GET_NO_NEW_PRIVS, 0, 0, 0, 0));
		rc = syscall(__NR_prctl, PR_GET_TIMERSLACK, 0, 0, 0, 0);
		line("prctl GET_TIMERSLACK = %s", rc > 0 ? "positive" : "not");
		rc = syscall(__NR_prctl, 0x7fffffff, 0, 0, 0, 0);
		line("prctl bad = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
		rc = syscall(__NR_prctl, PR_GET_PDEATHSIG, (void *) 8, 0, 0, 0);
		line("prctl GET_PDEATHSIG bad-pointer = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
		rc = syscall(__NR_prctl, PR_GET_PDEATHSIG, &value, 0, 0, 0);
		line("prctl GET_PDEATHSIG = %ld %d", rc, value);

		rc = syscall(__NR_wait4, -1, &status, WNOHANG, NULL);
		line("wait4 no-child = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
		child = fork();
		if (child == 0)
			_exit(7);
		rc = syscall(__NR_wait4, child, &status, 0, &usage);
		line("wait4 child = %s status %x", rc == child ? "child" : "other", status);
		child = fork();
		if (child == 0) {
			usleep(100000);
			_exit(3);
		}
		rc = syscall(__NR_wait4, child, &status, WNOHANG, NULL);
		line("wait4 WNOHANG running = %ld", rc);
		rc = syscall(__NR_wait4, child, &status, 0, NULL);
		line("wait4 later = %s status %x", rc == child ? "child" : "other", status);

		rc = syscall(__NR_ioctl, 9, FIONREAD, &value);
		line("ioctl FIONREAD pipe = %ld %d", rc, value);
		rc = syscall(__NR_ioctl, 11, TCGETS, &tio);
		line("ioctl TCGETS file = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
		rc = syscall(__NR_ioctl, 77, FIONREAD, &value);
		line("ioctl closed = %ld %s", rc, rc < 0 ? strerrorname_np(errno) : "");
	}

	/* Another thread, a child process, a 32-bit personality.  */
	pthread_create(&thread, NULL, thread_main, NULL);
	pthread_join(thread, NULL);
	snprintf(tid_text, sizeof(tid_text), "%d", getpid());

	child = fork();
	if (child == 0) {
		snprintf(text, sizeof(text), "%d", getpid());
		snprintf(pid_text, sizeof(pid_text), "%s", text);
		snprintf(tid_text, sizeof(tid_text), "%s", text);
		probe_path("/proc/self", false);
		probe_path("/proc/self/fd/9", false);
		probe_fd("child pipe", 9, false);
		if (personality(PER_LINUX32) >= 0)
			probe_uname("linux32");
		if (personality(PER_LINUX | UNAME26) >= 0)
			probe_uname("uname26");
		personality(PER_LINUX);
		probe_uname("linux");
		_exit(0);
	}
	waitpid(child, &status, 0);
	line("child status %d", status);

	/* A normal user (the IDs are fake_id0's).  */
	if (setresgid(1000, 1000, 1000) == 0 && setresuid(1000, 1000, 1000) == 0) {
		probe_ids("user");
		probe_path("@file", true);
		probe_path("@locked/inside", false);
		probe_path("/proc/self/status", false);
		probe_fd("file as user", 11, true);
	}
	else
		line("can't become a user: %s", strerrorname_np(errno));
	return 0;
}
