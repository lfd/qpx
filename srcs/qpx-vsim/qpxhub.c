/* SPDX-License-Identifier: GPL-2.0-only */
/* qpxhub - the T=0 hub: hold freezes every timebase at 0, go releases them. */

#include <string.h>
#include "error.h"
#include "util.h"
#define QPX_LOG_TAG "qpxhub"
#include "qpxlog.h"

#include "qpx.h"

void qpx_hub_op_hold(struct qcp_req *r)
{
	struct qpx *q = r->ctx;

	/* Asserting T=0 restarts every timebase, the sim and the decoder. */
	if (!q->hub.held) {
		qpx_sim_t0(q);
		qpx_decoder_t0(q);
	}
	q->hub.held = 1;
	qcp_ok(r, NULL);
}

void qpx_hub_op_go(struct qcp_req *r)
{
	struct qpx *q = r->ctx;

	q->hub.held = 0;
	qcp_ok(r, NULL);
}

int qpx_hub_pads(struct qpx *q, struct pad_s *pads)
{
	q->hub.t0 = qpx_pads_get(pads, "qpx_t0");
	return q->hub.t0 ? RC_OK : RC_ERROR;
}

void qpx_hub_tick(struct qpx *q)
{
	*q->hub.t0 = q->hub.held;
}
