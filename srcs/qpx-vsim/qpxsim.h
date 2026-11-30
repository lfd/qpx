/* SPDX-License-Identifier: GPL-2.0-only */
/* The channel-seam part: the pulse log, the model, the readouts, the faults. */

#ifndef QPXSIM_H
#define QPXSIM_H

#include <stdint.h>

#include "list.h"

struct qpx;
struct qpx_unit;
struct qcp_req;
struct pad_s;
struct chan_prof;		/* qpxsim.c's own */
struct chan_map;

#define QPX_MAX_RO	32
#define QPX_TEXT_MAX	128

struct qpx_unit {
	int n_channels;			/* what this unit's variant of board carries */
	const int *slot;		/* per channel, the type of line */
	uint32_t *valid;		/* bit c: channel c played this tick */
	uint32_t **prof;		/* per channel, the profile it played */
	uint32_t **frame;		/* per channel, the phase frame at fire */
	uint32_t *tick_lo;
	uint32_t *tick_hi;
	uint32_t *busy;			/* bit c: channel c still plays */
	uint64_t *busy_until;		/* per channel, first free tick */
	struct chan_prof *ptab;		/* per channel, replaced by a load */
	struct chan_map *cmap;		/* per channel, from the layout */
	char **wave;			/* id -> name, replaced by a load */
	uint32_t n_waves;

	/* Readout ports, in channel order. */
	uint32_t **result;
	uint32_t **ro_valid;
	int ro_ch[QPX_MAX_RO];		/* port -> channel */
	int64_t ready_at[QPX_MAX_RO];	/* tick the results land, -1 idle */
	uint32_t pending[QPX_MAX_RO];	/* bits sampled at the arm */
	int n_ro;
};

struct qpx_sim {
	int d_ro;
	int mapped;		/* the channel map printed and checked */
	int qsim;		/* model socket, -1 while unconnected */
	char url[QPX_TEXT_MAX];
	unsigned int seed;

	/* The model takes time as dt lines in nanoseconds; 0 Hz sends none. */
	uint64_t tick_hz;
	uint64_t now;		/* the tick being processed */
	uint64_t ns_sent;	/* where the model's clock stands */
	uint64_t ro_span;	/* ticks a readout tone occupies its channel */

	/*
	 * Specs are what add/remove edit and a run never consumes: T=0
	 * deals the live list from the absolute ones, each completed round
	 * resolves the decoder ones into it, and firing empties it.
	 */
	struct {
		struct list_head spec;	/* tick-sorted, ids only grow */
		struct list_head dec;	/* round-anchored, round then offset */
		struct list_head live;
		uint64_t seen;	/* the tick inject_due last ran at */
		/* Set by the decoder's callbacks. */
		struct {
			uint64_t anchor;	/* where the last one completed */
			unsigned int done;	/* how many this shot */
		} round;
		int rearm;	/* T=0 asserted, rewind pending */
		unsigned int count;	/* specs, both lists together */
		unsigned int ids;
		unsigned int dids;
	} fault;
};

int qpx_sim_init(struct qpx *q, const char *backend, unsigned int seed,
		 int d_ro, uint64_t tick_hz);
int qpx_sim_pads(struct qpx *q, int node, struct pad_s *pads);
int qpx_sim_tick(struct qpx *q);
void qpx_sim_t0(struct qpx *q);
void qpx_sim_shot(struct qpx *q);
void qpx_sim_round(struct qpx *q);
void qpx_sim_op_load(struct qcp_req *r);
void qpx_sim_op_seed(struct qcp_req *r);
void qpx_sim_op_inject(struct qcp_req *r);

#endif /* QPXSIM_H */
