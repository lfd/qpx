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
	if (!q->t0_held) {
		qpx_sim_t0(q);
		qpx_decoder_t0(q);
	}
	q->t0_held = 1;
	qcp_ok(r, NULL);
}

void qpx_hub_op_go(struct qcp_req *r)
{
	struct qpx *q = r->ctx;

	q->t0_held = 0;
	qcp_ok(r, NULL);
}

int qpx_hub_pads(struct qpx *q, int node, struct pad_s *pads)
{
	struct qpx_node *s;

	if (!qpx_unit(q, node))
		return RC_ERROR;
	s = q->node[node];
	s->t0 = qpx_pads_get(pads, "qpx_t0");
	return s->t0 ? RC_OK : RC_ERROR;
}

void qpx_hub_tick(struct qpx *q)
{
	struct qpx_node *s;
	int i;

	for_each_node(q, i, s)
		if (s->t0)
			*s->t0 = q->t0_held;
}
