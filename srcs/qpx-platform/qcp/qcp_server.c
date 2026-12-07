/* SPDX-License-Identifier: GPL-2.0-only */
/* QCP's server half. Lines in, lines out, sized bodies where
 * a payload is opaque; the connection is the session.
 *
 * The POSIX names are the same on both sides, only the headers differ:
 * Zephyr keeps them under zephyr/posix/, which is what CONFIG_POSIX_API
 * turns on.
 */

#include <errno.h>
#include <stdio.h>
#include <string.h>

#if defined(__ZEPHYR__)
#include <zephyr/posix/netinet/in.h>
#include <zephyr/posix/netinet/tcp.h>
#include <zephyr/posix/sys/socket.h>
#include <zephyr/posix/sys/eventfd.h>
#include <zephyr/posix/arpa/inet.h>
#include <zephyr/posix/unistd.h>
#include <zephyr/posix/fcntl.h>
#include <zephyr/posix/poll.h>
#else
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <sys/socket.h>
#include <sys/eventfd.h>
#include <arpa/inet.h>
#include <unistd.h>
#include <fcntl.h>
#include <poll.h>
#endif

#include "qcp_server.h"

#if defined(__ZEPHYR__)
/* Listener, eventfd, and per session one POLLIN and one POLLOUT. */
BUILD_ASSERT(CONFIG_ZVFS_POLL_MAX >= 2 + 2 * QCP_CONNS_MAX);
#endif

static void conn_reset(struct qcp_conn *c)
{
	memset(c, 0, sizeof(*c));
	c->fd = -1;
	c->body_op = -1;
}

static void conn_drop(struct qcp_server *s, struct qcp_conn *c)
{
	if (c->fd >= 0)
		close(c->fd);
	if (s->body_owner == c)
		s->body_owner = NULL;
	conn_reset(c);
}

static bool conn_fits(const struct qcp_conn *c, uint32_t len)
{
	return c->out_len + len <= sizeof(c->out);
}

static void conn_put(struct qcp_conn *c, const void *data, uint32_t len)
{
	memcpy(c->out + c->out_len, data, len);
	c->out_len += len;
}

static int line_make(char *buf, uint32_t size, const char *lead,
		     const char *fmt, va_list ap)
{
	int n = 0;

	if (lead)
		n = snprintf(buf, size - 1, "%s", lead);
	if (fmt && n < (int)size - 1) {
		if (n > 0)
			buf[n++] = ' ';
		n += vsnprintf(buf + n, size - 1 - n, fmt, ap);
	}
	if (n > (int)size - 2)
		n = size - 2;
	buf[n++] = '\n';
	return n;
}

/* A reply's line and body are queued as one unit or refused whole. */
static void conn_say(struct qcp_conn *c, const char *lead, const void *body,
		     uint32_t len, const char *fmt, va_list ap)
{
	static const char over[] = "err EMSGSIZE the reply does not fit\n";
	char buf[QCP_LINE_MAX];
	int n;

	if (c->fd < 0)
		return;

	n = line_make(buf, sizeof(buf), lead, fmt, ap);
	if (!conn_fits(c, n + len)) {
		if (conn_fits(c, sizeof(over) - 1))
			conn_put(c, over, sizeof(over) - 1);
		c->closing = true;
		return;
	}
	conn_put(c, buf, n);
	if (len > 0)
		conn_put(c, body, len);
}

static void conn_sayf(struct qcp_conn *c, const char *lead, const char *fmt,
		      ...)
{
	va_list ap;

	va_start(ap, fmt);
	conn_say(c, lead, NULL, 0, fmt, ap);
	va_end(ap);
}

static void conn_flush(struct qcp_server *s, struct qcp_conn *c)
{
	ssize_t n;

	while (c->out_len > 0) {
		n = send(c->fd, c->out, c->out_len, 0);
		if (n <= 0)
			return;
		c->out_len -= n;
		if (c->out_len > 0)
			memmove(c->out, c->out + n, c->out_len);
	}
	if (c->closing) {
		shutdown(c->fd, SHUT_WR);
		conn_drop(s, c);
	}
}

void qcp_ok(struct qcp_req *r, const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	conn_say(r->conn, "ok", NULL, 0, fmt, ap);
	va_end(ap);
}

void qcp_ok_body(struct qcp_req *r, const void *body, uint32_t len,
		 const char *fmt, ...)
{
	va_list ap;

	va_start(ap, fmt);
	conn_say(r->conn, "ok", body, len, fmt, ap);
	va_end(ap);
}

void qcp_err(struct qcp_req *r, const char *name, const char *fmt, ...)
{
	char lead[32];
	va_list ap;

	snprintf(lead, sizeof(lead), "err %s", name);
	va_start(ap, fmt);
	conn_say(r->conn, lead, NULL, 0, fmt, ap);
	va_end(ap);
}

void qcp_close_after_reply(struct qcp_req *r)
{
	r->conn->closing = true;
}

static struct qcp_conn *owner_get(struct qcp_server *s)
{
	struct qcp_conn *c;
	int i;

	for (i = 0; i < QCP_CONNS_MAX; i++) {
		c = &s->conns[i];
		if (c->fd >= 0 && c->owner && c->greeted)
			return c;
	}
	return NULL;
}

/* Queued whole or not at all; a push never costs the session. */
static int conn_push(struct qcp_server *s, struct qcp_conn *c,
		     const char *lead, const void *body, uint32_t len,
		     const char *fmt, va_list ap)
{
	char buf[QCP_LINE_MAX];
	int n;

	n = line_make(buf, sizeof(buf), lead, fmt, ap);
	if (!conn_fits(c, n + len))
		return -EAGAIN;
	conn_put(c, buf, n);
	if (len > 0)
		conn_put(c, body, len);
	conn_flush(s, c);
	return 0;
}

int qcp_push(struct qcp_server *s, const char *fmt, ...)
{
	struct qcp_conn *c;
	va_list ap;
	int err;

	c = owner_get(s);
	if (!c)
		return -ENOTCONN;
	va_start(ap, fmt);
	err = conn_push(s, c, "result", NULL, 0, fmt, ap);
	va_end(ap);
	return err;
}

int qcp_push_body(struct qcp_server *s, const void *body, uint32_t len,
		  const char *fmt, ...)
{
	struct qcp_conn *c;
	va_list ap;
	int err;

	c = owner_get(s);
	if (!c)
		return -ENOTCONN;
	va_start(ap, fmt);
	err = conn_push(s, c, NULL, body, len, fmt, ap);
	va_end(ap);
	return err;
}

/* Split in place; argv[0] is the keyword. */
static int tokenise(char *line, char **argv, int max)
{
	int argc = 0;

	while (*line != '\0' && argc < max) {
		while (*line == ' ')
			line++;
		if (*line == '\0')
			break;
		argv[argc++] = line;
		while (*line != '\0' && *line != ' ')
			line++;
		if (*line == ' ')
			*line++ = '\0';
	}
	return argc;
}

static bool to_u32(const char *s, uint32_t *out)
{
	uint32_t v = 0;
	int base = 10;
	int d;

	if (s[0] == '0' && (s[1] == 'x' || s[1] == 'X')) {
		base = 16;
		s += 2;
	}
	if (*s == '\0')
		return false;
	for (; *s != '\0'; s++) {
		if (*s >= '0' && *s <= '9')
			d = *s - '0';
		else if (base == 16 && *s >= 'a' && *s <= 'f')
			d = *s - 'a' + 10;
		else if (base == 16 && *s >= 'A' && *s <= 'F')
			d = *s - 'A' + 10;
		else
			return false;
		if (v > (UINT32_MAX - d) / base)
			return false;
		v = v * base + d;
	}
	*out = v;
	return true;
}

static const struct qcp_op *op_find(struct qcp_server *s, const char *key)
{
	int i;

	for (i = 0; i < s->cfg.n_ops; i++) {
		if (strcmp(s->cfg.ops[i].keyword, key) == 0)
			return &s->cfg.ops[i];
	}
	return NULL;
}

static void req_make(struct qcp_req *r, struct qcp_server *s,
		     struct qcp_conn *c, uint32_t body_len)
{
	r->srv = s;
	r->conn = c;
	r->ctx = s->cfg.ctx;
	r->argv = c->argv;
	r->argc = c->argc;
	r->body = s->body;
	r->body_len = body_len;
}

static void do_hello(struct qcp_server *s, struct qcp_conn *c)
{
	struct qcp_req r;
	char who[24];

	req_make(&r, s, c, 0);
	c->greeted = true;
	who[0] = '\0';
	if (s->cfg.unit != QCP_UNIT_NONE)
		snprintf(who, sizeof(who), "unit %u ", s->cfg.unit);
	qcp_ok(&r, "%s %s %srole %s", s->cfg.impl, s->cfg.version, who,
	       c->owner ? "owner" : "observer");
}

static void dispatch(struct qcp_req *r, const struct qcp_op *op,
		     uint32_t body_len)
{
	r->body_len = body_len;
	if (op->owner_only && !r->conn->owner) {
		qcp_err(r, "EBUSY", "another session owns this endpoint");
		return;
	}
	if (op->args >= 0 && r->argc - 1 != op->args) {
		qcp_err(r, "EINVAL", "%s takes %d argument(s)", op->keyword,
			op->args);
		return;
	}
	op->fn(r);
}

/* The tokens point into c->line and stay valid while the body arrives. */
static void line_done(struct qcp_server *s, struct qcp_conn *c)
{
	const struct qcp_op *op;
	struct qcp_req r;
	uint32_t want;

	req_make(&r, s, c, 0);

	if (c->argc == 0)
		return;

	if (strcmp(c->argv[0], "hello") == 0) {
		if (c->greeted) {
			qcp_err(&r, "EPROTO", "hello comes once");
			c->closing = true;
		} else {
			do_hello(s, c);
		}
		return;
	}

	if (!c->greeted) {
		qcp_err(&r, "EPROTO", "hello comes first");
		c->closing = true;
		return;
	}

	/* Every endpoint answers it in every role, so no table carries it. */
	if (strcmp(c->argv[0], "ping") == 0) {
		qcp_ok(&r, NULL);
		return;
	}

	op = op_find(s, c->argv[0]);
	if (!op) {
		qcp_err(&r, "ENOSYS", "unknown: %s", c->argv[0]);
		return;
	}

	if (op->body_arg == 0) {
		dispatch(&r, op, 0);
		return;
	}

	if (op->body_arg >= c->argc) {
		qcp_err(&r, "EINVAL", "%s wants a byte count", op->keyword);
		return;
	}
	if (!to_u32(c->argv[op->body_arg], &want)) {
		qcp_err(&r, "EINVAL", "%s: not a byte count", op->keyword);
		return;
	}
	if (want > QCP_BODY_MAX) {
		qcp_err(&r, "EMSGSIZE", "%u bytes exceeds %u", want,
			(unsigned int)QCP_BODY_MAX);
		c->closing = true;
		return;
	}
	if (want == 0) {
		dispatch(&r, op, 0);
		return;
	}
	/* One body buffer serves the endpoint; two at once would overwrite. */
	if (s->body_owner) {
		qcp_err(&r, "EBUSY", "another session is sending a body");
		return;
	}

	s->body_owner = c;
	c->body_op = (int)(op - s->cfg.ops);
	c->body_want = want;
	c->body_got = 0;
	c->in_body = true;
}

static void body_done(struct qcp_server *s, struct qcp_conn *c)
{
	const struct qcp_op *op = &s->cfg.ops[c->body_op];
	struct qcp_req r;

	req_make(&r, s, c, c->body_want);
	c->in_body = false;
	s->body_owner = NULL;
	dispatch(&r, op, c->body_want);
	c->body_op = -1;
}

static void conn_too_long(struct qcp_conn *c)
{
	c->in_len = 0;
	conn_sayf(c, "err EPROTO", "a line is at most %d bytes",
		  QCP_LINE_MAX);
	c->closing = true;
}

static void conn_took(struct qcp_conn *c, uint32_t n)
{
	c->in_len -= n;
	if (c->in_len > 0)
		memmove(c->in, c->in + n, c->in_len);
}

static void conn_consume(struct qcp_server *s, struct qcp_conn *c)
{
	uint32_t take, i;

	while (c->in_len > 0 && !c->closing) {
		if (c->in_body) {
			take = c->body_want - c->body_got;
			if (take > c->in_len)
				take = c->in_len;
			memcpy(s->body + c->body_got, c->in, take);
			c->body_got += take;
			conn_took(c, take);
			if (c->body_got == c->body_want)
				body_done(s, c);
			continue;
		}

		for (i = 0; i < c->in_len; i++) {
			if (c->in[i] == '\n')
				break;
		}
		/* No newline within the cap, or one past it: too long. */
		if (i >= QCP_LINE_MAX) {
			conn_too_long(c);
			return;
		}
		if (i == c->in_len)
			return;

		memcpy(c->line, c->in, i);
		c->line[i] = '\0';
		if (i > 0 && c->line[i - 1] == '\r')
			c->line[i - 1] = '\0';
		conn_took(c, i + 1);

		c->argc = tokenise(c->line, c->argv, QCP_ARGS_MAX);
		line_done(s, c);
	}
}

static void conn_read(struct qcp_server *s, struct qcp_conn *c)
{
	ssize_t n;

	if (c->in_len >= sizeof(c->in))
		return;
	n = recv(c->fd, c->in + c->in_len, sizeof(c->in) - c->in_len, 0);
	if (n == 0) {
		conn_drop(s, c);
		return;
	}
	if (n < 0) {
		if (errno != EAGAIN && errno != EWOULDBLOCK)
			conn_drop(s, c);
		return;
	}
	c->in_len += n;
	conn_consume(s, c);
}

static void srv_accept(struct qcp_server *s)
{
	static const char full[] = "err EBUSY no session slot\n";
	struct sockaddr_in peer;
	struct qcp_conn *slot;
	socklen_t pl;
	int yes = 1;
	bool owned;
	int fd, i;

	pl = sizeof(peer);
	fd = accept(s->fd, (struct sockaddr *)&peer, &pl);
	if (fd < 0)
		return;

	slot = NULL;
	owned = false;
	for (i = 0; i < QCP_CONNS_MAX; i++) {
		if (s->conns[i].fd >= 0) {
			if (s->conns[i].owner)
				owned = true;
		} else if (!slot) {
			slot = &s->conns[i];
		}
	}

	if (!slot) {
		send(fd, full, sizeof(full) - 1, 0);
		shutdown(fd, SHUT_WR);
		close(fd);
		return;
	}

	fcntl(fd, F_SETFL, O_NONBLOCK);
	/* Nagle would hold each push back for the previous one's ACK. */
	setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &yes, sizeof(yes));
	conn_reset(slot);
	slot->fd = fd;
	slot->owner = !owned;
}

int qcp_listen(struct qcp_server *s, const struct qcp_config *cfg)
{
	struct sockaddr_in a;
	int yes = 1;
	int err;
	int i;

	memset(s, 0, sizeof(*s));
	s->cfg = *cfg;
	s->body_owner = NULL;
	for (i = 0; i < QCP_CONNS_MAX; i++)
		conn_reset(&s->conns[i]);

	/* Wakes an endpoint that waits forever; one that polls ignores it. */
	s->wake = eventfd(0, EFD_NONBLOCK);
	if (s->wake < 0)
		return -1;

	s->fd = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
	if (s->fd < 0)
		goto out_wake;
	setsockopt(s->fd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));
	fcntl(s->fd, F_SETFL, O_NONBLOCK);

	memset(&a, 0, sizeof(a));
	a.sin_family = AF_INET;
	a.sin_port = htons(cfg->port);
	a.sin_addr.s_addr = htonl(INADDR_ANY);
	err = bind(s->fd, (struct sockaddr *)&a, sizeof(a));
	if (err == 0)
		err = listen(s->fd, QCP_CONNS_MAX);
	if (err < 0)
		goto out_fd;
	return 0;

out_fd:
	close(s->fd);
	s->fd = -1;
out_wake:
	close(s->wake);
	s->wake = -1;
	return -1;
}

int qcp_poll(struct qcp_server *s, int timeout_ms)
{
	struct pollfd fds[2 + QCP_CONNS_MAX];
	struct qcp_conn *c;
	eventfd_t posted;
	int i, n;
	int err;

	fds[0].fd = s->fd;
	fds[0].events = POLLIN;
	fds[0].revents = 0;
	for (i = 0; i < QCP_CONNS_MAX; i++) {
		fds[1 + i].fd = s->conns[i].fd;
		fds[1 + i].events = POLLIN;
		if (s->conns[i].out_len > 0)
			fds[1 + i].events |= POLLOUT;
		fds[1 + i].revents = 0;
	}
	n = 1 + QCP_CONNS_MAX;
	fds[n].fd = s->wake;
	fds[n].events = POLLIN;
	fds[n].revents = 0;
	n++;

	err = poll(fds, n, timeout_ms);
	if (err < 0)
		return errno == EINTR ? 0 : -1;

	if (fds[n - 1].revents & POLLIN)
		eventfd_read(s->wake, &posted);

	if (fds[0].revents & POLLIN)
		srv_accept(s);

	for (i = 0; i < QCP_CONNS_MAX; i++) {
		c = &s->conns[i];
		if (c->fd < 0)
			continue;
		if (fds[1 + i].revents & (POLLHUP | POLLERR | POLLNVAL)) {
			conn_drop(s, c);
			continue;
		}
		if (fds[1 + i].revents & POLLIN)
			conn_read(s, c);
		if (c->fd >= 0)
			conn_flush(s, c);
	}
	return 0;
}

void qcp_wake(struct qcp_server *s)
{
	if (s->wake >= 0)
		eventfd_write(s->wake, 1);
}

void qcp_shutdown(struct qcp_server *s)
{
	int i;

	for (i = 0; i < QCP_CONNS_MAX; i++)
		conn_drop(s, &s->conns[i]);
	if (s->wake >= 0)
		close(s->wake);
	if (s->fd >= 0)
		close(s->fd);
	s->wake = -1;
	s->fd = -1;
}
