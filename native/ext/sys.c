/* --ratbox-sys=DIR: virtual /sys device classes kept by the Android side.
 *
 * DIR mirrors the layout of /sys.  Every entry at depth two,
 * DIR/<a>/<b> (for instance DIR/class/power_supply, DIR/class/backlight,
 * DIR/bus/usb, DIR/devices/virtual), is bound at /sys/<a>/<b>, over the
 * host's /sys (which Android mostly denies to apps: /sys/class,
 * /sys/bus and /sys/devices can't even be listed).  The rest of /sys
 * stays the host's, e.g. /sys/devices/system/cpu, which apps may read.
 *
 * The contents are plain files the app writes (atomically: write a temp
 * file, rename it in place).  Guest writes land in the same files, so the
 * app sees them with inotify (FileObserver CLOSE_WRITE) and applies them;
 * that's how e.g. /sys/class/backlight/<x>/brightness is routed back.
 * The bindings are made when proot starts: the bridges must create the
 * <a>/<b> directories before the session starts; entries inside them
 * (devices) may come and go at any time.
 *
 * Exception: DIR/bus is bound whole at /sys/bus.  Apps can't read any
 * of the host's /sys/bus (not even list it), and udev-style enumeration
 * (libudev, so libusb) starts by listing /sys/bus to find the buses.
 * So is DIR/block at /sys/block (M9 W28): its entries, the drives the
 * app shows (sda, mmcblk0), come and go while proot runs; lsblk lists it.
 *
 * statfs()/fstatfs() of anything in DIR report sysfs (SYSFS_MAGIC):
 * libudev (systemd 256+) refuses a syspath that isn't on sysfs.
 *
 * GPL-2.0-or-later.  */

#include <dirent.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/stat.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "path/binding.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
#include "tracee/abi.h"
#include "cli/note.h"

#define SYSFS_MAGIC 0x62656572

static char tree[PATH_MAX];	/* DIR, canonical */
static size_t tree_length;

typedef struct {
	bool statfs_in_tree;	/* this statfs()'s path is in DIR */
} SysConfig;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_statfs,	FILTER_SYSEXIT },
	{ PR_fstatfs,	FILTER_SYSEXIT },
	FILTERED_SYSNUM_END,
};

static bool in_tree(const char *path)
{
	return tree_length > 0 && strncmp(path, tree, tree_length) == 0
		&& (path[tree_length] == '/' || path[tree_length] == '\0');
}

/* Exit of a successful statfs/fstatfs: the file system type.  */
static void statfs_exit(Tracee *tracee, SysConfig *config)
{
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
	bool ours = false;

	if (sysnum == PR_statfs) {
		ours = config->statfs_in_tree;
		config->statfs_in_tree = false;
	}
	else if (sysnum == PR_fstatfs) {
		char link[64], path[PATH_MAX];
		ssize_t size;

		snprintf(link, sizeof(link), "/proc/%d/fd/%d", tracee->pid,
			 (int) peek_reg(tracee, ORIGINAL, SYSARG_1));
		size = readlink(link, path, sizeof(path) - 1);
		if (size > 0) {
			path[size] = '\0';
			ours = in_tree(path);
		}
	}
	if (ours && (long) peek_reg(tracee, CURRENT, SYSARG_RESULT) == 0) {
		/* f_type is the first field, a word.  */
		word_t type = SYSFS_MAGIC;
		(void) write_data(tracee, peek_reg(tracee, ORIGINAL, SYSARG_2), &type, sizeof_word(tracee));
	}
}

int ratbox_sys_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
	case INHERIT_CHILD:
		extension->config = talloc_zero(extension, SysConfig);
		if (extension->config == NULL)
			return -1;
		extension->filtered_sysnums = filtered_sysnums;
		return 0;

	case INHERIT_PARENT:
		return 1;

	case TRANSLATED_PATH: {
		Tracee *tracee = TRACEE(extension);
		SysConfig *config = talloc_get_type_abort(extension->config, SysConfig);
		/* Only the syscall's own path: proot's statfs exit translates
		 * /dev/shm too (syscall/exit.c).  */
		if (IS_IN_SYSENTER(tracee) && get_sysnum(tracee, ORIGINAL) == PR_statfs)
			config->statfs_in_tree = in_tree((const char *) data1);
		return 0;
	}

	case SYSCALL_EXIT_END: {
		Tracee *tracee = TRACEE(extension);
		Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
		if (sysnum == PR_statfs || sysnum == PR_fstatfs)
			statfs_exit(tracee, talloc_get_type_abort(extension->config, SysConfig));
		return 0;
	}

	default:
		return 0;
	}
}

static bool is_name(const char *name)
{
	return strcmp(name, ".") != 0 && strcmp(name, "..") != 0;
}

int ratbox_option_sys(Tracee *tracee, const Cli *cli UNUSED, const char *value)
{
	struct dirent *top_entry;
	DIR *top;

	top = opendir(value);
	if (top == NULL) {
		note(tracee, WARNING, SYSTEM, "--ratbox-sys: can't open \"%s\"", value);
		return 0;
	}
	if (realpath(value, tree) != NULL)
		tree_length = strlen(tree);
	if (initialize_extension(tracee, ratbox_sys_callback, NULL) < 0)
		note(tracee, WARNING, INTERNAL, "--ratbox-sys: statfs emulation not initialized");
	/* Listable directories (sysdirs.c) and ENOENT for what the guest
	 * can't see (denied.c).  */
	if (ratbox_sysdirs_init(tracee, tree_length > 0 ? tree : NULL) < 0)
		note(tracee, WARNING, INTERNAL, "--ratbox-sys: listable directories not initialized");
	ratbox_denied_enable(tracee, "/sys");

	while ((top_entry = readdir(top)) != NULL) {
		char top_path[PATH_MAX];
		struct dirent *entry;
		DIR *dir;

		if (!is_name(top_entry->d_name) || top_entry->d_name[0] == '.')
			continue;
		if (snprintf(top_path, PATH_MAX, "%s/%s", value, top_entry->d_name) >= PATH_MAX)
			continue;
		if (strcmp(top_entry->d_name, "bus") == 0 || strcmp(top_entry->d_name, "block") == 0) {
			char guest[PATH_MAX];
			snprintf(guest, sizeof(guest), "/sys/%s", top_entry->d_name);
			if (new_binding(tracee, top_path, guest, true) == NULL)
				note(tracee, WARNING, INTERNAL, "--ratbox-sys: can't bind %s", guest);
			continue;
		}
		dir = opendir(top_path);
		if (dir == NULL)
			continue;

		while ((entry = readdir(dir)) != NULL) {
			char host[PATH_MAX], guest[PATH_MAX];

			if (!is_name(entry->d_name) || entry->d_name[0] == '.')
				continue;
			if (snprintf(host, PATH_MAX, "%s/%s", top_path, entry->d_name) >= PATH_MAX
			    || snprintf(guest, PATH_MAX, "/sys/%s/%s", top_entry->d_name,
					entry->d_name) >= PATH_MAX)
				continue;
			if (new_binding(tracee, host, guest, true) == NULL)
				note(tracee, WARNING, INTERNAL, "--ratbox-sys: can't bind %s", guest);
		}
		closedir(dir);
	}
	closedir(top);
	return 0;
}
