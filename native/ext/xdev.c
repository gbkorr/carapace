/* --ratbox-xdev: hard links across bindings fail with EXDEV.
 *
 * Every binding (-b, the rootfs itself) is a separate host directory
 * tree, like a separate file system on a real machine: the app binds the
 * guest's /home and /root from its user data area, /tmp from a directory
 * it wipes at each session, /etc/resolv.conf from a file it rewrites.
 * --link2symlink fakes a hard link with symbolic links holding absolute
 * host paths (name -> "<dir>/.l2s.<name>NNNN" -> the data file), and the
 * canonicalisation maps such a host path back into the guest only when
 * it lies in the rootfs or in the binding the link itself is in
 * (detranslate_path()).  So a faked link in the rootfs whose data lives
 * in another binding ("ln /home/u/f /usr/local/x") can be stat'ed, which
 * link2symlink answers on the host side, but not opened: ENOENT.  Links
 * the other way work today, but tie the trees together: a system
 * rollback, a home restore or the /tmp wipe leaves the other tree's
 * names dangling, or silently takes their data along.
 *
 * Here link()/linkat() fail with EXDEV when the data of the source (the
 * file itself, or for a faked hard link the file its links point to)
 * and the directory of the new name are in different bindings, as
 * between two mounts on Linux; cp, mv, rsync, git, dpkg and apt fall
 * back to copying.  rename() is left to the host (one file system there,
 * so it works and stays atomic), except for a faked hard link moved out
 * of the binding that holds its data, which would break the same way:
 * that is EXDEV too, so mv copies it.  A linkat() of /proc/<pid>/fd/<n>
 * (O_TMPFILE) is left alone, link2symlink copies the file there.
 *
 * The two paths are taken from the TRANSLATED_PATH events of the
 * syscall (the source first, then the new name's parent directory, or
 * for rename() the new name), so the order of the extensions doesn't
 * matter: link2symlink, which turns link() into symlinks at
 * SYSCALL_ENTER_END, never sees a refused syscall.
 *
 * Link stores (M6).  link2symlink used to keep a faked link's files
 * (".l2s.<name>NNNN" and its data, ".l2s.<name>NNNN.<count>") next to
 * the first name, so renaming a directory that held them broke every
 * link to them, removing it left the data behind ("rm -rf": Directory
 * not empty), and "cp -a" copied them.  git does all three to itself:
 * each object it writes is a hard link (tmp file -> object, then the
 * tmp file is removed), so a renamed repository lost its objects, and a
 * push lost the objects it received with the quarantine directory.
 * ratbox_l2s_store() (called by link2symlink, patch 0007) gives each
 * tree one store, "<tree>/.l2s" (the guest's /.l2s, /home/.l2s,
 * /root/.l2s, /tmp/.l2s), for the files of new links: the link names
 * hold only absolute paths into it, which no rename of the guest
 * changes.  A store stays inside its tree, so snapshots, home backups
 * and the /tmp wipe take it along with the names, and the EXDEV rule
 * above still compares the tree of the data.  Trees on another host
 * file system than the rootfs (shared storage) get none.  The store is
 * hidden from listings of its tree's top directory (getdents); it can
 * still be reached by its path.  Links made before keep their files
 * where they are, and work as before.
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <sys/stat.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "path/binding.h"
#include "path/path.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"
#include "cli/note.h"

#include "syscall/chain.h"
#include "tracee/mem.h"
#include "tracee/abi.h"

#ifndef RENAME_EXCHANGE
#define RENAME_EXCHANGE (1 << 1)
#endif

#define L2S_PREFIX ".l2s."	/* link2symlink's, without USERLAND */
#define L2S_STORE ".l2s"	/* a tree's link store, "<tree>/.l2s" */

typedef struct {
	int seen;		/* paths of this syscall translated so far */
	char first[PATH_MAX];	/* the host path of the first one */
} XdevConfig;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_link,		0 },
	{ PR_linkat,		0 },
	{ PR_rename,		0 },
	{ PR_renameat,		0 },
	{ PR_renameat2,		0 },
	{ PR_getdents,		FILTER_SYSEXIT },
	{ PR_getdents64,	FILTER_SYSEXIT },
	FILTERED_SYSNUM_END,
};

/* The host tree @host_path is in: the host path of its binding, or the
 * rootfs's (get_binding() answers NULL for the paths of the rootfs).  */
static const char *tree_of(const Tracee *tracee, const char *host_path)
{
	const char *binding = get_path_binding(tracee, HOST, host_path);
	return binding != NULL ? binding : get_root(tracee);
}

static bool same_tree(const Tracee *tracee, const char *a, const char *b)
{
	const char *tree_a = tree_of(tracee, a);
	const char *tree_b = tree_of(tracee, b);
	if (tree_a == NULL || tree_b == NULL)
		return true;
	return compare_paths(tree_a, tree_b) == PATHS_ARE_EQUAL;
}

/* If @host_path is a faked hard link (a symbolic link to an absolute
 * "<dir>/.l2s.<name>NNNN"), copy its intermediate to @target.  */
static bool faked_link(const char *host_path, char target[PATH_MAX])
{
	struct stat statl;
	const char *name;
	ssize_t size;

	if (lstat(host_path, &statl) < 0 || !S_ISLNK(statl.st_mode))
		return false;
	size = readlink(host_path, target, PATH_MAX - 1);
	if (size <= 0)
		return false;
	target[size] = '\0';
	if (target[0] != '/')
		return false;
	name = strrchr(target, '/') + 1;
	return strncmp(name, L2S_PREFIX, strlen(L2S_PREFIX)) == 0;
}

static int check_link(const Tracee *tracee, const char *source, const char *new_parent)
{
	char data[PATH_MAX];
	Comparison comparison = compare_paths("/proc", source);

	if (comparison == PATH1_IS_PREFIX || comparison == PATHS_ARE_EQUAL)
		return 0;
	if (!faked_link(source, data))
		strcpy(data, source);
	return same_tree(tracee, data, new_parent) ? 0 : -EXDEV;
}

static int check_rename(const Tracee *tracee, const char *old_path, const char *new_path)
{
	char data[PATH_MAX];

	if (faked_link(old_path, data) && !same_tree(tracee, data, new_path))
		return -EXDEV;
	if (get_sysnum(tracee, ORIGINAL) == PR_renameat2
	    && (peek_reg(tracee, ORIGINAL, SYSARG_5) & RENAME_EXCHANGE) != 0
	    && faked_link(new_path, data) && !same_tree(tracee, data, old_path))
		return -EXDEV;
	return 0;
}

/* link2symlink's hook (patch 0007): the store for a new faked link of
 * @original, created if needed.  False (files next to @original, as
 * upstream) without --ratbox-xdev, for a tree that isn't a directory on
 * the rootfs's file system, or when the store can't be a directory.  */
bool ratbox_l2s_store(Tracee *tracee, const char *original, char store[PATH_MAX])
{
	struct stat root_st, tree_st, st;
	const char *root, *tree;
	int length;

	if (get_extension(tracee, ratbox_xdev_callback) == NULL)
		return false;
	root = get_root(tracee);
	tree = tree_of(tracee, original);
	if (root == NULL || tree == NULL)
		return false;
	if (stat(root, &root_st) < 0 || lstat(tree, &tree_st) < 0
	    || !S_ISDIR(tree_st.st_mode) || tree_st.st_dev != root_st.st_dev)
		return false;

	length = snprintf(store, PATH_MAX, "%s/" L2S_STORE, strcmp(tree, "/") == 0 ? "" : tree);
	if (length < 0 || length >= PATH_MAX)
		return false;
	if (mkdir(store, 0700) < 0 && errno != EEXIST)
		return false;
	return lstat(store, &st) == 0 && S_ISDIR(st.st_mode);
}

/* Remove the store from a listing of its tree's top directory.  The
 * directory is only looked up when the listing has an entry of that
 * name, which other directories rarely do.  */
static int hide_store(Tracee *tracee)
{
	int result = (int) peek_reg(tracee, CURRENT, SYSARG_RESULT);
	int fd = (int) peek_reg(tracee, ORIGINAL, SYSARG_1);
	word_t address = peek_reg(tracee, ORIGINAL, SYSARG_2);
	word_t count = peek_reg(tracee, ORIGINAL, SYSARG_3);
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
	bool dirent64 = (sysnum == PR_getdents64);
	size_t reclen_offset = dirent64 ? 16 : 2 * sizeof_word(tracee);
	size_t name_offset = dirent64 ? 19 : reclen_offset + 2;
	char directory[PATH_MAX];
	unsigned short reclen = 0;
	size_t offset;
	char *buffer;
	const char *tree;

	if (result <= 0)
		return 0;
	buffer = talloc_size(tracee->ctx, result);
	if (buffer == NULL || read_data(tracee, buffer, address, result) < 0)
		return 0;

	for (offset = 0; offset + name_offset < (size_t) result; offset += reclen) {
		memcpy(&reclen, buffer + offset + reclen_offset, sizeof(reclen));
		if (reclen <= name_offset || reclen > (size_t) result - offset)
			return 0;
		if (strncmp(buffer + offset + name_offset, L2S_STORE, reclen - name_offset) == 0)
			break;
	}
	if (offset + name_offset >= (size_t) result)
		return 0;

	if (readlink_proc_pid_fd(tracee->pid, fd, directory) < 0)
		return 0;
	tree = tree_of(tracee, directory);
	if (tree == NULL || compare_paths(tree, directory) != PATHS_ARE_EQUAL)
		return 0;

	if ((size_t) result == reclen) {
		/* It was the only entry: list the next ones instead, an
		 * empty result would end the listing.  */
		register_chained_syscall(tracee, sysnum, fd, address, count, 0, 0, 0);
		return 0;
	}
	if (offset + reclen < (size_t) result
	    && write_data(tracee, address + offset, buffer + offset + reclen, result - offset - reclen) < 0)
		return 0;
	poke_reg(tracee, SYSARG_RESULT, result - reclen);
	return 0;
}

static int translated_path(Extension *extension, const char *path)
{
	Tracee *tracee = TRACEE(extension);
	XdevConfig *config;

	switch (get_sysnum(tracee, ORIGINAL)) {
	case PR_link:
	case PR_linkat:
	case PR_rename:
	case PR_renameat:
	case PR_renameat2:
		break;
	default:
		return 0;
	}

	if (extension->config == NULL) {
		extension->config = talloc_zero(extension, XdevConfig);
		if (extension->config == NULL)
			return 0;
	}
	config = talloc_get_type_abort(extension->config, XdevConfig);

	switch (config->seen++) {
	case 0:
		strcpy(config->first, path);
		return 0;
	case 1:
		switch (get_sysnum(tracee, ORIGINAL)) {
		case PR_link:
		case PR_linkat:
			return check_link(tracee, config->first, path);
		default:
			return check_rename(tracee, config->first, path);
		}
	default:
		return 0;
	}
}

int ratbox_option_xdev(Tracee *tracee, const Cli *cli UNUSED, const char *value UNUSED)
{
	if (initialize_extension(tracee, ratbox_xdev_callback, NULL) < 0) {
		note(tracee, ERROR, INTERNAL, "--ratbox-xdev not initialized");
		return -1;
	}
	return 0;
}

int ratbox_xdev_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
		extension->filtered_sysnums = filtered_sysnums;
		return 0;

	case INHERIT_PARENT:	/* per-syscall state only: the child starts empty */
		return 1;

	case INHERIT_CHILD:
		return 0;

	case SYSCALL_ENTER_START:
		if (extension->config != NULL)
			(talloc_get_type_abort(extension->config, XdevConfig))->seen = 0;
		return 0;

	case TRANSLATED_PATH:
		return translated_path(extension, (const char *) data1);

	case SYSCALL_EXIT_END:
	case SYSCALL_CHAINED_EXIT: {
		Tracee *tracee = TRACEE(extension);
		Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
		if ((sysnum == PR_getdents || sysnum == PR_getdents64)
		    && (event == SYSCALL_EXIT_END || get_sysnum(tracee, CURRENT) == sysnum))
			return hide_store(tracee);
		return 0;
	}

	default:
		return 0;
	}
}
