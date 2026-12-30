/* --ratbox-binfmt: binfmt_misc, emulated.
 *
 * Debian registers interpreters for file formats with update-binfmts
 * (binfmt-support): executable JARs (jarwrapper, OpenJDK's jexec), Mono
 * and Wine's PE files, Python's .pyc...  The kernel learns of them through
 * /proc/sys/fs/binfmt_misc, which an app can't mount: under proot such a
 * file fails with ENOEXEC ("cannot execute binary file: Exec format
 * error"; Debian's logisim is a bare JAR in /usr/bin).
 *
 * Here, an execve() of a file that is neither ELF nor a #! script (where
 * the kernel would try binfmt_misc) looks at the guest's registrations,
 * binfmt-support's admin files /var/lib/binfmts/<name> (ten lines:
 * package, type, offset, magic or extension, mask, interpreter, detector,
 * credentials, preserve, fix_binary).  A match runs the file through the
 * interpreter, argv[0] replaced by the file's path, as the kernel does
 * without the P flag: proot's #! expansion does the rest (an interpreter
 * may itself be a script).  ELF files and scripts never get here, so the
 * common path costs nothing; this is only reached by what failed before.
 *
 * Differences to the kernel: registrations are read from the admin files
 * (update-binfmts --display shows them "disabled": there is no
 * binfmt_misc in the guest), at each such execve; detectors aren't run
 * (an entry without one is preferred when several match, else the first
 * by name); P (preserve argv[0]), C and F are ignored; foreign ELF
 * binaries (qemu-user's registrations) aren't handled.
 *
 * GPL-2.0-or-later.  */

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "ext/ratbox.h"
#include "path/path.h"
#include "tracee/tracee.h"
#include "cli/note.h"

#define MAX_MAGIC 128

static bool enabled;

int ratbox_option_binfmt(Tracee *tracee UNUSED, const Cli *cli UNUSED, const char *value UNUSED)
{
	enabled = true;
	return 0;
}

/* Decode binfmt_misc's \xHH escapes (and \\) of @text into @out.  */
static size_t unescape(const char *text, unsigned char out[MAX_MAGIC])
{
	size_t n = 0;

	while (*text != '\0' && n < MAX_MAGIC) {
		if (text[0] == '\\' && text[1] == 'x' && text[2] != '\0' && text[3] != '\0') {
			char hex[3] = { text[2], text[3], '\0' };
			out[n++] = (unsigned char) strtoul(hex, NULL, 16);
			text += 4;
		} else if (text[0] == '\\' && text[1] == '\\') {
			out[n++] = '\\';
			text += 2;
		} else {
			out[n++] = (unsigned char) *text++;
		}
	}
	return n;
}

/* Whether the admin file @path registers a handler for this file; its
 * interpreter is then in @interpreter and @has_detector says whether
 * the registration has a detector.  */
static bool matches(const char *path, const char *user_path, const unsigned char *head, size_t size,
		char interpreter[PATH_MAX], bool *has_detector)
{
	char lines[10][PATH_MAX];
	unsigned char magic[MAX_MAGIC], mask[MAX_MAGIC];
	size_t nmagic, nmask, offset, i;
	int count = 0;
	FILE *f;

	f = fopen(path, "re");
	if (f == NULL)
		return false;
	while (count < 10 && fgets(lines[count], PATH_MAX, f) != NULL) {
		size_t len = strlen(lines[count]);
		while (len > 0 && (lines[count][len - 1] == '\n' || lines[count][len - 1] == ' '
				   || lines[count][len - 1] == '\t' || lines[count][len - 1] == '\r'))
			lines[count][--len] = '\0';
		count++;
	}
	fclose(f);
	if (count < 6 || lines[5][0] != '/')
		return false;	/* corrupt, or no interpreter */
	for (i = count; i < 10; i++)
		lines[i][0] = '\0';

	if (strcmp(lines[1], "extension") == 0) {
		const char *base = strrchr(user_path, '/');
		const char *dot;
		base = base != NULL ? base + 1 : user_path;
		dot = strrchr(base, '.');
		if (dot == NULL || dot == base || lines[3][0] == '\0' || strcmp(dot + 1, lines[3]) != 0)
			return false;
	} else if (strcmp(lines[1], "magic") == 0) {
		offset = strtoul(lines[2], NULL, 10);
		nmagic = unescape(lines[3], magic);
		nmask = unescape(lines[4], mask);
		if (nmagic == 0 || offset + nmagic > size)
			return false;
		for (i = 0; i < nmagic; i++) {
			unsigned char m = i < nmask ? mask[i] : 0xff;
			if (((head[offset + i] ^ magic[i]) & m) != 0)
				return false;
		}
	} else {
		return false;
	}

	strncpy(interpreter, lines[5], PATH_MAX - 1);
	interpreter[PATH_MAX - 1] = '\0';
	*has_detector = lines[6][0] != '\0';
	return true;
}

static int by_name(const struct dirent **a, const struct dirent **b)
{
	return strcmp((*a)->d_name, (*b)->d_name);
}

bool ratbox_binfmt_interpreter(Tracee *tracee, const char *user_path,
		const unsigned char *head, size_t size, char interpreter[PATH_MAX])
{
	char dir[PATH_MAX], path[PATH_MAX], found[PATH_MAX], candidate[PATH_MAX];
	struct dirent **entries;
	bool have = false, have_detector = true;
	int n, i;

	if (!enabled)
		return false;
	if (translate_path(tracee, dir, AT_FDCWD, "/var/lib/binfmts", true) < 0)
		return false;
	n = scandir(dir, &entries, NULL, by_name);
	if (n < 0)
		return false;
	for (i = 0; i < n; i++) {
		bool detector;

		if (entries[i]->d_name[0] != '.'
		    && (size_t) snprintf(path, sizeof(path), "%s/%s", dir, entries[i]->d_name) < sizeof(path)
		    && matches(path, user_path, head, size, candidate, &detector)
		    && (!have || (have_detector && !detector))) {
			strcpy(found, candidate);
			have = true;
			have_detector = detector;
		}
		free(entries[i]);
	}
	free(entries);
	if (!have)
		return false;
	strcpy(interpreter, found);
	VERBOSE(tracee, 1, "binfmt_misc (emulated): %s runs through %s", user_path, found);
	return true;
}
