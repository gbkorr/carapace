/* ENOENT for what Android hides in /proc and /sys (part of --ratbox-proc
 * and --ratbox-sys).
 *
 * Android's SELinux policy denies apps even stat(2) of many /proc entries
 * (/proc/cgroups, /proc/pressure/..., /proc/net/..., other apps'
 * /proc/<pid>, ...), so a lookup there fails with EACCES (or EPERM).  On
 * Linux these files are world-readable, and programs treat a lookup error
 * other than ENOENT as fatal: C++'s std::filesystem::exists() and
 * status() throw on it (GNOME System Monitor aborted at start on
 * /proc/cgroups), Python's pathlib exists() raises, Go's os.IsNotExist()
 * says no.  To the guest such an entry doesn't exist: a lookup (stat,
 * access, readlink, getxattr, chdir, or a read-only open) of a path below
 * the guest's /proc or /sys whose host lstat(2) fails with EACCES or
 * EPERM fails with ENOENT, without reaching the host.  An entry the host
 * shows but won't let us read (lstat works, open doesn't) still fails
 * with EACCES, as an unreadable file does; so do writes.
 *
 * Paths the --ratbox-proc table or the --ratbox-sys tree answer aren't
 * host paths below /proc or /sys and are left alone.  It costs proot one
 * lstat(2) per lookup below /proc or /sys, and no ptrace stop.
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>

#include "ext/ratbox.h"
#include "path/binding.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
#include "cli/note.h"

/* One per guest root ("/proc", "/sys"): its host path, once known.  */
static struct {
	const char *guest;
	char host[PATH_MAX];
	size_t length;
	int state;	/* 0: not enabled, 1: to look up, 2: known, -1: not bound */
} roots[2] = { { "/proc", "", 0, 0 }, { "/sys", "", 0, 0 } };
static bool initialized;

bool ratbox_is_lookup(Tracee *tracee)
{
	word_t flags;

	switch (get_sysnum(tracee, ORIGINAL)) {
	case PR_access:
	case PR_faccessat:
	case PR_faccessat2:
	case PR_stat:
	case PR_lstat:
	case PR_stat64:
	case PR_lstat64:
	case PR_newfstatat:
	case PR_fstatat64:
	case PR_statx:
	case PR_readlink:
	case PR_readlinkat:
	case PR_getxattr:
	case PR_lgetxattr:
	case PR_listxattr:
	case PR_llistxattr:
	case PR_chdir:
		return true;
	case PR_open:
		flags = peek_reg(tracee, ORIGINAL, SYSARG_2);
		break;
	case PR_openat:
		flags = peek_reg(tracee, ORIGINAL, SYSARG_3);
		break;
	case PR_openat2: {
		uint64_t how_flags;	/* struct open_how starts with the flags */
		if (read_data(tracee, &how_flags, peek_reg(tracee, ORIGINAL, SYSARG_3), sizeof(how_flags)) < 0)
			return false;
		flags = how_flags;
		break;
	}
	default:
		return false;
	}
	return (flags & O_ACCMODE) == O_RDONLY && (flags & (O_CREAT | O_TRUNC)) == 0;
}

static int translated_path(Tracee *tracee, const char *path)
{
	struct stat statl;
	size_t i;

	if (!IS_IN_SYSENTER(tracee) || path[0] != '/')
		return 0;
	for (i = 0; i < sizeof(roots) / sizeof(roots[0]); i++) {
		if (roots[i].state == 1) {
			/* The launcher's -b /proc, -b /sys.  */
			char guest[PATH_MAX];
			Binding *binding;

			snprintf(guest, PATH_MAX, "%s", roots[i].guest);
			binding = get_binding(tracee, GUEST, guest);
			roots[i].state = -1;
			if (binding != NULL && strcmp(binding->guest.path, roots[i].guest) == 0
			    && strcmp(binding->host.path, "/") != 0
			    && snprintf(roots[i].host, PATH_MAX, "%s", binding->host.path) < PATH_MAX) {
				roots[i].length = strlen(roots[i].host);
				roots[i].state = 2;
			}
		}
		if (roots[i].state != 2 || strncmp(path, roots[i].host, roots[i].length) != 0
		    || (path[roots[i].length] != '/' && path[roots[i].length] != '\0'))
			continue;
		if (!ratbox_is_lookup(tracee))
			return 0;
		if (lstat(path, &statl) < 0 && (errno == EACCES || errno == EPERM))
			return -ENOENT;
		return 0;
	}
	return 0;
}

static int denied_callback(Extension *extension, ExtensionEvent event, intptr_t data1,
			   intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
	case INHERIT_PARENT:	/* stateless per tracee */
		return 0;

	case TRANSLATED_PATH:
		return translated_path(TRACEE(extension), (const char *) data1);

	default:
		return 0;
	}
}

void ratbox_denied_enable(Tracee *tracee, const char *root)
{
	size_t i;

	for (i = 0; i < sizeof(roots) / sizeof(roots[0]); i++)
		if (strcmp(roots[i].guest, root) == 0 && roots[i].state == 0)
			roots[i].state = 1;
	if (initialized)
		return;
	if (initialize_extension(tracee, denied_callback, NULL) < 0) {
		note(tracee, WARNING, INTERNAL, "ratbox: ENOENT for hidden /proc and /sys entries not initialized");
		return;
	}
	initialized = true;
}
