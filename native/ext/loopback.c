/* Carapace's per-session loopback: --carapace-lo=ADDR[:PORT,...].
 *
 * Carapace's sessions are proot guests of one Android app, and all of them
 * share the phone's loopback with each other and with the app's own
 * server: a server one session starts on 127.0.0.1:8000 would answer
 * every other session.  Android apps get no network namespaces or
 * netfilter, but the kernel routes all of 127.0.0.0/8 to lo, and a socket
 * bound to 127.x.y.z only gets connections made to that address.  So each
 * session gets its own loopback address ADDR (127.x.y.z, chosen by the
 * app) and this extension moves the session's loopback traffic there:
 *
 *  - bind() of a TCP socket to an IPv4 loopback address or to the
 *    unspecified one (0.0.0.0, ::, IPv4-mapped forms) binds ADDR
 *    (::ffff:ADDR for an IPv6 socket that isn't IPV6_V6ONLY); for other
 *    sockets (UDP) too, except a wildcard bind to port 0, which is how
 *    clients pick a source port for the internet and is left alone.  The
 *    session's servers are therefore reachable from the session only, not
 *    from other sessions and not from the LAN.
 *  - bind() to ::1 fails with EADDRNOTAVAIL, as on a machine without IPv6
 *    loopback.  It used to bind ADDR too, but servers that bind "localhost"
 *    as ::1 and 127.0.0.1 separately on one port (chromedriver, some dev
 *    servers) then got EADDRINUSE for the second bind and exited; they
 *    take a failed ::1 bind as "no IPv6" and go on with IPv4.  There is no
 *    second private address that ::1 could get instead: a `::` listener
 *    would then answer only one of the two.
 *  - connect(), sendto(), sendmsg() and sendmmsg() to a local address
 *    (127.0.0.0/8, ::1, the unspecified address, one of the phone's own
 *    addresses) go to ADDR: its own servers answer, another session's
 *    can't be reached under any of its addresses.  Local PORTs (the app's
 *    server, which listens on every address) are refused with
 *    ECONNREFUSED.  Everything else (the internet) is left alone.
 *  - getsockname(), getpeername(), accept() and, when the caller asked
 *    for the peer's address, recvfrom()/recvmsg() show ADDR as 127.0.0.1
 *    again, so the guest sees ordinary loopback.
 *
 * Connects to ::1 still go to ADDR (above): every server the session can
 * have is on ADDR, so a client that tries ::1 first, or only, reaches it.
 * glibc's getaddrinfo() then also sorts 127.0.0.1 before ::1 for
 * "localhost" (its RFC 6724 probe of ::1 gets an IPv4-mapped source), so
 * Node's listen(port, "localhost"), which takes the first answer, binds
 * 127.0.0.1 rather than ::1.
 *
 * Limits: an IPV6_V6ONLY socket keeps its :: bind (the real one: reachable
 * over IPv6 from the LAN, not from the session, whose connects to ::1 are
 * moved to ADDR); a
 * TCP client that binds the wildcard address before connecting to the
 * internet gets a loopback source and fails; sendmmsg's destinations are
 * rewritten in the caller's own sockaddr buffers (with ADDR, which counts
 * as local again), and its peer addresses aren't shown back; io_uring's
 * socket operations aren't seen (Android doesn't give apps io_uring).
 * Not a security boundary against a guest that sets out to escape (see
 * carapace.c).
 *
 * GPL-2.0-or-later, like proot.  */

#include <errno.h>
#include <ifaddrs.h>
#include <netinet/in.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <arpa/inet.h>
#include <time.h>
#include <unistd.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
#include "tracee/abi.h"
#include "tracee/tracee.h"
#include "cli/note.h"

#ifndef SYS_pidfd_open
#define SYS_pidfd_open 434
#endif
#ifndef SYS_pidfd_getfd
#define SYS_pidfd_getfd 438
#endif

#define MSGHDR_SIZE 56
#define MSGHDR_NAMELEN 8
#define MMSGHDR_SIZE 64
#define MAX_DENY 16
#define MAX_MMSG 1024

static uint8_t lo_addr[4];		/* ADDR */
static uint16_t deny[MAX_DENY];
static int n_deny;

typedef struct {
	int family;		/* AF_INET or AF_INET6 */
	uint8_t addr[16];	/* IPv4 (also IPv4-mapped) in the first 4 */
	uint16_t port;
} Endpoint;

/* Per tracee: what the exit needs.  */
typedef struct {
	int pending;		/* -1: nothing; else the address buffer's size */
} LoState;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_bind,		0 },
	{ PR_connect,		0 },
	{ PR_sendto,		0 },
	{ PR_sendmsg,		0 },
	{ PR_sendmmsg,		0 },
	{ PR_getsockname,	FILTER_SYSEXIT },
	{ PR_getpeername,	FILTER_SYSEXIT },
	{ PR_accept,		FILTER_SYSEXIT },
	{ PR_accept4,		FILTER_SYSEXIT },
	{ PR_recvfrom,		0 },
	{ PR_recvmsg,		0 },
	FILTERED_SYSNUM_END,
};

static const uint8_t mapped_prefix[12] = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff };

/* ---- addresses -------------------------------------------------------- */

static bool to_endpoint(const uint8_t *raw, size_t size, Endpoint *e)
{
	sa_family_t family;

	if (size < sizeof(family))
		return false;
	memcpy(&family, raw, sizeof(family));
	memset(e, 0, sizeof(*e));
	if (family == AF_INET && size >= sizeof(struct sockaddr_in)) {
		const struct sockaddr_in *in = (const void *) raw;
		e->family = AF_INET;
		memcpy(e->addr, &in->sin_addr, 4);
		e->port = ntohs(in->sin_port);
		return true;
	}
	if (family == AF_INET6 && size >= sizeof(struct sockaddr_in6)) {
		const struct sockaddr_in6 *in6 = (const void *) raw;
		e->port = ntohs(in6->sin6_port);
		if (memcmp(&in6->sin6_addr, mapped_prefix, 12) == 0) {
			e->family = AF_INET;
			memcpy(e->addr, ((const uint8_t *) &in6->sin6_addr) + 12, 4);
		} else {
			e->family = AF_INET6;
			memcpy(e->addr, &in6->sin6_addr, 16);
		}
		return true;
	}
	return false;
}

/* Write the IPv4 address @v4 into the sockaddr bytes @raw (IPv4-mapped
 * in an AF_INET6 one).  */
static void set_v4(uint8_t *raw, const uint8_t v4[4])
{
	sa_family_t family;

	memcpy(&family, raw, sizeof(family));
	if (family == AF_INET)
		memcpy(&((struct sockaddr_in *) (void *) raw)->sin_addr, v4, 4);
	else {
		struct sockaddr_in6 *in6 = (void *) raw;
		memcpy(&in6->sin6_addr, mapped_prefix, 12);
		memcpy(((uint8_t *) &in6->sin6_addr) + 12, v4, 4);
	}
}

static bool is_loopback(const Endpoint *e)
{
	static const uint8_t one[16] = { [15] = 1 };
	return e->family == AF_INET ? e->addr[0] == 127 : memcmp(e->addr, one, 16) == 0;
}

static bool is_any(const Endpoint *e)
{
	static const uint8_t zero[16];
	return memcmp(e->addr, zero, e->family == AF_INET ? 4 : 16) == 0;
}

static bool is_ours(const Endpoint *e)
{
	return e->family == AF_INET && memcmp(e->addr, lo_addr, 4) == 0;
}

/* The phone's own addresses, refreshed every 5 s.  */
static Endpoint own[32];
static int n_own;
static time_t own_checked;

static bool is_own(const Endpoint *e)
{
	struct timespec now;
	int i;

	clock_gettime(CLOCK_MONOTONIC_COARSE, &now);
	if (own_checked == 0 || now.tv_sec - own_checked >= 5) {
		struct ifaddrs *list, *a;

		own_checked = now.tv_sec;
		n_own = 0;
		if (getifaddrs(&list) == 0) {
			for (a = list; a != NULL && n_own < 32; a = a->ifa_next)
				if (a->ifa_addr != NULL
				    && to_endpoint((const uint8_t *) a->ifa_addr,
						   a->ifa_addr->sa_family == AF_INET ? sizeof(struct sockaddr_in)
						   : sizeof(struct sockaddr_in6), &own[n_own]))
					n_own++;
			freeifaddrs(list);
		}
	}
	for (i = 0; i < n_own; i++)
		if (own[i].family == e->family && memcmp(own[i].addr, e->addr, e->family == AF_INET ? 4 : 16) == 0)
			return true;
	return false;
}

static bool is_local(const Endpoint *e)
{
	return is_loopback(e) || is_any(e) || is_own(e);
}

static bool denied_port(uint16_t port)
{
	int i;
	for (i = 0; i < n_deny; i++)
		if (deny[i] == port)
			return true;
	return false;
}

/* A copy of @tracee's descriptor @fd in proot (pidfd_getfd), -1 on error. */
static int copy_fd(const Tracee *tracee, int fd)
{
	int pidfd, copy;

	pidfd = syscall(SYS_pidfd_open, tracee->pid, 0);
	if (pidfd < 0 && errno == EINVAL) {
		/* A thread: pidfd_open wants the thread-group leader.  */
		char path[64], line[128];
		FILE *status;
		pid_t tgid = 0;

		snprintf(path, sizeof(path), "/proc/%d/status", tracee->pid);
		status = fopen(path, "re");
		if (status == NULL)
			return -1;
		while (fgets(line, sizeof(line), status) != NULL)
			if (sscanf(line, "Tgid: %d", &tgid) == 1)
				break;
		fclose(status);
		if (tgid <= 0)
			return -1;
		pidfd = syscall(SYS_pidfd_open, tgid, 0);
	}
	if (pidfd < 0)
		return -1;
	copy = syscall(SYS_pidfd_getfd, pidfd, fd, 0);
	close(pidfd);
	return copy;
}

/* ---- syscalls --------------------------------------------------------- */

/* How a bind of the socket @fd to @e changes: true to bind ADDR.  */
static bool bind_moves(const Tracee *tracee, int fd, const Endpoint *e, int family)
{
	int copy, type = 0, v6only = 0;
	socklen_t length;

	if (!is_loopback(e) && !is_any(e))
		return false;	/* a LAN address: as asked */
	if (is_ours(e))
		return false;
	copy = copy_fd(tracee, fd);
	if (copy < 0)
		return true;	/* can't tell: keep it private */
	length = sizeof(type);
	(void) getsockopt(copy, SOL_SOCKET, SO_TYPE, &type, &length);
	if (family == AF_INET6 && e->family == AF_INET6) {
		length = sizeof(v6only);
		(void) getsockopt(copy, IPPROTO_IPV6, IPV6_V6ONLY, &v6only, &length);
	}
	close(copy);
	if (v6only)
		return false;	/* can't take an IPv4 address */
	if (type != SOCK_STREAM && is_any(e) && e->port == 0)
		return false;	/* a client's source port for the internet */
	return true;
}

/* Rewrite the sockaddr at *@address (@size bytes) for a bind (@fd) or a
 * destination (@fd -1).  1: *@address is a new copy; 0: unchanged;
 * < 0: fail the call with that errno.  */
static int rewrite_in(Tracee *tracee, word_t *address, word_t size, int fd, bool in_place)
{
	uint8_t raw[sizeof(struct sockaddr_in6)];
	size_t readable = size < sizeof(raw) ? size : sizeof(raw);
	sa_family_t family;
	Endpoint e;
	word_t copy;

	if (*address == 0 || size < sizeof(struct sockaddr_in) || size > 128)
		return 0;
	memset(raw, 0, sizeof(raw));
	if (read_data(tracee, raw, *address, readable) < 0 || !to_endpoint(raw, readable, &e))
		return 0;
	memcpy(&family, raw, sizeof(family));
	if (fd >= 0) {
		if (e.family == AF_INET6 && is_loopback(&e))
			return -EADDRNOTAVAIL;	/* ::1: no IPv6 loopback here */
		if (!bind_moves(tracee, fd, &e, family))
			return 0;
	} else {
		if (!is_local(&e))
			return 0;
		if (denied_port(e.port))
			return -ECONNREFUSED;
		if (is_ours(&e))
			return 0;
	}
	set_v4(raw, lo_addr);
	if (in_place)
		return write_data(tracee, *address, raw, readable) < 0 ? 0 : 1;
	copy = alloc_mem(tracee, sizeof(raw));
	if (copy == 0 || write_data(tracee, copy, raw, readable) < 0)
		return -EFAULT;
	*address = copy;
	return 1;
}

static int handle_sendmsg(Tracee *tracee)
{
	uint8_t msghdr[MSGHDR_SIZE];
	word_t name, copy;
	uint32_t namelen;
	int status;

	if (read_data(tracee, msghdr, peek_reg(tracee, CURRENT, SYSARG_2), sizeof(msghdr)) < 0)
		return 0;
	memcpy(&name, msghdr, sizeof(name));
	memcpy(&namelen, msghdr + MSGHDR_NAMELEN, sizeof(namelen));
	status = rewrite_in(tracee, &name, namelen, -1, false);
	if (status <= 0)
		return status;
	memcpy(msghdr, &name, sizeof(name));
	copy = alloc_mem(tracee, sizeof(msghdr));
	if (copy == 0 || write_data(tracee, copy, msghdr, sizeof(msghdr)) < 0)
		return -EFAULT;
	poke_reg(tracee, SYSARG_2, copy);
	return 0;
}

/* sendmmsg: each destination rewritten in place (the kernel writes each
 * message's msg_len back into the caller's array, so the array can't be
 * swapped for a copy).  */
static int handle_sendmmsg(Tracee *tracee)
{
	word_t vec = peek_reg(tracee, CURRENT, SYSARG_2);
	word_t vlen = peek_reg(tracee, CURRENT, SYSARG_3);
	word_t i;
	int status;

	if (vec == 0)
		return 0;
	if (vlen > MAX_MMSG)
		vlen = MAX_MMSG;
	for (i = 0; i < vlen; i++) {
		uint8_t msghdr[MSGHDR_SIZE];
		word_t name;
		uint32_t namelen;

		if (read_data(tracee, msghdr, vec + i * MMSGHDR_SIZE, sizeof(msghdr)) < 0)
			return 0;
		memcpy(&name, msghdr, sizeof(name));
		memcpy(&namelen, msghdr + MSGHDR_NAMELEN, sizeof(namelen));
		status = rewrite_in(tracee, &name, namelen, -1, true);
		if (status < 0)
			return status;
	}
	return 0;
}

static int handle_enter(Tracee *tracee, LoState *state)
{
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
	word_t address;
	int status;

	state->pending = -1;
	switch (sysnum) {
	case PR_bind:
	case PR_connect:
		address = peek_reg(tracee, CURRENT, SYSARG_2);
		status = rewrite_in(tracee, &address, peek_reg(tracee, CURRENT, SYSARG_3),
				    sysnum == PR_bind ? (int) peek_reg(tracee, CURRENT, SYSARG_1) : -1, false);
		if (status > 0)
			poke_reg(tracee, SYSARG_2, address);
		return status < 0 ? status : 0;

	case PR_sendto:
		address = peek_reg(tracee, CURRENT, SYSARG_5);
		status = rewrite_in(tracee, &address, peek_reg(tracee, CURRENT, SYSARG_6), -1, false);
		if (status > 0)
			poke_reg(tracee, SYSARG_5, address);
		return status < 0 ? status : 0;

	case PR_sendmsg:
		return handle_sendmsg(tracee);

	case PR_sendmmsg:
		return sizeof_word(tracee) == 8 ? handle_sendmmsg(tracee) : 0;

	case PR_recvfrom: {
		word_t length = peek_reg(tracee, ORIGINAL, SYSARG_6);
		int32_t value;
		if (peek_reg(tracee, ORIGINAL, SYSARG_5) == 0 || length == 0)
			return 0;
		value = peek_int32(tracee, length);
		if (errno != 0)
			return 0;
		state->pending = value;
		tracee->sysexit_pending = true;
		tracee->restart_how = PTRACE_SYSCALL;
		return 0;
	}

	case PR_recvmsg: {
		uint8_t msghdr[MSGHDR_SIZE];
		word_t name;
		uint32_t namelen;

		if (read_data(tracee, msghdr, peek_reg(tracee, ORIGINAL, SYSARG_2), sizeof(msghdr)) < 0)
			return 0;
		memcpy(&name, msghdr, sizeof(name));
		memcpy(&namelen, msghdr + MSGHDR_NAMELEN, sizeof(namelen));
		if (name == 0 || namelen == 0)
			return 0;
		state->pending = (int) namelen;
		tracee->sysexit_pending = true;
		tracee->restart_how = PTRACE_SYSCALL;
		return 0;
	}

	case PR_getsockname:
	case PR_getpeername:
	case PR_accept:
	case PR_accept4: {
		word_t length = peek_reg(tracee, ORIGINAL, SYSARG_3);
		if (length != 0) {
			int32_t value = peek_int32(tracee, length);
			state->pending = errno == 0 ? value : -1;
		}
		return 0;
	}

	default:
		return 0;
	}
}

/* ADDR → 127.0.0.1 in the sockaddr the kernel wrote at @address (buffer
 * @size, actual @length).  */
static void show_loopback(Tracee *tracee, word_t address, int size, int length)
{
	static const uint8_t localhost[4] = { 127, 0, 0, 1 };
	uint8_t raw[sizeof(struct sockaddr_in6)];
	int readable = length < size ? length : size;
	Endpoint e;

	if (address == 0 || readable < (int) sizeof(struct sockaddr_in))
		return;
	if (readable > (int) sizeof(raw))
		readable = sizeof(raw);
	memset(raw, 0, sizeof(raw));
	if (read_data(tracee, raw, address, readable) < 0 || !to_endpoint(raw, readable, &e) || !is_ours(&e))
		return;
	set_v4(raw, localhost);
	(void) write_data(tracee, address, raw, readable);
}

static void handle_exit(Tracee *tracee, LoState *state)
{
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
	long result = (long) peek_reg(tracee, CURRENT, SYSARG_RESULT);
	word_t address, length_address, msghdr;
	int length;

	if (state->pending < 0 || result < 0)
		goto end;

	switch (sysnum) {
	case PR_accept:
	case PR_accept4:
	case PR_getsockname:
	case PR_getpeername:
		address = peek_reg(tracee, ORIGINAL, SYSARG_2);
		length_address = peek_reg(tracee, ORIGINAL, SYSARG_3);
		if (length_address == 0)
			goto end;
		length = peek_int32(tracee, length_address);
		if (errno == 0)
			show_loopback(tracee, address, state->pending, length);
		goto end;

	case PR_recvfrom:
		address = peek_reg(tracee, ORIGINAL, SYSARG_5);
		length = peek_int32(tracee, peek_reg(tracee, ORIGINAL, SYSARG_6));
		if (errno == 0)
			show_loopback(tracee, address, state->pending, length);
		goto end;

	case PR_recvmsg:
		msghdr = peek_reg(tracee, ORIGINAL, SYSARG_2);
		address = peek_word(tracee, msghdr);
		if (errno != 0)
			goto end;
		length = peek_uint32(tracee, msghdr + MSGHDR_NAMELEN);
		if (errno == 0)
			show_loopback(tracee, address, state->pending, length);
		goto end;

	default:
		goto end;
	}
end:
	state->pending = -1;
}

/* ---- option and callback ---------------------------------------------- */

int carapace_option_lo(Tracee *tracee, const Cli *cli UNUSED, const char *value)
{
	char copy[64];
	char *ports, *port, *save = NULL;
	struct in_addr in;

	if (value == NULL || strlen(value) >= sizeof(copy)) {
		note(tracee, ERROR, USER, "--carapace-lo=127.X.Y.Z[:PORT,...]");
		return -1;
	}
	strcpy(copy, value);
	ports = strchr(copy, ':');
	if (ports != NULL)
		*ports++ = '\0';
	if (inet_pton(AF_INET, copy, &in) != 1 || ((uint8_t *) &in)[0] != 127) {
		note(tracee, ERROR, USER, "--carapace-lo: the address must be in 127.0.0.0/8");
		return -1;
	}
	memcpy(lo_addr, &in, 4);
	n_deny = 0;
	for (port = ports != NULL ? strtok_r(ports, ",", &save) : NULL; port != NULL; port = strtok_r(NULL, ",", &save)) {
		char *end;
		long p = strtol(port, &end, 10);
		if (*end != '\0' || p < 1 || p > 65535 || n_deny == MAX_DENY) {
			note(tracee, ERROR, USER, "--carapace-lo: bad port list (at most %d ports)", MAX_DENY);
			return -1;
		}
		deny[n_deny++] = (uint16_t) p;
	}
	return initialize_extension(tracee, carapace_lo_callback, NULL);
}

int carapace_lo_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
	case INHERIT_CHILD: {
		LoState *state = talloc_zero(extension, LoState);
		if (state == NULL)
			return -1;
		state->pending = -1;
		extension->config = state;
		if (event == INITIALIZATION)
			extension->filtered_sysnums = filtered_sysnums;
		return 0;
	}

	case INHERIT_PARENT:
		return 1;	/* a state of its own (INHERIT_CHILD) */

	case SYSCALL_ENTER_END:
		if ((int) data1 < 0)
			return 0;
		return handle_enter(TRACEE(extension), talloc_get_type_abort(extension->config, LoState));

	case SYSCALL_EXIT_END:
		handle_exit(TRACEE(extension), talloc_get_type_abort(extension->config, LoState));
		return 0;

	default:
		return 0;
	}
}
