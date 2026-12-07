/* SPDX-License-Identifier: GPL-2.0-only */
/* The QCP server half, shared by every endpoint that answers:
 * qpxd on a unit, qpxhub and qpxsim in the simulation. One listener, one
 * owner session, observers beside it.
 *
 * Nothing here blocks. qpxhub and qpxsim call qcp_poll() from inside
 * Verilator's tick, where a blocking call would stall the whole system;
 * qpxd passes a timeout and lets it wait.
 */

#ifndef QCP_SERVER_H
#define QCP_SERVER_H

#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>

#define QCP_PORT	4223
#define QCP_LINE_MAX	256
#define QCP_ARGS_MAX	8
#define QCP_CONNS_MAX	2

/* The largest body (a LOADed .qab) and the slack before a push says EAGAIN. */
#ifndef QCP_BODY_MAX
#define QCP_BODY_MAX	16384
#endif
#ifndef QCP_OUT_MAX
#define QCP_OUT_MAX	8192
#endif
#ifndef QCP_IN_MAX
#define QCP_IN_MAX	2048
#endif

struct qcp_server;
struct qcp_conn;

/* One request, tokenised and role-checked. argv[0] is the keyword. */
struct qcp_req {
	struct qcp_server *srv;
	struct qcp_conn *conn;
	void *ctx;
	int argc;
	char **argv;
	const uint8_t *body;
	uint32_t body_len;
};

struct qcp_op {
	const char *keyword;
	int args;		/* arguments after the keyword; -1 is any */
	bool owner_only;
	int body_arg;		/* argv index holding the body size; 0 is none */
	void (*fn)(struct qcp_req *r);
};

/* An op table row by name, so reordering the struct breaks no table. */
#define QCP_OP(kw, nargs, owner, body, handler) {	\
	.keyword = (kw),				\
	.args = (nargs),				\
	.owner_only = (owner),				\
	.body_arg = (body),				\
	.fn = (handler),				\
}

struct qcp_config {
	uint16_t port;
	const char *impl;	/* "qpxd", named in the hello reply */
	const char *version;
	uint16_t unit;		/* QCP_UNIT_NONE for a service */
	const struct qcp_op *ops;
	int n_ops;
	void *ctx;
};

#define QCP_UNIT_NONE	0xffff

struct qcp_conn {
	int fd;
	bool greeted;
	bool owner;
	bool closing;
	bool in_body;
	int body_op;		/* the op whose body is arriving; -1 is none */
	uint32_t body_want;
	uint32_t body_got;
	char line[QCP_LINE_MAX];
	char *argv[QCP_ARGS_MAX];
	int argc;
	uint8_t in[QCP_IN_MAX];
	uint32_t in_len;
	uint8_t out[QCP_OUT_MAX];
	uint32_t out_len;
};

struct qcp_server {
	int fd;
	int wake;		/* qcp_wake() posts here; -1 if none */
	struct qcp_config cfg;
	struct qcp_conn conns[QCP_CONNS_MAX];
	struct qcp_conn *body_owner;
	uint8_t body[QCP_BODY_MAX];
};

int qcp_listen(struct qcp_server *s, const struct qcp_config *cfg);
int qcp_poll(struct qcp_server *s, int timeout_ms);
void qcp_shutdown(struct qcp_server *s);

/* End a waiting qcp_poll(); it writes, so thread context only. */
void qcp_wake(struct qcp_server *s);

/* Replies. A NULL format is a bare "ok". */
void qcp_ok(struct qcp_req *r, const char *fmt, ...);
void qcp_ok_body(struct qcp_req *r, const void *body, uint32_t len,
		 const char *fmt, ...);
void qcp_err(struct qcp_req *r, const char *name, const char *fmt, ...);

/*
 * Unsolicited, to the owner: 0, -EAGAIN (no room now), -ENOTCONN.
 * qcp_push leads with "result"; qcp_push_body sends fmt's line whole,
 * then len raw bytes.
 */
int qcp_push(struct qcp_server *s, const char *fmt, ...);
int qcp_push_body(struct qcp_server *s, const void *body, uint32_t len,
		  const char *fmt, ...);

/* Let the reply out, then end the session. What halt needs. */
void qcp_close_after_reply(struct qcp_req *r);

#endif /* QCP_SERVER_H */
