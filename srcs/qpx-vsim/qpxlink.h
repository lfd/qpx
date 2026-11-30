/* SPDX-License-Identifier: GPL-2.0-only */
/* The state mirror part: one ring, every unit the same committed view. */

#ifndef QPXLINK_H
#define QPXLINK_H

#include <stdint.h>

struct qpx;
struct qpx_node;
struct pad_s;

/* A node's handles on the mirror: a unit's pads, a decoder's own words. */
struct qpx_node_link {
	uint32_t *seg_out;	/* this node's published segment */
	uint32_t **shadow;	/* its view: shadow_0..segments-1 */
};

struct qpx_link {
	int d_pub;
	int hist;		/* ring length in generations */
	int64_t gen;		/* rising edges seen, -1 before the first */
	uint32_t *ring;		/* hist * segments */
	uint32_t *stage;	/* segments: what each holds this generation */
	uint32_t *pub;		/* segments: published this generation */
};

int qpx_link_init(struct qpx *q, int d_pub);
int qpx_link_pads(struct qpx *q, int node, struct pad_s *pads);
int qpx_link_local(struct qpx *q, struct qpx_node *s);
void qpx_link_tick(struct qpx *q);

#endif /* QPXLINK_H */
