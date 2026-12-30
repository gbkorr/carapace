/* --ratbox-dev: a curated /dev instead of binding the host's wholesale.
 *
 * Binding all of the host /dev showed Android's device zoo and needed
 * -b /proc/self/fd:/dev/fd, which makes GNU du/fts abort.  Instead the
 * guest /dev is a small skeleton directory, $PROOT_TMP_DIR/ratbox-dev:
 *
 *   fd -> /proc/self/fd, stdin/stdout/stderr -> /proc/self/fd/{0,1,2}
 *                         real symlinks, as udev/devtmpfs make them;
 *   null zero full random urandom tty ptmx
 *                         empty placeholders (so readdir lists them), each
 *                         with the host node bound over it; full falls
 *                         back to the host's zero when apps can't open it;
 *   pts/                  the host devpts, bound;
 *   shm/                  mount point for the launcher's -b <tmp>:/dev/shm;
 *   dri/                  the host's /dev/dri, if present (GPU work, M7);
 *   kgsl-3d0 dma_heap/ ion
 *                         Qualcomm's GPU nodes, each if present, only on
 *                         devices with kgsl-3d0 (turnip-zink, M7);
 *   bus/usb/              mount point for the device layer, --ratbox-usb
 *                         (usb.c), which binds the app's placeholders there;
 *   input/                mount point for the gamepads' nodes, --ratbox-input
 *                         (input.c); empty without it, as on a machine with
 *                         no input devices Linux may use.
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <sys/stat.h>

#include "ext/ratbox.h"
#include "path/binding.h"
#include "cli/note.h"

static char skeleton[PATH_MAX];

static void make_dir(const char *name)
{
	char path[PATH_MAX];

	if (snprintf(path, PATH_MAX, "%s/%s", skeleton, name) < PATH_MAX)
		(void) mkdir(path, 0755);
}

static void make_file(const char *name, mode_t mode)
{
	char path[PATH_MAX];
	int fd;

	if (snprintf(path, PATH_MAX, "%s/%s", skeleton, name) >= PATH_MAX)
		return;
	fd = open(path, O_WRONLY | O_CREAT | O_CLOEXEC, mode);
	if (fd >= 0)
		close(fd);
}

static void make_symlink(const char *name, const char *target)
{
	char path[PATH_MAX], current[PATH_MAX];
	ssize_t size;

	if (snprintf(path, PATH_MAX, "%s/%s", skeleton, name) >= PATH_MAX)
		return;
	size = readlink(path, current, sizeof(current) - 1);
	if (size >= 0) {
		current[size] = '\0';
		if (strcmp(current, target) == 0)
			return;
	}
	(void) unlink(path);
	(void) symlink(target, path);
}

/* Bind the host node @host at /dev/@name, over its placeholder.  */
static void bind_node(Tracee *tracee, const char *name, const char *host)
{
	char guest[PATH_MAX];

	if (access(host, F_OK) < 0)
		return;
	snprintf(guest, PATH_MAX, "/dev/%s", name);
	if (new_binding(tracee, host, guest, false) == NULL)
		note(tracee, WARNING, INTERNAL, "--ratbox-dev: can't bind %s", guest);
}

int ratbox_option_dev(Tracee *tracee, const Cli *cli UNUSED, const char *value UNUSED)
{
	static const char *const nodes[] = { "null", "zero", "random", "urandom", "tty", "ptmx", NULL };
	const char *dir = ratbox_tmp_subdir("dev");
	int i, fd;

	if (dir == NULL) {
		note(tracee, ERROR, SYSTEM, "--ratbox-dev: can't create the /dev skeleton");
		return -1;
	}
	snprintf(skeleton, PATH_MAX, "%s", dir);
	(void) chmod(skeleton, 0755);

	make_symlink("fd", "/proc/self/fd");
	make_symlink("stdin", "/proc/self/fd/0");
	make_symlink("stdout", "/proc/self/fd/1");
	make_symlink("stderr", "/proc/self/fd/2");
	for (i = 0; nodes[i] != NULL; i++)
		make_file(nodes[i], 0666);
	make_file("full", 0666);
	make_dir("pts");
	make_dir("shm");
	make_dir("bus");
	make_dir("bus/usb");
	make_dir("input");

	if (new_binding(tracee, skeleton, "/dev", true) == NULL)
		return -1;
	for (i = 0; nodes[i] != NULL; i++) {
		char host[PATH_MAX];
		snprintf(host, PATH_MAX, "/dev/%s", nodes[i]);
		bind_node(tracee, nodes[i], host);
	}

	/* Android denies apps /dev/full; /dev/zero reads the same.  */
	fd = open("/dev/full", O_RDWR | O_CLOEXEC);
	if (fd >= 0) {
		close(fd);
		bind_node(tracee, "full", "/dev/full");
	}
	else
		bind_node(tracee, "full", "/dev/zero");

	bind_node(tracee, "pts", "/dev/pts");
	if (access("/dev/dri", X_OK) == 0) {
		make_dir("dri");
		bind_node(tracee, "dri", "/dev/dri");
	}
	/* Qualcomm Adreno: Mesa's Turnip opens kgsl-3d0 and allocates
	 * shareable buffers from dma_heap/ (or the older ion); the
	 * turnip-zink GPU driver (gpu/drivers/turnip-zink).  */
	if (access("/dev/kgsl-3d0", F_OK) == 0) {
		make_file("kgsl-3d0", 0666);
		bind_node(tracee, "kgsl-3d0", "/dev/kgsl-3d0");
		if (access("/dev/dma_heap", X_OK) == 0) {
			make_dir("dma_heap");
			bind_node(tracee, "dma_heap", "/dev/dma_heap");
		}
		if (access("/dev/ion", F_OK) == 0) {
			make_file("ion", 0666);
			bind_node(tracee, "ion", "/dev/ion");
		}
	}

	return 0;
}
