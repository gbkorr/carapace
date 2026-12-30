/* --ratbox-usb=DIR:SOCKET: the device layer for USB (Ratbox's).
 *
 * Android lets an app use a USB device only through a descriptor that
 * UsbManager.openDevice() hands out; the app can't open the device node
 * itself (SELinux).  The app keeps placeholder files for the attached
 * devices, DIR/BBB/DDD, and this extension binds DIR at /dev/bus/usb.
 * An open() of a placeholder is answered with the real usbfs descriptor:
 *
 *  1. At the open's path translation proot checks the caller's access
 *     against the placeholder's mode bits as if it were root:plugdev
 *     (fsuid 0 may always; others need the "other" bits or group
 *     plugdev, gid 46, Debian's fixed number) and asks the app for the
 *     device: a request on the control socket (protocol/README.md,
 *     "hello" + "usb.open" {bus, dev, program}), answered with the fd
 *     as SCM_RIGHTS, each open a new UsbDeviceConnection (so claims are
 *     per open, as with a real node).  Refusals become errno: EACCES (no
 *     Android permission, USB switched off), ENODEV (device gone),
 *     ENXIO (no answer).
 *  2. The open() becomes pidfd_open(<proot>) in the tracee, chained with
 *     pidfd_getfd(pidfd, <proot's fd>), fcntl(F_SETFD, 0) unless
 *     O_CLOEXEC was asked for (pidfd_getfd always sets it), close(pidfd),
 *     and the pidfd_getfd result is the open()'s result.  proot closes
 *     its copy, so the guest process holds the only reference: when it
 *     exits, the kernel releases its claims.  An app process may
 *     pidfd_getfd from a same-uid process under Android 14's seccomp
 *     and SELinux (measured); under Yama (not on Android) proot allows
 *     its descendants with PR_SET_PTRACER.
 *
 * The usbfs ioctls then go straight to the kernel.  Not done: O_NONBLOCK
 * is not applied (usbfs ignores it), and an O_RDONLY open gets the
 * read-write descriptor Android hands out (the mode bits are checked).
 *
 * Also: socket(AF_NETLINK, *, NETLINK_KOBJECT_UEVENT), which Android
 * denies apps (EACCES), becomes proot's fake netlink socket (an AF_UNIX
 * datagram socket that bind/getsockname treat as netlink, see
 * syscall/enter.c), so udev monitors open and simply never report
 * anything.  libusb_init() (built with udev in Debian) fails without
 * that.  Hotplug events aren't delivered: see native/README.md.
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
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <linux/netlink.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "path/binding.h"
#include "syscall/chain.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
#include "cli/note.h"

#ifndef PR_SET_PTRACER
#define PR_SET_PTRACER 0x59616d61
#endif
#ifndef NETLINK_KOBJECT_UEVENT
#define NETLINK_KOBJECT_UEVENT 15
#endif

#define PLUGDEV_GID 46
#define REPLY_TIMEOUT_MS 3000
#define MAX_LINE 65536

static char devices_dir[PATH_MAX];	/* DIR, bound at /dev/bus/usb */
static char control_socket[sizeof(((struct sockaddr_un *) 0)->sun_path)];

enum { IDLE = 0, PIDFD_OPEN, GETFD, FINISHING };

typedef struct {
	int step;
	int fd;			/* proot's copy of the device fd, or -1 */
	int pidfd;
	bool cloexec;
	int remaining;		/* chained syscalls of ours still to exit */
} UsbConfig;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_socket,	0 },
	FILTERED_SYSNUM_END,
};

static UsbConfig *usb_config(Extension *extension)
{
	return talloc_get_type_abort(extension->config, UsbConfig);
}

static int config_destructor(UsbConfig *config)
{
	if (config->fd >= 0)
		close(config->fd);
	config->fd = -1;
	return 0;
}

static UsbConfig *new_config(Extension *extension)
{
	UsbConfig *config = talloc_zero(extension, UsbConfig);

	if (config == NULL)
		return NULL;
	config->fd = -1;
	config->pidfd = -1;
	talloc_set_destructor(config, config_destructor);
	return config;
}

/* --- The control-channel request ---------------------------------------- */

static int milliseconds_left(const struct timespec *deadline)
{
	struct timespec now;
	long ms;

	clock_gettime(CLOCK_MONOTONIC, &now);
	ms = (deadline->tv_sec - now.tv_sec) * 1000 + (deadline->tv_nsec - now.tv_nsec) / 1000000;
	return ms < 0 ? 0 : (int) ms;
}

/* The string value of "@key" in the JSON line @line (no escapes needed for
 * the values we look at), or false.  */
static bool json_string(const char *line, const char *key, char *value, size_t size)
{
	char pattern[64];
	const char *p, *end;

	snprintf(pattern, sizeof(pattern), "\"%s\"", key);
	p = strstr(line, pattern);
	if (p == NULL)
		return false;
	p += strlen(pattern);
	while (*p == ' ' || *p == ':')
		p++;
	if (*p != '"')
		return false;
	end = strchr(++p, '"');
	if (end == NULL || (size_t) (end - p) >= size)
		return false;
	memcpy(value, p, end - p);
	value[end - p] = '\0';
	return true;
}

/* Read one line from @sock into @buffer (which may already hold bytes
 * from an earlier read, *@length of them), collecting received fds into
 * @fds.  Returns the line's length (without '\n'), or -errno.  */
static int read_line(int sock, char *buffer, size_t *length, int *fds, int *nfds, int max_fds,
		     const struct timespec *deadline)
{
	for (;;) {
		char *newline = memchr(buffer, '\n', *length);
		char control[CMSG_SPACE(16 * sizeof(int))];
		struct pollfd pfd = { .fd = sock, .events = POLLIN };
		struct iovec iov;
		struct msghdr msg;
		struct cmsghdr *cmsg;
		ssize_t got;
		int status;

		if (newline != NULL)
			return newline - buffer;
		if (*length >= MAX_LINE - 1)
			return -E2BIG;

		status = poll(&pfd, 1, milliseconds_left(deadline));
		if (status == 0)
			return -ETIMEDOUT;
		if (status < 0) {
			if (errno == EINTR)
				continue;
			return -errno;
		}

		iov.iov_base = buffer + *length;
		iov.iov_len = MAX_LINE - 1 - *length;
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
				int fd;
				memcpy(&fd, CMSG_DATA(cmsg) + i * sizeof(int), sizeof(int));
				if (*nfds < max_fds)
					fds[(*nfds)++] = fd;
				else
					close(fd);
			}
		}
		if (got == 0)
			return -ECONNRESET;
		*length += got;
		buffer[*length] = '\0';
	}
}

/* Drop the first line (and its '\n') from @buffer.  */
static void consume_line(char *buffer, size_t *length, int line)
{
	*length -= line + 1;
	memmove(buffer, buffer + line + 1, *length);
	buffer[*length] = '\0';
}

static int errno_of(const char *line)
{
	char code[64];

	if (!json_string(line, "code", code, sizeof(code)))
		return ENXIO;
	if (strcmp(code, "permission_denied") == 0 || strcmp(code, "unavailable") == 0)
		return EACCES;
	if (strcmp(code, "not_found") == 0)
		return ENODEV;
	return ENXIO;
}

/* Ask the app for the fd of device @bus/@dev.  Returns it, or -errno.  */
static int request_fd(int bus, int dev, const char *program)
{
	struct sockaddr_un address;
	struct timespec deadline;
	char request[512], *buffer;
	size_t length = 0;
	int fds[16], nfds = 0, line, result, sock, i;

	sock = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (sock < 0)
		return -ENXIO;
	memset(&address, 0, sizeof(address));
	address.sun_family = AF_UNIX;
	strcpy(address.sun_path, control_socket);
	if (connect(sock, (struct sockaddr *) &address, sizeof(address)) < 0) {
		close(sock);
		return -ENXIO;
	}

	/* hello and the request, pipelined (protocol/README.md).  */
	snprintf(request, sizeof(request),
		 "{\"id\":1,\"method\":\"hello\",\"params\":{\"protocol\":[1],\"client\":\"proot-usb\",\"uid\":0}}\n"
		 "{\"id\":2,\"method\":\"usb.open\",\"params\":{\"bus\":%d,\"dev\":%d,\"program\":\"%s\"}}\n",
		 bus, dev, program);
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
	deadline.tv_nsec += (REPLY_TIMEOUT_MS % 1000) * 1000000L;
	deadline.tv_sec += REPLY_TIMEOUT_MS / 1000 + deadline.tv_nsec / 1000000000L;
	deadline.tv_nsec %= 1000000000L;

	/* The hello reply, then ours (no subscriptions: nothing else comes).  */
	result = -ENXIO;
	line = read_line(sock, buffer, &length, fds, &nfds, 16, &deadline);
	if (line >= 0) {
		bool hello_ok;

		buffer[line] = '\0';
		hello_ok = strstr(buffer, "\"error\"") == NULL;
		consume_line(buffer, &length, line);
		/* Fds come only with the second reply (the kernel never
		 * merges a read across a message that carries some).  */
		line = hello_ok ? read_line(sock, buffer, &length, fds, &nfds, 16, &deadline) : -ENXIO;
	}
	if (line >= 0) {
		buffer[line] = '\0';
		if (strstr(buffer, "\"error\"") != NULL)
			result = -errno_of(buffer);
		else if (nfds >= 1) {
			result = fds[0];
			fds[0] = -1;
		}
	}
	for (i = 0; i < nfds; i++)
		if (fds[i] >= 0)
			close(fds[i]);
	talloc_free(buffer);
	close(sock);
	return result;
}

/* --- open() of a placeholder ------------------------------------------- */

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

/* May @tracee open a node with @mode bits (owner root, group plugdev)
 * with @flags?  */
static bool may_open(Tracee *tracee, mode_t mode, int flags)
{
	mode_t want = 0;

	switch (flags & O_ACCMODE) {
	case O_RDONLY: want = 4; break;
	case O_WRONLY: want = 2; break;
	default: want = 6; break;
	}
	/* Root by uid, not by fake_id0's capability flag: in app processes
	 * that flag survives "setpriv --reuid=… cmd" (measured; M5).  */
	if (ratbox_fake_fsroot(tracee))
		return true;
	if ((mode & want) == want)
		return true;
	return ((mode >> 3) & want) == want && ratbox_fake_in_group(tracee, PLUGDEV_GID);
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

/* TRANSLATED_PATH of an open(): @path is the host path.  Returns 0 to let
 * the open go on as is, -errno to fail it.  */
static int open_hook(Tracee *tracee, UsbConfig *config, const char *path)
{
	size_t length = strlen(devices_dir);
	char program[64];
	struct stat statl;
	int bus, dev, flags, fd, n = 0;

	if (length == 0 || strncmp(path, devices_dir, length) != 0 || path[length] != '/')
		return 0;
	if (sscanf(path + length, "/%3d/%3d%n", &bus, &dev, &n) != 2 || path[length + n] != '\0')
		return 0;
	if (stat(path, &statl) < 0 || !S_ISREG(statl.st_mode))
		return 0;
	if (config->step != IDLE)
		return 0;	/* translated twice in one syscall: already asked */

	flags = open_flags(tracee);
	if (flags < 0)
		return -EFAULT;
	if (flags & O_PATH)
		return 0;	/* no access to the device: the placeholder will do */
	if (flags & O_DIRECTORY)
		return -ENOTDIR;
	if (!may_open(tracee, statl.st_mode, flags))
		return -EACCES;

	program_name(tracee, program, sizeof(program));
	fd = request_fd(bus, dev, program);
	if (fd < 0) {
		VERBOSE(tracee, 1, "ratbox-usb: %03d/%03d for %s: %s", bus, dev, program, strerror(-fd));
		return fd;
	}
	config->fd = fd;
	config->cloexec = (flags & O_CLOEXEC) != 0;
	config->step = PIDFD_OPEN;
	return 0;
}

/* Undo a pending hand-over (the open failed for another reason).  */
static void reset(UsbConfig *config)
{
	if (config->fd >= 0)
		close(config->fd);
	config->fd = -1;
	config->pidfd = -1;
	config->remaining = 0;
	config->step = IDLE;
}

/* Enter of the open(), translated: make it pidfd_open(proot).  */
static void start_handover(Tracee *tracee)
{
	set_sysnum(tracee, PR_pidfd_open);
	poke_reg(tracee, SYSARG_1, getpid());
	poke_reg(tracee, SYSARG_2, 0);
	tracee->sysexit_pending = true;
	tracee->restart_how = PTRACE_SYSCALL;
}

/* Exit of pidfd_open (in the open()'s place).  */
static void pidfd_opened(Tracee *tracee, UsbConfig *config)
{
	int pidfd = (int) peek_reg(tracee, CURRENT, SYSARG_RESULT);

	if (pidfd < 0 || register_chained_syscall(tracee, PR_pidfd_getfd, pidfd, config->fd, 0, 0, 0, 0) < 0) {
		VERBOSE(tracee, 1, "ratbox-usb: pidfd_open in the tracee failed: %d", pidfd);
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

/* Exit of one of our chained syscalls.  */
static void chained_exit(Tracee *tracee, UsbConfig *config)
{
	long result = (long) peek_reg(tracee, CURRENT, SYSARG_RESULT);

	if (config->step == GETFD) {
		close(config->fd);	/* the tracee has its own now (or never will) */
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

/* --- udev monitors ----------------------------------------------------- */

/* Enter of socket(): a uevent netlink socket becomes proot's fake one.  */
static void socket_enter(Tracee *tracee)
{
	word_t domain = peek_reg(tracee, CURRENT, SYSARG_1);
	word_t type = peek_reg(tracee, CURRENT, SYSARG_2);
	word_t protocol = peek_reg(tracee, CURRENT, SYSARG_3);

	if (domain != AF_NETLINK || protocol != NETLINK_KOBJECT_UEVENT)
		return;
	poke_reg(tracee, SYSARG_1, AF_UNIX);
	poke_reg(tracee, SYSARG_2, SOCK_DGRAM | (type & (SOCK_CLOEXEC | SOCK_NONBLOCK)));
	poke_reg(tracee, SYSARG_3, 0);
	/* syscall/exit.c records the result in tracee->fake_netlink_fds.  */
	tracee->pending_fake_netlink_socket = true;
	tracee->sysexit_pending = true;
	tracee->restart_how = PTRACE_SYSCALL;
}

/* --- Option and callback ----------------------------------------------- */

int ratbox_option_usb(Tracee *tracee, const Cli *cli UNUSED, const char *value)
{
	const char *colon = strchr(value, ':');
	Binding *binding;
	size_t length;

	if (colon == NULL || colon == value || colon[1] == '\0') {
		note(tracee, ERROR, USER, "--ratbox-usb: expected DIR:SOCKET, got \"%s\"", value);
		return -1;
	}
	length = colon - value;
	if (length >= sizeof(devices_dir) || strlen(colon + 1) >= sizeof(control_socket)) {
		note(tracee, ERROR, USER, "--ratbox-usb: path too long");
		return -1;
	}
	memcpy(devices_dir, value, length);
	devices_dir[length] = '\0';
	strcpy(control_socket, colon + 1);

	/* Under Yama's ptrace_scope 1 (desktop Linux, for the host tests;
	 * Android kernels have no Yama) a guest process may pidfd_getfd
	 * from proot only if proot names itself as an allowed tracer of
	 * its descendants.  EINVAL without Yama.  */
	(void) prctl(PR_SET_PTRACER, getpid(), 0, 0, 0);

	binding = new_binding(tracee, devices_dir, "/dev/bus/usb", true);
	if (binding == NULL) {
		note(tracee, WARNING, SYSTEM, "--ratbox-usb: can't bind \"%s\"", devices_dir);
		devices_dir[0] = '\0';
	}
	else	/* canonical, as translated paths are */
		snprintf(devices_dir, sizeof(devices_dir), "%s", binding->host.path);
	if (initialize_extension(tracee, ratbox_usb_callback, NULL) < 0)
		note(tracee, WARNING, INTERNAL, "--ratbox-usb not initialized");
	return 0;
}

int ratbox_usb_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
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
		if (!ratbox_is_open_syscall(tracee))
			return 0;
		return open_hook(tracee, usb_config(extension), (const char *) data1);
	}

	case SYSCALL_ENTER_START: {
		Tracee *tracee = TRACEE(extension);
		if (get_sysnum(tracee, CURRENT) == PR_socket)
			socket_enter(tracee);
		return 0;
	}

	case SYSCALL_ENTER_END: {
		UsbConfig *config = usb_config(extension);
		if (config->step != PIDFD_OPEN)
			return 0;
		if ((int) data1 < 0) {
			reset(config);
			return 0;
		}
		start_handover(TRACEE(extension));
		return 0;
	}

	case SYSCALL_EXIT_START: {
		UsbConfig *config = usb_config(extension);
		if (config->step != PIDFD_OPEN)
			return 0;
		pidfd_opened(TRACEE(extension), config);
		return 1;	/* nothing of the open()'s own exit handling applies */
	}

	case SYSCALL_CHAINED_EXIT: {
		UsbConfig *config = usb_config(extension);
		if (config->step == GETFD || config->step == FINISHING)
			chained_exit(TRACEE(extension), config);
		return 0;
	}

	default:
		return 0;
	}
}
