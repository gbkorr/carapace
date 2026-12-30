/* --ratbox-abstract=TAG: a private abstract Unix socket namespace.
 *
 * Abstract socket names ("@name": sun_path[0] == '\0') are global to the
 * network namespace, i.e. to the whole phone, and proot doesn't translate
 * them.  Guest X clients try "@/tmp/.X11-unix/X0" before the socket file,
 * so they could reach another app's X server, and any app could
 * impersonate guest services that listen there (D-Bus does by default).
 *
 * Every abstract name the guest uses is prefixed with "ratbox.TAG:" on
 * the way in (bind, connect, sendto, sendmsg) and the prefix is removed
 * on the way out (getsockname, getpeername, accept, recvfrom, recvmsg).
 * Guest processes sharing a TAG see each other's abstract sockets as
 * usual; they can't reach any host abstract socket, and host apps would
 * have to guess the TAG to squat on a guest name.  The app passes a
 * random TAG per session (the same to every proot it starts in that
 * session).  Not handled: sendmmsg destinations, and names the kernel
 * autobinds (they are left unprefixed, so a guest peer can't connect to
 * one by name).
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <stddef.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "syscall/seccomp.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
#include "tracee/abi.h"
#include "tracee/tracee.h"
#include "cli/note.h"

#define OFFSETOF_PATH offsetof(struct sockaddr_un, sun_path)
#define SIZEOF_PATH sizeof(((struct sockaddr_un *) 0)->sun_path)
/* struct msghdr on LP64: msg_name at 0, msg_namelen at 8.  */
#define MSGHDR_SIZE 56
#define MSGHDR_NAMELEN 8

typedef struct {
	char prefix[64];
	size_t length;
	/* Size of the caller's address buffer, recorded at syscall entry for
	 * the syscalls that return an address.  -1: nothing to do.  */
	int pending_size;
} AbstractConfig;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_bind,		0 },
	{ PR_connect,		0 },
	{ PR_sendto,		0 },
	{ PR_sendmsg,		0 },
	{ PR_getsockname,	FILTER_SYSEXIT },
	{ PR_getpeername,	FILTER_SYSEXIT },
	{ PR_accept,		FILTER_SYSEXIT },
	{ PR_accept4,		FILTER_SYSEXIT },
	/* No FILTER_SYSEXIT: the exit stop is asked for at the entry, only
	 * when an address can come back (see want_exit()).  */
	{ PR_recvfrom,		0 },
	{ PR_recvmsg,		0 },
	FILTERED_SYSNUM_END,
};

/* recvfrom/recvmsg: stop at the exit only if the caller gave a buffer
 * large enough to receive one of our prefixed names (an abstract source
 * address can only be stripped then).  Most receives give none (recv(),
 * libxcb, libdbus, PipeWire, Firefox's IPC: msg_name NULL), and they
 * now cost proot one stop instead of two.  The other syscalls of the
 * list stop at their exit for proot's own sake anyway.  */
static void want_exit(Tracee *tracee, AbstractConfig *config, word_t address)
{
	if (address == 0 || config->pending_size < (int) (OFFSETOF_PATH + 1 + config->length)) {
		config->pending_size = -1;
		return;
	}
	tracee->sysexit_pending = true;
	tracee->restart_how = PTRACE_SYSCALL;
}

/* Rewrite the abstract address at @address (@size bytes) into a prefixed
 * copy in the tracee's memory.  Returns 1 with *@address and *@size updated,
 * 0 if there's nothing to do, -errno on error.  */
static int prefix_address(Tracee *tracee, const AbstractConfig *config, word_t *address, word_t *size)
{
	struct sockaddr_un sockaddr;
	size_t name_length;
	word_t copy;

	if (*address == 0 || *size <= OFFSETOF_PATH + 1 || *size > sizeof(sockaddr))
		return 0;
	memset(&sockaddr, 0, sizeof(sockaddr));
	if (read_data(tracee, &sockaddr, *address, *size) < 0)
		return 0;
	if (sockaddr.sun_family != AF_UNIX || sockaddr.sun_path[0] != '\0')
		return 0;

	name_length = *size - OFFSETOF_PATH - 1;
	if (1 + config->length + name_length > SIZEOF_PATH)
		return -EINVAL;
	memmove(sockaddr.sun_path + 1 + config->length, sockaddr.sun_path + 1, name_length);
	memcpy(sockaddr.sun_path + 1, config->prefix, config->length);

	copy = alloc_mem(tracee, sizeof(sockaddr));
	if (copy == 0)
		return -EFAULT;
	if (write_data(tracee, copy, &sockaddr, sizeof(sockaddr)) < 0)
		return -EFAULT;

	*address = copy;
	*size += config->length;
	return 1;
}

static int handle_sendmsg(Tracee *tracee, const AbstractConfig *config)
{
	uint8_t msghdr[MSGHDR_SIZE];
	word_t name, copy;
	uint32_t namelen;
	word_t size;
	int status;

	if (read_data(tracee, msghdr, peek_reg(tracee, CURRENT, SYSARG_2), sizeof(msghdr)) < 0)
		return 0;
	memcpy(&name, msghdr, sizeof(name));
	memcpy(&namelen, msghdr + MSGHDR_NAMELEN, sizeof(namelen));
	size = namelen;

	status = prefix_address(tracee, config, &name, &size);
	if (status <= 0)
		return status;

	namelen = size;
	memcpy(msghdr, &name, sizeof(name));
	memcpy(msghdr + MSGHDR_NAMELEN, &namelen, sizeof(namelen));
	copy = alloc_mem(tracee, sizeof(msghdr));
	if (copy == 0 || write_data(tracee, copy, msghdr, sizeof(msghdr)) < 0)
		return -EFAULT;
	poke_reg(tracee, SYSARG_2, copy);
	return 0;
}

static int handle_enter(Tracee *tracee, AbstractConfig *config)
{
	word_t address, size;
	Reg address_arg, size_arg;
	int status;

	config->pending_size = -1;

	switch (get_sysnum(tracee, ORIGINAL)) {
	case PR_bind:
	case PR_connect:
		address_arg = SYSARG_2;
		size_arg = SYSARG_3;
		break;

	case PR_sendto:
		address_arg = SYSARG_5;
		size_arg = SYSARG_6;
		break;

	case PR_sendmsg:
		return handle_sendmsg(tracee, config);

	case PR_getsockname:
	case PR_getpeername:
	case PR_accept:
	case PR_accept4:
	case PR_recvfrom: {
		bool recvfrom = get_sysnum(tracee, ORIGINAL) == PR_recvfrom;
		word_t length = peek_reg(tracee, ORIGINAL, recvfrom ? SYSARG_6 : SYSARG_3);
		if (length != 0) {
			int value = peek_int32(tracee, length);
			config->pending_size = errno == 0 ? value : -1;
		}
		if (recvfrom)
			want_exit(tracee, config, peek_reg(tracee, ORIGINAL, SYSARG_5));
		return 0;
	}

	case PR_recvmsg: {
		uint8_t msghdr[MSGHDR_SIZE];
		uint32_t namelen;
		word_t name;

		if (read_data(tracee, msghdr, peek_reg(tracee, ORIGINAL, SYSARG_2), sizeof(msghdr)) < 0)
			return 0;
		memcpy(&name, msghdr, sizeof(name));
		memcpy(&namelen, msghdr + MSGHDR_NAMELEN, sizeof(namelen));
		if (name != 0)
			config->pending_size = namelen > sizeof(struct sockaddr_un) ? (int) sizeof(struct sockaddr_un) : (int) namelen;
		want_exit(tracee, config, name);
		return 0;
	}

	default:
		return 0;
	}

	address = peek_reg(tracee, CURRENT, address_arg);
	size = peek_reg(tracee, CURRENT, size_arg);
	status = prefix_address(tracee, config, &address, &size);
	if (status <= 0)
		return status;
	poke_reg(tracee, address_arg, address);
	poke_reg(tracee, size_arg, size);
	return 0;
}

/* The address the kernel wrote at @address (buffer of config->pending_size
 * bytes, actual length *@length): remove our prefix.  Returns the new
 * length, or -1 if unchanged.  */
static int strip_address(Tracee *tracee, const AbstractConfig *config, word_t address, int length)
{
	struct sockaddr_un sockaddr;
	int readable = length;

	if (address == 0 || config->pending_size < 0)
		return -1;
	if (readable > config->pending_size)
		readable = config->pending_size;
	if (readable > (int) sizeof(sockaddr))
		readable = sizeof(sockaddr);
	if (readable < (int) (OFFSETOF_PATH + 1 + config->length))
		return -1;

	memset(&sockaddr, 0, sizeof(sockaddr));
	if (read_data(tracee, &sockaddr, address, readable) < 0)
		return -1;
	if (sockaddr.sun_family != AF_UNIX || sockaddr.sun_path[0] != '\0'
	    || memcmp(sockaddr.sun_path + 1, config->prefix, config->length) != 0)
		return -1;

	memmove(sockaddr.sun_path + 1, sockaddr.sun_path + 1 + config->length,
		SIZEOF_PATH - 1 - config->length);
	length -= config->length;
	readable = length < config->pending_size ? length : config->pending_size;
	if (readable > (int) sizeof(sockaddr))
		readable = sizeof(sockaddr);
	if (write_data(tracee, address, &sockaddr, readable) < 0)
		return -1;
	return length;
}

static void handle_exit(Tracee *tracee, AbstractConfig *config)
{
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
	int result = (int) peek_reg(tracee, CURRENT, SYSARG_RESULT);
	word_t address, length_address;
	int length;

	if (config->pending_size < 0 || result < 0)
		goto end;

	if (sysnum == PR_recvmsg) {
		word_t msghdr = peek_reg(tracee, ORIGINAL, SYSARG_2);
		uint32_t namelen;

		address = peek_word(tracee, msghdr);
		if (errno != 0)
			goto end;
		namelen = peek_uint32(tracee, msghdr + MSGHDR_NAMELEN);
		if (errno != 0)
			goto end;
		length = strip_address(tracee, config, address, namelen);
		if (length >= 0)
			poke_uint32(tracee, msghdr + MSGHDR_NAMELEN, length);
		goto end;
	}

	address = peek_reg(tracee, ORIGINAL, sysnum == PR_recvfrom ? SYSARG_5 : SYSARG_2);
	length_address = peek_reg(tracee, ORIGINAL, sysnum == PR_recvfrom ? SYSARG_6 : SYSARG_3);
	if (length_address == 0)
		goto end;
	length = peek_int32(tracee, length_address);
	if (errno != 0)
		goto end;
	length = strip_address(tracee, config, address, length);
	if (length >= 0)
		poke_int32(tracee, length_address, length);
end:
	config->pending_size = -1;
}

int ratbox_option_abstract(Tracee *tracee, const Cli *cli UNUSED, const char *value)
{
	if (value == NULL || value[0] == '\0' || strlen(value) > 40) {
		note(tracee, ERROR, USER, "--ratbox-abstract needs a tag of 1 to 40 characters");
		return -1;
	}
	if (initialize_extension(tracee, ratbox_abstract_callback, value) < 0) {
		note(tracee, ERROR, INTERNAL, "--ratbox-abstract not initialized");
		return -1;
	}
	return 0;
}

int ratbox_abstract_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION: {
		AbstractConfig *config = talloc_zero(extension, AbstractConfig);
		if (config == NULL)
			return -1;
		snprintf(config->prefix, sizeof(config->prefix), "ratbox.%s:", (const char *) data1);
		config->length = strlen(config->prefix);
		config->pending_size = -1;
		extension->config = config;
		extension->filtered_sysnums = filtered_sysnums;
		return 0;
	}

	case INHERIT_PARENT:
		return 1;

	case INHERIT_CHILD: {
		Extension *parent = (Extension *) data1;
		extension->config = talloc_memdup(extension, parent->config, sizeof(AbstractConfig));
		if (extension->config == NULL)
			return -1;
		talloc_set_name_const(extension->config, "AbstractConfig");
		((AbstractConfig *) extension->config)->pending_size = -1;
		return 0;
	}

	case SYSCALL_ENTER_END: {
		Tracee *tracee = TRACEE(extension);
		if ((int) data1 < 0)
			return 0;
		return handle_enter(tracee, talloc_get_type_abort(extension->config, AbstractConfig));
	}

	case SYSCALL_EXIT_END:
		handle_exit(TRACEE(extension), talloc_get_type_abort(extension->config, AbstractConfig));
		return 0;

	default:
		return 0;
	}
}
