/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * qpxlink - the QPX state mirror. One ring for the system, so every unit
 * sees identical shadows on the same edge, as the RTL's per-owner
 * Delay(D_pub-1) does.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "error.h"
#include "util.h"
#define QPX_LOG_TAG "qpxlink"
#include "qpxlog.h"

#include "qpx.h"

int qpx_link_init(struct qpx *q, int d_pub)
{
	struct qpx_link *l = &q->link;

	if (d_pub < 2) {
		qpx_err("d_pub must be >= 2\n");
		return RC_INVARG;
	}
	l->d_pub = d_pub;
	l->hist = d_pub + 1;
	l->gen = -1;
	l->ring = calloc((size_t)l->hist * q->segments, sizeof(uint32_t));
	l->stage = calloc(q->segments, sizeof(uint32_t));
	l->pub = calloc(q->segments, sizeof(uint32_t));
	if (!l->ring || !l->stage || !l->pub)
		return RC_NOENMEM;
	qpx_print("a mirror of %d segments, d_pub=%d\n", q->segments, d_pub);
	return RC_OK;
}

int qpx_link_pads(struct qpx *q, int node, struct pad_s *pads)
{
	struct qpx_node_link *ul;
	struct qpx_node *s;
	char name[32];
	int i;

	if (!qpx_unit(q, node))
		return RC_ERROR;
	s = q->node[node];
	ul = &s->link;
	ul->seg_out = qpx_pads_get(pads, "seg_out");
	if (!ul->seg_out)
		return RC_ERROR;

	ul->shadow = calloc(q->segments, sizeof(*ul->shadow));
	if (!ul->shadow)
		return RC_NOENMEM;
	for (i = 0; i < q->segments; i++) {
		snprintf(name, sizeof(name), "shadow_%d", i);
		ul->shadow[i] = qpx_pads_get(pads, name);
		if (!ul->shadow[i])
			return RC_ERROR;
	}
	return RC_OK;
}

int qpx_link_local(struct qpx *q, struct qpx_node *s)
{
	struct qpx_node_link *ul = &s->link;
	int i;

	s->view = calloc(q->segments, sizeof(*s->view));
	ul->shadow = calloc(q->segments, sizeof(*ul->shadow));
	if (!s->view || !ul->shadow) {
		free(s->view);
		free(ul->shadow);
		return RC_NOENMEM;
	}
	ul->seg_out = &s->out;
	for (i = 0; i < q->segments; i++)
		ul->shadow[i] = &s->view[i];
	return RC_OK;
}

void qpx_link_tick(struct qpx *q)
{
	struct qpx_link *l = &q->link;
	struct qpx_node *s;
	int64_t g, pg;
	int u, i;

	/*
	 * The lookback is D_pub-2, not D_pub: the module drives the shadow
	 * pad after eval and pushes into the ring one edge after sampling,
	 * two edges the RTL has not. A write commits at origin + D_pub, the
	 * writer included.
	 */
	g = ++l->gen;
	pg = g - (l->d_pub - 2);
	memcpy(&l->ring[(g % l->hist) * q->segments], l->stage,
	       q->segments * sizeof(uint32_t));
	if (pg >= 0)
		memcpy(l->pub, &l->ring[(pg % l->hist) * q->segments],
		       q->segments * sizeof(uint32_t));
	else
		memset(l->pub, 0, q->segments * sizeof(uint32_t));

	for_each_node(q, u, s)
		for (i = 0; i < q->segments; i++)
			*s->link.shadow[i] = l->pub[i];

	/* A decoder answers inside this edge: shadows out, then segments in. */
	qpx_decoder_tick(q);

	for_each_node(q, u, s)
		l->stage[u] = *s->link.seg_out;
}
