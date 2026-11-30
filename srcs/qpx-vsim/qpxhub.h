/* SPDX-License-Identifier: GPL-2.0-only */
/* The T=0 hub part: the shared line every timebase restarts on. */

#ifndef QPXHUB_H
#define QPXHUB_H

struct qpx;
struct qcp_req;
struct pad_s;

struct qpx_hub {
	char *t0;		/* the qpx_t0 pad we drive (1 bit) */
	int held;		/* 1 = frozen at 0, 0 = running */
};

int qpx_hub_pads(struct qpx *q, struct pad_s *pads);
void qpx_hub_tick(struct qpx *q);
void qpx_hub_op_hold(struct qcp_req *r);
void qpx_hub_op_go(struct qcp_req *r);

#endif /* QPXHUB_H */
