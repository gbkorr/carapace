/* --ratbox-attest=SOCKET: vouch for the fake identity of guest clients
 * of the control server (protocol/README.md, "Security model").
 *
 * The control protocol's admin tier is for guest root.  The server can
 * ask the kernel who connected (SO_PEERCRED), but every guest process has
 * the app's uid there; only proot knows the fake uid (fake_id0).  So
 * when a guest process's connect() to SOCKET (the control socket's host
 * path) succeeds, proot, before it lets the process go on, opens a
 * connection of its own to SOCKET and sends
 *
 *   {"id":1,"method":"hello","params":{"protocol":[1],"client":"proot-attest"}}
 *   {"id":2,"method":"attest","params":{"pid":P,"tid":T,"uid":U,"gid":G}}
 *
 * (P the process, T the connecting thread, U/G its fake effective ids at
 * connect time, as SO_PEERCRED reports them), and waits for both replies
 * (1 s at most).  The server believes it because the kernel says so: the
 * attesting connection's SO_PEERCRED pid must be the TracerPid of P's
 * thread T in /proc, i.e. the proot that runs P.  It binds the
 * attestation to P's connection, which is queued before proot's own
 * (accept order) and can't have sent anything yet: P is stopped in
 * connect() until the replies are in.
 *
 * Without -0 the ids are the real ones (the app's uid, never root).
 * Nothing is changed in the tracee; a server that doesn't know "attest"
 * answers unknown_method and the connection stays unverified.
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"
#include "cli/note.h"

#define REPLY_TIMEOUT_MS 1000

/* SOCKET as given, and canonicalised (its directory through realpath),
 * which is what translated paths are.  */
static char socket_path[sizeof(((struct sockaddr_un *) 0)->sun_path)];
static char socket_canonical[PATH_MAX];

typedef struct {
	bool pending;	/* this connect() is to SOCKET */
} AttestConfig;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_connect,	0 },	/* the exit is asked for only for SOCKET */
	FILTERED_SYSNUM_END,
};

static AttestConfig *attest_config(Extension *extension)
{
	return talloc_get_type_abort(extension->config, AttestConfig);
}

/* The thread group (process) of the thread @tid, or @tid itself.  */
static pid_t tgid_of(pid_t tid)
{
	char path[64], line[256];
	pid_t tgid = tid;
	FILE *status;

	snprintf(path, sizeof(path), "/proc/%d/status", tid);
	status = fopen(path, "re");
	if (status == NULL)
		return tid;
	while (fgets(line, sizeof(line), status) != NULL)
		if (sscanf(line, "Tgid: %d", &tgid) == 1)
			break;
	fclose(status);
	return tgid;
}

static int milliseconds_left(const struct timespec *deadline)
{
	struct timespec now;
	long ms;

	clock_gettime(CLOCK_MONOTONIC, &now);
	ms = (deadline->tv_sec - now.tv_sec) * 1000 + (deadline->tv_nsec - now.tv_nsec) / 1000000;
	return ms < 0 ? 0 : (int) ms;
}

/* Tell the server who @tracee is.  Returns 0 once the server has
 * answered the attestation (whatever it said), -errno otherwise.  */
static int attest(Tracee *tracee)
{
	struct sockaddr_un address;
	struct timespec deadline;
	char message[512], reply[4096];
	size_t lines = 0;
	uid_t uid;
	gid_t gid;
	int sock, length, status = -ETIMEDOUT;

	if (!ratbox_fake_effective_ids(tracee, &uid, &gid)) {
		uid = getuid();
		gid = getgid();
	}
	length = snprintf(message, sizeof(message),
		"{\"id\":1,\"method\":\"hello\",\"params\":{\"protocol\":[1],\"client\":\"proot-attest\"}}\n"
		"{\"id\":2,\"method\":\"attest\",\"params\":{\"pid\":%d,\"tid\":%d,\"uid\":%u,\"gid\":%u}}\n",
		tgid_of(tracee->pid), tracee->pid, (unsigned) uid, (unsigned) gid);

	/* Non-blocking: a full listen backlog fails at once (EAGAIN)
	 * instead of stalling every tracee.  */
	sock = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
	if (sock < 0)
		return -errno;
	memset(&address, 0, sizeof(address));
	address.sun_family = AF_UNIX;
	strcpy(address.sun_path, socket_path);
	if (connect(sock, (struct sockaddr *) &address, sizeof(address)) < 0
	    || write(sock, message, length) != length) {
		status = -errno;
		close(sock);
		return status;
	}

	/* Two reply lines: hello's and ours.  Their content doesn't
	 * matter here; the server has bound the attestation (or refused
	 * it) before it answers.  */
	clock_gettime(CLOCK_MONOTONIC, &deadline);
	deadline.tv_nsec += (REPLY_TIMEOUT_MS % 1000) * 1000000L;
	deadline.tv_sec += REPLY_TIMEOUT_MS / 1000 + deadline.tv_nsec / 1000000000L;
	deadline.tv_nsec %= 1000000000L;
	while (lines < 2) {
		struct pollfd pfd = { .fd = sock, .events = POLLIN };
		ssize_t n;
		int ready = poll(&pfd, 1, milliseconds_left(&deadline));

		if (ready == 0)
			break;
		if (ready < 0) {
			if (errno == EINTR)
				continue;
			status = -errno;
			break;
		}
		n = read(sock, reply, sizeof(reply));
		if (n < 0 && (errno == EINTR || errno == EAGAIN))
			continue;
		if (n <= 0) {
			status = n < 0 ? -errno : -ECONNRESET;
			break;
		}
		for (ssize_t i = 0; i < n; i++)
			if (reply[i] == '\n')
				lines++;
	}
	if (lines >= 2)
		status = 0;
	close(sock);
	return status;
}

int ratbox_option_attest(Tracee *tracee, const Cli *cli UNUSED, const char *value)
{
	char directory[PATH_MAX], resolved[PATH_MAX];
	const char *slash;

	if (value == NULL || value[0] != '/' || strlen(value) >= sizeof(socket_path)) {
		note(tracee, ERROR, USER, "--ratbox-attest needs the control socket's absolute host path (at most %zu bytes)",
		     sizeof(socket_path) - 1);
		return -1;
	}
	strcpy(socket_path, value);
	snprintf(socket_canonical, sizeof(socket_canonical), "%s", value);
	slash = strrchr(value, '/');
	if (slash != value && (size_t) (slash - value) < sizeof(directory)) {
		memcpy(directory, value, slash - value);
		directory[slash - value] = '\0';
		if (realpath(directory, resolved) != NULL)
			snprintf(socket_canonical, sizeof(socket_canonical), "%s%s", resolved, slash);
	}
	if (initialize_extension(tracee, ratbox_attest_callback, NULL) < 0) {
		note(tracee, WARNING, INTERNAL, "--ratbox-attest not initialized");
		return 0;
	}
	return 0;
}

int ratbox_attest_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
	case INHERIT_CHILD:
		extension->config = talloc_zero(extension, AttestConfig);
		if (extension->config == NULL)
			return -1;
		if (event == INITIALIZATION)
			extension->filtered_sysnums = filtered_sysnums;
		return 0;

	case INHERIT_PARENT:
		return 1;

	case SYSCALL_ENTER_START:
		attest_config(extension)->pending = false;
		return 0;

	case TRANSLATED_PATH: {
		Tracee *tracee = TRACEE(extension);
		const char *path = (const char *) data1;
		if (get_sysnum(tracee, ORIGINAL) != PR_connect)
			return 0;
		if (strcmp(path, socket_canonical) == 0 || strcmp(path, socket_path) == 0)
			attest_config(extension)->pending = true;
		return 0;
	}

	case SYSCALL_ENTER_END: {
		Tracee *tracee = TRACEE(extension);
		AttestConfig *config = attest_config(extension);
		if (!config->pending)
			return 0;
		if ((int) data1 < 0) {
			config->pending = false;
			return 0;
		}
		tracee->sysexit_pending = true;
		tracee->restart_how = PTRACE_SYSCALL;
		return 0;
	}

	case SYSCALL_EXIT_END: {
		Tracee *tracee = TRACEE(extension);
		AttestConfig *config = attest_config(extension);
		int status;

		if (!config->pending)
			return 0;
		config->pending = false;
		if ((int) peek_reg(tracee, CURRENT, SYSARG_RESULT) != 0)
			return 0;
		status = attest(tracee);
		if (status < 0)
			VERBOSE(tracee, 1, "ratbox-attest: pid %d: no attestation: %s", tracee->pid, strerror(-status));
		return 0;
	}

	default:
		return 0;
	}
}
