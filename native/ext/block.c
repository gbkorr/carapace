/* --ratbox-block=DIR:SOCKET: USB drives and SD cards (M9 W28).
 *
 * Android mounts the drives itself; the app shows its volumes to Linux
 * (android/README.md, "Drives"): links under /media/<user> into Android's
 * /storage (bound at /mnt/.storage), the sysfs entries lsblk and libudev
 * read, and the files this extension uses:
 *
 *  - /dev nodes: the app keeps an empty placeholder per disk and partition
 *    (sda, sda1, mmcblk0p1) in the /dev skeleton (dev.c,
 *    $PROOT_TMP_DIR/ratbox-dev), so readdir lists them and inotify sees
 *    them come and go.  stat() of one reports a block device, 0660, with
 *    the device number its name has on Linux (sdX: 8, 16 per disk; mmcblkN:
 *    179, 8 per card): gvfs finds a mount's volume by the st_rdev of the
 *    mount table's device, lsblk and blkid go by the number too.
 *  - open() of a node is a control request (as usb.c's): "hello" +
 *    "storage.block_open" {name, write, program}, answered with a seekable
 *    descriptor on the drive's sectors (the app's, raw access through
 *    usbfs: android/README.md, "Raw access") or an error: busy (Android
 *    has it mounted) → EBUSY, permission_denied → EACCES, not_found →
 *    ENXIO, unavailable → EIO; no answer in 3 s → ENXIO.  The caller needs
 *    fake fsuid 0 or group disk (6), as with root:disk 0660.  The
 *    descriptor goes into the tracee as usb.c's does (pidfd_getfd); its
 *    block-device ioctls (BLKGETSIZE64, BLKSSZGET, HDIO_GETGEO, ...) are
 *    answered here from the size and offset the reply gave.
 *  - the mount table: DIR/mounts, read at each generation of
 *    /proc/<pid>/mount{s,info} (proc.c): "hide <guest path>" drops that
 *    binding from the table (the /storage bind), "<device> <mount point>
 *    <type> <options> <major>:<minor>" adds a line, so a volume Android
 *    mounted shows as /dev/sda1 on /media/<user>/<label>.
 *  - the storage-access notice: a guest access below Android's /storage
 *    (the /mnt/android bind, the drives) that fails with EACCES or EPERM
 *    is reported to the app as "privacy.report_refusal" {bridge:
 *    "storage"}, not waited for, at most once every 10 s per proot; the
 *    app turns it into ratbox-indicator's desktop notification when the
 *    storage permission is missing (W21's refusal path).  Such a syscall
 *    gets an exit stop of its own; no other does.
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <linux/fs.h>
#include <linux/hdreg.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "path/binding.h"
#include "syscall/chain.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
#include "tracee/abi.h"
#include "cli/note.h"

#ifndef PR_SET_PTRACER
#define PR_SET_PTRACER 0x59616d61
#endif

#define DISK_GID 6
#define SD_MAJOR 8
#define MMC_MAJOR 179
#define MMC_MINORS 8
#define REPLY_TIMEOUT_MS 15000	/* the app may wait for a drive to spin up (BotDisk.init) */
#define NOTICE_INTERVAL_S 10
#define MAX_LINE 4096
#define MAX_MOUNTS 32

static char block_dir[PATH_MAX];	/* DIR */
static char dev_dir[PATH_MAX];		/* the /dev skeleton, canonical */
static size_t dev_dir_length;
static char control_socket[sizeof(((struct sockaddr_un *) 0)->sun_path)];
static char storage_root[PATH_MAX] = "/storage";	/* Android's; another for the host tests */
static size_t storage_root_length = 8;
static time_t last_notice;
static int notice_sock = -1;	/* the last report's connection, left open (below) */

/* A descriptor we handed over: the drive's numbers for the ioctls.  */
typedef struct {
	dev_t dev;
	ino_t ino;
	unsigned long long size;	/* bytes */
	unsigned long long start;	/* the partition's first sector, 0 for a disk */
	unsigned sector;
	bool read_only;
} Handed;

static Handed *handed;
static size_t nhanded;

enum { IDLE = 0, PIDFD_OPEN, GETFD, FINISHING };

typedef struct {
	int step;
	int fd;			/* proot's copy of the drive's fd, or -1 */
	int pidfd;
	bool cloexec;
	int remaining;
	bool stat_pending;	/* a stat of a node */
	dev_t stat_rdev;
	bool notice_pending;	/* a path below /storage: look at the result */
	bool result_pending;	/* an ioctl answered here */
	word_t result;
} BlockConfig;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_stat,	FILTER_SYSEXIT },
	{ PR_lstat,	FILTER_SYSEXIT },
	{ PR_newfstatat, FILTER_SYSEXIT },
	{ PR_fstatat64,	FILTER_SYSEXIT },	/* proot's name for arm64's fstatat (79) */
	{ PR_statx,	FILTER_SYSEXIT },
	{ PR_ioctl,	FILTER_SYSEXIT },	/* as input.c: noexit.c skips the exit of ioctls left alone */
	FILTERED_SYSNUM_END,
};

static BlockConfig *block_config(Extension *extension)
{
	return talloc_get_type_abort(extension->config, BlockConfig);
}

static int config_destructor(BlockConfig *config)
{
	if (config->fd >= 0)
		close(config->fd);
	config->fd = -1;
	return 0;
}

static BlockConfig *new_config(Extension *extension)
{
	BlockConfig *config = talloc_zero(extension, BlockConfig);

	if (config == NULL)
		return NULL;
	config->fd = -1;
	config->pidfd = -1;
	talloc_set_destructor(config, config_destructor);
	return config;
}

/* --- Names ---------------------------------------------------------------- */

/* The device number Linux gives the node @name (sda, sda1, mmcblk0,
 * mmcblk0p1), or false if it isn't such a name.  */
static bool node_number(const char *name, dev_t *rdev)
{
	long index, part = 0;
	char *end;

	if (strncmp(name, "sd", 2) == 0 && name[2] >= 'a' && name[2] <= 'p') {
		index = name[2] - 'a';
		if (name[3] != '\0') {
			if (name[3] < '1' || name[3] > '9')
				return false;
			part = strtol(name + 3, &end, 10);
			if (*end != '\0' || part > 15)
				return false;
		}
		*rdev = makedev(SD_MAJOR, index * 16 + part);
		return true;
	}
	if (strncmp(name, "mmcblk", 6) == 0 && name[6] >= '0' && name[6] <= '9') {
		index = strtol(name + 6, &end, 10);
		if (index > 31)
			return false;
		if (*end == 'p' && end[1] >= '1' && end[1] <= '9') {
			part = strtol(end + 1, &end, 10);
			if (part >= MMC_MINORS)
				return false;
		}
		if (*end != '\0')
			return false;
		*rdev = makedev(MMC_MAJOR, index * MMC_MINORS + part);
		return true;
	}
	return false;
}

/* The node name @path (a host path) is a placeholder of, or NULL.  */
static const char *node_of(const char *path, dev_t *rdev)
{
	const char *name;

	if (dev_dir_length == 0 || strncmp(path, dev_dir, dev_dir_length) != 0 || path[dev_dir_length] != '/')
		return NULL;
	name = path + dev_dir_length + 1;
	if (strchr(name, '/') != NULL || !node_number(name, rdev))
		return NULL;
	return name;
}

/* --- The mount table (proc.c) --------------------------------------------- */

/* Reads DIR/mounts: up to @max added lines into @mounts (the count is
 * returned) and, if @hidden isn't NULL, whether @hidden is a "hide" line.  */
static size_t read_mounts(RatboxMount *mounts, size_t max, const char *hidden, bool *is_hidden)
{
	char path[PATH_MAX], line[PATH_MAX + 1024];
	size_t count = 0;
	FILE *f;

	if (is_hidden != NULL)
		*is_hidden = false;
	if (block_dir[0] == '\0' || snprintf(path, sizeof(path), "%s/mounts", block_dir) >= (int) sizeof(path))
		return 0;
	f = fopen(path, "re");
	if (f == NULL)
		return 0;
	while (fgets(line, sizeof(line), f) != NULL) {
		RatboxMount m;
		char hide[PATH_MAX];

		line[strcspn(line, "\n")] = '\0';
		if (sscanf(line, "hide %4095s", hide) == 1) {
			if (hidden != NULL && strcmp(hide, hidden) == 0)
				*is_hidden = true;
			continue;
		}
		if (mounts == NULL || count >= max)
			continue;
		memset(&m, 0, sizeof(m));
		if (sscanf(line, "%255s %4095s %31s %511s %u:%u", m.source, m.point, m.type, m.options,
			   &m.major, &m.minor) == 6)
			mounts[count++] = m;
	}
	fclose(f);
	return count;
}

bool ratbox_block_hidden(const char *guest)
{
	bool hidden;

	(void) read_mounts(NULL, 0, guest, &hidden);
	return hidden;
}

size_t ratbox_block_mounts(RatboxMount *mounts, size_t max)
{
	return read_mounts(mounts, max, NULL, NULL);
}

/* --- The control channel -------------------------------------------------- */

static int connect_control(int extra_flags)
{
	struct sockaddr_un address;
	int sock;

	if (control_socket[0] == '\0')
		return -1;
	sock = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | extra_flags, 0);
	if (sock < 0)
		return -1;
	memset(&address, 0, sizeof(address));
	address.sun_family = AF_UNIX;
	strcpy(address.sun_path, control_socket);
	if (connect(sock, (struct sockaddr *) &address, sizeof(address)) < 0) {
		close(sock);
		return -1;
	}
	return sock;
}

/* A name safe to put in a JSON string.  */
static void program_name(Tracee *tracee, char *name, size_t size)
{
	const char *exe = tracee->exe != NULL ? tracee->exe : "?";
	const char *base = strrchr(exe, '/');
	size_t i;

	snprintf(name, size, "%s", base != NULL ? base + 1 : exe);
	for (i = 0; name[i] != '\0'; i++)
		if (!(name[i] == '.' || name[i] == '-' || name[i] == '_' || name[i] == '+'
		      || (name[i] >= '0' && name[i] <= '9') || (name[i] >= 'a' && name[i] <= 'z')
		      || (name[i] >= 'A' && name[i] <= 'Z')))
			name[i] = '_';
}

/* The storage-access notice: tell the app, without waiting for it.  */
static void report_denied(Tracee *tracee)
{
	struct timespec now;
	char request[512], program[64];
	int sock;

	clock_gettime(CLOCK_MONOTONIC, &now);
	if (last_notice != 0 && now.tv_sec - last_notice < NOTICE_INTERVAL_S)
		return;
	last_notice = now.tv_sec;
	program_name(tracee, program, sizeof(program));
	sock = connect_control(SOCK_NONBLOCK);
	if (sock < 0)
		return;
	snprintf(request, sizeof(request),
		 "{\"id\":1,\"method\":\"hello\",\"params\":{\"protocol\":[1],\"client\":\"proot-storage\",\"uid\":0}}\n"
		 "{\"id\":2,\"method\":\"privacy.report_refusal\",\"params\":{\"bridge\":\"storage\",\"who\":\"%s\"}}\n",
		 program);
	if (write(sock, request, strlen(request)) < 0)
		VERBOSE(tracee, 1, "ratbox-block: storage notice not sent: %s", strerror(errno));
	else
		VERBOSE(tracee, 1, "ratbox-block: %s was refused below /storage: reported", program);
	/* Not waited for, and not closed until the next report: closed at
	 * once, the server's reply to "hello" could fail before it read the
	 * report.  The replies stay unread in the socket's buffer.  */
	if (notice_sock >= 0)
		close(notice_sock);
	notice_sock = sock;
}

static int milliseconds_left(const struct timespec *deadline)
{
	struct timespec now;
	long ms;

	clock_gettime(CLOCK_MONOTONIC, &now);
	ms = (deadline->tv_sec - now.tv_sec) * 1000 + (deadline->tv_nsec - now.tv_nsec) / 1000000;
	return ms < 0 ? 0 : (int) ms;
}

/* The JSON number value of "@key" in @line, or false.  */
static bool json_number(const char *line, const char *key, unsigned long long *value)
{
	char pattern[64];
	const char *p;

	snprintf(pattern, sizeof(pattern), "\"%s\"", key);
	p = strstr(line, pattern);
	if (p == NULL)
		return false;
	p += strlen(pattern);
	while (*p == ' ' || *p == ':')
		p++;
	if (*p < '0' || *p > '9')
		return false;
	*value = strtoull(p, NULL, 10);
	return true;
}

static int errno_of(const char *line)
{
	const char *code = strstr(line, "\"code\"");

	if (code == NULL)
		return ENXIO;
	if (strstr(code, "\"busy\"") != NULL)
		return EBUSY;
	if (strstr(code, "\"permission_denied\"") != NULL)
		return EACCES;
	if (strstr(code, "\"not_found\"") != NULL)
		return ENXIO;
	if (strstr(code, "\"unavailable\"") != NULL)
		return EIO;
	return ENXIO;
}

/* Reads replies from @sock until the one with "id":2, collecting a passed
 * fd.  Returns its length in @buffer, or -errno.  */
static int read_reply(int sock, char *buffer, size_t size, int *fd, const struct timespec *deadline)
{
	size_t length = 0;

	*fd = -1;
	for (;;) {
		char control[CMSG_SPACE(4 * sizeof(int))];
		struct pollfd pfd = { .fd = sock, .events = POLLIN };
		struct iovec iov;
		struct msghdr msg;
		struct cmsghdr *cmsg;
		char *line, *newline;
		ssize_t got;
		int status;

		/* Complete lines first.  */
		line = buffer;
		while ((newline = memchr(line, '\n', length - (line - buffer))) != NULL) {
			*newline = '\0';
			if (strstr(line, "\"id\":2") != NULL) {
				memmove(buffer, line, newline - line + 1);
				return newline - line;
			}
			line = newline + 1;
		}
		memmove(buffer, line, length - (line - buffer));
		length -= line - buffer;
		if (length >= size - 1)
			return -E2BIG;

		status = poll(&pfd, 1, milliseconds_left(deadline));
		if (status == 0)
			return -ETIMEDOUT;
		if (status < 0) {
			if (errno == EINTR)
				continue;
			return -errno;
		}
		iov.iov_base = buffer + length;
		iov.iov_len = size - 1 - length;
		memset(&msg, 0, sizeof(msg));
		msg.msg_iov = &iov;
		msg.msg_iovlen = 1;
		msg.msg_control = control;
		msg.msg_controllen = sizeof(control);
		got = recvmsg(sock, &msg, MSG_CMSG_CLOEXEC);
		if (got < 0) {
			if (errno == EINTR)
				continue;
			return -errno;
		}
		for (cmsg = CMSG_FIRSTHDR(&msg); cmsg != NULL; cmsg = CMSG_NXTHDR(&msg, cmsg)) {
			int n, i;
			if (cmsg->cmsg_level != SOL_SOCKET || cmsg->cmsg_type != SCM_RIGHTS)
				continue;
			n = (cmsg->cmsg_len - CMSG_LEN(0)) / sizeof(int);
			for (i = 0; i < n; i++) {
				int passed;
				memcpy(&passed, CMSG_DATA(cmsg) + i * sizeof(int), sizeof(int));
				if (*fd < 0)
					*fd = passed;
				else
					close(passed);
			}
		}
		if (got == 0)
			return -ECONNRESET;
		length += got;
		buffer[length] = '\0';
	}
}

static void remember(int fd, unsigned long long size, unsigned long long start, unsigned sector, bool read_only)
{
	struct stat st;
	size_t i;

	if (fstat(fd, &st) < 0)
		return;
	for (i = 0; i < nhanded; i++)
		if (handed[i].dev == st.st_dev && handed[i].ino == st.st_ino)
			break;
	if (i == nhanded) {
		if (nhanded % 16 == 0) {
			Handed *bigger = realloc(handed, (nhanded + 16) * sizeof(Handed));
			if (bigger == NULL)
				return;
			handed = bigger;
		}
		nhanded++;
	}
	handed[i] = (Handed) { st.st_dev, st.st_ino, size, start, sector != 0 ? sector : 512, read_only };
}

/* Ask the app for the drive's descriptor.  Returns it, or -errno.  */
static int request_fd(const char *name, bool write_access, const char *program)
{
	struct timespec deadline;
	char request[512], *buffer;
	unsigned long long size = 0, start = 0, sector = 512, read_only = 0;
	int sock, line, fd, result;

	sock = connect_control(0);
	if (sock < 0)
		return -ENXIO;
	snprintf(request, sizeof(request),
		 "{\"id\":1,\"method\":\"hello\",\"params\":{\"protocol\":[1],\"client\":\"proot-block\",\"uid\":0}}\n"
		 "{\"id\":2,\"method\":\"storage.block_open\",\"params\":{\"name\":\"%s\",\"write\":%s,\"program\":\"%s\"}}\n",
		 name, write_access ? "true" : "false", program);
	if (write(sock, request, strlen(request)) != (ssize_t) strlen(request)) {
		close(sock);
		return -ENXIO;
	}
	buffer = talloc_size(NULL, MAX_LINE);
	if (buffer == NULL) {
		close(sock);
		return -ENOMEM;
	}
	clock_gettime(CLOCK_MONOTONIC, &deadline);
	deadline.tv_sec += REPLY_TIMEOUT_MS / 1000;

	line = read_reply(sock, buffer, MAX_LINE, &fd, &deadline);
	if (line < 0)
		result = -ENXIO;
	else if (strstr(buffer, "\"error\"") != NULL)
		result = -errno_of(buffer);
	else if (fd < 0)
		result = -ENXIO;
	else {
		(void) json_number(buffer, "size", &size);
		(void) json_number(buffer, "start", &start);
		(void) json_number(buffer, "sector", &sector);
		(void) json_number(buffer, "read_only", &read_only); /* absent unless 1 */
		if (strstr(buffer, "\"read_only\":true") != NULL)
			read_only = 1;
		remember(fd, size, start, (unsigned) sector, read_only != 0);
		result = fd;
		fd = -1;
	}
	if (fd >= 0)
		close(fd);
	talloc_free(buffer);
	close(sock);
	return result;
}

/* --- open() of a node ----------------------------------------------------- */

static int open_flags(Tracee *tracee)
{
	switch (get_sysnum(tracee, ORIGINAL)) {
	case PR_open:
		return (int) peek_reg(tracee, ORIGINAL, SYSARG_2);
	case PR_openat:
		return (int) peek_reg(tracee, ORIGINAL, SYSARG_3);
	case PR_creat:
		return O_CREAT | O_WRONLY | O_TRUNC;
	case PR_openat2: {
		uint64_t flags = 0;
		if (read_data(tracee, &flags, peek_reg(tracee, ORIGINAL, SYSARG_3), sizeof(flags)) < 0)
			return -1;
		return (int) flags;
	}
	default:
		return -1;
	}
}

static int open_hook(Tracee *tracee, BlockConfig *config, const char *path)
{
	char program[64];
	struct stat statl;
	const char *name;
	dev_t rdev;
	int flags, fd;
	bool write_access;

	name = node_of(path, &rdev);
	if (name == NULL || stat(path, &statl) < 0 || !S_ISREG(statl.st_mode))
		return 0;
	if (config->step != IDLE)
		return 0;	/* translated twice in one syscall: already asked */
	flags = open_flags(tracee);
	if (flags < 0)
		return -EFAULT;
	if (flags & O_PATH)
		return 0;
	if (flags & O_DIRECTORY)
		return -ENOTDIR;
	/* root:disk 0660, as udev makes them.  */
	if (!ratbox_fake_fsroot(tracee) && !ratbox_fake_in_group(tracee, DISK_GID))
		return -EACCES;
	write_access = (flags & O_ACCMODE) != O_RDONLY;
	program_name(tracee, program, sizeof(program));
	fd = request_fd(name, write_access, program);
	if (fd < 0) {
		VERBOSE(tracee, 1, "ratbox-block: %s for %s: %s", name, program, strerror(-fd));
		return fd;
	}
	config->fd = fd;
	config->cloexec = (flags & O_CLOEXEC) != 0;
	config->step = PIDFD_OPEN;
	return 0;
}

static void reset(BlockConfig *config)
{
	if (config->fd >= 0)
		close(config->fd);
	config->fd = -1;
	config->pidfd = -1;
	config->remaining = 0;
	config->step = IDLE;
}

static void start_handover(Tracee *tracee)
{
	set_sysnum(tracee, PR_pidfd_open);
	poke_reg(tracee, SYSARG_1, getpid());
	poke_reg(tracee, SYSARG_2, 0);
	tracee->sysexit_pending = true;
	tracee->restart_how = PTRACE_SYSCALL;
}

static void pidfd_opened(Tracee *tracee, BlockConfig *config)
{
	int pidfd = (int) peek_reg(tracee, CURRENT, SYSARG_RESULT);

	if (pidfd < 0 || register_chained_syscall(tracee, PR_pidfd_getfd, pidfd, config->fd, 0, 0, 0, 0) < 0) {
		VERBOSE(tracee, 1, "ratbox-block: pidfd_open in the tracee failed: %d", pidfd);
		if (pidfd >= 0) {
			(void) register_chained_syscall(tracee, PR_close, pidfd, 0, 0, 0, 0, 0);
			force_chain_final_result(tracee, (word_t) -ENXIO);
		}
		reset(config);
		return;
	}
	config->pidfd = pidfd;
	config->step = GETFD;
	config->remaining = 1;
}

static void chained_exit(Tracee *tracee, BlockConfig *config)
{
	long result = (long) peek_reg(tracee, CURRENT, SYSARG_RESULT);

	if (config->step == GETFD) {
		close(config->fd);
		config->fd = -1;
		config->remaining = 0;
		if (result >= 0 && !config->cloexec
		    && register_chained_syscall(tracee, PR_fcntl, result, F_SETFD, 0, 0, 0, 0) == 0)
			config->remaining++;
		if (register_chained_syscall(tracee, PR_close, config->pidfd, 0, 0, 0, 0, 0) == 0)
			config->remaining++;
		force_chain_final_result(tracee, (word_t) result);
		config->step = config->remaining > 0 ? FINISHING : IDLE;
		return;
	}
	if (config->step == FINISHING && --config->remaining <= 0)
		reset(config);
}

/* --- stat() of a node ------------------------------------------------------ */

static bool is_stat_syscall(Tracee *tracee)
{
	switch (get_sysnum(tracee, ORIGINAL)) {
	case PR_stat:
	case PR_lstat:
	case PR_newfstatat:
	case PR_fstatat64:
	case PR_statx:
		return true;
	default:
		return false;
	}
}

static void patch_stat(Tracee *tracee, BlockConfig *config)
{
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
	word_t address;

	if ((long) peek_reg(tracee, CURRENT, SYSARG_RESULT) != 0 || is_32on64_mode(tracee))
		return;
	if (sysnum == PR_statx) {
		uint16_t mode = S_IFBLK | 0660;
		uint32_t rdev[2] = { major(config->stat_rdev), minor(config->stat_rdev) };

		address = peek_reg(tracee, ORIGINAL, SYSARG_5);
		(void) write_data(tracee, address + 28, &mode, sizeof(mode));		/* stx_mode */
		(void) write_data(tracee, address + 128, rdev, sizeof(rdev));		/* stx_rdev_major, _minor */
		return;
	}
	address = peek_reg(tracee, ORIGINAL,
			   (sysnum == PR_newfstatat || sysnum == PR_fstatat64) ? SYSARG_3 : SYSARG_2);
	{
		struct stat st;

		if (read_data(tracee, &st, address, sizeof(st)) < 0)
			return;
		st.st_mode = S_IFBLK | 0660;
		st.st_rdev = config->stat_rdev;
		(void) write_data(tracee, address, &st, sizeof(st));
	}
}

/* --- Block ioctls on a handed-over descriptor ------------------------------ */

static Handed *handed_of(Tracee *tracee, int fd)
{
	char link[64];
	struct stat st;
	size_t i;

	if (nhanded == 0 || fd < 0)
		return NULL;
	snprintf(link, sizeof(link), "/proc/%d/fd/%d", tracee->pid, fd);
	if (stat(link, &st) < 0)
		return NULL;
	for (i = 0; i < nhanded; i++)
		if (handed[i].dev == st.st_dev && handed[i].ino == st.st_ino)
			return &handed[i];
	return NULL;
}

static long put(Tracee *tracee, word_t address, const void *value, size_t size)
{
	return write_data(tracee, address, value, size) < 0 ? -EFAULT : 0;
}

static long block_ioctl(Tracee *tracee, const Handed *h, unsigned long request, word_t arg)
{
	switch (request) {
	case BLKGETSIZE64: {
		uint64_t v = h->size;
		return put(tracee, arg, &v, sizeof(v));
	}
	case BLKGETSIZE: {	/* sectors of 512, as an unsigned long */
		word_t v = h->size / 512;
		return put(tracee, arg, &v, sizeof_word(tracee));
	}
	case BLKSSZGET:
	case BLKPBSZGET:
	case BLKIOMIN: {
		int v = (int) h->sector;
		return put(tracee, arg, &v, sizeof(v));
	}
	case BLKBSZGET: {
		int v = 4096;
		return put(tracee, arg, &v, sizeof(v));
	}
	case BLKIOOPT:
	case BLKALIGNOFF:
	case BLKDISCARDZEROES: {
		int v = 0;
		return put(tracee, arg, &v, sizeof(v));
	}
	case BLKROGET: {
		int v = h->read_only ? 1 : 0;
		return put(tracee, arg, &v, sizeof(v));
	}
	case BLKFLSBUF:
	case BLKRRPART:		/* Android reads the partitions when it gets the drive back */
	case BLKBSZSET:
		return 0;
	case BLKDISCARD:
	case BLKSECDISCARD:
	case BLKZEROOUT:
		return -EOPNOTSUPP;
	case HDIO_GETGEO: {
		struct hd_geometry g;
		unsigned long long cylinders = h->size / (255ULL * 63 * 512);
		memset(&g, 0, sizeof(g));
		g.heads = 255;
		g.sectors = 63;
		g.cylinders = cylinders > 0xffff ? 0xffff : (unsigned short) cylinders;
		g.start = h->start;
		return put(tracee, arg, &g, sizeof(g));
	}
	default:
		return -ENOTTY;
	}
}

static int ioctl_enter(Tracee *tracee, BlockConfig *config)
{
	unsigned long request = (unsigned long) peek_reg(tracee, CURRENT, SYSARG_2);
	Handed *h;

	if (nhanded == 0 || is_32on64_mode(tracee) || (_IOC_TYPE(request) != 0x12 && request != HDIO_GETGEO))
		return 0;
	h = handed_of(tracee, (int) peek_reg(tracee, CURRENT, SYSARG_1));
	if (h == NULL)
		return 0;
	config->result = (word_t) block_ioctl(tracee, h, request, peek_reg(tracee, CURRENT, SYSARG_3));
	config->result_pending = true;
	set_sysnum(tracee, PR_void);
	return 1;
}

/* --- The storage-access notice --------------------------------------------- */

/* A host path below Android's /storage that a refusal there is about: a
 * volume or shared storage, not /storage, /storage/emulated or
 * /storage/self themselves (those are never listable).  */
static bool storage_path(const char *path)
{
	const char *rest;

	if (strncmp(path, storage_root, storage_root_length) != 0 || path[storage_root_length] != '/')
		return false;
	rest = path + storage_root_length + 1;
	if (*rest == '\0' || strcmp(rest, "emulated") == 0 || strcmp(rest, "self") == 0
	    || strncmp(rest, "self/", 5) == 0)
		return false;
	return true;
}

/* --- Option and callback --------------------------------------------------- */

int ratbox_option_block(Tracee *tracee, const Cli *cli UNUSED, const char *value)
{
	const char *colon = strchr(value, ':'), *storage;
	const char *skeleton;
	size_t length, socket_length;

	if (colon == NULL || colon == value || colon[1] == '\0') {
		note(tracee, ERROR, USER, "--ratbox-block: expected DIR:SOCKET[:STORAGE], got \"%s\"", value);
		return -1;
	}
	length = colon - value;
	storage = strchr(colon + 1, ':');
	socket_length = storage != NULL ? (size_t) (storage - colon - 1) : strlen(colon + 1);
	if (length >= sizeof(block_dir) - 16 || socket_length >= sizeof(control_socket)
	    || (storage != NULL && strlen(storage + 1) >= sizeof(storage_root))) {
		note(tracee, ERROR, USER, "--ratbox-block: path too long");
		return -1;
	}
	memcpy(block_dir, value, length);
	block_dir[length] = '\0';
	memcpy(control_socket, colon + 1, socket_length);
	control_socket[socket_length] = '\0';
	/* STORAGE: where Android's /storage is (the host tests use a directory of their own).  */
	if (storage != NULL && storage[1] == '/') {
		strcpy(storage_root, storage + 1);
		storage_root_length = strlen(storage_root);
		while (storage_root_length > 1 && storage_root[storage_root_length - 1] == '/')
			storage_root[--storage_root_length] = '\0';
	}

	/* The nodes live in --ratbox-dev's skeleton (dev.c).  */
	skeleton = ratbox_tmp_subdir("dev");
	if (skeleton != NULL && realpath(skeleton, dev_dir) != NULL)
		dev_dir_length = strlen(dev_dir);
	else
		note(tracee, WARNING, SYSTEM, "--ratbox-block: no /dev skeleton: no drive nodes");

	(void) prctl(PR_SET_PTRACER, getpid(), 0, 0, 0);	/* as usb.c, for the host tests */
	if (initialize_extension(tracee, ratbox_block_callback, NULL) < 0)
		note(tracee, WARNING, INTERNAL, "--ratbox-block not initialized");
	return 0;
}

int ratbox_block_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
		extension->config = new_config(extension);
		if (extension->config == NULL)
			return -1;
		extension->filtered_sysnums = filtered_sysnums;
		return 0;

	case INHERIT_PARENT:
		return 1;

	case INHERIT_CHILD:
		extension->config = new_config(extension);
		return extension->config == NULL ? -1 : 0;

	case TRANSLATED_PATH: {
		Tracee *tracee = TRACEE(extension);
		BlockConfig *config = block_config(extension);
		const char *path = (const char *) data1;
		dev_t rdev;

		if (storage_path(path))
			config->notice_pending = true;
		if (ratbox_is_open_syscall(tracee))
			return open_hook(tracee, config, path);
		if (is_stat_syscall(tracee) && node_of(path, &rdev) != NULL) {
			config->stat_pending = true;
			config->stat_rdev = rdev;
		}
		return 0;
	}

	case SYSCALL_ENTER_START: {
		Tracee *tracee = TRACEE(extension);
		BlockConfig *config = block_config(extension);

		config->stat_pending = false;
		config->notice_pending = false;
		config->result_pending = false;
		if (get_sysnum(tracee, CURRENT) == PR_ioctl)
			return ioctl_enter(tracee, config);
		return 0;
	}

	case SYSCALL_ENTER_END: {
		Tracee *tracee = TRACEE(extension);
		BlockConfig *config = block_config(extension);

		if ((int) data1 < 0) {
			config->notice_pending = false;
			if (config->step == PIDFD_OPEN)
				reset(config);
			return 0;
		}
		if (config->step == PIDFD_OPEN) {
			config->notice_pending = false;
			start_handover(tracee);
			return 0;
		}
		if (config->notice_pending) {
			/* This one syscall's exit: did Android refuse it?  */
			tracee->sysexit_pending = true;
			tracee->restart_how = PTRACE_SYSCALL;
		}
		return 0;
	}

	case SYSCALL_EXIT_START: {
		BlockConfig *config = block_config(extension);
		if (config->step != PIDFD_OPEN)
			return 0;
		pidfd_opened(TRACEE(extension), config);
		return 1;
	}

	case SYSCALL_EXIT_END: {
		Tracee *tracee = TRACEE(extension);
		BlockConfig *config = block_config(extension);

		if (config->result_pending) {
			config->result_pending = false;
			poke_reg(tracee, SYSARG_RESULT, config->result);
		}
		else if (config->stat_pending) {
			config->stat_pending = false;
			patch_stat(tracee, config);
		}
		if (config->notice_pending) {
			long result = (long) peek_reg(tracee, CURRENT, SYSARG_RESULT);
			config->notice_pending = false;
			if (result == -EACCES || result == -EPERM)
				report_denied(tracee);
		}
		return 0;
	}

	case SYSCALL_CHAINED_EXIT: {
		BlockConfig *config = block_config(extension);
		if (config->step == GETFD || config->step == FINISHING)
			chained_exit(TRACEE(extension), config);
		return 0;
	}

	default:
		return 0;
	}
}
