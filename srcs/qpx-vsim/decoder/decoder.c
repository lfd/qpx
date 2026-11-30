/* SPDX-License-Identifier: GPL-2.0-only */
/* The declared decoders, their table and the mirror handshake they speak. */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#define QPX_LOG_TAG "decoder"
#include "qpxlog.h"
#include "error.h"
#include "util.h"
#include "qpx.h"
#include "qpxsim.h"

/* The decoders the linker gathered are in no particular order. */
static const struct qpx_decoder_ops *find(const char *name)
{
	const struct qpx_decoder_ops *const *d;

	for (d = __start_qpx_decoders; d < __stop_qpx_decoders; d++)
		if (!strcmp((*d)->name, name))
			return *d;
	return NULL;
}

int qpx_decoder_arm(struct qpx *q, struct qpx_node *s, const char *name,
		    unsigned int latency)
{
	const struct qpx_decoder_ops *const *k;
	const struct qpx_decoder_ops *ops;
	struct qpx_decoder *d;
	int ret;

	ops = find(name);
	if (!ops) {
		qpx_err("no decoder called '%s' (", name);
		for (k = __start_qpx_decoders; k < __stop_qpx_decoders; k++)
			qpx_print("%s%s", k == __start_qpx_decoders ? "" : ", ",
				  (*k)->name);
		qpx_print(")\n");
		return RC_ERROR;
	}
	/* No board behind it: the words it reads and writes are its own. */
	ret = qpx_link_local(q, s);
	if (ret != RC_OK)
		return ret;

	d = &s->u.decoder;
	d->latency = latency;
	d->ops = ops;
	snprintf(d->who, sizeof(d->who), "%s@%d", ops->name, s->segment);
	qpx_print("segment %d: a %s decoder, latency %u tick(s), waiting for its map\n",
		  s->segment, name, latency);
	return RC_OK;
}

/* Reset what belongs to the shot; the map and the model's tables stay. */
static void dec_t0(struct qpx_decoder *in)
{
	/* Frame mode starts with the flags down, physical mode with them up. */
	in->phase = in->map.frame ? QPX_DEC_DOWN : QPX_DEC_UP;
	in->busy = 0;
	in->more = 0;
	in->wipe = 1;
	in->flag = 1;
	in->round = 0;
	in->shot = 0;
	in->expect = 0;
	in->sprev = 0;
	memset(in->last, 0, sizeof(in->last));
	if (in->ops->reset)
		in->ops->reset(in);
}

int qpx_decoder_load(struct qpx *q, int segment, const char *name,
		     const char *text, uint32_t n)
{
	struct qpx_decoder *in;
	int ret, k;

	in = qpx_decoder(q, segment);
	if (!in) {
		qpx_err("a map for segment %d, which holds no decoder\n",
			segment);
		return RC_ERROR;
	}
	if (strcmp(in->ops->name, name)) {
		qpx_err("a %s map for segment %d, which holds a %s\n",
			name, segment, in->ops->name);
		return RC_ERROR;
	}

	in->map.loaded = 0;
	ret = qec_map_parse(&in->map, text, n);
	if (ret != RC_OK)
		return ret;
	for (k = 0; k < in->map.n_data; k++) {
		if (in->map.data[k].unit >= q->segments)
			goto no_unit;
	}
	for (k = 0; k < in->map.n_measure; k++) {
		if (in->map.measure[k].unit >= q->segments)
			goto no_unit;
	}

	in->zbits = 0;
	in->xbits = 0;
	for (k = 0; k < in->map.n_measure; k++)
		if (in->map.basis[k] == 'X')
			in->xbits |= 1u << k;
		else
			in->zbits |= 1u << k;

	ret = in->ops->load(in);
	if (ret != RC_OK)
		return ret;
	in->map.loaded = 1;
	dec_t0(in);

	qpx_print_as(in->who, "%d data, %d measure, weight %d, %d rounds, latency %u tick(s), %s\n",
		     in->map.n_data, in->map.n_measure, in->map.weight,
		     in->map.rounds, in->latency,
		     in->map.frame ? "frame" : "physical");

	/* Name each syndrome and fix bit once; the rounds print them as hex. */
	for (k = 0; k < in->map.n_measure; k++)
		qpx_print_as(in->who, "  syn bit %d: %-3s u%u g%u\n", k,
			     in->map.mname[k], in->map.measure[k].unit,
			     in->map.measure[k].bit);
	for (k = 0; k < in->map.n_data; k++)
		qpx_print_as(in->who, "  fix bit %d: %-3s X g%u Z g%u\n", k,
			     in->map.dname[k], in->map.fix_x[k],
			     in->map.fix_z[k]);
	return RC_OK;

no_unit:
	qpx_err("the map for segment %d names a unit outside the %d segments\n",
		segment, q->segments);
	return RC_ERROR;
}

/* Are the ready bits at `up` on every node that holds a unit? */
static int flags_are(struct qpx *q, const struct qec_map *m,
		     const uint32_t *view, int up)
{
	struct qpx_unit *u;
	int i;

	for_each_unit(q, i, u)
		if (!(view[i] >> m->b_ready & 1) != !up)
			return 0;
	return 1;
}

/* Each stabilizer's parity: the raw reading xor the round before. */
static unsigned int dec_parity(struct qpx_decoder *in, const uint32_t *view,
			       unsigned int *raw)
{
	unsigned int s = 0, bit;
	int i;

	*raw = 0;
	for (i = 0; i < in->map.n_measure; i++) {
		bit = view[in->map.measure[i].unit] >> in->map.measure[i].bit & 1;
		if (bit != in->last[i])
			s |= 1u << i;
		in->last[i] = bit;
		*raw |= bit << i;
	}
	return s;
}

/* The closing round: the Z stabilizers' parities from the data readout. */
static unsigned int dec_close(const struct qpx_decoder *in,
			      const uint32_t *view)
{
	const struct qec_map *m = &in->map;
	unsigned int s = 0, par;
	int i, j, d;

	for (i = 0; i < m->n_measure; i++) {
		if (m->basis[i] != 'Z')
			continue;
		par = 0;
		for (j = 0; j < QEC_MAX_WEIGHT && m->support[i][j] >= 0; j++) {
			d = m->support[i][j];
			par ^= view[m->data[d].unit] >> m->data[d].bit & 1;
		}
		s |= par << i;
	}
	return s;
}

static uint32_t dec_fixbits(const struct qpx_decoder *in, unsigned int x,
			    unsigned int z)
{
	uint32_t seg = 0;
	int i;

	for (i = 0; i < in->map.n_data; i++) {
		if (x >> i & 1)
			seg |= 1u << in->map.fix_x[i];
		if (z >> i & 1)
			seg |= 1u << in->map.fix_z[i];
	}
	return seg;
}

static void dec_tick(struct qpx *q, struct qpx_node *node)
{
	struct qpx_decoder *in = &node->u.decoder;
	unsigned int s, e, p, raw, x = 0, z = 0;
	const uint32_t *view = node->view;
	int got;

	/* Wipe the answer a frame mode run left standing, mapped or not. */
	if (in->wipe) {
		node->out = 0;
		in->wipe = 0;
	}

	/* Armed but not mapped: the segment has nothing to say. */
	if (!in->map.loaded)
		return;

	switch (in->phase) {
	case QPX_DEC_UP:
		/* In frame mode the expected ready level alternates. */
		if (!flags_are(q, &in->map, view, in->map.frame ? in->flag : 1))
			return;
		in->flag = !in->flag;
		if (in->map.close && in->round == in->map.rounds) {
			/* The toggle after the last round is the readout. */
			s = (in->sprev & in->xbits) | dec_close(in, view);
			p = s;
			raw = s;
		} else {
			p = dec_parity(in, view, &raw);

			/* The first round's X half is the shot's reference. */
			if (!in->round) {
				in->expect = p & in->xbits;
				qpx_print_as(in->who, "shot %u: reference %02x, the X half of the first parity\n",
					     in->shot, in->expect);
				qpx_sim_shot(q);
			}
			s = p ^ in->expect;
		}

		/* s accumulates in frame mode; e is the round's increment. */
		e = s ^ in->sprev;
		in->sprev = s;

		in->more = ++in->round < qec_rounds(&in->map);
		got = in->ops->answer(in, s, e, !in->more, &x, &z);
		in->answer = 1u << in->map.b_valid;
		if (in->more)
			in->answer |= 1u << in->map.b_run;
		if (got)
			in->answer |= dec_fixbits(in, x, z);

		/* One line a round: the reading, its difference, the answer. */
		qpx_print_as(in->who, "shot %u round %u: raw %02x par %02x syn %02x evt %02x -> X %03x Z %03x%s%s\n",
			     in->shot, in->round, raw, p, s, e, x, z,
			     got ? "" : "  (held)",
			     in->more ? "" : "  (last)");
		/* The closing round is the readout and is not counted. */
		if (in->round <= in->map.rounds)
			qpx_sim_round(q);

		if (!in->more) {
			/* A shot's count, reference and stream start over. */
			qpx_print_as(in->who, "shot %u done: %d rounds, %s, reference %02x dropped\n",
				     in->shot, in->map.rounds,
				     in->map.frame ? "frame standing" : "corrected",
				     in->expect);
			in->shot++;
			in->round = 0;
			in->expect = 0;
			in->sprev = 0;
			memset(in->last, 0, sizeof(in->last));
			if (in->ops->reset)
				in->ops->reset(in);
		}
		in->busy = in->latency;
		in->phase = QPX_DEC_BUSY;
		/* No latency answers in this same tick. */
		/* fall through */
	case QPX_DEC_BUSY:
		if (in->busy) {
			in->busy--;
			return;
		}
		node->out = in->answer;
		in->phase = in->map.frame && in->more ? QPX_DEC_UP
						      : QPX_DEC_DOWN;
		break;
	case QPX_DEC_DOWN:
		if (!flags_are(q, &in->map, view, 0))
			return;
		/*
		 * The answer goes in physical mode; a frame stays to be read.
		 * The flags being down fixes the next shot's first ready level.
		 */
		if (!in->map.frame)
			node->out = 0;
		in->flag = 1;
		in->phase = QPX_DEC_UP;
		break;
	}
}

void qpx_decoder_forget(struct qpx *q)
{
	struct qpx_decoder *d;
	int i;

	for_each_decoder(q, i, d) {
		d->map.loaded = 0;
		d->wipe = 1;
	}
}

void qpx_decoder_tick(struct qpx *q)
{
	struct qpx_node *s;
	int i;

	for_each_node(q, i, s)
		if (s->role == QPX_NODE_DECODER)
			dec_tick(q, s);
}

void qpx_decoder_t0(struct qpx *q)
{
	struct qpx_decoder *d;
	int i;

	for_each_decoder(q, i, d)
		if (d->map.loaded)
			dec_t0(d);
}
