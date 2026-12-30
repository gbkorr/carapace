/* Listable /sys directories (part of --ratbox-sys).
 *
 * Android lets apps stat almost everything in /sys but list almost
 * nothing: /sys, /sys/devices, /sys/class, /sys/devices/system, every
 * class directory, ... fail opendir(3) with EACCES (measured on Android
 * 14; only /sys/devices/system/cpu and below can be listed).  Linux
 * programs don't expect that: btop's std::filesystem::directory_iterator
 * over /sys/devices threw ("Permission denied [/sys/devices]") and btop
 * died at start; `ls /sys` failed even as root.
 *
 * Here a directory below the guest's /sys that the host won't let us
 * list is answered by a skeleton directory instead, made on first use in
 * $PROOT_TMP_DIR/ratbox-sys/ (it mirrors /sys: the skeleton of
 * /sys/devices is .../ratbox-sys/devices).  Its entries are what the
 * guest can reach there:
 *
 *  - the names of a built-in list (the usual top-level directories, the
 *    usual classes, ...) that exist on the host (lstat(2) works), each a
 *    placeholder of the same type (directory, file, a copy of a link);
 *  - the entries of the --ratbox-sys tree at that level (power_supply,
 *    backlight, ... in /sys/class; bus in /sys), which are bindings.
 *
 * A directory without a list (most class directories) is empty: an
 * empty listing rather than an error.  Only the directory itself is
 * redirected (lookups and reads of that path but chdir, so that stat(2)
 * and fstat(2) of the opened directory agree, as fts checks; rmdir, chmod,
 * ... still reach the host and fail there): paths below it
 * are translated as before and reach the host's /sys.  The skeleton is
 * bound at the guest path /sys/.ratbox (ALIAS), never listed, so that a
 * descriptor of a skeleton directory translates back: openat(fd, "x")
 * and fchdir(fd) on one are rewritten to the /sys path it stands for, and
 * readlink of /proc/<pid>/fd/<fd> shows that path too.
 *
 * statfs()/fstatfs() of a skeleton directory report sysfs, as sys.c does
 * for the --ratbox-sys tree, unless the host directory is another file
 * system mounted on sysfs (it isn't on the file system of /sys itself):
 * then they report that one's type.  /sys/fs/cgroup is cgroup2 on Android
 * and can't be listed, and libsystemd decides from its type how to read
 * /proc/<pid>/cgroup: reported as sysfs, sd_pid_get_session() failed
 * (ENODATA), so polkit found no session for any process and its agent
 * (lxpolkit: "No session for pid") couldn't register.
 *
 * GPL-2.0-or-later.  */

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/stat.h>
#include <sys/vfs.h>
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
#define ALIAS "/sys/.ratbox"
#define ALIAS_LENGTH (sizeof(ALIAS) - 1)

static char skeleton[PATH_MAX];	/* host path of the skeleton of /sys */
static size_t skeleton_length;
static char tree[PATH_MAX];	/* the --ratbox-sys tree */
static char host_sys[PATH_MAX];	/* host path of the guest's /sys */
static size_t host_sys_length;
static int host_sys_state;	/* 0: not looked up yet, 1: known, -1: no /sys binding */

typedef struct {
	word_t statfs_type;	/* this statfs()'s path is a skeleton: the type to report; 0: not */
} SysdirsConfig;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_statfs,	FILTER_SYSEXIT },
	{ PR_fstatfs,	FILTER_SYSEXIT },
	FILTERED_SYSNUM_END,
};

/* Names worth listing, per directory (relative to /sys).  Only those
 * that exist on the host are listed.  */
static const char *const top_names[] = {
	"block", "bus", "class", "dev", "devices", "firmware", "fs", "hypervisor", "kernel",
	"module", "power", NULL };
static const char *const devices_names[] = {
	"platform", "system", "virtual", "software", "breakpoint", "kprobe", "uprobe",
	"tracepoint", "soc0", "armv8_pmuv3", "armv8_pmuv3_0", "arm_dsu_0", "arm_dsu_1",
	"armv8_cortex_a53", "armv8_cortex_a55", "armv8_cortex_a57", "armv8_cortex_a72",
	"armv8_cortex_a73", "armv8_cortex_a75", "armv8_cortex_a76", "armv8_cortex_a77",
	"armv8_cortex_a78", "armv8_cortex_x1", "armv9_cortex_a510", "armv9_cortex_a520",
	"armv9_cortex_a710", "armv9_cortex_a715", "armv9_cortex_a720", "armv9_cortex_x2",
	"armv9_cortex_x3", "armv9_cortex_x4", "cpu", "msr", "power", "LNXSYSTM:00",
	"pci0000:00", "pnp0", NULL };
static const char *const system_names[] = {
	"clockevents", "clocksource", "container", "cpu", "edac", "machinecheck", "memory",
	"node", "soc", "timer", "workqueue", NULL };
static const char *const class_names[] = {
	"android_usb", "ata_device", "ata_link", "ata_port", "backlight", "bdi", "block",
	"bluetooth", "bsg", "devcoredump", "devfreq", "devlink", "dma", "dma_heap", "dmi",
	"drm", "extcon", "firmware", "gpio", "graphics", "hidraw", "hwmon", "i2c-adapter",
	"i2c-dev", "ieee80211", "input", "iommu", "kgsl", "leds", "lirc", "mdio_bus", "mem",
	"misc", "mmc_host", "net", "pci_bus", "phy", "power_supply", "powercap", "pps", "ptp",
	"pwm", "rc", "regulator", "remoteproc", "rfkill", "rtc", "scsi_device", "scsi_disk",
	"scsi_generic", "scsi_host", "sound", "spi_master", "spidev", "thermal", "tpm",
	"tpmrm", "tty", "typec", "typec_mux", "udc", "usb_role", "vc", "video4linux",
	"virtio-ports", "vtconsole", "watchdog", "wakeup", "zram-control", NULL };
static const char *const fs_names[] = {
	"bpf", "cgroup", "erofs", "ext4", "f2fs", "fuse", "incremental-fs", "pstore",
	"selinux", NULL };
static const char *const kernel_names[] = {
	"btf", "cgroup", "config", "debug", "dmabuf", "fscaps", "irq", "mm", "notes",
	"profiling", "rcu_expedited", "rcu_normal", "security", "slab", "tracing",
	"uevent_helper", "uevent_seqnum", "vmcoreinfo", NULL };
static const char *const firmware_names[] = {
	"acpi", "devicetree", "dmi", "efi", "fdt", "memmap", "psci", "qcom_scm", NULL };
static const char *const dev_names[] = { "block", "char", NULL };
static const char *const power_names[] = {
	"autosleep", "mem_sleep", "pm_async", "state", "suspend_stats", "wake_lock",
	"wake_unlock", "wakeup_count", NULL };

static const struct { const char *dir; const char *const *names; } lists[] = {
	{ "", top_names },
	{ "/devices", devices_names },
	{ "/devices/system", system_names },
	{ "/class", class_names },
	{ "/fs", fs_names },
	{ "/kernel", kernel_names },
	{ "/firmware", firmware_names },
	{ "/dev", dev_names },
	{ "/power", power_names },
};

/* ---- skeletons ------------------------------------------------------------ */

typedef struct {
	char name[256];
	mode_t type;		/* S_IFDIR, S_IFREG or S_IFLNK */
	mode_t mode;
	char target[PATH_MAX];	/* for links */
} Wanted;

static int add_wanted(Wanted **wanted, size_t *count, size_t *capacity, const char *name,
		      mode_t type, mode_t mode, const char *target)
{
	size_t i;

	for (i = 0; i < *count; i++)
		if (strcmp((*wanted)[i].name, name) == 0)
			return 0;
	if (strlen(name) >= sizeof((*wanted)[0].name))
		return 0;
	if (*count == *capacity) {
		size_t capacity2 = *capacity ? 2 * *capacity : 32;
		Wanted *wanted2 = realloc(*wanted, capacity2 * sizeof(Wanted));
		if (wanted2 == NULL)
			return -1;
		*wanted = wanted2;
		*capacity = capacity2;
	}
	strcpy((*wanted)[*count].name, name);
	(*wanted)[*count].type = type;
	(*wanted)[*count].mode = mode & 07777;
	snprintf((*wanted)[*count].target, PATH_MAX, "%s", target != NULL ? target : "");
	(*count)++;
	return 0;
}

static bool matches(const char *path, const Wanted *w)
{
	char target[PATH_MAX];
	struct stat statl;
	ssize_t size;

	if (lstat(path, &statl) < 0 || (statl.st_mode & S_IFMT) != w->type)
		return false;
	if (w->type != S_IFLNK)
		return true;
	size = readlink(path, target, sizeof(target) - 1);
	if (size < 0)
		return false;
	target[size] = '\0';
	return strcmp(target, w->target) == 0;
}

static void remove_entry(const char *path)
{
	/* A directory: rmdir, which leaves a nested skeleton with entries.  */
	if (unlink(path) < 0 && (errno == EISDIR || errno == EPERM))
		(void) rmdir(path);
}

/* Make sure the skeleton of /sys@rel (rel "" or "/a/b") exists and holds
 * the entries the guest can reach there.  Concurrent proots of a session
 * share it and compute the same entries.  */
static int build_skeleton(const char *rel)
{
	char dir[PATH_MAX], path[PATH_MAX];
	Wanted *wanted = NULL;
	size_t count = 0, capacity = 0, i, j;
	struct dirent *entry;
	const char *p;
	DIR *stream;

	if (snprintf(dir, PATH_MAX, "%s%s", skeleton, rel) >= PATH_MAX)
		return -1;
	/* mkdir -p, every level 0755 like sysfs's.  */
	for (p = dir + skeleton_length + 1; p <= dir + strlen(dir); p++) {
		if (*p != '/' && *p != '\0')
			continue;
		memcpy(path, dir, p - dir);
		path[p - dir] = '\0';
		if (mkdir(path, 0755) < 0 && errno != EEXIST)
			return -1;
	}

	/* Host entries from the list.  */
	for (i = 0; i < sizeof(lists) / sizeof(lists[0]); i++) {
		if (strcmp(lists[i].dir, rel) != 0)
			continue;
		for (j = 0; lists[i].names[j] != NULL; j++) {
			char target[PATH_MAX];
			struct stat statl;
			ssize_t size = 0;

			if (snprintf(path, PATH_MAX, "%s%s/%s", host_sys, rel, lists[i].names[j]) >= PATH_MAX
			    || lstat(path, &statl) < 0)
				continue;
			if (S_ISLNK(statl.st_mode)) {
				size = readlink(path, target, sizeof(target) - 1);
				if (size < 0)
					continue;
				target[size] = '\0';
			}
			if (add_wanted(&wanted, &count, &capacity, lists[i].names[j],
				       S_ISDIR(statl.st_mode) ? S_IFDIR : S_ISLNK(statl.st_mode) ? S_IFLNK : S_IFREG,
				       statl.st_mode, S_ISLNK(statl.st_mode) ? target : NULL) < 0)
				goto error;
		}
	}

	/* The --ratbox-sys tree's entries at this level are bound there.  */
	if (tree[0] != '\0' && snprintf(path, PATH_MAX, "%s%s", tree, rel) < PATH_MAX
	    && (stream = opendir(path)) != NULL) {
		while ((entry = readdir(stream)) != NULL) {
			if (entry->d_name[0] == '.')
				continue;
			if (add_wanted(&wanted, &count, &capacity, entry->d_name, S_IFDIR, 0755, NULL) < 0) {
				closedir(stream);
				goto error;
			}
		}
		closedir(stream);
	}

	/* Remove what doesn't belong (left by an older proot), make the rest.  */
	stream = opendir(dir);
	if (stream != NULL) {
		while ((entry = readdir(stream)) != NULL) {
			if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0)
				continue;
			if (snprintf(path, PATH_MAX, "%s/%s", dir, entry->d_name) >= PATH_MAX)
				continue;
			for (i = 0; i < count; i++)
				if (strcmp(wanted[i].name, entry->d_name) == 0)
					break;
			if (i == count || !matches(path, &wanted[i]))
				remove_entry(path);
		}
		closedir(stream);
	}
	for (i = 0; i < count; i++) {
		int fd;

		if (snprintf(path, PATH_MAX, "%s/%s", dir, wanted[i].name) >= PATH_MAX)
			continue;
		if (matches(path, &wanted[i]))
			continue;
		switch (wanted[i].type) {
		case S_IFDIR:
			(void) mkdir(path, 0755);
			break;
		case S_IFLNK:
			(void) symlink(wanted[i].target, path);
			break;
		default:
			fd = open(path, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, wanted[i].mode & 0666);
			if (fd >= 0)
				close(fd);
			break;
		}
	}
	free(wanted);
	return 0;

error:
	free(wanted);
	return -1;
}

/* ---- which directories ------------------------------------------------------ */

/* Paths below /sys already looked at: whether each one is a skeleton.
 * Open addressing; when full, paths are probed every time.  */
#define CACHE_SLOTS 4096
static struct { char *rel; bool skeleton; } cache[CACHE_SLOTS];
static size_t cache_used;

static uint32_t hash(const char *s)
{
	uint32_t h = 2166136261u;

	for (; *s != '\0'; s++)
		h = (h ^ (unsigned char) *s) * 16777619u;
	return h;
}

/* Whether /sys@rel is (now) answered by its skeleton.  */
static bool is_skeleton(const char *rel)
{
	uint32_t slot = hash(rel) % CACHE_SLOTS;
	char path[PATH_MAX];
	struct stat statl;
	bool result = false;
	size_t n;
	int fd;

	for (n = 0; n < CACHE_SLOTS && cache[slot].rel != NULL; n++, slot = (slot + 1) % CACHE_SLOTS)
		if (strcmp(cache[slot].rel, rel) == 0)
			return cache[slot].skeleton;

	/* A directory we can see (lstat) but not list.  */
	if (snprintf(path, PATH_MAX, "%s%s", host_sys, rel) >= PATH_MAX)
		return false;
	if (lstat(path, &statl) == 0 && S_ISDIR(statl.st_mode)) {
		fd = open(path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
		if (fd >= 0)
			close(fd);
		else if ((errno == EACCES || errno == EPERM) && build_skeleton(rel) == 0)
			result = true;
	}

	/* Keep a quarter free, so that misses stay short.  */
	if (cache_used < CACHE_SLOTS * 3 / 4 && n < CACHE_SLOTS && cache[slot].rel == NULL) {
		cache[slot].rel = strdup(rel);
		if (cache[slot].rel != NULL) {
			cache[slot].skeleton = result;
			cache_used++;
		}
	}
	return result;
}

static bool under(const char *path, const char *prefix, size_t length)
{
	return length > 0 && strncmp(path, prefix, length) == 0
		&& (path[length] == '/' || path[length] == '\0');
}

/* The host path of the guest's /sys: the binding the launcher made with
 * -b /sys.  Looked up once the bindings are initialised.  */
static bool find_host_sys(Tracee *tracee)
{
	char guest[PATH_MAX] = "/sys";
	Binding *binding;

	if (host_sys_state != 0)
		return host_sys_state > 0;
	host_sys_state = -1;
	binding = get_binding(tracee, GUEST, guest);
	if (binding == NULL || strcmp(binding->guest.path, "/sys") != 0
	    || snprintf(host_sys, PATH_MAX, "%s", binding->host.path) >= PATH_MAX)
		return false;
	host_sys_length = strlen(host_sys);
	if (host_sys_length <= 1)
		return false;	/* -b /:/sys isn't a sysfs */
	host_sys_state = 1;
	return true;
}

/* The file system type statfs() of the skeleton of /sys@rel reports:
 * sysfs, or the host directory's own type when another file system is
 * mounted there (cgroup2 at /sys/fs/cgroup, tracefs, bpf, ...).  */
static word_t skeleton_fs_type(const char *rel)
{
	static long sys_type;	/* the type of the host's /sys; 0: not known yet */
	char path[PATH_MAX];
	struct statfs fs;

	if (sys_type == 0) {
		if (statfs(host_sys, &fs) < 0)
			return SYSFS_MAGIC;
		sys_type = (long) fs.f_type;
	}
	if (snprintf(path, PATH_MAX, "%s%s", host_sys, rel) >= PATH_MAX || statfs(path, &fs) < 0
	    || (long) fs.f_type == sys_type)
		return SYSFS_MAGIC;
	return (word_t) fs.f_type;
}

/* ---- events ----------------------------------------------------------------- */

static void translated_path(Tracee *tracee, SysdirsConfig *config, char path[PATH_MAX])
{
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
	char normal[PATH_MAX], result[PATH_MAX];

	if (sysnum == PR_statfs && IS_IN_SYSENTER(tracee))
		config->statfs_type = 0;
	if (path[0] != '/' || !find_host_sys(tracee) || !under(path, host_sys, host_sys_length))
		return;
	/* Only lookups and reads: rmdir, chmod, rename, ... reach the host
	 * (and fail there), not the skeleton.  fchdir(fd)/chdir neither: the
	 * cwd stays the /sys path, so that getcwd(3) shows it; it's never
	 * listed through the cwd itself.  */
	if (sysnum == PR_chdir || sysnum == PR_fchdir
	    || !(sysnum == PR_statfs || sysnum == PR_statfs64 || ratbox_is_lookup(tracee)))
		return;
	/* proot leaves a final "." or ".." (open(".") in a cwd below /sys);
	 * the components before it are canonical, so it's lexical.  */
	strcpy(normal, path);
	ratbox_normalize(normal);
	if (!under(normal, host_sys, host_sys_length) || !is_skeleton(normal + host_sys_length))
		return;
	if (snprintf(result, PATH_MAX, "%s%s", skeleton, normal + host_sys_length) >= PATH_MAX)
		return;
	strcpy(path, result);
	if (sysnum == PR_statfs && IS_IN_SYSENTER(tracee))
		config->statfs_type = skeleton_fs_type(normal + host_sys_length);
}

/* A descriptor of a skeleton directory translates to the alias; the base
 * of a path relative to it is the /sys path it stands for.  */
static void guest_path(char base[PATH_MAX])
{
	if (strncmp(base, ALIAS, ALIAS_LENGTH) != 0
	    || (base[ALIAS_LENGTH] != '/' && base[ALIAS_LENGTH] != '\0'))
		return;
	memmove(base + 4, base + ALIAS_LENGTH, strlen(base + ALIAS_LENGTH) + 1);
}

static void readlink_proc_fd(struct readlink_proc_fd_state *state)
{
	char result[PATH_MAX];

	if (host_sys_state <= 0 || !under(state->host_path, skeleton, skeleton_length))
		return;
	if (snprintf(result, PATH_MAX, "%s%s", host_sys_length > 0 ? host_sys : "",
		     state->host_path + skeleton_length) >= PATH_MAX)
		return;
	if (result[0] == '\0')
		strcpy(result, "/");
	strcpy(state->host_path, result);
	state->substituted = true;
}

static void statfs_exit(Tracee *tracee, SysdirsConfig *config)
{
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
	word_t type = 0;

	if (sysnum == PR_statfs) {
		type = config->statfs_type;
		config->statfs_type = 0;
	}
	else if (sysnum == PR_fstatfs) {
		char link[64], path[PATH_MAX];
		ssize_t size;

		snprintf(link, sizeof(link), "/proc/%d/fd/%d", tracee->pid,
			 (int) peek_reg(tracee, ORIGINAL, SYSARG_1));
		size = readlink(link, path, sizeof(path) - 1);
		if (size > 0) {
			path[size] = '\0';
			if (under(path, skeleton, skeleton_length) && host_sys_state > 0)
				type = skeleton_fs_type(path + skeleton_length);
		}
	}
	if (type != 0 && (long) peek_reg(tracee, CURRENT, SYSARG_RESULT) == 0) {
		(void) write_data(tracee, peek_reg(tracee, ORIGINAL, SYSARG_2), &type, sizeof_word(tracee));
	}
}

static int sysdirs_callback(Extension *extension, ExtensionEvent event, intptr_t data1,
			    intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
	case INHERIT_CHILD:
		extension->config = talloc_zero(extension, SysdirsConfig);
		if (extension->config == NULL)
			return -1;
		extension->filtered_sysnums = filtered_sysnums;
		return 0;

	case INHERIT_PARENT:
		return 1;

	case GUEST_PATH:
		guest_path((char *) data1);
		return 0;

	case TRANSLATED_PATH:
		translated_path(TRACEE(extension), talloc_get_type_abort(extension->config, SysdirsConfig),
				(char *) data1);
		return 0;

	case READLINK_PROC_FD:
		readlink_proc_fd((struct readlink_proc_fd_state *) data1);
		return 0;

	case SYSCALL_EXIT_END: {
		Tracee *tracee = TRACEE(extension);
		Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
		if (sysnum == PR_statfs || sysnum == PR_fstatfs)
			statfs_exit(tracee, talloc_get_type_abort(extension->config, SysdirsConfig));
		return 0;
	}

	default:
		return 0;
	}
}

int ratbox_sysdirs_init(Tracee *tracee, const char *tree_path)
{
	const char *dir = ratbox_tmp_subdir("sys");

	if (dir == NULL || snprintf(skeleton, PATH_MAX, "%s", dir) >= PATH_MAX) {
		note(tracee, WARNING, SYSTEM, "--ratbox-sys: can't create the /sys skeleton");
		return -1;
	}
	(void) chmod(skeleton, 0755);
	if (realpath(dir, skeleton) == NULL)
		snprintf(skeleton, PATH_MAX, "%s", dir);
	skeleton_length = strlen(skeleton);
	if (tree_path != NULL)
		snprintf(tree, PATH_MAX, "%s", tree_path);
	if (new_binding(tracee, skeleton, ALIAS, true) == NULL) {
		note(tracee, WARNING, INTERNAL, "--ratbox-sys: can't bind the /sys skeleton");
		return -1;
	}
	return initialize_extension(tracee, sysdirs_callback, NULL);
}
