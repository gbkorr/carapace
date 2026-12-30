/* Unix socket ping-pong for proot's socket syscall overhead
 * (native/test/recv-bench.sh): two processes bounce one byte over a
 * socketpair, N round trips, each side sendmsg() + a receive per trip.
 *
 *   recv-bench N MODE     MODE: noname   recvmsg, msg_name NULL (X, D-Bus, Firefox IPC)
 *                               name     recvmsg with a sockaddr_un buffer
 *                               recv     recv() (recvfrom without an address)
 *                               read     read() (no socket syscall traced)
 *
 * Prints "MODE N us_per_round_trip".  Built static, so the same binary
 * runs on the host, in any guest and on Android.  GPL-2.0-or-later.  */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>

static int mode;	/* 0 noname, 1 name, 2 recv, 3 read */

static void put(int fd)
{
	char c = 'x';
	struct iovec iov = { &c, 1 };
	struct msghdr msg = { .msg_iov = &iov, .msg_iovlen = 1 };
	if (sendmsg(fd, &msg, 0) != 1)
		_exit(2);
}

static void get(int fd)
{
	char c;
	struct sockaddr_un from;
	struct iovec iov = { &c, 1 };
	struct msghdr msg = { .msg_iov = &iov, .msg_iovlen = 1 };
	ssize_t n;

	switch (mode) {
	case 1:
		msg.msg_name = &from;
		msg.msg_namelen = sizeof(from);
		/* fall through */
	case 0:
		n = recvmsg(fd, &msg, 0);
		break;
	case 2:
		n = recv(fd, &c, 1, 0);
		break;
	default:
		n = read(fd, &c, 1);
		break;
	}
	if (n != 1)
		_exit(3);
}

int main(int argc, char **argv)
{
	static const char *names[] = { "noname", "name", "recv", "read" };
	struct timespec t0, t1;
	long i, n;
	int sv[2], status;
	pid_t child;
	double us;

	if (argc != 3)
		goto usage;
	n = atol(argv[1]);
	for (mode = 0; mode < 4; mode++)
		if (strcmp(argv[2], names[mode]) == 0)
			break;
	if (n <= 0 || mode == 4)
		goto usage;
	if (socketpair(AF_UNIX, SOCK_STREAM, 0, sv) < 0) {
		perror("socketpair");
		return 1;
	}
	child = fork();
	if (child == 0) {
		close(sv[0]);
		for (i = 0; i < n; i++) {
			get(sv[1]);
			put(sv[1]);
		}
		_exit(0);
	}
	close(sv[1]);
	clock_gettime(CLOCK_MONOTONIC, &t0);
	for (i = 0; i < n; i++) {
		put(sv[0]);
		get(sv[0]);
	}
	clock_gettime(CLOCK_MONOTONIC, &t1);
	waitpid(child, &status, 0);
	us = ((t1.tv_sec - t0.tv_sec) * 1e9 + (t1.tv_nsec - t0.tv_nsec)) / 1e3 / n;
	printf("%s %ld %.2f\n", names[mode], n, us);
	return 0;
usage:
	fprintf(stderr, "usage: recv-bench N noname|name|recv|read\n");
	return 2;
}
