/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * Two models off one table, the lightest error for every syndrome; what
 * differs is what the table is asked about. The handshake both sit in is
 * decoder.c.
 *
 * `lookup` asks about the standing departure from the reference, so it is
 * the physical model: a correction in the loop keeps the standing syndrome
 * one round's own. Frame mode is refused, where nothing cancels and errors
 * apart in time meet in one index - the table takes them for the lighter
 * coset, and half of d1.d7 is d4, the logical operator.
 *
 * `window` asks about each round's increment and keeps the frame as the xor
 * of its answers, so errors apart in time never share an index. A window of
 * one round in the sense of Tomita and Svore, "Low-distance Surface Codes
 * under Realistic Quantum Noise", Phys. Rev. A 90, 062320 (2014). One fault
 * does not fit a round: a data qubit flipped between the CZs of its two
 * stabilizers has an event in each of two, and where the map names the pair
 * (split) the window reaches one round back for it. Physical mode is
 * refused there, since a correction already differences.
 */
#include <stdlib.h>
#include <string.h>
#define QPX_LOG_TAG "lookup"
#include "qpxlog.h"
#include "error.h"
#include "util.h"
#include "decoder.h"

/* No error of at most QEC_MAX_DATA bits has this value. */
#define UNREACHED	(~0u)

struct lookup {
	int window;			/* decode the increment, not the sum */
	unsigned int fx;		/* the frame so far, X half */
	unsigned int fz;		/* and its Z half */
	unsigned int held;		/* window: the last round's events */
	unsigned int stood[2];		/* lookup: the last round's syndrome */
	unsigned int *fix[2];		/* 1 << n_measure entries each */
};

/* The other basis's stabilizers an error overlaps an odd number of times. */
static unsigned int syndrome_of(const struct qec_map *m, unsigned int err,
				char basis)
{
	unsigned int s = 0;
	int i, j, n;

	for (i = 0; i < m->n_measure; i++) {
		if (m->basis[i] == basis)
			continue;
		n = 0;
		for (j = 0; j < m->weight; j++)
			if (m->support[i][j] >= 0 &&
			    (err >> m->support[i][j] & 1))
				n++;
		if (n & 1)
			s |= 1u << i;
	}
	return s;
}

static int weight(unsigned int v)
{
	int n = 0;

	for (; v; v &= v - 1)
		n++;
	return n;
}

/* The lightest error for every syndrome, by walking all of them. */
static int table_build(const struct qec_map *m, struct lookup *l)
{
	unsigned int err, s, mask, n;
	int k;

	mask = (1u << m->n_data) - 1;
	n = 1u << m->n_measure;
	for (k = 0; k < 2; k++) {
		free(l->fix[k]);
		l->fix[k] = malloc(n * sizeof(*l->fix[k]));
		if (!l->fix[k])
			return RC_NOENMEM;
		for (s = 0; s < n; s++)
			l->fix[k][s] = UNREACHED;
		for (err = 0; err <= mask; err++) {
			s = syndrome_of(m, err, k ? 'Z' : 'X');
			if (l->fix[k][s] == UNREACHED ||
			    weight(err) < weight(l->fix[k][s]))
				l->fix[k][s] = err;
		}
		for (s = 0; s < n; s++) {
			if (l->fix[k][s] == UNREACHED)
				l->fix[k][s] = 0;
		}
	}
	return RC_OK;
}

static int load_common(struct qpx_decoder *in, int window)
{
	struct lookup *l = in->priv;

	if (window && !in->map.frame) {
		qpx_err_as(in->who, "a window differences the rounds, which a correction already does; mode = physical wants lookup\n");
		return RC_INVARG;
	}
	if (!window && in->map.frame) {
		qpx_err_as(in->who, "an accumulated syndrome conflates errors apart in time; mode = frame wants window or unionfind\n");
		return RC_INVARG;
	}
	if (!l) {
		l = calloc(1, sizeof(*l));
		if (!l)
			return RC_NOENMEM;
		in->priv = l;
	}
	l->window = window;
	l->fx = 0;
	l->fz = 0;
	l->held = 0;
	l->stood[0] = 0;
	l->stood[1] = 0;
	return table_build(&in->map, l);
}

static int lookup_load(struct qpx_decoder *in)
{
	return load_common(in, 0);
}

static int window_load(struct qpx_decoder *in)
{
	return load_common(in, 1);
}

static void lookup_reset(struct qpx_decoder *in)
{
	struct lookup *l = in->priv;

	if (l) {
		l->fx = 0;
		l->fz = 0;
		l->held = 0;
		l->stood[0] = 0;
		l->stood[1] = 0;
	}
}

/* X errors light Z stabilizers and Z errors X ones: a table for each half. */
static int lookup_answer(struct qpx_decoder *in, unsigned int s,
			 unsigned int event, int last, unsigned int *x,
			 unsigned int *z)
{
	unsigned int open, now, next, zs, xs;
	struct lookup *l = in->priv;
	int i;

	if (!l->window) {
		/* Answer a syndrome that stood two rounds, or the last one. */
		zs = s & in->zbits;
		xs = s & in->xbits;
		*x = last || zs == l->stood[0] ? l->fix[0][zs] : 0;
		*z = last || xs == l->stood[1] ? l->fix[1][xs] : 0;
		l->stood[0] = zs;
		l->stood[1] = xs;
		return 1;
	}
	/* A split fault's late half is pulled back into its first's round. */
	open = l->held;
	for (i = 0; i < in->map.n_split; i++) {
		now = 1u << in->map.split[i].now;
		next = 1u << in->map.split[i].next;
		if ((open & now) && !(l->held & next) && (event & next)) {
			l->held |= next;
			event &= ~next;
			open &= ~now;
		}
	}
	l->fx ^= l->fix[0][l->held & in->zbits];
	l->fz ^= l->fix[1][l->held & in->xbits];
	l->held = event;
	/* The round just read may yet lose an event to the next one. */
	*x = l->fx ^ l->fix[0][event & in->zbits];
	*z = l->fz ^ l->fix[1][event & in->xbits];
	return 1;
}

static const struct qpx_decoder_ops lookup_decoder = {
	.name = "lookup",
	.load = lookup_load,
	.answer = lookup_answer,
	.reset = lookup_reset,
};

QPX_DECODER(lookup_decoder);

static const struct qpx_decoder_ops window_decoder = {
	.name = "window",
	.load = window_load,
	.answer = lookup_answer,
	.reset = lookup_reset,
};

QPX_DECODER(window_decoder);
