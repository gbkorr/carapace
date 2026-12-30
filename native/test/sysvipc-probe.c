/* SysV IPC probe for native/test/sysvipc-host-test.sh:
 * the call sequences of PostgreSQL's sysv_shmem.c and of Qt 6's System V
 * QSystemSemaphore/QSharedMemory backends, plus the kernel semantics they
 * rely on. Each check prints "ok <name>" or "FAIL <name>: <why>"; the exit
 * status is the number of failures. Run natively first: the expectations
 * are the Linux kernel's.
 *
 *   sysvipc-probe DIR [check...]     DIR: a writable directory for key files
 *
 * Checks: shm-excl shm-rmid-attached shm-cycle pg sem-ops sem-setval sem-undo
 * qt-sem qt-shm (default: all).
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ipc.h>
#include <sys/sem.h>
#include <sys/shm.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

static const char *dir;
static int fails;
static char failed_why[256];

#define CHECK(cond, ...) do { if (!(cond)) { snprintf(failed_why, sizeof(failed_why), __VA_ARGS__); return -1; } } while (0)

union semun_garbage {	/* what C/C++ callers pass: an 8-byte union whose int member alone is set */
	int val;
	struct semid_ds *buf;
	unsigned short *array;
	void *ptr;
};

static key_t key_for(const char *name, int proj)
{
	char path[512];
	snprintf(path, sizeof(path), "%s/%s", dir, name);
	int fd = open(path, O_CREAT | O_RDWR, 0600);
	if (fd >= 0) close(fd);
	return ftok(path, proj);
}

static int wait_child(pid_t pid)
{
	int status;
	if (waitpid(pid, &status, 0) != pid) return -1;
	return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
}

static int nattch(int id)
{
	struct shmid_ds ds;
	if (shmctl(id, IPC_STAT, &ds) != 0) return -errno;
	return (int) ds.shm_nattch;
}

/* IPC_EXCL, ENOENT without IPC_CREAT, EINVAL for a bigger size, nattch over
 * a child's attach and exit, the key free again after IPC_RMID.  */
static int shm_excl(void)
{
	key_t k = key_for("shm-excl", 'E');
	CHECK(k != -1, "ftok: %s", strerror(errno));
	int old = shmget(k, 0, 0);
	if (old >= 0) shmctl(old, IPC_RMID, NULL);	/* a leftover of an aborted run */
	errno = 0;
	CHECK(shmget(k, 4096, 0600) == -1 && errno == ENOENT, "shmget without IPC_CREAT of a new key: %d %s", errno, strerror(errno));
	int id = shmget(k, 4096, IPC_CREAT | IPC_EXCL | 0600);
	CHECK(id >= 0, "shmget IPC_CREAT|IPC_EXCL: %s", strerror(errno));
	errno = 0;
	CHECK(shmget(k, 4096, IPC_CREAT | IPC_EXCL | 0600) == -1 && errno == EEXIST, "second IPC_EXCL: errno %d", errno);
	CHECK(shmget(k, 0, 0) == id, "shmget(key, 0, 0) gives another id");
	CHECK(shmget(k, 4096, IPC_CREAT | 0600) == id, "shmget IPC_CREAT of an existing key gives another id");
	errno = 0;
	CHECK(shmget(k, 1 << 20, 0600) == -1 && errno == EINVAL, "a bigger size: errno %d", errno);
	char *a = shmat(id, NULL, 0);
	CHECK(a != (void *) -1, "shmat: %s", strerror(errno));
	strcpy(a, "parent");
	struct shmid_ds ds;
	CHECK(shmctl(id, IPC_STAT, &ds) == 0, "IPC_STAT: %s", strerror(errno));
	CHECK(ds.shm_segsz >= 4096 && ds.shm_segsz < 8192, "shm_segsz %zu", (size_t) ds.shm_segsz);
	CHECK(ds.shm_nattch == 1, "nattch %lu after one shmat", (unsigned long) ds.shm_nattch);
	int p[2]; CHECK(pipe(p) == 0, "pipe");
	pid_t pid = fork();
	if (pid == 0) {
		close(p[0]);
		int cid = shmget(k, 0, 0);
		char *c = shmat(cid, NULL, 0);
		if (c == (void *) -1 || strcmp(c, "parent") != 0) _exit(1);
		strcpy(c, "child");
		char n = (char) nattch(cid);
		(void) !write(p[1], &n, 1);
		_exit(0);
	}
	close(p[1]);
	char n = 0; (void) !read(p[0], &n, 1); close(p[0]);
	CHECK(wait_child(pid) == 0, "the child couldn't attach and read the segment");
	CHECK(n == 3, "nattch %d with the child attached (want 3: the parent, the child's inherited and its own attach)", n);
	CHECK(strcmp(a, "child") == 0, "the child's write isn't seen");
	CHECK(nattch(id) == 1, "nattch %d after the child exited", nattch(id));
	CHECK(shmdt(a) == 0, "shmdt: %s", strerror(errno));
	CHECK(nattch(id) == 0, "nattch %d after shmdt", nattch(id));
	CHECK(shmctl(id, IPC_RMID, NULL) == 0, "IPC_RMID: %s", strerror(errno));
	errno = 0;
	CHECK(shmget(k, 0, 0) == -1 && errno == ENOENT, "the key still exists after IPC_RMID (errno %d)", errno);
	int id2 = shmget(k, 4096, IPC_CREAT | IPC_EXCL | 0600);
	CHECK(id2 >= 0, "IPC_EXCL after IPC_RMID: %s", strerror(errno));
	CHECK(shmctl(id2, IPC_RMID, NULL) == 0, "IPC_RMID of the new segment");
	return 0;
}

/* IPC_RMID of an attached segment: the key is free at once (a new segment
 * with it), the old mapping stays usable until it's detached.  */
static int shm_rmid_attached(void)
{
	key_t k = key_for("shm-rmid", 'R');
	int old = shmget(k, 0, 0);
	if (old >= 0) shmctl(old, IPC_RMID, NULL);
	int id = shmget(k, 8192, IPC_CREAT | IPC_EXCL | 0600);
	CHECK(id >= 0, "create: %s", strerror(errno));
	char *a = shmat(id, NULL, 0);
	CHECK(a != (void *) -1, "shmat: %s", strerror(errno));
	strcpy(a, "old");
	CHECK(shmctl(id, IPC_RMID, NULL) == 0, "IPC_RMID: %s", strerror(errno));
	errno = 0;
	CHECK(shmget(k, 0, 0) == -1 && errno == ENOENT, "the key still names the removed segment (errno %d)", errno);
	int id2 = shmget(k, 4096, IPC_CREAT | IPC_EXCL | 0600);
	CHECK(id2 >= 0, "create with the key again: %s", strerror(errno));
	char *b = shmat(id2, NULL, 0);
	CHECK(b != (void *) -1, "shmat of the new one: %s", strerror(errno));
	CHECK(b[0] == 0, "the new segment has the old one's data");
	strcpy(b, "new");
	CHECK(strcmp(a, "old") == 0, "the old mapping changed");
	CHECK(shmdt(a) == 0 && shmdt(b) == 0, "shmdt");
	CHECK(shmctl(id2, IPC_RMID, NULL) == 0, "IPC_RMID of the new one");
	return 0;
}

/* create, attach, detach, remove the same key 20 times, each in its own
 * process (initdb's repeated "postgres --check" runs).  */
static int shm_cycle(void)
{
	key_t k = key_for("shm-cycle", 'C');
	for (int i = 0; i < 20; i++) {
		pid_t pid = fork();
		if (pid == 0) {
			int id = shmget(k, 56, IPC_CREAT | IPC_EXCL | 0600);
			if (id < 0) _exit(10);
			char *a = shmat(id, NULL, 0);
			if (a == (void *) -1) _exit(11);
			a[0] = 'x';
			if (shmdt(a) != 0) _exit(12);
			if (shmctl(id, IPC_RMID, NULL) != 0) _exit(13);
			_exit(0);
		}
		int st = wait_child(pid);
		CHECK(st == 0, "round %d: status %d (10 shmget, 11 shmat, 12 shmdt, 13 IPC_RMID)", i, st);
	}
	return 0;
}

/* PostgreSQL's PGSharedMemoryCreate (src/backend/port/sysv_shmem.c): a
 * segment left by a crashed postmaster (attached, never removed) is found
 * by IPC_EXCL, checked (IPC_STAT nattch, shmat, header), removed and made
 * again; each try is bounded here (PostgreSQL would loop for ever).  */
struct pg_header { int32_t magic; pid_t creator; dev_t device; ino_t inode; };
#define PG_MAGIC 679834894
static void *pg_internal_create(key_t k, size_t size, int *out_id)
{
	int id = shmget(k, size, IPC_CREAT | IPC_EXCL | 0600);
	if (id < 0) {
		if (errno == EEXIST || errno == EACCES || errno == EIDRM) return NULL;
		return (void *) -2;
	}
	void *a = shmat(id, NULL, 0);
	if (a == (void *) -1) return (void *) -3;
	*out_id = id;
	return a;
}
static int pg_create(key_t k, int *tries, int *out_id)
{
	struct stat st;
	stat(dir, &st);
	for (*tries = 1; *tries <= 5; (*tries)++) {
		void *a = pg_internal_create(k, 4096, out_id);
		if (a == (void *) -2 || a == (void *) -3) return -1;
		if (a) {
			struct pg_header *h = a;
			h->magic = PG_MAGIC; h->creator = getpid(); h->device = st.st_dev; h->inode = st.st_ino;
			return 0;
		}
		int id = shmget(k, sizeof(struct pg_header), 0);
		if (id < 0) { k++; continue; }	/* SHMSTATE_FOREIGN */
		struct shmid_ds ds;
		if (shmctl(id, IPC_STAT, &ds) < 0) { if (errno == EINVAL) continue; return -2; }
		struct pg_header *h = shmat(id, NULL, 0);
		if (h == (void *) -1) return -3;
		if (h->magic != PG_MAGIC || h->device != st.st_dev || h->inode != st.st_ino) { k++; shmdt(h); continue; }
		if (ds.shm_nattch != 0) { shmdt(h); return -4; }	/* "pre-existing shared memory block is still in use" */
		if (shmctl(id, IPC_RMID, NULL) < 0) k++;
		shmdt(h);
	}
	return -5;
}
static int pg(void)
{
	key_t k = key_for("pg", 'G');
	int old = shmget(k, 0, 0);
	if (old >= 0) shmctl(old, IPC_RMID, NULL);
	/* "postgres --check" runs: create, detach, remove at exit */
	for (int i = 0; i < 3; i++) {
		pid_t pid = fork();
		if (pid == 0) {
			int tries, id;
			if (pg_create(k, &tries, &id) != 0 || tries != 1) _exit(20 + tries);
			if (shmdt(shmat(id, NULL, 0)) != 0) _exit(30);
			struct shmid_ds ds;	/* our own attach is the only one */
			if (shmctl(id, IPC_STAT, &ds) != 0 || ds.shm_nattch != 1) _exit(31);
			_exit(shmctl(id, IPC_RMID, NULL) == 0 ? 0 : 32);
		}
		int st = wait_child(pid);
		CHECK(st == 0, "check run %d: status %d", i, st);
	}
	/* a crashed postmaster: attached, exits without removing */
	pid_t pid = fork();
	if (pid == 0) { int tries, id; _exit(pg_create(k, &tries, &id) == 0 ? 0 : 1); }
	CHECK(wait_child(pid) == 0, "the crashing postmaster couldn't create");
	/* the next start finds it, removes it and makes a new one */
	int tries, id;
	int r = pg_create(k, &tries, &id);
	CHECK(r == 0, "start after the crash: %d (-4 still in use, -5 looped)", r);
	CHECK(tries == 2, "start after the crash took %d tries", tries);
	CHECK(shmctl(id, IPC_RMID, NULL) == 0, "IPC_RMID");
	return 0;
}

/* semop/semctl as the kernel does them.  */
static int sem_ops(void)
{
	int id = semget(IPC_PRIVATE, 3, IPC_CREAT | 0600);
	CHECK(id >= 0, "semget: %s", strerror(errno));
	unsigned short vals[3] = { 1, 2, 3 }, got[3] = { 0 };
	CHECK(semctl(id, 0, SETALL, vals) == 0, "SETALL: %s", strerror(errno));
	CHECK(semctl(id, 0, GETALL, got) == 0 && got[0] == 1 && got[1] == 2 && got[2] == 3, "GETALL %d %d %d", got[0], got[1], got[2]);
	struct sembuf op = { 1, -2, 0 };
	CHECK(semop(id, &op, 1) == 0, "semop: %s", strerror(errno));
	CHECK(semctl(id, 1, GETVAL) == 0, "GETVAL %d", semctl(id, 1, GETVAL));
	CHECK(semctl(id, 1, GETPID) == getpid(), "GETPID %d, pid %d", semctl(id, 1, GETPID), getpid());
	CHECK(semctl(id, 0, GETNCNT) == 0 && semctl(id, 0, GETZCNT) == 0, "GETNCNT/GETZCNT");
	struct semid_ds ds; memset(&ds, 0, sizeof(ds));
	union semun_garbage arg; arg.buf = &ds;
	CHECK(semctl(id, 0, IPC_STAT, arg) == 0, "IPC_STAT: %s", strerror(errno));
	CHECK(ds.sem_nsems == 3, "sem_nsems %lu", (unsigned long) ds.sem_nsems);
	CHECK((ds.sem_perm.mode & 0777) == 0600, "mode %o", ds.sem_perm.mode);
	CHECK(ds.sem_perm.uid == geteuid(), "uid %u, euid %u", ds.sem_perm.uid, geteuid());
	/* a waiter woken by another process */
	pid_t pid = fork();
	if (pid == 0) { struct sembuf w = { 1, -1, 0 }; _exit(semop(id, &w, 1) == 0 ? 0 : 1); }
	for (int i = 0; i < 200 && semctl(id, 1, GETNCNT) != 1; i++) usleep(10000);
	CHECK(semctl(id, 1, GETNCNT) == 1, "GETNCNT %d with a waiter", semctl(id, 1, GETNCNT));
	struct sembuf post = { 1, 1, 0 };
	CHECK(semop(id, &post, 1) == 0, "post");
	CHECK(wait_child(pid) == 0, "the waiter wasn't woken");
	errno = 0;
	struct sembuf nw = { 1, -1, IPC_NOWAIT };
	CHECK(semop(id, &nw, 1) == -1 && errno == EAGAIN, "IPC_NOWAIT: errno %d", errno);
	CHECK(semctl(id, 0, IPC_RMID) == 0, "IPC_RMID");
	errno = 0;
	CHECK(semctl(id, 0, GETVAL) == -1 && (errno == EINVAL || errno == EIDRM), "GETVAL after IPC_RMID: errno %d", errno);
	return 0;
}

/* SETVAL through glibc's variadic semctl with an 8-byte union whose upper half
 * isn't zero (C/C++ callers set only .val; Qt's QSystemSemaphore does): the
 * kernel takes the int. Also the range: 0..32767.  */
static int sem_setval(void)
{
	int id = semget(IPC_PRIVATE, 1, IPC_CREAT | 0600);
	CHECK(id >= 0, "semget: %s", strerror(errno));
	union semun_garbage u;
	u.ptr = (void *) (uintptr_t) 0x5a5a5a5a00000000ULL;
	u.val = 1;
	CHECK(semctl(id, 0, SETVAL, u) == 0, "SETVAL 1 (upper half set): %s", strerror(errno));
	CHECK(semctl(id, 0, GETVAL) == 1, "GETVAL %d", semctl(id, 0, GETVAL));
	u.val = 32767;
	CHECK(semctl(id, 0, SETVAL, u) == 0 && semctl(id, 0, GETVAL) == 32767, "SETVAL 32767: %s", strerror(errno));
	u.val = 32768; errno = 0;
	CHECK(semctl(id, 0, SETVAL, u) == -1 && errno == ERANGE, "SETVAL 32768: errno %d", errno);
	u.val = -1; errno = 0;
	CHECK(semctl(id, 0, SETVAL, u) == -1 && errno == ERANGE, "SETVAL -1: errno %d", errno);
	semctl(id, 0, IPC_RMID);
	return 0;
}

/* SEM_UNDO: a process that exits holding a lock gives it back.  */
static int sem_undo(void)
{
	int id = semget(IPC_PRIVATE, 2, IPC_CREAT | 0600);
	CHECK(id >= 0, "semget: %s", strerror(errno));
	union semun_garbage u; u.ptr = NULL; u.val = 1;
	CHECK(semctl(id, 0, SETVAL, u) == 0, "SETVAL");
	pid_t pid = fork();
	if (pid == 0) {
		struct sembuf ops[2] = { { 0, -1, SEM_UNDO }, { 1, 5, SEM_UNDO } };
		if (semop(id, ops, 2) != 0) _exit(1);
		if (semctl(id, 0, GETVAL) != 0 || semctl(id, 1, GETVAL) != 5) _exit(2);
		_exit(0);	/* exits holding semaphore 0 */
	}
	CHECK(wait_child(pid) == 0, "the child's semop failed");
	CHECK(semctl(id, 0, GETVAL) == 1, "semaphore 0 is %d after the holder exited (want 1)", semctl(id, 0, GETVAL));
	CHECK(semctl(id, 1, GETVAL) == 0, "semaphore 1 is %d after the holder exited (want 0)", semctl(id, 1, GETVAL));
	/* undo through execve, a thread's exit doesn't undo */
	pid = fork();
	if (pid == 0) {
		struct sembuf op = { 0, -1, SEM_UNDO };
		if (semop(id, &op, 1) != 0) _exit(1);
		execl("/bin/true", "true", (char *) NULL);
		_exit(3);
	}
	CHECK(wait_child(pid) == 0, "the exec child failed");
	CHECK(semctl(id, 0, GETVAL) == 1, "semaphore 0 is %d after the holder exec'd and exited", semctl(id, 0, GETVAL));
	/* released by hand: nothing to undo */
	pid = fork();
	if (pid == 0) {
		struct sembuf op = { 0, -1, SEM_UNDO }, rel = { 0, 1, SEM_UNDO };
		_exit(semop(id, &op, 1) == 0 && semop(id, &rel, 1) == 0 ? 0 : 1);
	}
	CHECK(wait_child(pid) == 0, "lock/unlock child");
	CHECK(semctl(id, 0, GETVAL) == 1, "semaphore 0 is %d after lock+unlock+exit", semctl(id, 0, GETVAL));
	semctl(id, 0, IPC_RMID);
	return 0;
}

/* Qt 6.8 QSystemSemaphoreSystemV::handle + modifySemaphore + cleanHandle.  */
static int qt_sem_open(key_t k, int initial, int *created)
{
	int s = semget(k, 1, 0600 | IPC_CREAT | IPC_EXCL);
	*created = 0;
	if (s == -1) {
		if (errno == EEXIST) s = semget(k, 1, 0600 | IPC_CREAT);
		if (s == -1) return -1;
	} else {
		*created = 1;
	}
	if (*created && initial >= 0) {
		union semun_garbage init_op;
		init_op.ptr = (void *) (uintptr_t) 0x7fff00000000ULL;	/* what's left on the stack */
		init_op.val = initial;
		if (semctl(s, 0, SETVAL, init_op) == -1) return -2;
	}
	return s;
}
static int qt_sem(void)
{
	char path[512];
	snprintf(path, sizeof(path), "%s/qipc_systemsem_test", dir);
	unlink(path);
	int fd = open(path, O_EXCL | O_CREAT | O_RDWR, 0640);
	CHECK(fd >= 0, "key file: %s", strerror(errno));
	close(fd);
	key_t k = ftok(path, 'Q');
	CHECK(k != -1, "ftok: %s", strerror(errno));
	int created, s = qt_sem_open(k, 1, &created);
	CHECK(s >= 0, "handle(): %s (%s)", s == -2 ? "semctl SETVAL" : "semget", strerror(errno));
	CHECK(created, "the semaphore wasn't new");
	struct sembuf acquire = { 0, -1, SEM_UNDO }, release = { 0, 1, SEM_UNDO };
	CHECK(semop(s, &acquire, 1) == 0, "acquire: %s", strerror(errno));
	/* another QSystemSemaphore on the same key (Open mode): EEXIST, then the same one */
	int created2, s2 = qt_sem_open(k, 1, &created2);
	CHECK(s2 == s && !created2, "second handle %d (first %d), created %d", s2, s, created2);
	errno = 0;
	struct sembuf try = { 0, -1, SEM_UNDO | IPC_NOWAIT };
	CHECK(semop(s2, &try, 1) == -1 && errno == EAGAIN, "a second acquire didn't block (errno %d)", errno);
	CHECK(semop(s, &release, 1) == 0, "release: %s", strerror(errno));
	CHECK(semctl(s, 0, GETVAL) == 1, "value %d after release", semctl(s, 0, GETVAL));
	CHECK(semctl(s, 0, IPC_RMID, 0) == 0, "cleanHandle IPC_RMID: %s", strerror(errno));
	unlink(path);
	return 0;
}

/* Qt 6.8 QSharedMemorySystemV: create, attach (shmget(key, 0, 0600), shmat,
 * IPC_STAT size), a second attacher, detach (nattch check, IPC_RMID when 0,
 * key file removed), attach again → NotFound.  */
static int qt_shm(void)
{
	char path[512];
	snprintf(path, sizeof(path), "%s/qipc_sharedmemory_test", dir);
	unlink(path);
	int fd = open(path, O_EXCL | O_CREAT | O_RDWR, 0640);
	CHECK(fd >= 0, "key file");
	close(fd);
	key_t k = ftok(path, 'Q');
	CHECK(shmget(k, 1000, 0600 | IPC_CREAT | IPC_EXCL) != -1, "create: %s", strerror(errno));
	int id = shmget(k, 0, 0600);
	CHECK(id != -1, "attach shmget: %s", strerror(errno));
	char *m = shmat(id, NULL, 0);
	CHECK(m != (void *) -1, "shmat: %s", strerror(errno));
	struct shmid_ds ds;
	CHECK(shmctl(id, IPC_STAT, &ds) == 0, "IPC_STAT: %s", strerror(errno));
	CHECK(ds.shm_segsz >= 1000, "size %zu", (size_t) ds.shm_segsz);
	strcpy(m, "qt");
	pid_t pid = fork();
	if (pid == 0) {	/* another instance: attach, read, detach without removing */
		int cid = shmget(k, 0, 0600);
		char *c = shmat(cid, NULL, SHM_RDONLY);
		if (c == (void *) -1 || strcmp(c, "qt") != 0) _exit(1);
		struct shmid_ds cds;
		if (shmctl(cid, IPC_STAT, &cds) != 0 || cds.shm_nattch != 3) _exit(2);	/* the parent, the inherited one, its own */
		shmdt(c);
		if (shmctl(shmget(k, 0, 0400), IPC_STAT, &cds) != 0 || cds.shm_nattch != 2) _exit(3);
		_exit(0);
	}
	int st = wait_child(pid);
	CHECK(st == 0, "second instance: status %d (1 attach, 2 nattch with both, 3 nattch after its detach)", st);
	CHECK(shmdt(m) == 0, "shmdt");
	int id2 = shmget(k, 0, 0400);
	CHECK(id2 == id, "shmget after detach: %d", id2);
	CHECK(shmctl(id2, IPC_STAT, &ds) == 0 && ds.shm_nattch == 0, "nattch %lu after the last detach", (unsigned long) ds.shm_nattch);
	CHECK(shmctl(id2, IPC_RMID, &ds) == 0, "IPC_RMID: %s", strerror(errno));
	unlink(path);
	errno = 0;
	CHECK(shmget(k, 0, 0600) == -1 && errno == ENOENT, "attach after removal: errno %d (want ENOENT)", errno);
	return 0;
}

static const struct { const char *name; int (*fn)(void); } checks[] = {
	{ "shm-excl", shm_excl }, { "shm-rmid-attached", shm_rmid_attached }, { "shm-cycle", shm_cycle },
	{ "pg", pg }, { "sem-ops", sem_ops }, { "sem-setval", sem_setval }, { "sem-undo", sem_undo },
	{ "qt-sem", qt_sem }, { "qt-shm", qt_shm },
};

int main(int argc, char **argv)
{
	if (argc < 2) { fprintf(stderr, "usage: %s DIR [check...]\n", argv[0]); return 100; }
	dir = argv[1];
	setvbuf(stdout, NULL, _IOLBF, 0);
	for (size_t i = 0; i < sizeof(checks) / sizeof(checks[0]); i++) {
		int wanted = argc == 2;
		for (int j = 2; j < argc; j++) wanted |= strcmp(argv[j], checks[i].name) == 0;
		if (!wanted) continue;
		failed_why[0] = 0;
		if (checks[i].fn() == 0) printf("ok %s\n", checks[i].name);
		else { printf("FAIL %s: %s\n", checks[i].name, failed_why); fails++; }
	}
	return fails;
}
