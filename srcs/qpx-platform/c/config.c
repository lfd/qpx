/* SPDX-License-Identifier: GPL-2.0-only */
/* A system and what it pins, for the half that is not Python. */

#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <tomlc17.h>

#define QPX_LOG_TAG "config"
#include "qpxlog.h"

#include "config.h"

struct qpx_config_edge {
	int a;
	int b;
};

struct qpx_config_waveform {
	char *name;
	double duration;
};

struct qpx_config_system {
	char *name;
	char **qubit;		/* names, in the layout's order */
	int n_qubits;
	struct qpx_config_edge *edge;
	int n_edges;
	struct qpx_config_waveform *wave;
	int n_waves;
	struct qpx_config_node *node;
	int n_nodes;
	double ro_duration;
	int64_t tick_hz;
	int64_t qsim_seed;
	int d_pub;
	int d_ro;
	int control_port;
	char *qsim_backend;
};

static int pin_path(char *out, size_t n, const char *sys, const char *ref)
{
	const char *slash;
	int w;

	slash = strrchr(sys, '/');
	if (*ref == '/' || !slash)
		w = snprintf(out, n, "%s", ref);
	else
		w = snprintf(out, n, "%.*s%s", (int)(slash - sys + 1), sys,
			     ref);
	return (w < 0 || (size_t)w >= n) ? -1 : 0;
}

/* Opened here, so a missing file is said once, with its path. */
static int parse(const char *path, toml_result_t *out)
{
	FILE *f;

	f = fopen(path, "r");
	if (!f) {
		qpx_err("%s: %s\n", path, strerror(errno));
		return -1;
	}
	*out = toml_parse_file(f);
	fclose(f);
	if (!out->ok) {
		qpx_err("%s: %s\n", path, out->errmsg);
		toml_free(*out);
		return -1;
	}
	return 0;
}

static const char *want_string(toml_datum_t tab, const char *key)
{
	toml_datum_t d;

	d = toml_seek(tab, key);
	return d.type == TOML_STRING ? d.u.s : NULL;
}

/* The coupling pin is optional; a system without one has no edges. */
static int read_coupling(struct qpx_config_system *r, const char *path,
			 toml_datum_t top)
{
	toml_result_t coupling;
	char pinned[PATH_MAX];
	toml_datum_t edges, e;
	const char *s;
	int i, ret;

	s = want_string(top, "coupling");
	if (!s)
		return 0;
	ret = pin_path(pinned, sizeof(pinned), path, s);
	if (ret) {
		qpx_err("%s: the coupling pin does not fit a path\n", path);
		return -1;
	}
	ret = parse(pinned, &coupling);
	if (ret)
		return -1;

	ret = 0;
	edges = toml_seek(coupling.toptab, "edges");
	if (edges.type != TOML_ARRAY || !edges.u.arr.size)
		goto out;

	ret = -1;
	r->edge = calloc(edges.u.arr.size, sizeof(*r->edge));
	if (!r->edge) {
		qpx_err("%s: out of memory\n", pinned);
		goto out;
	}

	for (i = 0; i < edges.u.arr.size; i++) {
		e = edges.u.arr.elem[i];
		if (e.type != TOML_ARRAY || e.u.arr.size != 2 ||
		    e.u.arr.elem[0].type != TOML_STRING ||
		    e.u.arr.elem[1].type != TOML_STRING) {
			qpx_err("%s: an edge is a pair of qubit names\n",
				pinned);
			goto out;
		}
		r->edge[i].a = qpx_config_qubit(r, e.u.arr.elem[0].u.s);
		r->edge[i].b = qpx_config_qubit(r, e.u.arr.elem[1].u.s);
		if (r->edge[i].a < 0 || r->edge[i].b < 0) {
			qpx_err("%s: the edge %s,%s names a qubit the layout does not\n",
				pinned, e.u.arr.elem[0].u.s,
				e.u.arr.elem[1].u.s);
			goto out;
		}
		r->n_edges++;
	}
	ret = 0;

out:
	toml_free(coupling);
	return ret;
}

static int64_t want_int64(toml_datum_t tab, const char *key)
{
	toml_datum_t d;

	d = toml_seek(tab, key);
	return d.type == TOML_INT64 ? d.u.int64 : -1;
}

static int want_int(toml_datum_t tab, const char *key)
{
	int64_t v;

	v = want_int64(tab, key);
	return v >= 0 && v <= INT_MAX ? (int)v : -1;
}

/* What the system states about itself; a key it omits reads negative. */
static int read_scalars(struct qpx_config_system *r, const char *path,
			toml_datum_t top)
{
	toml_datum_t sim;
	const char *s;

	r->tick_hz = want_int64(top, "tick_hz");
	r->d_pub = want_int(top, "d_pub");
	r->d_ro = want_int(top, "d_ro");

	r->control_port = -1;
	s = want_string(top, "control");
	if (s && strrchr(s, ':'))
		r->control_port = atoi(strrchr(s, ':') + 1);

	r->qsim_seed = -1;
	sim = toml_seek(top, "sim");
	if (sim.type != TOML_TABLE)
		return 0;
	r->qsim_seed = want_int64(sim, "qsim_seed");
	s = want_string(sim, "qsim_backend");
	if (!s)
		return 0;
	r->qsim_backend = strdup(s);
	if (!r->qsim_backend) {
		qpx_err("%s: out of memory\n", path);
		return -1;
	}
	return 0;
}

/* The stanza's key says what sits there; a consumer judges the rest. */
static int read_nodes(struct qpx_config_system *r, const char *path,
		      toml_datum_t top)
{
	struct qpx_config_node *n;
	toml_datum_t nodes;
	const char *s;
	char *end;
	int i;

	nodes = toml_seek(top, "nodes");
	if (nodes.type != TOML_TABLE || !nodes.u.tab.size)
		return 0;
	r->node = calloc(nodes.u.tab.size, sizeof(*r->node));
	if (!r->node) {
		qpx_err("%s: out of memory\n", path);
		return -1;
	}

	for (i = 0; i < nodes.u.tab.size; i++) {
		n = &r->node[i];
		r->n_nodes++;
		n->segment = strtol(nodes.u.tab.key[i], &end, 10);
		if (end == nodes.u.tab.key[i] || *end || n->segment < 0) {
			qpx_err("%s: [nodes.%s] is not a segment\n", path,
				nodes.u.tab.key[i]);
			return -1;
		}
		n->latency = want_int(nodes.u.tab.value[i], "latency");
		s = want_string(nodes.u.tab.value[i], "unit");
		if (s) {
			n->unit = strdup(s);
			if (!n->unit)
				goto nomem;
		}
		s = want_string(nodes.u.tab.value[i], "decoder");
		if (s) {
			n->decoder = strdup(s);
			if (!n->decoder)
				goto nomem;
		}
	}
	return 0;

nomem:
	qpx_err("%s: out of memory\n", path);
	return -1;
}

static double want_seconds(toml_datum_t tab, const char *key)
{
	toml_datum_t d;

	if (tab.type != TOML_TABLE)
		return -1.0;
	d = toml_seek(tab, key);
	if (d.type == TOML_INT64)
		return (double)d.u.int64;
	return d.type == TOML_FP64 ? d.u.fp64 : -1.0;
}

static int read_calib(struct qpx_config_system *r, const char *path,
		      toml_datum_t top)
{
	struct qpx_config_waveform *w;
	char pinned[PATH_MAX];
	toml_result_t calib;
	toml_datum_t waves;
	const char *s;
	int i, ret;

	r->ro_duration = -1.0;
	s = want_string(top, "calib");
	if (!s)
		return 0;
	ret = pin_path(pinned, sizeof(pinned), path, s);
	if (ret) {
		qpx_err("%s: the calib pin does not fit a path\n", path);
		return -1;
	}
	ret = parse(pinned, &calib);
	if (ret)
		return -1;

	r->ro_duration = want_seconds(toml_seek(calib.toptab, "readout"),
				      "duration");

	ret = 0;
	waves = toml_seek(calib.toptab, "waveforms");
	if (waves.type != TOML_TABLE || !waves.u.tab.size)
		goto out;

	ret = -1;
	r->wave = calloc(waves.u.tab.size, sizeof(*r->wave));
	if (!r->wave) {
		qpx_err("%s: out of memory\n", pinned);
		goto out;
	}

	for (i = 0; i < waves.u.tab.size; i++) {
		w = &r->wave[i];
		w->name = strdup(waves.u.tab.key[i]);
		if (!w->name) {
			qpx_err("%s: out of memory\n", pinned);
			goto out;
		}
		r->n_waves++;
		w->duration = want_seconds(waves.u.tab.value[i], "duration");
		if (w->duration < 0) {
			qpx_err("%s: [waveforms.%s] carries no duration\n",
				pinned, w->name);
			goto out;
		}
	}
	ret = 0;

out:
	toml_free(calib);
	return ret;
}

struct qpx_config_system *qpx_config_system_read(const char *path)
{
	struct qpx_config_system *r;
	toml_result_t sys, layout;
	char pinned[PATH_MAX];
	toml_datum_t qubits;
	const char *s;
	int ret = -1;
	int err;
	int i;

	r = calloc(1, sizeof(*r));
	if (!r) {
		qpx_err("%s: out of memory\n", path);
		return NULL;
	}
	err = parse(path, &sys);
	if (err) {
		free(r);
		return NULL;
	}

	s = want_string(sys.toptab, "name");
	if (!s) {
		qpx_err("%s: no system name\n", path);
		goto out_system;
	}
	r->name = strdup(s);
	if (!r->name) {
		qpx_err("%s: out of memory\n", path);
		goto out_system;
	}

	s = want_string(sys.toptab, "layout");
	if (!s) {
		qpx_err("%s: pins no layout\n", path);
		goto out_system;
	}
	err = pin_path(pinned, sizeof(pinned), path, s);
	if (err) {
		qpx_err("%s: the layout pin does not fit a path\n", path);
		goto out_system;
	}

	err = parse(pinned, &layout);
	if (err)
		goto out_system;
	qubits = toml_seek(layout.toptab, "qubits");
	if (qubits.type != TOML_TABLE) {
		qpx_err("%s: no [qubits]\n", pinned);
		goto out_layout;
	}
	if (!qubits.u.tab.size) {
		qpx_err("%s: [qubits] names none\n", pinned);
		goto out_layout;
	}
	r->n_qubits = qubits.u.tab.size;

	r->qubit = calloc(r->n_qubits, sizeof(*r->qubit));
	if (!r->qubit) {
		qpx_err("%s: out of memory\n", path);
		goto out_layout;
	}

	for (i = 0; i < r->n_qubits; i++) {
		r->qubit[i] = strdup(qubits.u.tab.key[i]);
		if (!r->qubit[i]) {
			qpx_err("%s: out of memory\n", path);
			goto out_layout;
		}
	}

	err = read_coupling(r, path, sys.toptab);
	if (err)
		goto out_layout;
	err = read_calib(r, path, sys.toptab);
	if (err)
		goto out_layout;
	err = read_scalars(r, path, sys.toptab);
	if (err)
		goto out_layout;
	err = read_nodes(r, path, sys.toptab);
	if (err)
		goto out_layout;

	ret = 0;

out_layout:
	toml_free(layout);
out_system:
	toml_free(sys);
	if (!ret)
		return r;
	qpx_config_system_free(r);
	return NULL;
}

void qpx_config_system_free(struct qpx_config_system *r)
{
	int i;

	if (!r)
		return;
	for (i = 0; r->qubit && i < r->n_qubits; i++)
		free(r->qubit[i]);
	free(r->qubit);
	free(r->edge);
	for (i = 0; i < r->n_waves; i++)
		free(r->wave[i].name);
	free(r->wave);
	for (i = 0; i < r->n_nodes; i++) {
		free(r->node[i].unit);
		free(r->node[i].decoder);
	}
	free(r->node);
	free(r->qsim_backend);
	free(r->name);
	free(r);
}

const char *qpx_config_system_name(const struct qpx_config_system *r)
{
	return r->name;
}

int qpx_config_num_qubits(const struct qpx_config_system *r)
{
	return r->n_qubits;
}

const char *qpx_config_qubit_name(const struct qpx_config_system *r, int q)
{
	return q >= 0 && q < r->n_qubits ? r->qubit[q] : NULL;
}

int qpx_config_qubit(const struct qpx_config_system *r, const char *name)
{
	int q;

	for (q = 0; q < r->n_qubits; q++) {
		if (!strcmp(r->qubit[q], name))
			return q;
	}
	return -1;
}

int qpx_config_coupled(const struct qpx_config_system *r, int a, int b)
{
	const struct qpx_config_edge *e;
	int i;

	for (i = 0; i < r->n_edges; i++) {
		e = &r->edge[i];
		if ((e->a == a && e->b == b) || (e->a == b && e->b == a))
			return 1;
	}
	return 0;
}

double qpx_config_waveform_duration(const struct qpx_config_system *r,
				    const char *name)
{
	int i;

	for (i = 0; i < r->n_waves; i++) {
		if (!strcmp(r->wave[i].name, name))
			return r->wave[i].duration;
	}
	return -1.0;
}

double qpx_config_readout_duration(const struct qpx_config_system *r)
{
	return r->ro_duration;
}

int64_t qpx_config_tick_hz(const struct qpx_config_system *r)
{
	return r->tick_hz;
}

int qpx_config_d_pub(const struct qpx_config_system *r)
{
	return r->d_pub;
}

int qpx_config_d_ro(const struct qpx_config_system *r)
{
	return r->d_ro;
}

int qpx_config_control_port(const struct qpx_config_system *r)
{
	return r->control_port;
}

const char *qpx_config_qsim_backend(const struct qpx_config_system *r)
{
	return r->qsim_backend;
}

int64_t qpx_config_qsim_seed(const struct qpx_config_system *r)
{
	return r->qsim_seed;
}

/* The mirror is as wide as the highest node. */
int qpx_config_segments(const struct qpx_config_system *r)
{
	int i, top = -1;

	for (i = 0; i < r->n_nodes; i++) {
		if (r->node[i].segment > top)
			top = r->node[i].segment;
	}
	return top + 1;
}

int qpx_config_num_nodes(const struct qpx_config_system *r)
{
	return r->n_nodes;
}

const struct qpx_config_node *
qpx_config_node(const struct qpx_config_system *r, int i)
{
	return i >= 0 && i < r->n_nodes ? &r->node[i] : NULL;
}
