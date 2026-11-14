/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * The qpx simulation module, inside: it binds the system's pads and takes
 * the tick. Its parts see each other through this structure, nowhere else.
 */

#ifndef QPX_MOD_H
#define QPX_MOD_H

#include "config.h"
#include "util.h"
#include "qcp_server.h"
#include "qpxhub.h"
#include "qpxlink.h"
#include "qpxsim.h"
#include "decoder/decoder.h"

enum qpx_node_role { QPX_NODE_UNIT, QPX_NODE_DECODER };

/* A place at the link: publishes one segment, is handed every other. */
struct qpx_node {
	enum qpx_node_role role;
	int segment;
	struct qpx_node_link link;
	char *t0;		/* a unit's qpx_t0 pad, which the hub drives */
	uint32_t out;		/* what a decoder publishes; a unit has a pad */
	uint32_t *view;		/* and what it is handed, `segments` long */
	union {
		struct qpx_unit unit;
		struct qpx_decoder decoder;
	} u;
};

struct qpx {
	int segments;
	char *clk;
	clk_edge_state_t edge;
	int serving;		/* the control channel was asked for */
	struct qcp_server srv;
	int t0_held;		/* 1 = frozen at 0, 0 = running */

	struct qpx_link link;
	struct qpx_sim sim;
	struct qpx_config_system *config;

	/* By segment, `segments` long; a null is headroom. */
	struct qpx_node **node;
};

static inline struct qpx_unit *qpx_unit(struct qpx *q, int node)
{
	struct qpx_node *s;

	if (node < 0 || node >= q->segments)
		return NULL;
	s = q->node[node];
	if (!s)
		return NULL;
	return s->role == QPX_NODE_UNIT ? &s->u.unit : NULL;
}

static inline struct qpx_decoder *qpx_decoder(struct qpx *q, int node)
{
	struct qpx_node *s;

	if (node < 0 || node >= q->segments)
		return NULL;
	s = q->node[node];
	if (!s)
		return NULL;
	return s->role == QPX_NODE_DECODER ? &s->u.decoder : NULL;
}

/* Skips headroom; the trailing else is the dangling-else guard. */
#define for_each_node(q, i, s)						\
	for ((i) = 0;							\
	     (i) < (q)->segments && ((s) = (q)->node[(i)], 1);		\
	     (i)++)							\
		if (!(s))						\
			continue;					\
		else

#define for_each_unit(q, i, u)						\
	for ((i) = 0;							\
	     (i) < (q)->segments && ((u) = qpx_unit((q), (i)), 1);	\
	     (i)++)							\
		if (!(u))						\
			continue;					\
		else

#define for_each_decoder(q, i, d)					\
	for ((i) = 0;							\
	     (i) < (q)->segments && ((d) = qpx_decoder((q), (i)), 1);	\
	     (i)++)							\
		if (!(d))						\
			continue;					\
		else

#endif /* QPX_MOD_H */
