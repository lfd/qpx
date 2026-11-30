/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * The union-find decoder as a participant on the mirror. Where lookup
 * answers a snapshot, this one decodes a history.
 *
 * A data error flips two neighbouring stabilizers in the same round. The
 * measure qubits are not reset, so a fault on one is two events on the
 * same stabilizer: a flipped qubit in round t and t+1, a misread in t and
 * t+2, since that reading enters the parity of its own round and of the
 * next. So the events - where the parity stream changed - lay out on a
 * space-time graph whose spatial edges are data qubits and whose time
 * edges, t to t+1 and t to t+2, are measurement faults. A data qubit
 * flipped between the CZs of its two stabilizers is both at once: one
 * event in that round, the other a round on, so its edge runs diagonally.
 * The map names those pairs (split).
 *
 * Clusters grow around the events until each holds an even number or
 * touches the boundary, then a spanning forest of every cluster is peeled
 * leaf by leaf into the pairing. Spatial and diagonal edges on the pairing
 * flip their data qubit in the frame; time edges flip nothing.
 *
 * Without probabilities every edge counts the same. With them an edge is
 * as long as its fault is unlikely, ln((1 - p) / p), and the likelier
 * explanation is the one the growth reaches first: Huang, Newman and
 * Brown, "Fault-tolerant weighted union-find decoding on the toric code",
 * Phys. Rev. A 102, 012419 (2020).
 *
 * It carries the frame and never asks for a correction, so it decodes once
 * per shot and answers run high until the last round. A map that says
 * mode = physical is refused: answering every round takes a decoder of the
 * snapshot, which is lookup.
 */

#include <stdlib.h>
#include <string.h>
#define QPX_LOG_TAG "unionfind"
#include "qpxlog.h"
#include "error.h"
#include "util.h"
#include "decoder.h"

/* The window is the whole shot, so this bounds rounds, not the code. */
#define UF_MAX_ROUNDS	256
#define UF_MAX_NODES	(UF_MAX_ROUNDS * QEC_MAX_MEASURE + 1)
/* A round lays two edges per data qubit and two per stabilizer. */
#define UF_MAX_EDGES	(UF_MAX_ROUNDS * (2 * QEC_MAX_DATA + 2 * QEC_MAX_MEASURE))
/* Growth steps of the likeliest fault's edge; the others are longer. */
#define UF_UNIT		8
#define UF_MAX_LEN	255
/* The edges' total length bounds the epochs of growth. */
#define UF_MAX_EPOCHS	(UF_MAX_LEN * UF_MAX_EDGES)

/* A spatial edge: two stabilizers on a data qubit, or one and the boundary. */
struct uf_span {
	signed char a;
	signed char b;			/* k-index, -1 for the boundary */
	signed char d;			/* the data qubit the edge is */
};

/* The matching graph of one stabilizer basis, as the map implies it. */
struct uf_graph {
	int nk;
	signed char stab[QEC_MAX_MEASURE];	/* k -> measure index */
	int ns;
	struct uf_span span[QEC_MAX_DATA];
	/* a in round t to b in round t+1: d flipped between their CZs */
	int nd;
	struct uf_span diag[QEC_MAX_DATA];
	/*
	 * In steps: [0] a spatial edge, [1] t to t+1, [2] t to t+2, [3] t to
	 * t+1 into a closing round. A time edge of length 0 is not laid.
	 */
	unsigned char len[4];
	int close;			/* the last round is the data readout */
};

/* One instance: the graphs its map implies and the shot's events so far. */
struct uf {
	struct uf_graph g[2];		/* [0] Z stabs -> X frame, [1] X -> Z */
	uint16_t event[UF_MAX_ROUNDS];	/* detection events, one word a round */
};

/* The decode's scratch, shared: the hub ticks one decoder at a time. */
static struct {
	int na;
	int nb;
	int d;				/* d < 0 is a time edge */
	unsigned char sup;		/* grown so far, full at len */
	unsigned char len;
} edge[UF_MAX_EDGES];
static int parent[UF_MAX_NODES];	/* DSU */
static int parity[UF_MAX_NODES];
static unsigned char has_b[UF_MAX_NODES];
static unsigned char odd0[UF_MAX_NODES];	/* odd at epoch start, by root */
static unsigned char defect[UF_MAX_NODES];
static int head[UF_MAX_NODES];		/* grown-edge adjacency */
static int enext[2 * UF_MAX_EDGES];
static int eto[2 * UF_MAX_EDGES];
static int eid[2 * UF_MAX_EDGES];
static int order[UF_MAX_NODES];		/* BFS, for the reverse peel */
static int pedge[UF_MAX_NODES];
static int pnode[UF_MAX_NODES];
static unsigned char seen[UF_MAX_NODES];

static int find(int v)
{
	while (parent[v] != v) {
		parent[v] = parent[parent[v]];
		v = parent[v];
	}
	return v;
}

static void join(int a, int b)
{
	a = find(a);
	b = find(b);
	if (a == b)
		return;
	parent[b] = a;
	parity[a] += parity[b];
	has_b[a] |= has_b[b];
}

/* ln y for y > 1, without libm, which the module does not link. */
static double uf_ln(double y)
{
	double u, u2, term, sum = 0;
	int halvings = 0, n;

	while (y >= 2) {
		y /= 2;
		halvings++;
	}
	u = (y - 1) / (y + 1);
	u2 = u * u;
	term = u;
	for (n = 1; n < 40; n += 2) {
		sum += term / n;
		term *= u2;
	}
	return 2 * sum + halvings * 0.69314718055994530942;
}

/* The edge lengths the map's probabilities imply, the same for both bases. */
static void uf_lengths(const struct qec_map *m, unsigned char len[4])
{
	/* The step into a closing round is either measurement fault. */
	const double p[4] = { m->p_data, m->p_flip, m->p_misread,
			      m->p_flip + m->p_misread -
			      2 * m->p_flip * m->p_misread };
	double w[4], wmin = 0;
	long n;
	int i;

	if (!m->has_prob) {
		len[0] = 2;
		len[1] = 2;
		len[2] = 2;
		len[3] = 2;
		return;
	}
	/* p < 0.5, so every weight is positive; p_data > 0 sets wmin */
	for (i = 0; i < 4; i++) {
		w[i] = p[i] > 0 ? uf_ln((1 - p[i]) / p[i]) : 0;
		if (w[i] > 0 && (wmin == 0 || w[i] < wmin))
			wmin = w[i];
	}
	for (i = 0; i < 4; i++) {
		if (!(p[i] > 0)) {
			len[i] = 0;
			continue;
		}
		n = (long)(UF_UNIT * w[i] / wmin + 0.5);
		len[i] = n > UF_MAX_LEN ? UF_MAX_LEN : n;
	}
}

/* The spatial edges of one basis, read off the stabilizers' supports. */
static int uf_build(const struct qec_map *m, struct uf_graph *g, char basis)
{
	int d, i, j, k, n, at[2];

	g->nk = 0;
	for (i = 0; i < m->n_measure; i++)
		if (m->basis[i] == basis)
			g->stab[g->nk++] = i;

	g->ns = 0;
	for (d = 0; d < m->n_data; d++) {
		n = 0;
		for (k = 0; k < g->nk; k++) {
			i = g->stab[k];
			for (j = 0; j < m->weight; j++)
				if (m->support[i][j] == d) {
					if (n < 2)
						at[n] = k;
					n++;
				}
		}
		if (n > 2) {
			qpx_err("%s touches %d %c stabilizers; a matching edge has two ends\n",
				m->dname[d], n, basis);
			return RC_INVARG;
		}
		if (!n)
			continue;
		g->span[g->ns].a = at[0];
		g->span[g->ns].b = n == 2 ? at[1] : -1;
		g->span[g->ns].d = d;
		g->ns++;
	}
	/* The map's splits of this basis, as k-indices. */
	g->nd = 0;
	for (i = 0; i < m->n_split; i++) {
		if (m->basis[m->split[i].now] != basis)
			continue;
		for (k = 0; k < g->nk; k++) {
			if (g->stab[k] == m->split[i].now)
				g->diag[g->nd].a = k;
			if (g->stab[k] == m->split[i].next)
				g->diag[g->nd].b = k;
		}
		g->diag[g->nd].d = m->split[i].data;
		g->nd++;
	}
	uf_lengths(m, g->len);
	g->close = m->close;
	return RC_OK;
}

/* One kind of measurement fault: the same stabilizer, step rounds apart. */
static int uf_lay_time(const struct uf_graph *g, int rounds, int step,
		       int ne)
{
	int t, k, len;

	for (t = 0; t + step < rounds; t++) {
		len = g->len[step];
		if (step == 1 && g->close && t + 2 == rounds)
			len = g->len[3];
		if (!len)
			continue;
		for (k = 0; k < g->nk; k++) {
			edge[ne].na = t * g->nk + k;
			edge[ne].nb = (t + step) * g->nk + k;
			edge[ne].d = -1;
			edge[ne].sup = 0;
			edge[ne].len = len;
			ne++;
		}
	}
	return ne;
}

/* Grow odd clusters and merge what meets, then peel each cluster's forest. */
static unsigned int uf_match(const struct uf_graph *g, const uint16_t *ev,
			     int rounds)
{
	int ne, qh, qt, epoch, odd;
	int e, i, k, t, v, w, r;
	unsigned int frame = 0;
	int nn, nb;

	if (!g->nk || rounds < 1 || rounds > UF_MAX_ROUNDS)
		return 0;

	nn = rounds * g->nk + 1;	/* nodes, the boundary last */
	nb = rounds * g->nk;

	ne = 0;
	for (t = 0; t < rounds; t++)
		for (i = 0; i < g->ns; i++) {
			edge[ne].na = t * g->nk + g->span[i].a;
			edge[ne].nb = g->span[i].b < 0 ? nb
				      : t * g->nk + g->span[i].b;
			edge[ne].d = g->span[i].d;
			edge[ne].sup = 0;
			edge[ne].len = g->len[0];
			ne++;
		}
	/* a flipped measure qubit: events in t and t+1 */
	ne = uf_lay_time(g, rounds, 1, ne);
	/* a flipped reading: it enters two parities, events in t and t+2 */
	ne = uf_lay_time(g, rounds, 2, ne);
	/* a data qubit flipped inside the round: events a round apart */
	for (t = 0; t + 1 < rounds; t++)
		for (i = 0; i < g->nd; i++) {
			edge[ne].na = t * g->nk + g->diag[i].a;
			edge[ne].nb = (t + 1) * g->nk + g->diag[i].b;
			edge[ne].d = g->diag[i].d;
			edge[ne].sup = 0;
			edge[ne].len = g->len[0];
			ne++;
		}

	for (v = 0; v < nn; v++) {
		parent[v] = v;
		parity[v] = 0;
		has_b[v] = 0;
		defect[v] = 0;
	}
	has_b[nb] = 1;
	for (t = 0; t < rounds; t++)
		for (k = 0; k < g->nk; k++)
			if (ev[t] >> g->stab[k] & 1) {
				v = t * g->nk + k;
				defect[v] = 1;
				parity[v] = 1;
			}

	for (epoch = 0; epoch < UF_MAX_EPOCHS; epoch++) {
		odd = 0;
		for (v = 0; v < nn; v++) {
			r = find(v);
			odd0[v] = (parity[r] & 1) && !has_b[r];
			odd |= odd0[v];
		}
		if (!odd)
			break;
		for (e = 0; e < ne; e++) {
			if (edge[e].sup >= edge[e].len)
				continue;
			if (odd0[edge[e].na])
				edge[e].sup++;
			if (edge[e].sup < edge[e].len && odd0[edge[e].nb] &&
			    find(edge[e].na) != find(edge[e].nb))
				edge[e].sup++;
		}
		for (e = 0; e < ne; e++)
			if (edge[e].sup >= edge[e].len)
				join(edge[e].na, edge[e].nb);
	}
	if (epoch >= UF_MAX_EPOCHS) {
		qpx_err("the clusters never went neutral; no frame\n");
		return 0;
	}

	/* The boundary is searched first: only that root absorbs a defect. */
	for (v = 0; v < nn; v++) {
		head[v] = -1;
		seen[v] = 0;
	}
	i = 0;
	for (e = 0; e < ne; e++) {
		if (edge[e].sup < edge[e].len)
			continue;
		eto[i] = edge[e].nb;
		eid[i] = e;
		enext[i] = head[edge[e].na];
		head[edge[e].na] = i++;
		eto[i] = edge[e].na;
		eid[i] = e;
		enext[i] = head[edge[e].nb];
		head[edge[e].nb] = i++;
	}

	qh = 0;
	qt = 0;
	for (w = 0; w < nn; w++) {
		v = w ? w - 1 : nb;	/* boundary, then the rest */
		if (seen[v])
			continue;
		seen[v] = 1;
		pedge[v] = -1;
		pnode[v] = -1;
		order[qt++] = v;
		while (qh < qt) {
			v = order[qh++];
			for (i = head[v]; i >= 0; i = enext[i])
				if (!seen[eto[i]]) {
					seen[eto[i]] = 1;
					pedge[eto[i]] = eid[i];
					pnode[eto[i]] = v;
					order[qt++] = eto[i];
				}
		}
	}

	for (i = qt - 1; i >= 0; i--) {
		v = order[i];
		if (!defect[v])
			continue;
		if (pnode[v] < 0) {
			if (v != nb)
				qpx_err("a defect with nothing to pair\n");
			continue;
		}
		e = pedge[v];
		if (edge[e].d >= 0)
			frame ^= 1u << edge[e].d;
		defect[pnode[v]] ^= 1;
		defect[v] = 0;
	}
	return frame;
}

static int uf_load(struct qpx_decoder *in)
{
	struct uf *u = in->priv;
	int ret;

	if (!in->map.frame) {
		qpx_err_as(in->who, "a history decoder answers once a shot; mode = physical wants lookup\n");
		return RC_INVARG;
	}
	if (qec_rounds(&in->map) > UF_MAX_ROUNDS) {
		qpx_err_as(in->who, "%d rounds against a window of %d\n",
			   qec_rounds(&in->map), UF_MAX_ROUNDS);
		return RC_INVARG;
	}
	if (!u) {
		u = calloc(1, sizeof(*u));
		if (!u)
			return RC_NOENMEM;
		in->priv = u;
	}
	memset(u->event, 0, sizeof(u->event));

	ret = uf_build(&in->map, &u->g[0], 'Z');
	if (ret != RC_OK)
		return ret;
	return uf_build(&in->map, &u->g[1], 'X');
}

static void uf_reset(struct qpx_decoder *in)
{
	struct uf *u = in->priv;

	if (u)
		memset(u->event, 0, sizeof(u->event));
}

/* The events are kept until the last round, which decodes the history. */
static int uf_answer(struct qpx_decoder *in, unsigned int s, unsigned int event,
		     int last, unsigned int *x, unsigned int *z)
{
	struct uf *u = in->priv;

	(void)s;
	u->event[in->round - 1] = event;
	*x = 0;
	*z = 0;
	if (!last)
		return 0;
	*x = uf_match(&u->g[0], u->event, qec_rounds(&in->map));
	*z = uf_match(&u->g[1], u->event, qec_rounds(&in->map));
	return 1;
}

static const struct qpx_decoder_ops unionfind_decoder = {
	.name = "unionfind",
	.load = uf_load,
	.answer = uf_answer,
	.reset = uf_reset,
};

QPX_DECODER(unionfind_decoder);
