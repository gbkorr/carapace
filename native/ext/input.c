/* --ratbox-input=DIR:SOCKET: gamepads as evdev and joydev nodes (M9 W8g).
 *
 * The guest has no kernel input layer it may use (uinput is the kernel's
 * and denied to apps), so this extension plays the part of evdev and
 * joydev for the gamepads the app bridges from Android
 * (android/README.md, "Gamepads"):
 *
 *  - Nodes: DIR/dev is bound at /dev/input.  The app keeps an empty
 *    placeholder file there per pad, eventN and jsN.  stat() of one says
 *    what a kernel node says: a character device 13:64+N (evdev) or 13:N
 *    (joydev), mode 0666 (SDL tells pads apart by st_rdev).
 *  - open() of a placeholder asks the app on the control socket SOCKET
 *    for the pad (protocol/README.md: "hello" + "gamepad.open" {node,
 *    program}), answered with one end of a stream socket pair as
 *    SCM_RIGHTS and the pad's id; the fd is handed into the tracee as
 *    --ratbox-usb does it (pidfd_open + pidfd_getfd chained in the
 *    tracee), with O_NONBLOCK applied when asked for.  read() then gets
 *    the app's struct input_event (or struct js_event) records, poll()
 *    works as on the real node, and write() (force feedback's EV_FF
 *    play/stop) reaches the app.  Refusals become errno: EACCES (the
 *    bridge switched off), ENODEV (the pad is gone), ENXIO (no answer).
 *  - ioctl(): the requests of evdev ('E') and joydev ('j') on such a
 *    descriptor are answered here, from DIR/pads/<id>.desc (the pad's
 *    description, a text file the app writes before the placeholder
 *    appears) and DIR/pads/<id>.state (keys held and axis values, which
 *    the app rewrites in place with every change): EVIOCGVERSION, GID,
 *    GNAME, GPHYS, GUNIQ, GPROP, GBIT, GKEY, GABS, GLED/GSND/GSW (empty),
 *    GEFFECTS, SFF/RMFF (rumble effects, kept in DIR/pads/<id>.ff for the
 *    app to play), GRAB, REVOKE, SCLOCKID (accepted), SABS (ignored);
 *    JSIOCGVERSION, GAXES, GBUTTONS, GNAME, GAXMAP, GBTNMAP, GCORR (and
 *    the setters, accepted).  A descriptor is ours when its socket inode
 *    (readlink of /proc/<pid>/fd/<fd>) was handed over by this proot.
 *
 * Hotplug: the placeholders appear and go away in a host directory, so
 * inotify on /dev/input sees them (SDL's fallback detection, which the
 * guest session selects with SDL_JOYSTICK_DISABLE_UDEV=1); udev monitors
 * stay silent (see --ratbox-usb).
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <linux/input.h>
#include <linux/joystick.h>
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
#ifndef INPUT_PROP_CNT
#define INPUT_PROP_CNT 0x20
#endif

#define REPLY_TIMEOUT_MS 3000
#define MAX_LINE 65536
#define INPUT_MAJOR 13
#define MAX_EFFECTS 16
#define EFFECT_SLOT 16		/* bytes per effect in <id>.ff */
#define LONG_BYTES(bits) ((((bits) + 63) / 64) * 8)	/* the kernel's BITS_TO_LONGS * sizeof(long), 64-bit */

/* <id>.state: written by the app (android/README.md, "Gamepads").  */
#define STATE_KEYS 8		/* KEY_CNT bits */
#define STATE_ABS (STATE_KEYS + KEY_CNT / 8)	/* ABS_CNT int32 values */
#define STATE_SIZE (STATE_ABS + ABS_CNT * 4)

static char nodes_dir[PATH_MAX];	/* DIR/dev, bound at /dev/input */
static char pads_dir[PATH_MAX];		/* DIR/pads */
static char control_socket[sizeof(((struct sockaddr_un *) 0)->sun_path)];

/* A pad's description (<id>.desc), parsed once per open.  */
typedef struct {
	char id[64];
	char name[256], phys[64], uniq[64];
	struct input_id ids;
	uint8_t key[KEY_CNT / 8];
	uint8_t abs[ABS_CNT / 8];
	uint8_t ff[FF_CNT / 8];
	struct input_absinfo absinfo[ABS_CNT];
	int effects;
	uint8_t jsaxes[ABS_CNT];		/* joydev's axis map: axis index -> ABS code */
	int njsaxes;
	uint16_t jsbuttons[KEY_MAX - BTN_MISC + 1];	/* button index -> key code */
	int njsbuttons;
} Pad;

/* A descriptor this proot handed over: its socket's inode.  */
typedef struct {
	unsigned long ino;
	bool js;
	Pad *pad;	/* malloc()ed */
} Open;

static Open *opens;
static size_t nopens;

enum { IDLE = 0, PIDFD_OPEN, GETFD, FINISHING };

typedef struct {
	int step;
	int fd;			/* proot's copy of the socket, or -1 */
	int pidfd;
	bool cloexec, nonblock;
	int remaining;
	bool result_pending;	/* an ioctl answered here */
	word_t result;
	bool stat_pending;	/* a stat of a placeholder */
	dev_t stat_rdev;
} InputConfig;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_ioctl,	FILTER_SYSEXIT },
	{ PR_stat,	FILTER_SYSEXIT },
	{ PR_lstat,	FILTER_SYSEXIT },
	{ PR_newfstatat, FILTER_SYSEXIT },
	{ PR_fstatat64,	FILTER_SYSEXIT },	/* proot's name for arm64's fstatat (79) */
	{ PR_statx,	FILTER_SYSEXIT },
	FILTERED_SYSNUM_END,
};

static InputConfig *input_config(Extension *extension)
{
	return talloc_get_type_abort(extension->config, InputConfig);
}

static int config_destructor(InputConfig *config)
{
	if (config->fd >= 0)
		close(config->fd);
	config->fd = -1;
	return 0;
}

static InputConfig *new_config(Extension *extension)
{
	InputConfig *config = talloc_zero(extension, InputConfig);

	if (config == NULL)
		return NULL;
	config->fd = -1;
	config->pidfd = -1;
	talloc_set_destructor(config, config_destructor);
	return config;
}

static void set_bit8(uint8_t *bits, size_t nbytes, unsigned n)
{
	if (n / 8 < nbytes)
		bits[n / 8] |= 1 << (n % 8);
}

static bool test_bit8(const uint8_t *bits, size_t nbytes, unsigned n)
{
	return n / 8 < nbytes && (bits[n / 8] >> (n % 8)) & 1;
}

/* --- The pad's files ---------------------------------------------------- */

/* A name of ours: letters, digits, '-', '_', '.' but not a leading '.'.  */
static bool safe_name(const char *s)
{
	size_t i;

	if (s[0] == '\0' || s[0] == '.')
		return false;
	for (i = 0; s[i] != '\0'; i++)
		if (!(s[i] == '-' || s[i] == '_' || s[i] == '.' || (s[i] >= '0' && s[i] <= '9')
		      || (s[i] >= 'a' && s[i] <= 'z') || (s[i] >= 'A' && s[i] <= 'Z')))
			return false;
	return i < 64;
}

static void pad_file(char path[PATH_MAX], const Pad *pad, const char *suffix)
{
	snprintf(path, PATH_MAX, "%.3900s/%.63s.%.8s", pads_dir, pad->id, suffix);
}

static void copy_rest(char *dest, size_t size, const char *rest)
{
	size_t n = strcspn(rest, "\n");

	if (n >= size)
		n = size - 1;
	memcpy(dest, rest, n);
	dest[n] = '\0';
}

/* Parses <id>.desc into a new Pad (malloc()ed), or NULL.  */
static Pad *load_pad(const char *id)
{
	char path[PATH_MAX], line[4096];
	Pad *pad;
	FILE *f;

	if (!safe_name(id))
		return NULL;
	pad = calloc(1, sizeof(Pad));
	if (pad == NULL)
		return NULL;
	snprintf(pad->id, sizeof(pad->id), "%s", id);
	pad_file(path, pad, "desc");
	f = fopen(path, "re");
	if (f == NULL) {
		free(pad);
		return NULL;
	}
	while (fgets(line, sizeof(line), f) != NULL) {
		char *p, *end;
		long v;

		if (strncmp(line, "name ", 5) == 0)
			copy_rest(pad->name, sizeof(pad->name), line + 5);
		else if (strncmp(line, "phys ", 5) == 0)
			copy_rest(pad->phys, sizeof(pad->phys), line + 5);
		else if (strncmp(line, "uniq ", 5) == 0)
			copy_rest(pad->uniq, sizeof(pad->uniq), line + 5);
		else if (strncmp(line, "id ", 3) == 0) {
			unsigned b = 0, ve = 0, pr = 0, vs = 0;
			if (sscanf(line + 3, "%x %x %x %x", &b, &ve, &pr, &vs) == 4) {
				pad->ids.bustype = b;
				pad->ids.vendor = ve;
				pad->ids.product = pr;
				pad->ids.version = vs;
			}
		}
		else if (strncmp(line, "abs ", 4) == 0) {
			int c, mn, mx, fz, fl, rs;
			if (sscanf(line + 4, "%d %d %d %d %d %d", &c, &mn, &mx, &fz, &fl, &rs) == 6 && c >= 0 && c < ABS_CNT) {
				set_bit8(pad->abs, sizeof(pad->abs), c);
				pad->absinfo[c].minimum = mn;
				pad->absinfo[c].maximum = mx;
				pad->absinfo[c].fuzz = fz;
				pad->absinfo[c].flat = fl;
				pad->absinfo[c].resolution = rs;
			}
		}
		else if (strncmp(line, "effects ", 8) == 0) {
			pad->effects = atoi(line + 8);
			if (pad->effects < 0 || pad->effects > MAX_EFFECTS)
				pad->effects = MAX_EFFECTS;
		}
		else if (strncmp(line, "key ", 4) == 0 || strncmp(line, "ff ", 3) == 0
			 || strncmp(line, "jsaxes ", 7) == 0 || strncmp(line, "jsbuttons ", 10) == 0) {
			char kind = line[0] == 'k' ? 'k' : line[0] == 'f' ? 'f' : line[2] == 'a' ? 'a' : 'b';
			p = strchr(line, ' ');
			for (;;) {
				v = strtol(p, &end, 10);
				if (end == p)
					break;
				p = end;
				if (kind == 'k' && v >= 0 && v < KEY_CNT)
					set_bit8(pad->key, sizeof(pad->key), v);
				else if (kind == 'f' && v >= 0 && v < FF_CNT)
					set_bit8(pad->ff, sizeof(pad->ff), v);
				else if (kind == 'a' && v >= 0 && v < ABS_CNT && pad->njsaxes < ABS_CNT)
					pad->jsaxes[pad->njsaxes++] = v;
				else if (kind == 'b' && v >= 0 && v < KEY_CNT && pad->njsbuttons < KEY_MAX - BTN_MISC + 1)
					pad->jsbuttons[pad->njsbuttons++] = v;
			}
		}
	}
	fclose(f);
	return pad;
}

/* The keys held and axis values the app last wrote (zeros if unreadable).  */
static void read_state(const Pad *pad, uint8_t state[STATE_SIZE])
{
	char path[PATH_MAX];
	int fd;

	memset(state, 0, STATE_SIZE);
	pad_file(path, pad, "state");
	fd = open(path, O_RDONLY | O_CLOEXEC);
	if (fd < 0)
		return;
	if (pread(fd, state, STATE_SIZE, 0) != STATE_SIZE)
		memset(state, 0, STATE_SIZE);
	close(fd);
}

static int32_t state_abs(const uint8_t state[STATE_SIZE], int code)
{
	int32_t v;

	memcpy(&v, state + STATE_ABS + 4 * code, 4);	/* little-endian, as the app writes it */
	return v;
}

/* --- The table of handed-over descriptors -------------------------------- */

static Open *find_open(unsigned long ino)
{
	size_t i;

	for (i = 0; i < nopens; i++)
		if (opens[i].ino == ino)
			return &opens[i];
	return NULL;
}

static void remember(unsigned long ino, bool js, const char *pad_id)
{
	Open *o = find_open(ino);
	Pad *pad;

	pad = load_pad(pad_id);
	if (pad == NULL)
		return;
	if (o != NULL) {	/* an inode number reused after a close */
		free(o->pad);
		o->pad = pad;
		o->js = js;
		return;
	}
	if (nopens % 64 == 0) {
		Open *bigger = realloc(opens, (nopens + 64) * sizeof(Open));
		if (bigger == NULL) {
			free(pad);
			return;
		}
		opens = bigger;
	}
	opens[nopens].ino = ino;
	opens[nopens].js = js;
	opens[nopens].pad = pad;
	nopens++;
}

/* The descriptor @fd of @tracee, if it's one of ours.  */
static Open *open_of(Tracee *tracee, int fd)
{
	char link[64], target[64];
	unsigned long ino;
	ssize_t n;

	if (nopens == 0 || fd < 0)
		return NULL;
	snprintf(link, sizeof(link), "/proc/%d/fd/%d", tracee->pid, fd);
	n = readlink(link, target, sizeof(target) - 1);
	if (n <= 0)
		return NULL;
	target[n] = '\0';
	if (sscanf(target, "socket:[%lu]", &ino) != 1)
		return NULL;
	return find_open(ino);
}

/* --- The control-channel request (as usb.c's) ---------------------------- */

static int milliseconds_left(const struct timespec *deadline)
{
	struct timespec now;
	long ms;

	clock_gettime(CLOCK_MONOTONIC, &now);
	ms = (deadline->tv_sec - now.tv_sec) * 1000 + (deadline->tv_nsec - now.tv_nsec) / 1000000;
	return ms < 0 ? 0 : (int) ms;
}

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

/* Ask the app for node @node.  Returns the fd (its pad's id in @pad), or
 * -errno.  */
static int request_fd(const char *node, const char *program, char *pad, size_t pad_size)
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
	snprintf(request, sizeof(request),
		 "{\"id\":1,\"method\":\"hello\",\"params\":{\"protocol\":[1],\"client\":\"proot-input\",\"uid\":0}}\n"
		 "{\"id\":2,\"method\":\"gamepad.open\",\"params\":{\"node\":\"%s\",\"program\":\"%s\"}}\n",
		 node, program);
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

	result = -ENXIO;
	line = read_line(sock, buffer, &length, fds, &nfds, 16, &deadline);
	if (line >= 0) {
		bool hello_ok;

		buffer[line] = '\0';
		hello_ok = strstr(buffer, "\"error\"") == NULL;
		consume_line(buffer, &length, line);
		line = hello_ok ? read_line(sock, buffer, &length, fds, &nfds, 16, &deadline) : -ENXIO;
	}
	if (line >= 0) {
		buffer[line] = '\0';
		if (strstr(buffer, "\"error\"") != NULL)
			result = -errno_of(buffer);
		else if (nfds >= 1 && json_string(buffer, "pad", pad, pad_size) && safe_name(pad)) {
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

/* --- open() of a placeholder --------------------------------------------- */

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

/* The placeholder @path names: its node name in @node, whether it's a js
 * node, its minor number.  False if it's no placeholder of ours.  */
static bool placeholder(const char *path, char node[16], bool *js, int *minor)
{
	size_t length = strlen(nodes_dir);
	const char *name;
	int n = 0, number;

	if (length == 0 || strncmp(path, nodes_dir, length) != 0 || path[length] != '/')
		return false;
	name = path + length + 1;
	if (sscanf(name, "event%3d%n", &number, &n) == 1 && name[n] == '\0' && number >= 0 && number < 32) {
		*js = false;
		*minor = 64 + number;
	}
	else if (sscanf(name, "js%3d%n", &number, &n) == 1 && name[n] == '\0' && number >= 0 && number < 32) {
		*js = true;
		*minor = number;
	}
	else
		return false;
	snprintf(node, 16, "%s", name);
	return true;
}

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

static int open_hook(Tracee *tracee, InputConfig *config, const char *path)
{
	char program[64], node[16], pad[64];
	struct stat statl;
	int flags, fd, minor;
	bool js;

	if (!placeholder(path, node, &js, &minor))
		return 0;
	if (stat(path, &statl) < 0 || !S_ISREG(statl.st_mode))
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

	program_name(tracee, program, sizeof(program));
	fd = request_fd(node, program, pad, sizeof(pad));
	if (fd < 0) {
		VERBOSE(tracee, 1, "ratbox-input: %s for %s: %s", node, program, strerror(-fd));
		return fd;
	}
	if (fstat(fd, &statl) == 0 && S_ISSOCK(statl.st_mode))
		remember((unsigned long) statl.st_ino, js, pad);
	config->fd = fd;
	config->cloexec = (flags & O_CLOEXEC) != 0;
	config->nonblock = (flags & O_NONBLOCK) != 0;
	config->step = PIDFD_OPEN;
	return 0;
}

static void reset(InputConfig *config)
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

static void pidfd_opened(Tracee *tracee, InputConfig *config)
{
	int pidfd = (int) peek_reg(tracee, CURRENT, SYSARG_RESULT);

	if (pidfd < 0 || register_chained_syscall(tracee, PR_pidfd_getfd, pidfd, config->fd, 0, 0, 0, 0) < 0) {
		VERBOSE(tracee, 1, "ratbox-input: pidfd_open in the tracee failed: %d", pidfd);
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

static void chained_exit(Tracee *tracee, InputConfig *config)
{
	long result = (long) peek_reg(tracee, CURRENT, SYSARG_RESULT);

	if (config->step == GETFD) {
		close(config->fd);
		config->fd = -1;
		config->remaining = 0;
		if (result >= 0 && !config->cloexec
		    && register_chained_syscall(tracee, PR_fcntl, result, F_SETFD, 0, 0, 0, 0) == 0)
			config->remaining++;
		if (result >= 0 && config->nonblock
		    && register_chained_syscall(tracee, PR_fcntl, result, F_SETFL, O_RDWR | O_NONBLOCK, 0, 0, 0) == 0)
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

/* --- stat() of a placeholder --------------------------------------------- */

static void patch_stat(Tracee *tracee, InputConfig *config)
{
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
	word_t address;

	if ((long) peek_reg(tracee, CURRENT, SYSARG_RESULT) != 0 || is_32on64_mode(tracee))
		return;
	if (sysnum == PR_statx) {
		uint16_t mode = S_IFCHR | 0666;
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
		st.st_mode = S_IFCHR | 0666;
		st.st_rdev = config->stat_rdev;
		(void) write_data(tracee, address, &st, sizeof(st));
	}
}

/* --- ioctl() ------------------------------------------------------------- */

/* Copies min(@length, @size) bytes of @data to @address; returns that
 * count, or -EFAULT.  */
static long copy_out(Tracee *tracee, word_t address, const void *data, size_t length, size_t size)
{
	size_t n = length < size ? length : size;

	if (n > 0 && write_data(tracee, address, data, n) < 0)
		return -EFAULT;
	return (long) n;
}

static long copy_string(Tracee *tracee, word_t address, const char *s, size_t size)
{
	return copy_out(tracee, address, s, strlen(s) + 1, size);
}

static long upload_effect(Tracee *tracee, const Pad *pad, word_t address)
{
	uint8_t slots[MAX_EFFECTS * EFFECT_SLOT], *slot;
	struct ff_effect effect;
	char path[PATH_MAX];
	int fd, id;

	if (!test_bit8(pad->ff, sizeof(pad->ff), FF_RUMBLE) || pad->effects <= 0)
		return -EINVAL;
	if (read_data(tracee, &effect, address, sizeof(effect)) < 0)
		return -EFAULT;
	if (effect.type != FF_RUMBLE)
		return -EINVAL;
	pad_file(path, pad, "ff");
	fd = open(path, O_RDWR | O_CLOEXEC);
	if (fd < 0)
		return -EINVAL;
	memset(slots, 0, sizeof(slots));
	(void) pread(fd, slots, sizeof(slots), 0);
	id = effect.id;
	if (id == -1) {
		for (id = 0; id < pad->effects && slots[id * EFFECT_SLOT] != 0; id++)
			;
		if (id >= pad->effects) {
			close(fd);
			return -ENOSPC;
		}
	}
	else if (id < 0 || id >= pad->effects || slots[id * EFFECT_SLOT] == 0) {
		close(fd);
		return -EINVAL;
	}
	/* used, type, strong, weak, length (ms), delay (ms); little-endian.  */
	slot = slots + id * EFFECT_SLOT;
	memset(slot, 0, EFFECT_SLOT);
	slot[0] = 1;
	slot[1] = FF_RUMBLE;
	memcpy(slot + 2, &effect.u.rumble.strong_magnitude, 2);
	memcpy(slot + 4, &effect.u.rumble.weak_magnitude, 2);
	memcpy(slot + 6, &effect.replay.length, 2);
	memcpy(slot + 8, &effect.replay.delay, 2);
	if (pwrite(fd, slot, EFFECT_SLOT, id * EFFECT_SLOT) != EFFECT_SLOT) {
		close(fd);
		return -EIO;
	}
	close(fd);
	effect.id = id;
	if (write_data(tracee, address + offsetof(struct ff_effect, id), &effect.id, sizeof(effect.id)) < 0)
		return -EFAULT;
	return 0;
}

static long erase_effect(const Pad *pad, int id)
{
	uint8_t slot[EFFECT_SLOT] = { 0 }, used = 0;
	char path[PATH_MAX];
	int fd;

	if (id < 0 || id >= pad->effects)
		return -EINVAL;
	pad_file(path, pad, "ff");
	fd = open(path, O_RDWR | O_CLOEXEC);
	if (fd < 0)
		return -EINVAL;
	if (pread(fd, &used, 1, id * EFFECT_SLOT) != 1 || used == 0) {
		close(fd);
		return -EINVAL;
	}
	(void) pwrite(fd, slot, EFFECT_SLOT, id * EFFECT_SLOT);
	close(fd);
	return 0;
}

#define IOC_NOSIZE(r) ((r) & ~(_IOC_SIZEMASK << _IOC_SIZESHIFT))

/* evdev's answer to @request (linux/drivers/input/evdev.c).  */
static long evdev_ioctl(Tracee *tracee, const Pad *pad, unsigned request, word_t arg)
{
	unsigned nr = _IOC_NR(request), size = _IOC_SIZE(request);
	uint8_t zeros[LONG_BYTES(KEY_CNT)] = { 0 }, state[STATE_SIZE];
	int version = EV_VERSION;

	switch (request) {
	case EVIOCGVERSION:
		return write_data(tracee, arg, &version, sizeof(version)) < 0 ? -EFAULT : 0;
	case EVIOCGID:
		return write_data(tracee, arg, &pad->ids, sizeof(pad->ids)) < 0 ? -EFAULT : 0;
	case EVIOCGREP:
	case EVIOCSREP:
		return -ENOSYS;		/* no EV_REP, as for any pad */
	case EVIOCGKEYCODE:
	case EVIOCGKEYCODE_V2:
	case EVIOCSKEYCODE:
	case EVIOCSKEYCODE_V2:
		return -EINVAL;
	case EVIOCSFF:
		return upload_effect(tracee, pad, arg);
	case EVIOCRMFF:
		return erase_effect(pad, (int) arg);
	case EVIOCGEFFECTS: {
		int n = test_bit8(pad->ff, sizeof(pad->ff), FF_RUMBLE) ? pad->effects : 0;
		return write_data(tracee, arg, &n, sizeof(n)) < 0 ? -EFAULT : 0;
	}
	case EVIOCGRAB:
	case EVIOCREVOKE:
	case EVIOCSCLOCKID:
		return 0;
	default:
		break;
	}

	if (_IOC_TYPE(request) != 'E')
		return -EINVAL;
	if (_IOC_DIR(request) == _IOC_READ) {
		switch (IOC_NOSIZE(request)) {
		case IOC_NOSIZE(EVIOCGNAME(0)):
			return copy_string(tracee, arg, pad->name, size);
		case IOC_NOSIZE(EVIOCGPHYS(0)):
			return copy_string(tracee, arg, pad->phys, size);
		case IOC_NOSIZE(EVIOCGUNIQ(0)):
			return copy_string(tracee, arg, pad->uniq, size);
		case IOC_NOSIZE(EVIOCGPROP(0)):
			return copy_out(tracee, arg, zeros, LONG_BYTES(INPUT_PROP_CNT), size);
		case IOC_NOSIZE(EVIOCGMTSLOTS(0)):
			return -EINVAL;
		case IOC_NOSIZE(EVIOCGKEY(0)): {
			uint8_t keys[LONG_BYTES(KEY_CNT)] = { 0 };
			read_state(pad, state);
			memcpy(keys, state + STATE_KEYS, KEY_CNT / 8);
			return copy_out(tracee, arg, keys, LONG_BYTES(KEY_CNT), size);
		}
		case IOC_NOSIZE(EVIOCGLED(0)):
			return copy_out(tracee, arg, zeros, LONG_BYTES(LED_CNT), size);
		case IOC_NOSIZE(EVIOCGSND(0)):
			return copy_out(tracee, arg, zeros, LONG_BYTES(SND_CNT), size);
		case IOC_NOSIZE(EVIOCGSW(0)):
			return copy_out(tracee, arg, zeros, LONG_BYTES(SW_CNT), size);
		default:
			break;
		}
		if (nr >= 0x20 && nr < 0x20 + EV_CNT) {		/* EVIOCGBIT(ev, size) */
			uint8_t bits[LONG_BYTES(KEY_CNT)] = { 0 };
			unsigned ev = nr - 0x20;

			switch (ev) {
			case 0:
				set_bit8(bits, sizeof(bits), EV_SYN);
				for (ev = 0; ev < KEY_CNT / 8; ev++)
					if (pad->key[ev] != 0)
						set_bit8(bits, sizeof(bits), EV_KEY);
				for (ev = 0; ev < ABS_CNT / 8; ev++)
					if (pad->abs[ev] != 0)
						set_bit8(bits, sizeof(bits), EV_ABS);
				if (test_bit8(pad->ff, sizeof(pad->ff), FF_RUMBLE))
					set_bit8(bits, sizeof(bits), EV_FF);
				return copy_out(tracee, arg, bits, LONG_BYTES(EV_CNT), size);
			case EV_KEY:
				memcpy(bits, pad->key, sizeof(pad->key));
				return copy_out(tracee, arg, bits, LONG_BYTES(KEY_CNT), size);
			case EV_ABS:
				memcpy(bits, pad->abs, sizeof(pad->abs));
				return copy_out(tracee, arg, bits, LONG_BYTES(ABS_CNT), size);
			case EV_FF:
				memcpy(bits, pad->ff, sizeof(pad->ff));
				return copy_out(tracee, arg, bits, LONG_BYTES(FF_CNT), size);
			case EV_REL:
				return copy_out(tracee, arg, bits, LONG_BYTES(REL_CNT), size);
			case EV_MSC:
				return copy_out(tracee, arg, bits, LONG_BYTES(MSC_CNT), size);
			case EV_LED:
				return copy_out(tracee, arg, bits, LONG_BYTES(LED_CNT), size);
			case EV_SND:
				return copy_out(tracee, arg, bits, LONG_BYTES(SND_CNT), size);
			case EV_SW:
				return copy_out(tracee, arg, bits, LONG_BYTES(SW_CNT), size);
			default:
				return -EINVAL;
			}
		}
		if (nr >= 0x40 && nr < 0x40 + ABS_CNT) {	/* EVIOCGABS(abs) */
			struct input_absinfo info = pad->absinfo[nr - 0x40];

			read_state(pad, state);
			info.value = state_abs(state, nr - 0x40);
			return copy_out(tracee, arg, &info, sizeof(info), size) < 0 ? -EFAULT : 0;
		}
		return -EINVAL;
	}
	if (_IOC_DIR(request) == _IOC_WRITE && nr >= 0xc0 && nr < 0xc0 + ABS_CNT)
		return 0;		/* EVIOCSABS: the app owns the ranges */
	return -EINVAL;
}

/* joydev's correction for an axis by default (joydev_connect()).  */
static void default_corr(const struct input_absinfo *a, struct js_corr *c)
{
	int t;

	memset(c, 0, sizeof(*c));
	c->type = JS_CORR_BROKEN;
	c->prec = a->fuzz;
	t = (a->maximum - a->minimum) / 2 - 2 * a->flat;
	c->coef[0] = (a->maximum + a->minimum) / 2 - a->flat;
	c->coef[1] = (a->maximum + a->minimum) / 2 + a->flat;
	if (t > 0) {
		c->coef[2] = (1 << 29) / t;
		c->coef[3] = (1 << 29) / t;
	}
}

/* joydev's answer to @request (linux/drivers/input/joydev.c).  */
static long joydev_ioctl(Tracee *tracee, const Pad *pad, unsigned request, word_t arg)
{
	unsigned size = _IOC_SIZE(request);
	uint32_t version = JS_VERSION;
	uint8_t count;

	switch (request) {
	case JSIOCGVERSION:
		return write_data(tracee, arg, &version, sizeof(version)) < 0 ? -EFAULT : 0;
	case JSIOCGAXES:
		count = pad->njsaxes;
		return write_data(tracee, arg, &count, 1) < 0 ? -EFAULT : 0;
	case JSIOCGBUTTONS:
		count = pad->njsbuttons;
		return write_data(tracee, arg, &count, 1) < 0 ? -EFAULT : 0;
	case JSIOCSCORR:
	case JSIOCSAXMAP:
	case JSIOCSBTNMAP:
		return 0;	/* accepted, not applied: the app's encoding stays */
	case JSIOCGCORR: {
		struct js_corr corr[ABS_CNT];
		int i;

		for (i = 0; i < pad->njsaxes; i++)
			default_corr(&pad->absinfo[pad->jsaxes[i]], &corr[i]);
		if (pad->njsaxes > 0 && write_data(tracee, arg, corr, pad->njsaxes * sizeof(corr[0])) < 0)
			return -EFAULT;
		return 0;
	}
	default:
		break;
	}
	if (_IOC_TYPE(request) != 'j' || _IOC_DIR(request) != _IOC_READ)
		return -EINVAL;
	switch (IOC_NOSIZE(request)) {
	case IOC_NOSIZE(JSIOCGNAME(0)):
		return copy_string(tracee, arg, pad->name, size);
	case IOC_NOSIZE(JSIOCGAXMAP): {
		uint8_t map[ABS_CNT] = { 0 };
		memcpy(map, pad->jsaxes, pad->njsaxes);
		return copy_out(tracee, arg, map, sizeof(map), size);
	}
	case IOC_NOSIZE(JSIOCGBTNMAP): {
		uint16_t map[KEY_MAX - BTN_MISC + 1] = { 0 };
		memcpy(map, pad->jsbuttons, pad->njsbuttons * sizeof(map[0]));
		return copy_out(tracee, arg, map, sizeof(map), size);
	}
	default:
		return -EINVAL;
	}
}

/* Entry of an ioctl(): answered here if the descriptor is ours.  */
static int ioctl_enter(Tracee *tracee, InputConfig *config)
{
	unsigned request = (unsigned) peek_reg(tracee, CURRENT, SYSARG_2);
	Open *o;

	if (nopens == 0 || (_IOC_TYPE(request) != 'E' && _IOC_TYPE(request) != 'j') || is_32on64_mode(tracee))
		return 0;
	o = open_of(tracee, (int) peek_reg(tracee, CURRENT, SYSARG_1));
	if (o == NULL)
		return 0;
	if ((_IOC_TYPE(request) == 'j') != o->js)
		config->result = (word_t) -EINVAL;
	else
		config->result = (word_t) (o->js ? joydev_ioctl(tracee, o->pad, request, peek_reg(tracee, CURRENT, SYSARG_3))
					     : evdev_ioctl(tracee, o->pad, request, peek_reg(tracee, CURRENT, SYSARG_3)));
	config->result_pending = true;
	set_sysnum(tracee, PR_void);
	return 1;
}

/* --- Option and callback ------------------------------------------------- */

int ratbox_option_input(Tracee *tracee, const Cli *cli UNUSED, const char *value)
{
	const char *colon = strchr(value, ':');
	char dir[PATH_MAX - 16];
	Binding *binding;
	size_t length;

	if (colon == NULL || colon == value || colon[1] == '\0') {
		note(tracee, ERROR, USER, "--ratbox-input: expected DIR:SOCKET, got \"%s\"", value);
		return -1;
	}
	length = colon - value;
	if (length >= sizeof(dir) || strlen(colon + 1) >= sizeof(control_socket)) {
		note(tracee, ERROR, USER, "--ratbox-input: path too long");
		return -1;
	}
	memcpy(dir, value, length);
	dir[length] = '\0';
	strcpy(control_socket, colon + 1);
	snprintf(nodes_dir, sizeof(nodes_dir), "%s/dev", dir);
	snprintf(pads_dir, sizeof(pads_dir), "%s/pads", dir);

	(void) prctl(PR_SET_PTRACER, getpid(), 0, 0, 0);	/* as --ratbox-usb */

	binding = new_binding(tracee, nodes_dir, "/dev/input", true);
	if (binding == NULL) {
		note(tracee, WARNING, SYSTEM, "--ratbox-input: can't bind \"%s\"", nodes_dir);
		nodes_dir[0] = '\0';
	}
	else
		snprintf(nodes_dir, sizeof(nodes_dir), "%s", binding->host.path);
	if (initialize_extension(tracee, ratbox_input_callback, NULL) < 0)
		note(tracee, WARNING, INTERNAL, "--ratbox-input not initialized");
	return 0;
}

int ratbox_input_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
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
		InputConfig *config = input_config(extension);
		char node[16];
		bool js;
		int minor;

		if (ratbox_is_open_syscall(tracee))
			return open_hook(tracee, config, (const char *) data1);
		if (is_stat_syscall(tracee) && placeholder((const char *) data1, node, &js, &minor)) {
			config->stat_pending = true;
			config->stat_rdev = makedev(INPUT_MAJOR, minor);
		}
		return 0;
	}

	case SYSCALL_ENTER_START: {
		Tracee *tracee = TRACEE(extension);
		InputConfig *config = input_config(extension);

		config->stat_pending = false;
		config->result_pending = false;
		if (get_sysnum(tracee, CURRENT) == PR_ioctl)
			return ioctl_enter(tracee, config);
		return 0;
	}

	case SYSCALL_ENTER_END: {
		InputConfig *config = input_config(extension);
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
		InputConfig *config = input_config(extension);
		if (config->step != PIDFD_OPEN)
			return 0;
		pidfd_opened(TRACEE(extension), config);
		return 1;
	}

	case SYSCALL_EXIT_END: {
		Tracee *tracee = TRACEE(extension);
		InputConfig *config = input_config(extension);

		if (config->result_pending) {
			config->result_pending = false;
			poke_reg(tracee, SYSARG_RESULT, config->result);
		}
		else if (config->stat_pending) {
			config->stat_pending = false;
			patch_stat(tracee, config);
		}
		return 0;
	}

	case SYSCALL_CHAINED_EXIT: {
		InputConfig *config = input_config(extension);
		if (config->step == GETFD || config->step == FINISHING)
			chained_exit(TRACEE(extension), config);
		return 0;
	}

	default:
		return 0;
	}
}
