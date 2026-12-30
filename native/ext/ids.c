/* --ratbox-ids: complete the fake identities of fake_id0 (-0 / -i).
 *
 * fake_id0 already emulates the set*id/get*id syscalls, setuid/setgid bits
 * on execve (from the host mode bits), SO_PEERCRED and the ownership stat
 * reports.  What it leaves to the host, and what breaks uid switching
 * (sudo, su, runuser, setpriv) on Android, is handled here:
 *
 *  - supplementary groups: setgroups() is emulated per process and
 *    getgroups() reports the emulated list, instead of Android's
 *    (inet, everybody, all_aNNN, ...).  sudo's "%sudo" rules read the
 *    caller's groups with getgroups();
 *  - the id syscalls that Android's app seccomp filter traps (SIGSYS)
 *    and that fake_id0 doesn't take over in that case: setgroups() (proot
 *    would fake its success without effect) and setfsuid()/setfsgid()
 *    (ENOSYS).  run-as processes don't carry that filter, real app
 *    processes do, so test both;
 *  - prctl(PR_SET_KEEPCAPS / PR_SET_SECUREBITS / PR_CAPBSET_DROP /
 *    PR_CAP_AMBIENT) fail with EPERM for app processes (the securebits
 *    are locked by zygote); a fake-root caller gets success, and
 *    KEEPCAPS is mirrored into fake_id0's model (setpriv needs this);
 *  - /proc/<pid>/status (and task/<tid>/status) report the fake
 *    Uid/Gid/Groups/Cap* lines, and TracerPid 0 (proot is not a debugger
 *    from the guest's point of view): ps, top, pgrep -u, polkit read them;
 *  - stat of /proc/<pid>[/...] reports the fake euid/egid of that process
 *    (htop takes the owner of /proc/<pid>), root for host processes.
 *
 * GPL-2.0-or-later.  */

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/prctl.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "extension/fake_id0/config.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "syscall/seccomp.h"
#include "tracee/tracee.h"
#include "tracee/reg.h"
#include "tracee/mem.h"
#include "tracee/abi.h"
#include "tracee/statx.h"
#include "tracee/seccomp.h"
#include "cli/note.h"

#define MAX_GROUPS 65536
#define FULL_CAPS "000001ffffffffff"	/* CAP_LAST_CAP 40 on Linux 5.10 */

typedef struct {
	gid_t *groups;
	size_t ngroups;
	bool groups_set;
	bool pending_setgroups;
	bool stat_owner_pending;
	uid_t stat_uid;
	gid_t stat_gid;
} IdsConfig;

static FilteredSysnum filtered_sysnums[] = {
	{ PR_setgroups,		FILTER_SYSEXIT },
	{ PR_getgroups,		FILTER_SYSEXIT },
	{ PR_prctl,		FILTER_SYSEXIT },
	{ PR_newfstatat,	FILTER_SYSEXIT },
	{ PR_fstatat64,		FILTER_SYSEXIT },
	{ PR_stat,		FILTER_SYSEXIT },
	{ PR_lstat,		FILTER_SYSEXIT },
	{ PR_stat64,		FILTER_SYSEXIT },
	{ PR_lstat64,		FILTER_SYSEXIT },
	FILTERED_SYSNUM_END,
};

static Config *fake_ids(Tracee *tracee)
{
	Extension *extension;

	if (tracee == NULL)
		return NULL;
	extension = get_extension(tracee, fake_id0_callback);
	if (extension == NULL || extension->config == NULL)
		return NULL;
	return talloc_get_type_abort(extension->config, Config);
}

static IdsConfig *ids_config(Tracee *tracee)
{
	Extension *extension;

	if (tracee == NULL)
		return NULL;
	extension = get_extension(tracee, ratbox_ids_callback);
	if (extension == NULL || extension->config == NULL)
		return NULL;
	return talloc_get_type_abort(extension->config, IdsConfig);
}

static bool is_fake_privileged(const Config *ids)
{
	return ids != NULL && (ids->euid == 0 || ids->caps_active);
}

/* The supplementary groups of a process that never called setgroups():
 * those of the process proot started, that is, its gid alone.  */
static void ensure_groups(IdsConfig *config, const Config *ids)
{
	if (config->groups_set)
		return;
	config->groups = talloc_array(config, gid_t, 1);
	if (config->groups == NULL)
		return;
	config->groups[0] = ids != NULL ? ids->rgid : getgid();
	config->ngroups = 1;
	config->groups_set = true;
}

/* Emulate setgroups(), its arguments read from the @regs registers.  */
static int emulate_setgroups(Tracee *tracee, IdsConfig *config, RegVersion regs)
{
	Config *ids = fake_ids(tracee);
	int size = (int) peek_reg(tracee, regs, SYSARG_1);
	word_t list = peek_reg(tracee, regs, SYSARG_2);
	gid_t *groups;

	if (!is_fake_privileged(ids))
		return -EPERM;
	if (size < 0 || size > MAX_GROUPS)
		return -EINVAL;

	groups = talloc_array(config, gid_t, size > 0 ? size : 1);
	if (groups == NULL)
		return -ENOMEM;
	if (size > 0 && read_data(tracee, groups, list, size * sizeof(gid_t)) < 0) {
		talloc_free(groups);
		return -EFAULT;
	}

	talloc_free(config->groups);
	config->groups = groups;
	config->ngroups = size;
	config->groups_set = true;
	return 0;
}

static int handle_setgroups_enter(Tracee *tracee, IdsConfig *config)
{
	int status;

	if (fake_ids(tracee) == NULL)
		return 0;
	status = emulate_setgroups(tracee, config, ORIGINAL);
	if (status < 0)
		return status;
	config->pending_setgroups = true;
	set_sysnum(tracee, PR_void);
	return 0;
}

/* setfsuid()/setfsgid() after a SIGSYS, as fake_id0 does them otherwise
 * (its SETFSXID): the new value if allowed, the previous one returned.  */
static word_t emulate_setfsxid(Config *ids, bool uid, word_t value)
{
	unsigned id = (unsigned) value;
	unsigned *fs = uid ? &ids->fsuid : &ids->fsgid;
	unsigned old = *fs;

	if (id == (unsigned) -1)	/* not a valid id: a query */
		return old;
	if (ids->euid == 0 || ids->caps_active || id == old
	    || (uid ? (id == ids->ruid || id == ids->euid || id == ids->suid)
		    : (id == ids->rgid || id == ids->egid || id == ids->sgid)))
		*fs = id;
	return old;
}

/* A syscall trapped by the host's seccomp filter (Android's app filter
 * traps setgroups, setfsuid, setfsgid with SIGSYS): proot's handler asks
 * the extensions first.  Returns 0 if not ours, 2 when the result is set.  */
static int handle_sigsys(Tracee *tracee, IdsConfig *config)
{
	Config *ids = fake_ids(tracee);
	Sysnum sysnum = get_sysnum(tracee, CURRENT);

	if (ids == NULL)
		return 0;

	switch (sysnum) {
	case PR_setgroups:
	case PR_setgroups32:
		set_result_after_seccomp(tracee, (word_t) emulate_setgroups(tracee, config, CURRENT));
		return 2;
	case PR_setfsuid:
	case PR_setfsuid32:
	case PR_setfsgid:
	case PR_setfsgid32:
		set_result_after_seccomp(tracee, emulate_setfsxid(ids,
				sysnum == PR_setfsuid || sysnum == PR_setfsuid32,
				peek_reg(tracee, CURRENT, SYSARG_1)));
		return 2;
	default:
		return 0;
	}
}

bool ratbox_fake_privileged(Tracee *tracee)
{
	return is_fake_privileged(fake_ids(tracee));
}

bool ratbox_fake_effective_ids(Tracee *tracee, uid_t *euid, gid_t *egid)
{
	const Config *ids = fake_ids(tracee);

	if (ids == NULL)
		return false;
	*euid = ids->euid;
	*egid = ids->egid;
	return true;
}

bool ratbox_fake_fsroot(Tracee *tracee)
{
	const Config *ids = fake_ids(tracee);

	return ids == NULL || ids->fsuid == 0;
}

bool ratbox_fake_in_group(Tracee *tracee, gid_t gid)
{
	const Config *ids = fake_ids(tracee);
	IdsConfig *config = ids_config(tracee);
	size_t i;

	if (ids == NULL)
		return true;	/* no fake ids: nothing to tell users apart */
	if (ids->fsgid == gid || ids->egid == gid)
		return true;
	if (config == NULL)
		return false;
	ensure_groups(config, ids);
	for (i = 0; i < config->ngroups; i++)
		if (config->groups[i] == gid)
			return true;
	return false;
}

static void handle_getgroups_exit(Tracee *tracee, IdsConfig *config)
{
	int size = (int) peek_reg(tracee, ORIGINAL, SYSARG_1);
	word_t list = peek_reg(tracee, ORIGINAL, SYSARG_2);

	ensure_groups(config, fake_ids(tracee));
	if (size == 0) {
		poke_reg(tracee, SYSARG_RESULT, config->ngroups);
		return;
	}
	if (size < 0 || (size_t) size < config->ngroups) {
		poke_reg(tracee, SYSARG_RESULT, (word_t) -EINVAL);
		return;
	}
	if (config->ngroups > 0
	    && write_data(tracee, list, config->groups, config->ngroups * sizeof(gid_t)) < 0) {
		poke_reg(tracee, SYSARG_RESULT, (word_t) -EFAULT);
		return;
	}
	poke_reg(tracee, SYSARG_RESULT, config->ngroups);
}

static void handle_prctl_exit(Tracee *tracee)
{
	Config *ids = fake_ids(tracee);
	int option = (int) peek_reg(tracee, ORIGINAL, SYSARG_1);
	int result = (int) peek_reg(tracee, CURRENT, SYSARG_RESULT);

	if (result != -EPERM || !is_fake_privileged(ids))
		return;

	switch (option) {
	case PR_SET_KEEPCAPS:
		ids->keep_caps = peek_reg(tracee, ORIGINAL, SYSARG_2) != 0;
		poke_reg(tracee, SYSARG_RESULT, 0);
		break;
	case PR_SET_SECUREBITS:
	case PR_CAPBSET_DROP:
	case PR_CAP_AMBIENT:
		poke_reg(tracee, SYSARG_RESULT, 0);
		break;
	default:
		break;
	}
}

/* If @path is "/proc/<pid>" or below, put in *@pid the <pid> and in
 * *@rest what follows it ("" or "/...").  */
static bool parse_proc_pid(const char *path, pid_t *pid, const char **rest)
{
	char *end;
	long value;

	if (strncmp(path, "/proc/", 6) != 0 || path[6] < '1' || path[6] > '9')
		return false;
	value = strtol(path + 6, &end, 10);
	if (value <= 0 || value > 0x7fffffff || (*end != '\0' && *end != '/'))
		return false;
	*pid = value;
	*rest = end;
	return true;
}

/* The ids /proc reports for the process @pid: its fake ones if it is a
 * tracee, root's otherwise (proot itself, the app's other processes).  */
static void owner_of(pid_t pid, uid_t *uid, gid_t *gid)
{
	Config *ids = fake_ids(get_tracee(NULL, pid, false));

	*uid = ids != NULL ? ids->euid : 0;
	*gid = ids != NULL ? ids->egid : 0;
}

static bool is_stat_syscall(Sysnum sysnum)
{
	switch (sysnum) {
	case PR_newfstatat:
	case PR_fstatat64:
	case PR_stat:
	case PR_lstat:
	case PR_stat64:
	case PR_lstat64:
		return true;
	default:
		return false;
	}
}

static void handle_stat_exit(Tracee *tracee, IdsConfig *config, Sysnum sysnum)
{
	Reg sysarg = (sysnum == PR_newfstatat || sysnum == PR_fstatat64) ? SYSARG_3 : SYSARG_2;
	word_t address;

	if (!config->stat_owner_pending)
		return;
	config->stat_owner_pending = false;
	if (peek_reg(tracee, CURRENT, SYSARG_RESULT) != 0)
		return;

	address = peek_reg(tracee, ORIGINAL, sysarg);
	poke_uint32(tracee, address + offsetof_stat_uid(tracee), config->stat_uid);
	poke_uint32(tracee, address + offsetof_stat_gid(tracee), config->stat_gid);
}

static void print_ids(FILE *out, const char *label, unsigned a, unsigned b, unsigned c, unsigned d)
{
	fprintf(out, "%s\t%u\t%u\t%u\t%u\n", label, a, b, c, d);
}

/* Rewrite the host's /proc/<pid>/status at @path for the process @pid,
 * then make @path name the result.  */
static void rewrite_status(Tracee *tracee, char path[PATH_MAX], pid_t pid)
{
	Tracee *target = get_tracee(NULL, pid, false);
	Config *ids = fake_ids(target);
	IdsConfig *target_config = ids_config(target);
	const char *new_path;
	char line[1024];
	FILE *in, *out;

	in = fopen(path, "r");
	if (in == NULL)
		return;
	out = ratbox_temp_file(tracee, "ratbox-status", &new_path);
	if (out == NULL) {
		fclose(in);
		return;
	}

	while (fgets(line, sizeof(line), in) != NULL) {
		if (strncmp(line, "Uid:", 4) == 0) {
			if (ids != NULL)
				print_ids(out, "Uid:", ids->ruid, ids->euid, ids->suid, ids->fsuid);
			else
				print_ids(out, "Uid:", 0, 0, 0, 0);
		}
		else if (strncmp(line, "Gid:", 4) == 0) {
			if (ids != NULL)
				print_ids(out, "Gid:", ids->rgid, ids->egid, ids->sgid, ids->fsgid);
			else
				print_ids(out, "Gid:", 0, 0, 0, 0);
		}
		else if (strncmp(line, "Groups:", 7) == 0) {
			fputs("Groups:\t", out);
			if (target_config != NULL) {
				size_t i;
				ensure_groups(target_config, ids);
				for (i = 0; i < target_config->ngroups; i++)
					fprintf(out, "%u ", target_config->groups[i]);
			}
			else if (ids == NULL)
				fputs("0 ", out);
			fputc('\n', out);
		}
		else if (strncmp(line, "TracerPid:", 10) == 0) {
			pid_t tracer = 0;
			if (target != NULL && target->as_ptracee.ptracer != NULL)
				tracer = target->as_ptracee.ptracer->pid;
			if (target != NULL)
				fprintf(out, "TracerPid:\t%d\n", tracer);
			else
				fputs(line, out);
		}
		else if (ids != NULL && (strncmp(line, "CapPrm:", 7) == 0 || strncmp(line, "CapEff:", 7) == 0)) {
			line[7] = '\0';
			fprintf(out, "%s\t%s\n", line, is_fake_privileged(ids) ? FULL_CAPS : "0000000000000000");
		}
		else if (ids != NULL && strncmp(line, "CapBnd:", 7) == 0)
			fprintf(out, "CapBnd:\t%s\n", FULL_CAPS);
		else
			fputs(line, out);
	}
	fclose(in);
	fclose(out);
	strcpy(path, new_path);
}

static void translated_path(Tracee *tracee, IdsConfig *config, char path[PATH_MAX])
{
	const char *rest;
	pid_t pid;

	if (!parse_proc_pid(path, &pid, &rest))
		return;

	if (ratbox_is_open_syscall(tracee)) {
		pid_t tid = pid;
		char *end;

		if (strncmp(rest, "/task/", 6) == 0) {
			tid = strtol(rest + 6, &end, 10);
			rest = end;
		}
		if (strcmp(rest, "/status") == 0)
			rewrite_status(tracee, path, tid);
		return;
	}

	if (is_stat_syscall(get_sysnum(tracee, ORIGINAL))) {
		owner_of(pid, &config->stat_uid, &config->stat_gid);
		config->stat_owner_pending = true;
	}
}

static void handle_statx(struct statx_syscall_state *state)
{
	const char *rest;
	uid_t uid;
	gid_t gid;
	pid_t pid;

	if (!parse_proc_pid(state->host_path, &pid, &rest))
		return;
	owner_of(pid, &uid, &gid);
	if (state->statx_buf.stx_mask & STATX_UID)
		state->statx_buf.stx_uid = uid;
	if (state->statx_buf.stx_mask & STATX_GID)
		state->statx_buf.stx_gid = gid;
	state->updated_stats = true;
}

int ratbox_option_ids(Tracee *tracee, const Cli *cli UNUSED, const char *value UNUSED)
{
	if (initialize_extension(tracee, ratbox_ids_callback, NULL) < 0)
		note(tracee, WARNING, INTERNAL, "--ratbox-ids not initialized");
	if (ratbox_uts_init(tracee) < 0)
		note(tracee, WARNING, INTERNAL, "--ratbox-ids: host name emulation not initialized");
	if (ratbox_signals_init(tracee) < 0)
		note(tracee, WARNING, INTERNAL, "--ratbox-ids: guest-only signals not initialized");
	return 0;
}

int ratbox_ids_callback(Extension *extension, ExtensionEvent event, intptr_t data1, intptr_t data2 UNUSED)
{
	switch (event) {
	case INITIALIZATION:
		extension->config = talloc_zero(extension, IdsConfig);
		if (extension->config == NULL)
			return -1;
		extension->filtered_sysnums = filtered_sysnums;
		return 0;

	case INHERIT_PARENT:
		return 1;

	case INHERIT_CHILD: {
		Extension *parent = (Extension *) data1;
		IdsConfig *from = talloc_get_type_abort(parent->config, IdsConfig);
		IdsConfig *to;

		to = talloc_zero(extension, IdsConfig);
		if (to == NULL)
			return -1;
		extension->config = to;
		if (from->groups_set) {
			to->groups = talloc_memdup(to, from->groups,
					(from->ngroups > 0 ? from->ngroups : 1) * sizeof(gid_t));
			to->ngroups = from->ngroups;
			to->groups_set = to->groups != NULL;
		}
		return 0;
	}

	case SYSCALL_ENTER_START: {
		IdsConfig *config = talloc_get_type_abort(extension->config, IdsConfig);
		config->stat_owner_pending = false;
		config->pending_setgroups = false;
		return 0;
	}

	case SYSCALL_ENTER_END: {
		Tracee *tracee = TRACEE(extension);
		IdsConfig *config = talloc_get_type_abort(extension->config, IdsConfig);

		if ((int) data1 < 0)
			return 0;
		if (get_sysnum(tracee, ORIGINAL) == PR_setgroups)
			return handle_setgroups_enter(tracee, config);
		return 0;
	}

	case SYSCALL_EXIT_END: {
		Tracee *tracee = TRACEE(extension);
		IdsConfig *config = talloc_get_type_abort(extension->config, IdsConfig);
		Sysnum sysnum = get_sysnum(tracee, ORIGINAL);

		switch (sysnum) {
		case PR_setgroups:
			if (config->pending_setgroups) {
				config->pending_setgroups = false;
				poke_reg(tracee, SYSARG_RESULT, 0);
			}
			break;
		case PR_getgroups:
			handle_getgroups_exit(tracee, config);
			break;
		case PR_prctl:
			handle_prctl_exit(tracee);
			break;
		default:
			if (is_stat_syscall(sysnum))
				handle_stat_exit(tracee, config, sysnum);
			break;
		}
		return 0;
	}

	case TRANSLATED_PATH: {
		Tracee *tracee = TRACEE(extension);
		IdsConfig *config = talloc_get_type_abort(extension->config, IdsConfig);
		translated_path(tracee, config, (char *) data1);
		return 0;
	}

	case STATX_SYSCALL:
		handle_statx((struct statx_syscall_state *) data1);
		return 0;

	case SIGSYS_OCC:
		return handle_sigsys(TRACEE(extension),
				talloc_get_type_abort(extension->config, IdsConfig));

	default:
		return 0;
	}
}
