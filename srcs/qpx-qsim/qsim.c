/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * The quantum model behind qpxsim, out of process.
 * The model is linked in; this half is the socket and the lines.
 *
 *     qpx-qsim-<model> [--system <system.toml>]
 *                      [--listen unix:<path>|tcp:<host>:<port>] [-v]
 */

#include <errno.h>
#include <getopt.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <netdb.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>

#define QPX_LOG_TAG "qsim"
#include "qpxlog.h"

#include "config.h"
#include "qsim.h"
#include "view.h"

#define QSIM_LINE_MAX	256
#define QSIM_URL_MAX	256

#define URL_UNIX	"unix:"
#define URL_TCP		"tcp:"

#define QSIM_DEFAULT_LISTEN URL_UNIX "/tmp/qpx-qsim.sock"

/* One client is served; the queue lets the others read "err busy". */
#define LISTEN_BACKLOG	4

enum { P_CLIENT, P_LISTEN, P_COUNT };

struct conn {
	int fd;
	char buf[QSIM_LINE_MAX];
	int len;			/* bytes buffered, no newline among them */
	int greeted;
};

static struct qpx_config_system *sys;
static const char *unix_path;
static int verbose;

__attribute__((format(printf, 1, 2)))
static void vprint(const char *fmt, ...)
{
	va_list ap;

	if (!verbose)
		return;
	va_start(ap, fmt);
	qpx_say(stdout, fmt, ap);
	va_end(ap);
}

static int write_all(int fd, const char *s, size_t n)
{
	ssize_t w;

	while (n) {
		w = write(fd, s, n);
		if (w < 0) {
			if (errno == EINTR)
				continue;
			return -1;
		}
		s += w;
		n -= w;
	}
	return 0;
}

__attribute__((format(printf, 2, 3)))
static int sendf(int fd, const char *fmt, ...)
{
	char line[QSIM_LINE_MAX];
	va_list ap;
	int n;

	va_start(ap, fmt);
	n = vsnprintf(line, sizeof(line), fmt, ap);
	va_end(ap);
	if (n < 0 || n >= (int)sizeof(line))
		return -1;
	return write_all(fd, line, n);
}

/* err is always the last thing a connection sees. */
__attribute__((format(printf, 2, 3)))
static int fail(struct conn *c, const char *fmt, ...)
{
	char why[QSIM_LINE_MAX];
	va_list ap;

	va_start(ap, fmt);
	vsnprintf(why, sizeof(why), fmt, ap);
	va_end(ap);
	qpx_err("%s\n", why);
	sendf(c->fd, "err %s\n", why);
	return -1;
}

static int fail_qubit(struct conn *c, const char *name)
{
	return fail(c, "no qubit '%s' in the register", name);
}

static int handle(struct conn *c, char *line)
{
	char *op, *a1, *a2;
	unsigned long seed;
	int q, r, bit, ret;
	double angle;

	op = strtok(line, " ");
	a1 = strtok(NULL, " ");
	a2 = strtok(NULL, " ");

	if (!op)
		return fail(c, "empty line");

	if (!strcmp(op, "hello")) {
		if (c->greeted)
			return fail(c, "hello twice");
		c->greeted = 1;
		qpx_print("client up, %s\n", model_name());
		return sendf(c->fd, "ok %s %s\n", model_name(),
			     qpx_config_system_name(sys));
	}

	if (!c->greeted)
		return fail(c, "hello first");

	if (!strcmp(op, "seed")) {
		if (!a1)
			return fail(c, "seed wants a number");
		seed = strtoul(a1, NULL, 10);
		model_seed((unsigned int)seed);
		qpx_print("seeded %lu\n", seed);
		return sendf(c->fd, "ok\n");
	}

	if (!strcmp(op, "reset")) {
		q = qpx_config_num_qubits(sys);
		ret = model_reset(q);
		if (ret)
			return fail(c, "reset");
		qpx_print("reset, %d qubit(s)\n", q);
		view_tick(1);
		return sendf(c->fd, "ok\n");
	}

	/* Time advances; neither C model keeps a clock. */
	if (!strcmp(op, "dt")) {
		if (!a1)
			return fail(c, "dt wants nanoseconds");
		return 0;
	}

	if (!strcmp(op, "rx") || !strcmp(op, "rz")) {
		if (!a1 || !a2)
			return fail(c, "rotation wants a qubit and an angle");
		q = qpx_config_qubit(sys, a1);
		if (q < 0)
			return fail_qubit(c, a1);
		angle = strtod(a2, NULL);
		if (op[1] == 'x')
			ret = model_rx(q, angle);
		else
			ret = model_rz(q, angle);
		if (ret)
			return fail(c, "rotation failed");
		vprint("%s %s %+.4f\n", op, a1, angle);
		return 0;
	}

	if (!strcmp(op, "cz")) {
		if (!a1 || !a2)
			return fail(c, "cz wants two qubits");
		q = qpx_config_qubit(sys, a1);
		if (q < 0)
			return fail_qubit(c, a1);
		r = qpx_config_qubit(sys, a2);
		if (r < 0)
			return fail_qubit(c, a2);
		if (!qpx_config_coupled(sys, q, r))
			return fail(c, "no coupling between '%s' and '%s'",
				    a1, a2);
		ret = model_cz(q, r);
		if (ret)
			return fail(c, "cz failed");
		vprint("cz %s %s\n", a1, a2);
		return 0;
	}

	if (!strcmp(op, "measure")) {
		if (!a1)
			return fail(c, "measure wants a qubit");
		q = qpx_config_qubit(sys, a1);
		if (q < 0)
			return fail_qubit(c, a1);
		ret = model_measure(q, &bit);
		if (ret)
			return fail(c, "measure failed");
		vprint("measured %s -> %d\n", a1, bit);
		view_tick(1);
		return sendf(c->fd, "bit %d\n", bit);
	}

	return fail(c, "unknown operation");
}

static int feed(struct conn *c, const char *in, int n)
{
	int i, ret;

	for (i = 0; i < n; i++) {
		if (in[i] == '\n') {
			if (c->len && c->buf[c->len - 1] == '\r')
				c->len--;
			c->buf[c->len] = 0;
			c->len = 0;
			ret = handle(c, c->buf);
			if (ret)
				return -1;
			view_tick(0);
			continue;
		}
		if (c->len == QSIM_LINE_MAX - 1)
			return fail(c, "line too long");
		c->buf[c->len++] = in[i];
	}
	return 0;
}

static void unlink_sock(void)
{
	if (unix_path)
		unlink(unix_path);
}

static int listen_unix(const char *path)
{
	struct sockaddr_un a;
	struct stat st;
	int fd, ret;
	size_t len;

	len = strlen(path);
	if (len >= sizeof(a.sun_path)) {
		qpx_err("socket path too long: %s\n", path);
		return -1;
	}
	fd = socket(AF_UNIX, SOCK_STREAM, 0);
	if (fd < 0) {
		qpx_err("socket: %s\n", strerror(errno));
		return -1;
	}
	memset(&a, 0, sizeof(a));
	a.sun_family = AF_UNIX;
	memcpy(a.sun_path, path, len + 1);

	/* Only a path nobody accepts on is stale and may be unlinked. */
	ret = connect(fd, (struct sockaddr *)&a, sizeof(a));
	if (!ret) {
		qpx_err("a service already listens on %s\n", path);
		close(fd);
		return -1;
	}
	close(fd);
	ret = stat(path, &st);
	if (!ret && !S_ISSOCK(st.st_mode)) {
		qpx_err("%s exists and is not a socket\n", path);
		return -1;
	}
	if (!ret)
		unlink(path);
	fd = socket(AF_UNIX, SOCK_STREAM, 0);
	if (fd < 0) {
		qpx_err("socket: %s\n", strerror(errno));
		return -1;
	}
	ret = bind(fd, (struct sockaddr *)&a, sizeof(a));
	if (ret < 0) {
		qpx_err("bind: %s\n", strerror(errno));
		close(fd);
		return -1;
	}
	unix_path = path;
	atexit(unlink_sock);
	return fd;
}

static int listen_tcp(char *hostport)
{
	struct addrinfo hints, *res;
	int fd, on = 1, rc;
	char *port;

	port = strrchr(hostport, ':');
	if (!port) {
		qpx_err("tcp wants host:port\n");
		return -1;
	}
	*port++ = 0;

	memset(&hints, 0, sizeof(hints));
	hints.ai_family = AF_UNSPEC;
	hints.ai_socktype = SOCK_STREAM;
	hints.ai_flags = AI_PASSIVE;
	rc = getaddrinfo(*hostport ? hostport : NULL, port, &hints, &res);
	if (rc) {
		qpx_err("%s\n", gai_strerror(rc));
		return -1;
	}
	fd = socket(res->ai_family, res->ai_socktype, 0);
	if (fd < 0) {
		qpx_err("socket: %s\n", strerror(errno));
		freeaddrinfo(res);
		return -1;
	}
	setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof(on));
	rc = bind(fd, res->ai_addr, res->ai_addrlen);
	if (rc < 0) {
		qpx_err("bind: %s\n", strerror(errno));
		close(fd);
		freeaddrinfo(res);
		return -1;
	}
	freeaddrinfo(res);
	return fd;
}

/* What follows prefix in url, or NULL. */
static char *after(char *url, const char *prefix)
{
	size_t n;

	n = strlen(prefix);
	return strncmp(url, prefix, n) ? NULL : url + n;
}

static int listen_url(char *url)
{
	int fd, ret;
	char *rest;

	rest = after(url, URL_UNIX);
	if (rest) {
		fd = listen_unix(rest);
	} else {
		rest = after(url, URL_TCP);
		if (!rest) {
			qpx_err("listen wants " URL_UNIX "<path> or "
				URL_TCP "<host>:<port>\n");
			return -1;
		}
		fd = listen_tcp(rest);
	}
	if (fd < 0)
		return -1;
	ret = listen(fd, LISTEN_BACKLOG);
	if (ret < 0) {
		qpx_err("listen: %s\n", strerror(errno));
		close(fd);
		return -1;
	}
	return fd;
}

static void serve_one(int listen_fd)
{
	struct pollfd p[P_COUNT];
	char in[QSIM_LINE_MAX];
	int fd, second, ret;
	struct conn c;
	ssize_t n;

	fd = accept(listen_fd, NULL, NULL);
	if (fd < 0) {
		if (errno != EINTR)
			qpx_err("accept: %s\n", strerror(errno));
		return;
	}

	memset(&c, 0, sizeof(c));
	c.fd = fd;

	p[P_CLIENT].fd = fd;
	p[P_CLIENT].events = POLLIN;
	p[P_LISTEN].fd = listen_fd;
	p[P_LISTEN].events = POLLIN;

	for (;;) {
		ret = poll(p, P_COUNT, view_pending() ? QSIM_REDRAW_MS : -1);
		if (ret < 0) {
			if (errno == EINTR)
				continue;
			qpx_err("poll: %s\n", strerror(errno));
			break;
		}
		view_tick(0);

		/* A second client is refused, so it fails instead of hangs. */
		if (p[P_LISTEN].revents & POLLIN) {
			second = accept(listen_fd, NULL, NULL);
			if (second >= 0) {
				sendf(second, "err busy\n");
				close(second);
				qpx_err("refused a second client\n");
			}
		}
		if (!(p[P_CLIENT].revents & (POLLIN | POLLHUP | POLLERR)))
			continue;

		n = read(fd, in, sizeof(in));
		if (n < 0 && errno == EINTR)
			continue;
		if (n <= 0)
			break;
		ret = feed(&c, in, (int)n);
		if (ret)
			break;
	}

	model_drop();
	view_tick(1);
	close(fd);
	qpx_print("client gone\n");
}

int main(int argc, char **argv)
{
	static const struct option opts[] = {
		{ "system",  required_argument, NULL, 's' },
		{ "listen",  required_argument, NULL, 'l' },
		{ "verbose", no_argument,       NULL, 'v' },
		{ "view",    no_argument,       NULL, 'V' },
		{ "no-view", no_argument,       NULL, 'N' },
		{ "radius",  required_argument, NULL, 'r' },
		{ "help",    no_argument,       NULL, 'h' },
		{ NULL, 0, NULL, 0 },
	};
	const char *url = QSIM_DEFAULT_LISTEN;
	int radius = QSIM_RADIUS_DEFAULT;
	enum view_mode view = VIEW_AUTO;
	char urlbuf[QSIM_URL_MAX];
	const char *system_path;
	int listen_fd, ret, c;

	system_path = getenv(QPX_SYSTEM_ENV);

	while ((c = getopt_long(argc, argv, "s:l:vVr:h", opts, NULL)) != -1) {
		switch (c) {
		case 's':
			system_path = optarg;
			break;
		case 'l':
			url = optarg;
			break;
		case 'v':
			verbose = 1;
			break;
		case 'V':
			view = VIEW_ON;
			break;
		case 'N':
			view = VIEW_OFF;
			break;
		case 'r':
			radius = atoi(optarg);
			if (radius < QSIM_RADIUS_MIN || radius > QSIM_RADIUS_MAX) {
				qpx_err("radius wants %d..%d\n",
					QSIM_RADIUS_MIN, QSIM_RADIUS_MAX);
				return 2;
			}
			break;
		default:
			fprintf(stderr,
				"usage: %s [--system <system.toml>]\n"
				"           [-l " URL_UNIX "<path>|"
				URL_TCP "<host>:<port>] [-v]\n"
				"           [-V|--view] [--no-view] [-r <%d..%d>]\n"
				"       the system falls back to $" QPX_SYSTEM_ENV "\n"
				"       listen default: %s\n"
				"       the view is on when stdout is a terminal\n",
				argv[0], QSIM_RADIUS_MIN, QSIM_RADIUS_MAX,
				QSIM_DEFAULT_LISTEN);
			return c == 'h' ? 0 : 2;
		}
	}
	/* listen_url chops the string apart, and the default is a literal. */
	snprintf(urlbuf, sizeof(urlbuf), "%s", url);

	if (!system_path) {
		qpx_err("no system: pass --system or set " QPX_SYSTEM_ENV "\n");
		return 2;
	}
	sys = qpx_config_system_read(system_path);
	if (!sys)
		return 1;
	ret = model_reset(qpx_config_num_qubits(sys));
	if (ret) {
		qpx_err("%s does not hold the system's %d qubits\n",
			model_name(), qpx_config_num_qubits(sys));
		return 1;
	}

	signal(SIGPIPE, SIG_IGN);

	listen_fd = listen_url(urlbuf);
	if (listen_fd < 0)
		return 1;
	qpx_print("%s listening on %s, system %s, %d qubit(s)\n", model_name(),
		  url, qpx_config_system_name(sys), qpx_config_num_qubits(sys));
	view_init(view, radius);

	for (;;)
		serve_one(listen_fd);
}
