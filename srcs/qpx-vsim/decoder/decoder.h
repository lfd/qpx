/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * Decoders on the mirror: a segment the system hands to something that is
 * not a board. It publishes into its segment and reads every other, as a
 * unit does, but drives no channel and runs no program. Which node carries
 * which model is the machine's; what it decodes arrives with the program,
 * as a DECODER chunk whose body only that decoder reads.
 *
 * A round is a four-phase handshake: every unit raises its ready flag when
 * its syndrome is published, the decoder answers with corrections and the
 * validity bit, the units lower their flags, the decoder lowers validity.
 * Ordering needs no barrier - D_pub is uniform, so a flag written after
 * the syndrome bits arrives after them.
 *
 * In frame mode nobody waits for the answer, so there is no falling edge
 * to close a round on: the units toggle their flag and the decoder follows
 * the level they leave it at, which the ticks spent thinking cannot
 * swallow. The flags go down once a shot, and that is what says which way
 * up the next one starts. Nothing is taken off the segment between rounds:
 * the frame standing there is what the units read when the last round is
 * over.
 *
 * All of that holds whatever decodes, so it lives here. A model is handed
 * one round's syndrome and gives back a frame.
 */
#ifndef QPX_DECODER_H
#define QPX_DECODER_H

#include <stdint.h>
#include "map.h"

struct qpx;
struct qpx_node;
struct qpx_decoder;

/* A model registers itself here; the core walks what the linker gathered. */
#define QPX_DECODER(d)							\
	static const struct qpx_decoder_ops *const __qpx_decoder_##d	\
		__attribute__((used, section("qpx_decoders"))) = &(d)

extern const struct qpx_decoder_ops *const __start_qpx_decoders[];
extern const struct qpx_decoder_ops *const __stop_qpx_decoders[];

/* One model: `answer` returns non-zero when its frame goes on the segment. */
struct qpx_decoder_ops {
	const char *name;
	int  (*load)(struct qpx_decoder *d);
	int  (*answer)(struct qpx_decoder *d, unsigned int s,
		       unsigned int event, int last, unsigned int *x,
		       unsigned int *z);
	void (*reset)(struct qpx_decoder *d);
};

enum qpx_dec_phase { QPX_DEC_UP, QPX_DEC_BUSY, QPX_DEC_DOWN };

/* One decoder's own, for the node it holds. */
struct qpx_decoder {
	const struct qpx_decoder_ops *ops;
	struct qec_map map;
	void *priv;			/* the model's own, freed on reload */
	char who[24];			/* name@segment, which is how it logs */
	unsigned int latency;

	enum qpx_dec_phase phase;
	unsigned int busy;		/* ticks of latency still to run */
	uint32_t answer;		/* held for them */
	int more;			/* rounds after the one being answered */
	int wipe;			/* a segment left standing by the last run */
	int flag;			/* the ready level the next round carries */
	int round;
	unsigned int zbits;		/* syndrome bits of the Z stabilizers */
	unsigned int xbits;		/* and of the X ones */
	unsigned int expect;		/* the parities a clean round reads */
	unsigned int sprev;		/* the syndrome the round before left */
	unsigned int shot;		/* which experiment this is */
	unsigned char last[QEC_MAX_MEASURE];	/* the previous raw reading */
};

/* Put a decoder of this name in a node the system has already given it. */
int qpx_decoder_arm(struct qpx *q, struct qpx_node *s, const char *name,
		    unsigned int latency);

/* A DECODER chunk to whoever holds that segment, if the model matches. */
int qpx_decoder_load(struct qpx *q, int segment, const char *name,
		     const char *text, uint32_t n);

/* A new program is a different experiment: every decoder forgets its map. */
void qpx_decoder_forget(struct qpx *q);

void qpx_decoder_tick(struct qpx *q);
void qpx_decoder_t0(struct qpx *q);

#endif /* QPX_DECODER_H */
