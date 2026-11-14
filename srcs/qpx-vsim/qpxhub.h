/* SPDX-License-Identifier: GPL-2.0-only */
/* The T=0 hub part: one state on every unit's line its timebase restarts on. */

#ifndef QPXHUB_H
#define QPXHUB_H

struct qpx;
struct qcp_req;
struct pad_s;

int qpx_hub_pads(struct qpx *q, int node, struct pad_s *pads);
void qpx_hub_tick(struct qpx *q);
void qpx_hub_op_hold(struct qcp_req *r);
void qpx_hub_op_go(struct qcp_req *r);

#endif /* QPXHUB_H */
