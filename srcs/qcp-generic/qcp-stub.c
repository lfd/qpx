/* SPDX-License-Identifier: GPL-2.0-only */
/* A unit that answers QCP without a system behind it.
 *
 * It is what the protocol is tested against - test.sh drives it - and what
 * qpx-ctl can be pointed at when no simulation is running. The engine is a
 * handful of variables; nothing here pretends to be physics.
 */

#include <getopt.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "qcp_server.h"
#include "qcp_util.h"

#define STUB_SHOTS_MAX	1024
#define STUB_CHUNK	64
#define QAB_UNIT_MAGIC	0x32424151u	/* "QAB2", one unit's image */
#define QAB_UNIT_HEADER	16		/* magic, machine[8], unit */

static volatile sig_atomic_t running = 1;

struct engine {
	struct qpx_stat st;
	uint32_t words;
	uint32_t shots[STUB_SHOTS_MAX];
};

static struct engine eng = {
	.st = { .t0_held = 1 },
};

static const struct option longopts[] = {
	{ "port",    required_argument, NULL, 'p' },
	{ "unit",    required_argument, NULL, 'u' },
	{ "control", no_argument,       NULL, 'C' },
	{ NULL,      0,                 NULL, 0 },
};

static void stop_running(int sig)
{
	(void)sig;
	running = 0;
}

static void say_stat(struct qcp_req *r, bool push)
{
	char line[QCP_LINE_MAX];

	qcp_stat_line(&eng.st, line, sizeof(line));
	if (push)
		qcp_push(r->srv, "%s", line);
	else
		qcp_ok(r, "%s", line);
}

static void op_stat(struct qcp_req *r)
{
	say_stat(r, false);
}

/* The run's words to the owner, chunked the way a unit drains its ring. */
static void stream_shots(struct qcp_req *r)
{
	uint32_t first, n;
	int err;

	for (first = 0; first < eng.st.shots_done; first += n) {
		n = eng.st.shots_done - first;
		if (n > STUB_CHUNK)
			n = STUB_CHUNK;
		err = qcp_push_body(r->srv, &eng.shots[first],
				    n * sizeof(eng.shots[0]),
				    "shots %u %u", first, n);
		if (err)
			break;
	}
}

static void op_load(struct qcp_req *r)
{
	uint32_t magic;

	if (r->body_len < QAB_UNIT_HEADER) {
		qcp_err(r, "EINVAL", "not a unit image");
		return;
	}
	memcpy(&magic, r->body, 4);
	if (magic != QAB_UNIT_MAGIC) {
		qcp_err(r, "EINVAL", "bad magic");
		return;
	}
	if (eng.st.status != QPX_ST_HALTED) {
		qcp_err(r, "EBUSY", "the engine is %s", qpx_status_name(eng.st.status));
		return;
	}

	eng.words = (r->body_len - QAB_UNIT_HEADER) / 4;
	eng.st.stop_pc = 0;
	eng.st.fault = QPX_FAULT_NONE;
	qcp_ok(r, "loaded %u words", eng.words);
}

static void op_arm(struct qcp_req *r)
{
	unsigned long lead, shots;
	uint32_t i;

	if (eng.st.status != QPX_ST_HALTED) {
		qcp_err(r, "EBUSY", "the engine is %s", qpx_status_name(eng.st.status));
		return;
	}
	if (!eng.st.t0_held) {
		qcp_err(r, "EPERM", "T=0 is not held");
		return;
	}
	lead = strtoul(r->argv[1], NULL, 0);
	shots = strtoul(r->argv[2], NULL, 0);
	if (lead == 0 || shots == 0 || shots > STUB_SHOTS_MAX) {
		qcp_err(r, "EINVAL", "lead and shots are 1..%d",
			STUB_SHOTS_MAX);
		return;
	}

	/* No hub drives this one, so the run is over as soon as it begins. */
	eng.st.timebase = lead + shots * 125;
	eng.st.pulses = eng.words * 2;
	eng.st.cycles = shots * 125;
	eng.st.stop_pc = eng.words;
	eng.st.result = 0x5;
	eng.st.shots_done = shots;
	for (i = 0; i < shots; i++)
		eng.shots[i] = i & 1;
	qcp_ok(r, NULL);
	stream_shots(r);
	say_stat(r, true);
}

static void op_stop(struct qcp_req *r)
{
	eng.st.status = QPX_ST_HALTED;
	qcp_ok(r, NULL);
}

static void op_halt(struct qcp_req *r)
{
	qcp_ok(r, NULL);
	qcp_close_after_reply(r);
	running = 0;
}

static void op_hold(struct qcp_req *r)
{
	eng.st.t0_held = 1;
	qcp_ok(r, NULL);
}

static void op_go(struct qcp_req *r)
{
	eng.st.t0_held = 0;
	qcp_ok(r, NULL);
}

static void op_seed(struct qcp_req *r)
{
	qcp_ok(r, NULL);
}

static void op_inject(struct qcp_req *r)
{
	if (r->argc != 2 && r->argc != 4) {
		qcp_err(r, "EINVAL", "inject <tick> <qubit> <X|Y|Z>, or clear");
		return;
	}
	qcp_ok(r, NULL);
}

static const struct qcp_op unit_ops[] = {
	QCP_OP("stat",  0, false, 0, op_stat),
	QCP_OP("load",  1, true,  1, op_load),
	QCP_OP("arm",   2, true,  0, op_arm),
	QCP_OP("stop",  0, true,  0, op_stop),
	QCP_OP("halt",  0, true,  0, op_halt),
};

/* The control channel: T=0 and the simulation's lines, one endpoint. */
static const struct qcp_op control_ops[] = {
	QCP_OP("hold",   0,  true, 0, op_hold),
	QCP_OP("go",     0,  true, 0, op_go),
	QCP_OP("load",   -1, true, 1, op_load),
	QCP_OP("seed",   1,  true, 0, op_seed),
	QCP_OP("inject", -1, true, 0, op_inject),
};

int main(int argc, char **argv)
{
	const struct qcp_op *ops = unit_ops;
	int n_ops = ARRAY_SIZE(unit_ops);
	const char *what = "unit";
	struct qcp_config cfg;
	struct qcp_server srv;
	int port = QCP_PORT;
	int unit = 0;
	int err;
	int c;

	while ((c = getopt_long(argc, argv, "p:u:", longopts, NULL)) != -1) {
		switch (c) {
		case 'p':
			port = atoi(optarg);
			break;
		case 'u':
			unit = atoi(optarg);
			break;
		case 'C':
			ops = control_ops;
			n_ops = ARRAY_SIZE(control_ops);
			what = "control";
			unit = QCP_UNIT_NONE;
			break;
		default:
			fprintf(stderr, "usage: %s [--port N] [--unit N | --control]\n",
				argv[0]);
			return 2;
		}
	}

	signal(SIGINT, stop_running);
	signal(SIGTERM, stop_running);
	signal(SIGPIPE, SIG_IGN);

	memset(&cfg, 0, sizeof(cfg));
	cfg.port = port;
	cfg.impl = "qcp-stub";
	cfg.version = "0.3";
	cfg.unit = unit;
	cfg.ops = ops;
	cfg.n_ops = n_ops;

	err = qcp_listen(&srv, &cfg);
	if (err < 0) {
		fprintf(stderr, "qcp-stub: cannot listen on %d\n", port);
		return 1;
	}
	if (unit == QCP_UNIT_NONE)
		fprintf(stderr, "qcp-stub: %s on port %d\n", what, port);
	else
		fprintf(stderr, "qcp-stub: %s %d on port %d\n", what, unit,
			port);

	while (running) {
		err = qcp_poll(&srv, 200);
		if (err < 0)
			break;
	}

	qcp_shutdown(&srv);
	return 0;
}
