/* Helpers shared by the Ratbox extensions.  GPL-2.0-or-later.  */

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <talloc.h>

#include "ext/ratbox.h"
#include "path/temp.h"
#include "syscall/sysnum.h"

const char *ratbox_tmp_subdir(const char *name)
{
	static char paths[8][PATH_MAX];
	static char names[8][32];
	size_t i;

	for (i = 0; i < 8 && names[i][0] != '\0'; i++)
		if (strcmp(names[i], name) == 0)
			return paths[i];
	if (i == 8 || strlen(name) >= sizeof(names[i]))
		return NULL;

	if (snprintf(paths[i], PATH_MAX, "%s/ratbox-%s", get_temp_directory(), name) >= PATH_MAX)
		return NULL;
	if (mkdir(paths[i], 0700) < 0 && errno != EEXIST)
		return NULL;
	strcpy(names[i], name);
	return paths[i];
}

void ratbox_normalize(char path[PATH_MAX])
{
	char out[PATH_MAX];
	size_t o = 0;
	const char *p = path;

	while (*p != '\0') {
		const char *start;
		size_t len;

		while (*p == '/')
			p++;
		if (*p == '\0')
			break;
		start = p;
		while (*p != '\0' && *p != '/')
			p++;
		len = p - start;

		if (len == 1 && start[0] == '.')
			continue;
		if (len == 2 && start[0] == '.' && start[1] == '.') {
			while (o > 0 && out[o - 1] != '/')
				o--;
			if (o > 0)
				o--;
			continue;
		}
		if (o + 1 + len >= PATH_MAX)
			break;
		out[o++] = '/';
		memcpy(out + o, start, len);
		o += len;
	}
	if (o == 0)
		out[o++] = '/';
	out[o] = '\0';
	strcpy(path, out);
}

int ratbox_join(char result[PATH_MAX], const char *base, const char *path)
{
	int n;

	if (path[0] == '/')
		n = snprintf(result, PATH_MAX, "%s", path);
	else
		n = snprintf(result, PATH_MAX, "%s/%s", base, path);
	if (n < 0 || n >= PATH_MAX)
		return -1;
	ratbox_normalize(result);
	return 0;
}

long ratbox_meminfo_kb(const char *key)
{
	char line[256];
	size_t len = strlen(key);
	long value = -1;
	FILE *f;

	f = fopen("/proc/meminfo", "r");
	if (f == NULL)
		return -1;
	while (fgets(line, sizeof(line), f) != NULL) {
		if (strncmp(line, key, len) == 0 && line[len] == ':') {
			value = strtol(line + len + 1, NULL, 10);
			break;
		}
	}
	fclose(f);
	return value;
}

FILE *ratbox_temp_file(Tracee *tracee, const char *prefix, const char **path)
{
	const char *name;
	FILE *f;

	name = create_temp_file(tracee->ctx, prefix);
	if (name == NULL)
		return NULL;
	f = fopen(name, "w");
	if (f == NULL)
		return NULL;
	*path = name;
	return f;
}

bool ratbox_is_open_syscall(Tracee *tracee)
{
	switch (get_sysnum(tracee, ORIGINAL)) {
	case PR_creat:
	case PR_open:
	case PR_openat:
	case PR_openat2:
		return true;
	default:
		return false;
	}
}
