/* SPDX-License-Identifier: GPL-2.0-only */
#ifndef DECODER_MAP_H
#define DECODER_MAP_H

#include <stdint.h>

/* 2^data patterns into a 2^measure table: these bound the build. */
#define QEC_MAX_DATA	16
#define QEC_MAX_MEASURE	14
#define QEC_MAX_WEIGHT	8
#define QEC_NAME_MAX	8
#define QEC_LINE_MAX	256

/* One bit of a published segment: which unit's, and which bit of it. */
struct qec_site {
	unsigned char unit;
	unsigned char bit;
};

/* One fault seen as two events a round apart on two stabilizers of a basis. */
struct qec_split {
	signed char data;
	signed char now;		/* measure index: sees it this round */
	signed char next;		/* and this one a round on */
};

/* The map of the program's DECODER chunk, one format for every model. */
struct qec_map {
	int loaded;
	int frame;			/* carry the correction, do not apply it */
	int rounds;			/* of syndrome extraction */
	int close;			/* one more: the data readout, perfectly */
	int n_data;
	int n_measure;
	int weight;			/* the widest stabilizer */
	int b_valid;			/* bits of our own segment */
	int b_run;
	int b_ready;			/* in a unit's own segment */
	/* A round's fault probabilities, all three or none. */
	int has_prob;			/* bit 0 data, 1 flip, 2 misread */
	double p_data;
	double p_flip;
	double p_misread;
	int n_split;
	/* at most one per data qubit and basis */
	struct qec_split split[2 * QEC_MAX_DATA];
	struct qec_site data[QEC_MAX_DATA];
	struct qec_site measure[QEC_MAX_MEASURE];
	unsigned char fix_x[QEC_MAX_DATA];
	unsigned char fix_z[QEC_MAX_DATA];
	signed char support[QEC_MAX_MEASURE][QEC_MAX_WEIGHT];
	char basis[QEC_MAX_MEASURE];
	char dname[QEC_MAX_DATA][QEC_NAME_MAX];
	char mname[QEC_MAX_MEASURE][QEC_NAME_MAX];
};

/* Rounds a shot answers: the syndrome rounds, plus a closing readout. */
static inline int qec_rounds(const struct qec_map *m)
{
	return m->rounds + m->close;
}

int qec_map_parse(struct qec_map *m, const char *text, uint32_t n);

#endif
