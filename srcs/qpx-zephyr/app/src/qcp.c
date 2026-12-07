/* SPDX-License-Identifier: GPL-2.0-only */
/* qpxd's QCP endpoint. The protocol is the shared server half in
 * srcs/qpx-platform/qcp, so what is here is what a unit means by each
 * operation: the engine behind it, and the words its snapshot is
 * reported in.
 *
 * Everything pushed goes out from the loop, not from the interrupt: the ISR
 * drains the device queue into the ring and knocks, and the next turn
 * streams the ring - then, once it is empty after a run, the result. One
 * context owns the session that way, which a socket shared with an ISR
 * could not promise.
 */

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <zephyr/kernel.h>
#include <zephyr/devicetree.h>
#include <zephyr/sys/atomic.h>
#include <zephyr/sys/sys_io.h>

#include <qab.h>
#include <qcp_server.h>
#include <qpx_ee_abi.h>
#include <qpx_ee_qab.h>
#include <qpx_ee_regs.h>

#include "qpx.h"
#include "qcpd.h"

#define QPXD_VERSION	"0.3"

/* How long to wait out a poll that is failing rather than blocking. */
#define POLL_RETRY_MS	1000

/* A live run is also polled, for a tail the watermark never announces. */
#define STREAM_POLL_MS	250

/* Words a push carries at most; it bounds the work per turn. */
#define STREAM_CHUNK	256

#define FINISH DT_NODELABEL(finish0)

static struct qcp_server srv;
static struct qpx *dev;
static struct k_work wake_work;
static atomic_t push_due;
static bool halting;

/* A live run streams; between runs the loop is purely event-driven. */
static bool streaming;

/* Last engine status reported, so a stat logs transitions only. */
static int engine_state = -1;

static void qab_apply_mask(struct qpx *q, const struct qab_view *v)
{
	const uint32_t *w;
	uint32_t size, i;

	qpx_mask_clear(q);
	w = qab_find(v, QAB_SEC_UNIT_MASK, &size);
	if (!w)
		return;
	for (i = 0; i < size / 4; i++)
		qpx_mask(q, i, w[i]);
}

static void narrate(const struct qpx_stat *st)
{
	if ((int)st->status == engine_state)
		return;
	engine_state = st->status;
	if (st->status == QPX_ST_HALTED)
		printk("qpxd: halted at pc %u, %u pulses, %u cycles, %u shot(s), result 0x%x\n",
		       st->stop_pc, st->pulses, st->cycles, st->shots_done,
		       st->result);
	else if (st->status == QPX_ST_FAULTED)
		printk("qpxd: FAULTED (%s) at pc %u after %u cycles\n",
		       qpx_ee_fault_name(st->fault), st->stop_pc, st->cycles);
	else
		printk("qpxd: engine %s\n", qpx_ee_status_name(st->status));
}

static void op_stat(struct qcp_req *r)
{
	char line[QCP_LINE_MAX];
	struct qpx_stat st;
	int err;

	err = qpx_stat_read(dev, &st);
	if (err) {
		qcp_err(r, "EIO", "the engine did not answer a snapshot");
		return;
	}
	qpx_ee_stat_line(&st, line, sizeof(line));
	qcp_ok(r, "%s", line);
	narrate(&st);
}

/* The engine takes the words and the mask of a unit image, nothing else. */
static void op_load(struct qcp_req *r)
{
	const uint32_t *code;
	struct qab_view v;
	uint32_t size;
	int err;

	err = qab_open(&v, r->body, r->body_len);
	if (err || qab_is_container(&v)) {
		qcp_err(r, "EINVAL", "not a unit image");
		return;
	}
	if (!qab_machine_is(&v, QAB_MACHINE)) {
		qcp_err(r, "EINVAL", "image is for machine %s, this is %s",
			v.machine, QAB_MACHINE);
		return;
	}
	if (v.unit != dev->unit) {
		qcp_err(r, "EINVAL", "image is for unit %u, this is unit %u",
			v.unit, dev->unit);
		return;
	}

	code = qab_find(&v, QAB_SEC_CODE, &size);
	if (!code) {
		qcp_err(r, "EINVAL", "no CODE section");
		return;
	}
	if (size % 4) {
		qcp_err(r, "EINVAL", "CODE is not whole words (%u bytes)",
			size);
		return;
	}
	err = qpx_load_program(dev, code, size / 4);
	if (err) {
		qcp_err(r, "EBUSY", "the engine refused %u words (%d)",
			size / 4, err);
		return;
	}
	qab_apply_mask(dev, &v);

	engine_state = QPX_ST_HALTED;
	printk("qpxd: loaded %u instructions (%u bytes)\n", size / 4,
	       r->body_len);
	qcp_ok(r, "loaded %u words", size / 4);
}

static void op_arm(struct qcp_req *r)
{
	unsigned long lead, shots;
	char *rest;
	int err;

	lead = strtoul(r->argv[1], &rest, 0);
	if (*rest != '\0') {
		qcp_err(r, "EINVAL", "%s is not a tick", r->argv[1]);
		return;
	}
	shots = strtoul(r->argv[2], &rest, 0);
	if (*rest != '\0') {
		qcp_err(r, "EINVAL", "%s is not a shot count", r->argv[2]);
		return;
	}

	err = qpx_arm(dev, (uint32_t)lead, (uint32_t)shots);
	if (err == -EPERM) {
		qcp_err(r, "EPERM", "T=0 is not held");
		return;
	}
	if (err) {
		qcp_err(r, err == -EBUSY ? "EBUSY" : "EINVAL",
			"arm refused (%d)", err);
		return;
	}
	streaming = true;
	printk("qpxd: armed, lead %lu, %lu shot(s)\n", lead, shots);
	qcp_ok(r, NULL);
}

static void op_stop(struct qcp_req *r)
{
	qpx_stop(dev);
	engine_state = QPX_ST_HALTED;
	printk("qpxd: engine stopped\n");
	qcp_ok(r, NULL);
}

/* Confirm first; the loop takes the machine down once the reply has left. */
static void op_halt(struct qcp_req *r)
{
	printk("qpxd: halting\n");
	qcp_ok(r, NULL);
	qcp_close_after_reply(r);
	halting = true;
}

static const struct qcp_op unit_ops[] = {
	QCP_OP("stat",  0, false, 0, op_stat),
	QCP_OP("load",  1, true,  1, op_load),
	QCP_OP("arm",   2, true,  0, op_arm),
	QCP_OP("stop",  0, true,  0, op_stop),
	QCP_OP("halt",  0, true,  0, op_halt),
};

/* The wake is a write, which an ISR may not do; a work item does it. */
static void wake_loop(struct k_work *w)
{
	ARG_UNUSED(w);
	qcp_wake(&srv);
}

/* ISR context: the queue is drained, say so and get out. */
static void qcp_run_done(struct qpx *q)
{
	ARG_UNUSED(q);
	atomic_set(&push_due, 1);
	k_work_submit(&wake_work);
}

/* ISR context: new words are in the ring, knock on the loop. */
static void qcp_data_avail(struct qpx *q)
{
	ARG_UNUSED(q);
	k_work_submit(&wake_work);
}

/*
 * The ring to the owner, a chunk per push; false leaves words for the next
 * turn. Empty counts only after a drain of its own found nothing more, or
 * a tail still in the device would slip behind the result.
 */
static bool stream_shots(void)
{
	const uint32_t *words;
	bool drained = false;
	uint32_t n, first;
	int err;

	for (;;) {
		n = qpx_stream_peek(dev, &words, &first);
		if (n == 0) {
			if (drained)
				return true;
			qpx_stream_resume(dev);
			drained = true;
			continue;
		}
		drained = false;
		if (n > STREAM_CHUNK)
			n = STREAM_CHUNK;
		err = qcp_push_body(&srv, words, n * sizeof(*words),
				    "shots %u %u", first, n);
		if (err == -EAGAIN)
			return false;
		qpx_stream_take(dev, n);
	}
}

static int push_result(void)
{
	char line[QCP_LINE_MAX];
	struct qpx_stat st;
	int err;

	err = qpx_stat_read(dev, &st);
	if (err)
		return 0;
	qpx_ee_stat_line(&st, line, sizeof(line));
	err = qcp_push(&srv, "%s", line);
	if (err == -EAGAIN)
		return err;
	if (err == 0)
		printk("qpxd: run done, %u shot(s), result 0x%x pushed\n",
		       st.shots_done, st.result);
	return 0;
}

void qcp_run(struct qpx *q)
{
	struct qcp_config cfg;
	bool ended;
	int err;

	dev = q;

	memset(&cfg, 0, sizeof(cfg));
	cfg.port = QCP_PORT;
	cfg.impl = "qpxd";
	cfg.version = QPXD_VERSION;
	cfg.unit = q->unit;
	cfg.ops = unit_ops;
	cfg.n_ops = ARRAY_SIZE(unit_ops);
	cfg.ctx = q;

	err = qcp_listen(&srv, &cfg);
	if (err < 0) {
		printk("qpxd: cannot listen on port %u\n", QCP_PORT);
		return;
	}

	k_work_init(&wake_work, wake_loop);
	q->run_done = qcp_run_done;
	q->data_avail = qcp_data_avail;
	printk("qpxd: unit %u, QCP on TCP port %u\n", q->unit, QCP_PORT);

	/* Event-driven between runs; a live run is also polled. */
	while (!halting) {
		err = qcp_poll(&srv, streaming ? STREAM_POLL_MS : -1);
		if (err < 0) {
			printk("qpxd: the session poll failed (%d)\n", errno);
			/* A poll that keeps failing must not become a spin. */
			k_msleep(POLL_RETRY_MS);
		}
		/* Take the run's end first, or a tail trails the result. */
		ended = atomic_cas(&push_due, 1, 0);
		if (!stream_shots()) {
			if (ended)
				atomic_set(&push_due, 1);
			continue;
		}
		if (ended) {
			err = push_result();
			if (err == -EAGAIN)
				atomic_set(&push_due, 1);
			else
				streaming = false;
		}
	}

	qcp_shutdown(&srv);

#if DT_NODE_HAS_STATUS_OKAY(FINISH) && DT_NODE_HAS_PROP(FINISH, reg)
	sys_write32(1, DT_REG_ADDR(FINISH));
#endif
	for (;;)
		k_sleep(K_FOREVER);
}
