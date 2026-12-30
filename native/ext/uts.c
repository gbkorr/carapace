/* The guest's host name, part of --ratbox-ids.
 *
 * Under proot, uname() reports the host's node name, which is Android's
 * "localhost", so shell prompts, sudo, gethostname() and X clients don't
 * see the guest's /etc/hostname.  And sethostname() / setdomainname() are
 * trapped by Android's app seccomp filter (ENOSYS) or refused (EPERM).
 *
 * Here the node name comes from the rootfs's /etc/hostname (first word of
 * its first line, "ratbox" if it's missing or empty), read once at the
 * first query.  sethostname() / setdomainname() by fake root change the
 * emulated names for the rest of this proot instance (every guest process
 * it traces, as on a machine until reboot); others get EPERM.  The domain
 * name starts as "(none)", the kernel's default.  /proc/sys/kernel/
 * {hostname,domainname} report the same names (proc.c).
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "path/binding.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "syscall/seccomp.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
#include "tracee/seccomp.h"

#define UTS_LEN 64		/* __NEW_UTS_LEN */
#define DEFAULT_HOSTNAME "ratbox"

typedef struct {
	bool pending;		/* a set*name() emulated at sysenter */
} UtsConfig;

static bool enabled;
static bool loaded;
static char hostname[UTS_LEN + 1];
static char domainname[UTS_LEN + 1] = "(none)";

static FilteredSysnum filtered_sysnums[] = {
	{ PR_uname,		FILTER_SYSEXIT },
	{ PR_sethostname,	FILTER_SYSEXIT },
	{ PR_setdomainname,	FILTER_SYSEXIT },
	FILTERED_SYSNUM_END,
};

/* The host name in the guest's /etc/hostname, or the default.  The file
 * is read on the host side, below the root binding (not through a guest
 * symlink or another binding over it).  */
static void load(Tracee *tracee)
{
	const char *root = get_root(tracee);
	char path[PATH_MAX], buffer[256];
	ssize_t size = -1;
	size_t start, length;
	int fd;

	loaded = true;
	strcpy(hostname, DEFAULT_HOSTNAME);
	if (root == NULL || snprintf(path, PATH_MAX, "%s/etc/hostname", root) >= PATH_MAX)
		return;
	fd = open(path, O_RDONLY | O_NOFOLLOW | O_CLOEXEC);
	if (fd >= 0) {
		size = read(fd, buffer, sizeof(buffer) - 1);
		close(fd);
	}
	if (size <= 0)
		return;
	buffer[size] = '\0';
	start = strspn(buffer, " \t");
	length = strcspn(buffer + start, " \t\r\n");
	if (length == 0 || length > UTS_LEN)
		return;
	memcpy(hostname, buffer + start, length);
	hostname[length] = '\0';
}

const char *ratbox_hostname(Tracee *tracee)
{
	if (!enabled)
		return NULL;
	if (!loaded)
		load(tracee);
	return hostname;
}

const char *ratbox_domainname(Tracee *tracee UNUSED)
{
	return enabled ? domainname : NULL;
}

/* uname(): replace the host's node and domain names (struct
 * new_utsname: six fields of 65 bytes; nodename is the 2nd, domainname
 * the 6th).  */
static void handle_uname_exit(Tracee *tracee)
{
	char field[UTS_LEN + 1];
	word_t address;

	if ((int) peek_reg(tracee, CURRENT, SYSARG_RESULT) != 0)
		return;
	address = peek_reg(tracee, ORIGINAL, SYSARG_1);

	memset(field, 0, sizeof(field));
	strcpy(field, ratbox_hostname(tracee));
	if (write_data(tracee, address + 1 * (UTS_LEN + 1), field, sizeof(field)) < 0)
		return;
	memset(field, 0, sizeof(field));
	strcpy(field, domainname);
	(void) write_data(tracee, address + 5 * (UTS_LEN + 1), field, sizeof(field));
}

/* sethostname()/setdomainname(), arguments from the @regs registers.
 * The kernel's order of checks: privilege, length, then the copy.  */
static UtsConfig *uts_config(Extension *extension)
{
	return talloc_get_type_abort(extension->config, UtsConfig);
}

static int emulate_setname(Tracee *tracee, RegVersion regs)
{
	bool host = get_sysnum(tracee, regs) == PR_sethostname;
	word_t address = peek_reg(tracee, regs, SYSARG_1);
	long length = (long) peek_reg(tracee, regs, SYSARG_2);
	char name[UTS_LEN + 1];

	if (!ratbox_fake_privileged(tracee))
		return -EPERM;
	if (length < 0 || length > UTS_LEN)
		return -EINVAL;
	memset(name, 0, sizeof(name));
	if (length > 0 && read_data(tracee, name, address, length) < 0)
		return -EFAULT;

	if (host) {
		if (!loaded)
			load(tracee);
		memcpy(hostname, name, sizeof(name));
	}
	else
		memcpy(domainname, name, sizeof(name));
	return 0;
}

int ratbox_uts_init(Tracee *tracee)
{
	if (initialize_extension(tracee, ratbox_uts_callback, NULL) < 0)
		return -1;
	enabled = true;
	return 0;
}

int ratbox_uts_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
		extension->config = talloc_zero(extension, UtsConfig);
		if (extension->config == NULL)
			return -1;
		extension->filtered_sysnums = filtered_sysnums;
		return 0;

	case INHERIT_PARENT:
		return 1;

	case INHERIT_CHILD:
		extension->config = talloc_zero(extension, UtsConfig);
		return extension->config == NULL ? -1 : 0;

	case SYSCALL_ENTER_START:
		uts_config(extension)->pending = false;
		return 0;

	case SYSCALL_ENTER_END: {
		Tracee *tracee = TRACEE(extension);
		Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
		int status;

		if ((int) data1 < 0 || (sysnum != PR_sethostname && sysnum != PR_setdomainname))
			return 0;
		status = emulate_setname(tracee, ORIGINAL);
		if (status < 0)
			return status;
		uts_config(extension)->pending = true;
		set_sysnum(tracee, PR_void);
		return 0;
	}

	case SYSCALL_EXIT_END: {
		Tracee *tracee = TRACEE(extension);
		UtsConfig *config = uts_config(extension);

		switch (get_sysnum(tracee, ORIGINAL)) {
		case PR_uname:
			handle_uname_exit(tracee);
			break;
		case PR_sethostname:
		case PR_setdomainname:
			if (config->pending) {
				config->pending = false;
				poke_reg(tracee, SYSARG_RESULT, 0);
			}
			break;
		default:
			break;
		}
		return 0;
	}

	/* Android's app seccomp filter traps both setters.  */
	case SIGSYS_OCC: {
		Tracee *tracee = TRACEE(extension);
		Sysnum sysnum = get_sysnum(tracee, CURRENT);

		if (sysnum != PR_sethostname && sysnum != PR_setdomainname)
			return 0;
		set_result_after_seccomp(tracee, (word_t) emulate_setname(tracee, CURRENT));
		return 2;
	}

	default:
		return 0;
	}
}
