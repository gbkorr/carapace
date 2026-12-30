/* --ratbox-net=FILE[:FILE...]: port mapping, destination rewrites and
 * a packet filter for the guest's inet sockets (Ratbox's;
 * native/README.md).
 *
 * Android gives apps no netfilter (iptables/nftables need root) and
 * refuses binds below 1024.  This extension does in proot what a Linux
 * firewall and a port redirect would do, at the socket calls.  It knows
 * nothing of Android or of who writes the rules:
 *
 *  - "port G H", "port LO-HI +OFFSET": a guest bind() to port G (TCP or
 *    UDP, any local address) binds host port H (G + OFFSET for a range)
 *    instead; connect/sendto/sendmsg to a local address (loopback,
 *    unspecified, one of the phone's own) on port G go to H; getsockname,
 *    getpeername, accept, recvfrom and recvmsg show G again (for a local
 *    peer).  The first matching line wins, so "port 22 8022" before
 *    "port 1-1023 +10000" maps 22 to 8022 and the rest to 10000 + G.
 *    sshd listens on "22" in the guest and on 8022 for the network, and
 *    the guest's own "ssh localhost" works.
 *  - "dnat A P HA HP": connect/sendto/sendmsg to A:P go to HA:HP (and
 *    replies from HA:HP look as if they came from A:P: glibc's resolver
 *    checks an answer's source).  E.g. a DNS forwarder outside the guest:
 *    "dnat 127.0.0.53 53 127.0.0.1 5354".  IPv4 and IPv6; a rule whose
 *    families can't be expressed in the caller's sockaddr is skipped.
 *  - "filter on", "default allow|deny", "allow|deny PROTO PORT CIDR"
 *    (PROTO tcp/udp/any, PORT a guest port, LO-HI or any, CIDR or any),
 *    first match wins as in ufw/iptables: an accept()ed TCP connection whose
 *    peer is refused is closed in the tracee with SO_LINGER 0 (the peer
 *    gets a reset) and the accept() runs again, as if the connection
 *    never came (EAGAIN for a non-blocking listener); a datagram from a
 *    refused peer is dropped the same way (the receive runs again, or
 *    EAGAIN).  Loopback peers are always allowed (ufw's "-i lo -j
 *    ACCEPT").  Replies pass as conntrack's ESTABLISHED would let them:
 *    datagrams on a connected socket, and datagrams from a peer the
 *    guest sent to (sendto/sendmsg/connect) within the last 180 s
 *    ("replies SECONDS" changes it; 0: off).  The local port is looked
 *    up on a copy of the tracee's socket (pidfd_getfd); if that fails
 *    (kernels before 5.6), it passes.
 *
 * The files' rules are joined in the order given (up to 4 files; a
 * missing one counts as empty).  Each is re-read when its mtime changes,
 * checked at most once a second.  The app writes one (the port map, the
 * DNS forwarder's dnat), the guest's ufw stand-in another (the filter).
 * Not done: sendmmsg/recvmmsg (not stopped at all: trapping them would
 * add a stop to every batched send and receive), outgoing rules, "limit"
 * (treated as allow), interfaces ("in on wlan0"), ICMP.  A guest socket
 * bound straight to a port that is the host side of a mapping (8022,
 * 10001-11023 with the table above) shows the mapped guest port in
 * getsockname.
 *
 * GPL-2.0-or-later.  */


#include <errno.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <netinet/in.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <arpa/inet.h>
#include <time.h>
#include <unistd.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "syscall/seccomp.h"
#include "syscall/chain.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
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
#define MAX_RULES 1024

/* An inet endpoint, IPv4 kept as v4 (also when it came IPv4-mapped).  */
typedef struct {
	int family;		/* AF_INET or AF_INET6 */
	uint8_t addr[16];	/* 4 or 16 bytes used */
	uint16_t port;		/* host order */
} Endpoint;

typedef struct {
	bool allow;
	int proto;		/* 0: any, else IPPROTO_TCP/UDP */
	uint16_t port_lo, port_hi;	/* 0, 0: any (guest view) */
	int family;		/* 0: any address */
	uint8_t addr[16];
	int prefix;
} Rule;

/* Guest ports lo..hi <-> host ports host..host + (hi - lo).  */
typedef struct {
	uint16_t lo, hi, host;
} PortMap;

#define MAX_FILES 4

typedef struct {
	Endpoint from, to;
} Dnat;

static struct {
	char paths[MAX_FILES][PATH_MAX];
	struct timespec mtimes[MAX_FILES];
	int nfiles;
	time_t checked;		/* CLOCK_MONOTONIC seconds */
	bool filter, default_allow;
	int replies;		/* seconds a sent-to peer's datagrams pass */
	Rule rules[MAX_RULES];
	int nrules;
	PortMap maps[64];
	int nmaps;
	Dnat dnats[16];
	int ndnats;
	/* The phone's own addresses, refreshed every 5 s.  */
	Endpoint own[32];
	int nown;
	time_t own_checked;
} net;

/* Per tracee: what the exit needs.  */
typedef struct {
	int pending;		/* -1 none; else the receive's buffer size */
	word_t namelen_orig;	/* msg_namelen / *addrlen before the call */
	int restarting;		/* chained exits until our restarted receive or accept */
} NetState;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_bind,		0 },
	{ PR_connect,		0 },
	{ PR_sendto,		0 },
	{ PR_sendmsg,		0 },
	{ PR_getsockname,	FILTER_SYSEXIT },
	{ PR_getpeername,	FILTER_SYSEXIT },
	{ PR_accept,		FILTER_SYSEXIT },
	{ PR_accept4,		FILTER_SYSEXIT },
	{ PR_recvfrom,		0 },
	{ PR_recvmsg,		0 },
	FILTERED_SYSNUM_END,
};

/* --- rules file --------------------------------------------------- */

static int parse_addr(const char *text, Endpoint *e)
{
	memset(e, 0, sizeof(*e));
	if (inet_pton(AF_INET, text, e->addr) == 1) {
		e->family = AF_INET;
		return 0;
	}
	if (inet_pton(AF_INET6, text, e->addr) == 1) {
		e->family = AF_INET6;
		return 0;
	}
	return -1;
}

/* One file's rules, appended to what's loaded.  */
static void load_file(const char *path)
{
	char line[256];
	FILE *file;

	file = fopen(path, "re");
	if (file == NULL)
		return;
	while (fgets(line, sizeof(line), file) != NULL) {
		char a[64], b[64], c[64], d[64], e[64];
		int n = sscanf(line, "%63s %63s %63s %63s %63s", a, b, c, d, e);

		if (n < 1 || a[0] == '#')
			continue;
		if (strcmp(a, "filter") == 0 && n >= 2)
			net.filter = strcmp(b, "on") == 0;
		else if (strcmp(a, "default") == 0 && n >= 2)
			net.default_allow = strcmp(b, "allow") == 0;
		else if (strcmp(a, "replies") == 0 && n >= 2)
			net.replies = atoi(b) < 0 ? 0 : atoi(b);
		else if (strcmp(a, "port") == 0 && n >= 3 && net.nmaps < 64) {
			/* "port G H" or "port LO-HI +OFFSET" */
			long lo, hi, host;
			char *end;

			lo = strtol(b, &end, 10);
			hi = *end == '-' ? strtol(end + 1, &end, 10) : lo;
			if (*end != '\0' || lo < 1 || hi < lo || hi > 65535)
				continue;
			host = c[0] == '+' ? lo + strtol(c + 1, &end, 10) : strtol(c, &end, 10);
			if (*end != '\0' || host < 1 || host + (hi - lo) > 65535 || (c[0] != '+' && hi != lo))
				continue;
			net.maps[net.nmaps].lo = lo;
			net.maps[net.nmaps].hi = hi;
			net.maps[net.nmaps].host = host;
			net.nmaps++;
		} else if (strcmp(a, "dnat") == 0 && n >= 5 && net.ndnats < 16) {
			Dnat *x = &net.dnats[net.ndnats];
			if (parse_addr(b, &x->from) == 0 && parse_addr(d, &x->to) == 0) {
				x->from.port = atoi(c);
				x->to.port = atoi(e);
				net.ndnats++;
			}
		} else if ((strcmp(a, "allow") == 0 || strcmp(a, "deny") == 0) && n >= 4 && net.nrules < MAX_RULES) {
			Rule *r = &net.rules[net.nrules];
			memset(r, 0, sizeof(*r));
			r->allow = a[0] == 'a';
			r->proto = strcmp(b, "tcp") == 0 ? IPPROTO_TCP : strcmp(b, "udp") == 0 ? IPPROTO_UDP : 0;
			if (strcmp(c, "any") != 0) {
				/* "N" or "LO-HI" */
				char *end;
				long lo = strtol(c, &end, 10), hi = lo;
				if (*end == '-')
					hi = strtol(end + 1, &end, 10);
				if (*end != '\0' || lo < 1 || hi < lo || hi > 65535)
					continue;
				r->port_lo = lo;
				r->port_hi = hi;
			}
			if (strcmp(d, "any") != 0) {
				Endpoint ep;
				char *slash = strchr(d, '/');
				if (slash != NULL)
					*slash = '\0';
				if (parse_addr(d, &ep) < 0)
					continue;
				r->family = ep.family;
				memcpy(r->addr, ep.addr, 16);
				r->prefix = slash != NULL ? atoi(slash + 1) : (ep.family == AF_INET ? 32 : 128);
				if (r->prefix < 0 || r->prefix > (ep.family == AF_INET ? 32 : 128))
					continue;
			}
			net.nrules++;
		}
	}
	fclose(file);
}

static void load_rules(void)
{
	int i;

	net.filter = false;
	net.default_allow = true;
	net.replies = 180;
	net.nrules = net.nmaps = net.ndnats = 0;
	for (i = 0; i < net.nfiles; i++)
		load_file(net.paths[i]);
}

static void refresh_rules(void)
{
	struct timespec now;
	bool changed = false;
	int i;

	clock_gettime(CLOCK_MONOTONIC_COARSE, &now);
	if (net.checked == now.tv_sec)
		return;
	net.checked = now.tv_sec;
	for (i = 0; i < net.nfiles; i++) {
		struct stat st;
		struct timespec mtime = { 0, 0 };

		if (stat(net.paths[i], &st) == 0) {
			mtime = st.st_mtim;
			if (mtime.tv_sec == 0 && mtime.tv_nsec == 0)
				mtime.tv_nsec = 1;	/* present, unlike a missing file */
		}
		if (mtime.tv_sec != net.mtimes[i].tv_sec || mtime.tv_nsec != net.mtimes[i].tv_nsec) {
			net.mtimes[i] = mtime;
			changed = true;
		}
	}
	if (changed)
		load_rules();
}

/* --- addresses ---------------------------------------------------- */

/* sockaddr bytes → Endpoint; false if not inet.  */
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
		static const uint8_t mapped[12] = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff };
		e->port = ntohs(in6->sin6_port);
		if (memcmp(&in6->sin6_addr, mapped, 12) == 0) {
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

/* Write @e's address and port back into the sockaddr bytes @raw (same
 * family as they had; an IPv4-mapped v6 address stays mapped).  */
static void from_endpoint(uint8_t *raw, const Endpoint *e)
{
	sa_family_t family;

	memcpy(&family, raw, sizeof(family));
	if (family == AF_INET) {
		struct sockaddr_in *in = (void *) raw;
		memcpy(&in->sin_addr, e->addr, 4);
		in->sin_port = htons(e->port);
	} else {
		struct sockaddr_in6 *in6 = (void *) raw;
		if (e->family == AF_INET) {
			static const uint8_t mapped[12] = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff };
			memcpy(&in6->sin6_addr, mapped, 12);
			memcpy(((uint8_t *) &in6->sin6_addr) + 12, e->addr, 4);
		} else
			memcpy(&in6->sin6_addr, e->addr, 16);
		in6->sin6_port = htons(e->port);
	}
}

static bool same_addr(const Endpoint *a, const Endpoint *b)
{
	return a->family == b->family && memcmp(a->addr, b->addr, a->family == AF_INET ? 4 : 16) == 0;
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

static void refresh_own(void)
{
	struct timespec now;
	struct ifaddrs *list, *i;

	clock_gettime(CLOCK_MONOTONIC_COARSE, &now);
	if (net.own_checked != 0 && now.tv_sec - net.own_checked < 5)
		return;
	net.own_checked = now.tv_sec;
	net.nown = 0;
	if (getifaddrs(&list) < 0)
		return;
	for (i = list; i != NULL && net.nown < 32; i = i->ifa_next) {
		if (i->ifa_addr == NULL)
			continue;
		if (to_endpoint((const uint8_t *) i->ifa_addr,
				i->ifa_addr->sa_family == AF_INET ? sizeof(struct sockaddr_in) : sizeof(struct sockaddr_in6),
				&net.own[net.nown]))
			net.nown++;
	}
	freeifaddrs(list);
}

static bool is_local(const Endpoint *e)
{
	int i;

	if (is_loopback(e) || is_any(e))
		return true;
	refresh_own();
	for (i = 0; i < net.nown; i++)
		if (same_addr(e, &net.own[i]))
			return true;
	return false;
}

static int map_to_host(uint16_t port)
{
	int i;
	for (i = 0; i < net.nmaps; i++)
		if (net.maps[i].lo <= port && port <= net.maps[i].hi)
			return net.maps[i].host + (port - net.maps[i].lo);
	return -1;
}

/* The guest port whose mapping is host port @port, -1 if none.  */
static int map_to_guest(uint16_t port)
{
	int i;
	for (i = 0; i < net.nmaps; i++) {
		const PortMap *m = &net.maps[i];
		if (m->host <= port && port <= m->host + (m->hi - m->lo)) {
			int guest = m->lo + (port - m->host);
			if (map_to_host(guest) == port)	/* not shadowed by an earlier line */
				return guest;
		}
	}
	return -1;
}

/* Whether @e can be written into a sockaddr of @family: an IPv4 one
 * holds only IPv4, an IPv6 one either (IPv4-mapped).  */
static bool fits(int family, const Endpoint *e)
{
	return family == AF_INET6 || e->family == AF_INET;
}

/* Outgoing destination (connect/sendto/sendmsg) in a sockaddr of
 * @family: dnat, then the port map for local destinations.  True if @e
 * changed.  */
static bool rewrite_destination(int family, Endpoint *e)
{
	int i, port;

	for (i = 0; i < net.ndnats; i++)
		if (same_addr(e, &net.dnats[i].from) && e->port == net.dnats[i].from.port
		    && fits(family, &net.dnats[i].to)) {
			*e = net.dnats[i].to;
			return true;
		}
	if (net.nmaps > 0 && (port = map_to_host(e->port)) >= 0 && is_local(e)) {
		e->port = port;
		return true;
	}
	return false;
}

/* Incoming source or peer in a sockaddr of @family: the reverse.  True
 * if @e changed.  */
static bool rewrite_source(int family, Endpoint *e)
{
	int i, port;

	for (i = 0; i < net.ndnats; i++)
		if (same_addr(e, &net.dnats[i].to) && e->port == net.dnats[i].to.port
		    && fits(family, &net.dnats[i].from)) {
			*e = net.dnats[i].from;
			return true;
		}
	if (net.nmaps > 0 && (port = map_to_guest(e->port)) >= 0 && is_local(e)) {
		e->port = port;
		return true;
	}
	return false;
}

/* --- filter --------------------------------------------------------- */

static bool in_prefix(const Endpoint *e, const Rule *r)
{
	int bytes = r->prefix / 8, bits = r->prefix % 8;

	if (r->family == 0)
		return true;
	if (e->family != r->family)
		return false;
	if (memcmp(e->addr, r->addr, bytes) != 0)
		return false;
	if (bits == 0)
		return true;
	return ((e->addr[bytes] ^ r->addr[bytes]) & (0xff << (8 - bits))) == 0;
}

/* Peers the guest sent to lately (CLOCK_MONOTONIC seconds of the last
 * send): their datagrams are replies.  A small open-addressed table; a
 * full probe sequence drops its oldest entry.  */
#define PEERS 1024
#define PEER_PROBE 8

static struct {
	Endpoint e;
	time_t sent;		/* 0: empty */
} peers[PEERS];

static bool same_endpoint(const Endpoint *a, const Endpoint *b)
{
	return a->family == b->family && a->port == b->port
		&& memcmp(a->addr, b->addr, a->family == AF_INET ? 4 : 16) == 0;
}

static unsigned peer_slot(const Endpoint *e)
{
	uint32_t h = 2166136261u;
	int i;

	for (i = 0; i < (e->family == AF_INET ? 4 : 16); i++)
		h = (h ^ e->addr[i]) * 16777619u;
	h = (h ^ (e->port & 0xff)) * 16777619u;
	h = (h ^ (e->port >> 8)) * 16777619u;
	return h % PEERS;
}

static time_t seconds(void)
{
	struct timespec now;

	clock_gettime(CLOCK_MONOTONIC_COARSE, &now);
	return now.tv_sec + 1;	/* never 0 */
}

static void remember_peer(const Endpoint *e)
{
	unsigned i, slot = peer_slot(e), victim = slot;

	for (i = 0; i < PEER_PROBE; i++) {
		unsigned k = (slot + i) % PEERS;
		if (peers[k].sent != 0 && same_endpoint(&peers[k].e, e)) {
			peers[k].sent = seconds();
			return;
		}
		if (peers[k].sent < peers[victim].sent)
			victim = k;
	}
	peers[victim].e = *e;
	peers[victim].sent = seconds();
}

static bool sent_to(const Endpoint *e)
{
	unsigned i, slot = peer_slot(e);

	for (i = 0; i < PEER_PROBE; i++) {
		unsigned k = (slot + i) % PEERS;
		if (peers[k].sent != 0 && same_endpoint(&peers[k].e, e))
			return seconds() - peers[k].sent <= net.replies;
	}
	return false;
}

/* Whether a connection or datagram from @peer to the guest's @port
 * (guest view) over @proto passes.  */
static bool allowed(int proto, const Endpoint *peer, uint16_t port)
{
	int i;

	if (!net.filter || is_loopback(peer))
		return true;
	for (i = 0; i < net.nrules; i++) {
		const Rule *r = &net.rules[i];
		if ((r->proto == 0 || r->proto == proto) && (r->port_lo == 0 || (port >= r->port_lo && port <= r->port_hi))
		    && in_prefix(peer, r))
			return r->allow;
	}
	return net.default_allow;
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

/* Decide for the socket @fd of @tracee whose peer is @peer (null: ask
 * the socket).  True if it passes.  */
static bool fd_allowed(const Tracee *tracee, int fd, const Endpoint *peer, bool *nonblocking)
{
	struct sockaddr_storage storage;
	socklen_t length;
	Endpoint local, remote;
	int copy, type = 0, guest;
	socklen_t type_length = sizeof(type);
	bool result = true;

	copy = copy_fd(tracee, fd);
	if (copy < 0)
		return true;	/* can't tell: fail open (a prototype) */
	length = sizeof(storage);
	if (getsockname(copy, (struct sockaddr *) &storage, &length) < 0
	    || !to_endpoint((const uint8_t *) &storage, length, &local))
		goto end;
	if (peer == NULL) {
		length = sizeof(storage);
		if (getpeername(copy, (struct sockaddr *) &storage, &length) < 0
		    || !to_endpoint((const uint8_t *) &storage, length, &remote))
			goto end;
		peer = &remote;
	}
	(void) getsockopt(copy, SOL_SOCKET, SO_TYPE, &type, &type_length);
	if (type == SOCK_DGRAM) {
		/* A connected datagram socket gets only its peer's datagrams:
		 * replies, like conntrack's ESTABLISHED.  */
		length = sizeof(storage);
		if (getpeername(copy, (struct sockaddr *) &storage, &length) == 0)
			goto end;
	}
	if (nonblocking != NULL)
		*nonblocking = (fcntl(copy, F_GETFL) & O_NONBLOCK) != 0;
	guest = map_to_guest(local.port);
	result = allowed(type == SOCK_DGRAM ? IPPROTO_UDP : IPPROTO_TCP, peer,
			 guest >= 0 ? guest : local.port);
	if (!result && type == SOCK_STREAM) {
		/* Reset, not FIN, when the tracee's close drops the last
		 * reference.  */
		struct linger linger = { 1, 0 };
		(void) setsockopt(copy, SOL_SOCKET, SO_LINGER, &linger, sizeof(linger));
	}
end:
	close(copy);
	return result;
}

/* --- syscalls ------------------------------------------------------- */

/* Rewrite the sockaddr at *@address (@size bytes) in the tracee into a
 * new copy if @rewrite changes it.  Returns 1 if a copy was made.  */
static int rewrite_in(Tracee *tracee, word_t *address, word_t size, bool bind)
{
	uint8_t raw[sizeof(struct sockaddr_in6)];
	Endpoint e;
	word_t copy;
	int port;

	if (*address == 0 || size < sizeof(struct sockaddr_in) || size > 128)
		return 0;
	memset(raw, 0, sizeof(raw));
	if (read_data(tracee, raw, *address, size < sizeof(raw) ? size : sizeof(raw)) < 0)
		return 0;
	if (!to_endpoint(raw, size < sizeof(raw) ? size : sizeof(raw), &e))
		return 0;
	if (bind) {
		if ((port = map_to_host(e.port)) < 0)
			return 0;
		e.port = port;
	} else {
		bool changed = rewrite_destination(((const struct sockaddr *) raw)->sa_family, &e);
		if (net.filter && net.replies > 0 && !is_loopback(&e))
			remember_peer(&e);	/* its datagrams are replies */
		if (!changed)
			return 0;
	}
	from_endpoint(raw, &e);
	copy = alloc_mem(tracee, sizeof(raw));
	if (copy == 0 || write_data(tracee, copy, raw, size < sizeof(raw) ? size : sizeof(raw)) < 0)
		return -EFAULT;
	*address = copy;
	return 1;
}

static int handle_sendmsg(Tracee *tracee)
{
	uint8_t msghdr[MSGHDR_SIZE];
	word_t name, copy;
	uint32_t namelen;

	if (read_data(tracee, msghdr, peek_reg(tracee, CURRENT, SYSARG_2), sizeof(msghdr)) < 0)
		return 0;
	memcpy(&name, msghdr, sizeof(name));
	memcpy(&namelen, msghdr + MSGHDR_NAMELEN, sizeof(namelen));
	if (rewrite_in(tracee, &name, namelen, false) <= 0)
		return 0;
	memcpy(msghdr, &name, sizeof(name));
	copy = alloc_mem(tracee, sizeof(msghdr));
	if (copy == 0 || write_data(tracee, copy, msghdr, sizeof(msghdr)) < 0)
		return -EFAULT;
	poke_reg(tracee, SYSARG_2, copy);
	return 0;
}

static int handle_enter(Tracee *tracee, NetState *state)
{
	word_t address;
	int status;

	state->pending = -1;
	refresh_rules();
	if (!net.filter && net.nmaps == 0 && net.ndnats == 0)
		return 0;

	switch (get_sysnum(tracee, ORIGINAL)) {
	case PR_bind:
	case PR_connect:
		address = peek_reg(tracee, CURRENT, SYSARG_2);
		status = rewrite_in(tracee, &address, peek_reg(tracee, CURRENT, SYSARG_3),
				    get_sysnum(tracee, ORIGINAL) == PR_bind);
		if (status > 0)
			poke_reg(tracee, SYSARG_2, address);
		return status < 0 ? status : 0;

	case PR_sendto:
		address = peek_reg(tracee, CURRENT, SYSARG_5);
		status = rewrite_in(tracee, &address, peek_reg(tracee, CURRENT, SYSARG_6), false);
		if (status > 0)
			poke_reg(tracee, SYSARG_5, address);
		return status < 0 ? status : 0;

	case PR_sendmsg:
		return handle_sendmsg(tracee);

	case PR_recvfrom: {
		word_t length = peek_reg(tracee, ORIGINAL, SYSARG_6);
		if (peek_reg(tracee, ORIGINAL, SYSARG_5) == 0 || length == 0)
			return 0;
		state->namelen_orig = peek_uint32(tracee, length);
		if (errno != 0)
			return 0;
		state->pending = (int) state->namelen_orig;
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
		state->namelen_orig = namelen;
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
			int value = peek_int32(tracee, length);
			state->pending = errno == 0 ? value : -1;
			state->namelen_orig = value;
		} else
			state->pending = 0;
		return 0;
	}

	default:
		return 0;
	}
}

/* The sockaddr the kernel wrote at @address (buffer @size, actual
 * @length): apply @local (getsockname: host→guest port) or the source
 * rewrite.  Fills *@e with the address as the kernel gave it.  */
static bool fix_address(Tracee *tracee, word_t address, int size, int length, bool local, Endpoint *e)
{
	uint8_t raw[sizeof(struct sockaddr_in6)];
	int readable = length < size ? length : size;
	Endpoint changed;
	int port;

	if (address == 0 || readable < (int) sizeof(struct sockaddr_in))
		return false;
	if (readable > (int) sizeof(raw))
		readable = sizeof(raw);
	memset(raw, 0, sizeof(raw));
	if (read_data(tracee, raw, address, readable) < 0 || !to_endpoint(raw, readable, e))
		return false;
	changed = *e;
	if (local) {
		if ((port = map_to_guest(e->port)) < 0)
			return true;
		changed.port = port;
	} else if (!rewrite_source(((const struct sockaddr *) raw)->sa_family, &changed))
		return true;
	from_endpoint(raw, &changed);
	(void) write_data(tracee, address, raw, readable);
	return true;
}

static void handle_exit(Tracee *tracee, NetState *state)
{
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
	long result = (long) peek_reg(tracee, CURRENT, SYSARG_RESULT);
	word_t address, length_address;
	Endpoint e;
	int length;

	if (state->pending < 0 || result < 0)
		goto end;

	switch (sysnum) {
	case PR_accept:
	case PR_accept4:
		/* Filter first, on the real peer.  */
		if (net.filter && !fd_allowed(tracee, (int) result, NULL, NULL)) {
			/* Close it (a reset: SO_LINGER 0) in the tracee, then
			 * accept again as if it never came (EAGAIN for a
			 * non-blocking listener).  */
			bool nonblocking = false;
			int listener = copy_fd(tracee, (int) peek_reg(tracee, ORIGINAL, SYSARG_1));

			if (listener >= 0) {
				nonblocking = (fcntl(listener, F_GETFL) & O_NONBLOCK) != 0;
				close(listener);
			}
			VERBOSE(tracee, 1, "ratbox-net: refused a connection (fd %ld)", result);
			if (register_chained_syscall(tracee, PR_close, result, 0, 0, 0, 0, 0) < 0)
				goto end;
			if (nonblocking) {
				force_chain_final_result(tracee, (word_t) -EAGAIN);
				goto end;
			}
			length_address = peek_reg(tracee, ORIGINAL, SYSARG_3);
			if (length_address != 0)
				poke_int32(tracee, length_address, (int32_t) state->namelen_orig);
			if (restart_original_syscall(tracee) == 0) {
				state->restarting = 2;	/* the close's exit, then the accept's */
				return;
			}
			force_chain_final_result(tracee, (word_t) -ECONNABORTED);
			goto end;
		}
		/* Fall through: the peer as the guest sees it.  */
	case PR_getsockname:
	case PR_getpeername:
		address = peek_reg(tracee, ORIGINAL, SYSARG_2);
		length_address = peek_reg(tracee, ORIGINAL, SYSARG_3);
		if (length_address == 0)
			goto end;
		length = peek_int32(tracee, length_address);
		if (errno != 0)
			goto end;
		(void) fix_address(tracee, address, state->pending, length, sysnum == PR_getsockname, &e);
		goto end;

	case PR_recvfrom:
	case PR_recvmsg: {
		word_t msghdr = 0;
		bool nonblocking = false;
		if (sysnum == PR_recvmsg) {
			msghdr = peek_reg(tracee, ORIGINAL, SYSARG_2);
			address = peek_word(tracee, msghdr);
			if (errno != 0)
				goto end;
			length = peek_uint32(tracee, msghdr + MSGHDR_NAMELEN);
		} else {
			address = peek_reg(tracee, ORIGINAL, SYSARG_5);
			length = peek_int32(tracee, peek_reg(tracee, ORIGINAL, SYSARG_6));
		}
		if (errno != 0)
			goto end;
		if (!fix_address(tracee, address, state->pending, length, false, &e))
			goto end;
		if (net.filter && !is_loopback(&e) && !(net.replies > 0 && sent_to(&e))
		    && !fd_allowed(tracee, (int) peek_reg(tracee, ORIGINAL, SYSARG_1), &e, &nonblocking)) {
			/* Drop the datagram: EAGAIN for a non-blocking receive
			 * (the caller polls again), else receive again, with
			 * the caller's original address length.  */
			VERBOSE(tracee, 1, "ratbox-net: dropped a datagram");
			if (nonblocking || (peek_reg(tracee, ORIGINAL, sysnum == PR_recvmsg ? SYSARG_3 : SYSARG_4) & MSG_DONTWAIT)) {
				poke_reg(tracee, SYSARG_RESULT, (word_t) -EAGAIN);
				goto end;
			}
			if (sysnum == PR_recvmsg)
				poke_uint32(tracee, msghdr + MSGHDR_NAMELEN, (uint32_t) state->namelen_orig);
			else
				poke_uint32(tracee, peek_reg(tracee, ORIGINAL, SYSARG_6), (uint32_t) state->namelen_orig);
			if (restart_original_syscall(tracee) == 0) {
				state->restarting = 1;
				return;	/* keep pending for the chained exit */
			}
		}
		goto end;
	}

	default:
		goto end;
	}
end:
	state->pending = -1;
	state->restarting = 0;
}

int ratbox_option_net(Tracee *tracee, const Cli *cli UNUSED, const char *value)
{
	const char *start = value;

	if (value == NULL || value[0] == '\0') {
		note(tracee, ERROR, USER, "--ratbox-net needs a rules file path");
		return -1;
	}
	net.nfiles = 0;
	while (*start != '\0') {
		const char *end = strchrnul(start, ':');
		size_t length = end - start;

		if (length == 0 || length >= PATH_MAX || net.nfiles == MAX_FILES) {
			note(tracee, ERROR, USER, "--ratbox-net: at most 4 files, each a non-empty path");
			return -1;
		}
		memcpy(net.paths[net.nfiles], start, length);
		net.paths[net.nfiles][length] = '\0';
		net.nfiles++;
		start = *end == ':' ? end + 1 : end;
	}
	if (initialize_extension(tracee, ratbox_net_callback, value) < 0) {
		note(tracee, ERROR, INTERNAL, "--ratbox-net not initialized");
		return -1;
	}
	return 0;
}

int ratbox_net_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION: {
		NetState *state = talloc_zero(extension, NetState);
		if (state == NULL)
			return -1;
		state->pending = -1;
		extension->config = state;
		extension->filtered_sysnums = filtered_sysnums;
		return 0;
	}

	case INHERIT_PARENT:
		return 1;

	case INHERIT_CHILD: {
		NetState *state = talloc_zero(extension, NetState);
		if (state == NULL)
			return -1;
		state->pending = -1;
		extension->config = state;
		return 0;
	}

	case SYSCALL_ENTER_END: {
		if ((int) data1 < 0)
			return 0;
		return handle_enter(TRACEE(extension), talloc_get_type_abort(extension->config, NetState));
	}

	case SYSCALL_CHAINED_EXIT: {
		NetState *state = talloc_get_type_abort(extension->config, NetState);
		if (state->restarting > 0 && --state->restarting == 0)
			handle_exit(TRACEE(extension), state);
		return 0;
	}

	case SYSCALL_EXIT_END:
		handle_exit(TRACEE(extension), talloc_get_type_abort(extension->config, NetState));
		return 0;

	default:
		return 0;
	}
}
