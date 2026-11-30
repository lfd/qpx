/* SPDX-License-Identifier: GPL-2.0-only */
/* The DECODER chunk's text, parsed into the one map every decoder reads. */

#include <limits.h>
#include <stdio.h>
#include <string.h>
#define QPX_LOG_TAG "qec"
#include "qpxlog.h"
#include "error.h"
#include "map.h"

/* One name into its index, or -1. */
static int data_of(const struct qec_map *m, const char *name)
{
	int i;

	for (i = 0; i < m->n_data; i++)
		if (!strcmp(m->dname[i], name))
			return i;
	return -1;
}

static int measure_of(const struct qec_map *m, const char *name)
{
	int i;

	for (i = 0; i < m->n_measure; i++)
		if (!strcmp(m->mname[i], name))
			return i;
	return -1;
}

static int covers(const struct qec_map *m, int stab, int data)
{
	int j;

	for (j = 0; j < QEC_MAX_WEIGHT; j++)
		if (m->support[stab][j] == data)
			return 1;
	return 0;
}

/* "u<unit>.g<bit>" */
static int parse_site(const char *t, struct qec_site *s)
{
	unsigned int unit, bit;
	char tail;

	if (sscanf(t, "u%u.g%u%c", &unit, &bit, &tail) != 2)
		return -1;
	if (unit > 255 || bit > 31)
		return -1;
	s->unit = unit;
	s->bit = bit;
	return 0;
}

static int name_fits(const char *name)
{
	return strlen(name) < QEC_NAME_MAX;
}

/* "data <name> = <site> <xbit> <zbit>" */
static int parse_data(struct qec_map *m, char *rest, int lineno)
{
	struct qec_site site;
	char *name, *eq, *t;
	unsigned int x, z;
	int i;

	name = strtok_r(rest, " \t", &rest);
	eq = strtok_r(NULL, " \t", &rest);
	if (!name || !eq || strcmp(eq, "=")) {
		qpx_err("line %d: expected 'data <name> = <site> <x> <z>'\n",
			lineno);
		return RC_INVARG;
	}
	if (m->n_data >= QEC_MAX_DATA) {
		qpx_err("line %d: more than %d data qubits\n",
			lineno, QEC_MAX_DATA);
		return RC_INVARG;
	}
	if (!name_fits(name) || data_of(m, name) >= 0) {
		qpx_err("line %d: '%s' is too long or already declared\n",
			lineno, name);
		return RC_INVARG;
	}
	t = strtok_r(NULL, " \t", &rest);
	if (!t || parse_site(t, &site)) {
		qpx_err("line %d: '%s' is not a site like u0.g29\n",
			lineno, t ? t : "");
		return RC_INVARG;
	}
	t = strtok_r(NULL, " \t", &rest);
	if (!t || sscanf(t, "%u", &x) != 1 || x > 31)
		goto bad_fix;
	t = strtok_r(NULL, " \t", &rest);
	if (!t || sscanf(t, "%u", &z) != 1 || z > 31)
		goto bad_fix;
	if (strtok_r(NULL, " \t", &rest)) {
		qpx_err("line %d: a data qubit takes a site and two bits\n",
			lineno);
		return RC_INVARG;
	}

	i = m->n_data++;
	snprintf(m->dname[i], QEC_NAME_MAX, "%s", name);
	m->data[i] = site;
	m->fix_x[i] = x;
	m->fix_z[i] = z;
	return RC_OK;

bad_fix:
	qpx_err("line %d: the correction bits are two g-numbers 0..31\n",
		lineno);
	return RC_INVARG;
}

/* "stab <name> = <site> <X|Z> <data name>..." */
static int parse_stab(struct qec_map *m, char *rest, int lineno)
{
	struct qec_site site;
	char *name, *eq, *t;
	int i, j, d;

	name = strtok_r(rest, " \t", &rest);
	eq = strtok_r(NULL, " \t", &rest);
	if (!name || !eq || strcmp(eq, "=")) {
		qpx_err("line %d: expected 'stab <name> = <site> <X|Z> <data>...'\n",
			lineno);
		return RC_INVARG;
	}
	if (m->n_measure >= QEC_MAX_MEASURE) {
		qpx_err("line %d: more than %d measure qubits\n",
			lineno, QEC_MAX_MEASURE);
		return RC_INVARG;
	}
	if (!name_fits(name)) {
		qpx_err("line %d: '%s' is too long\n", lineno, name);
		return RC_INVARG;
	}
	t = strtok_r(NULL, " \t", &rest);
	if (!t || parse_site(t, &site)) {
		qpx_err("line %d: '%s' is not a site like u0.g30\n",
			lineno, t ? t : "");
		return RC_INVARG;
	}
	t = strtok_r(NULL, " \t", &rest);
	if (!t || t[1] || (*t != 'X' && *t != 'Z')) {
		qpx_err("line %d: a stabilizer is X or Z, not '%s'\n",
			lineno, t ? t : "");
		return RC_INVARG;
	}

	i = m->n_measure++;
	snprintf(m->mname[i], QEC_NAME_MAX, "%s", name);
	m->measure[i] = site;
	m->basis[i] = *t;
	for (j = 0; j < QEC_MAX_WEIGHT; j++)
		m->support[i][j] = -1;

	for (j = 0; (t = strtok_r(NULL, " \t", &rest)); j++) {
		if (j >= QEC_MAX_WEIGHT) {
			qpx_err("line %d: a stabilizer over more than %d qubits\n",
				lineno, QEC_MAX_WEIGHT);
			return RC_INVARG;
		}
		/* Data lines come first, so an unknown name is a typo. */
		d = data_of(m, t);
		if (d < 0) {
			qpx_err("line %d: no data qubit '%s'\n", lineno, t);
			return RC_INVARG;
		}
		m->support[i][j] = d;
	}
	if (!j) {
		qpx_err("line %d: a stabilizer covers at least one qubit\n",
			lineno);
		return RC_INVARG;
	}
	if (j > m->weight)
		m->weight = j;
	return RC_OK;
}

/* "<key> = <bit>" */
static int parse_bit(struct qec_map *m, const char *key, char *rest,
		     int lineno)
{
	unsigned int bit;
	char *eq, *t;
	int *into;

	eq = strtok_r(rest, " \t", &rest);
	t = strtok_r(NULL, " \t", &rest);
	if (!eq || strcmp(eq, "=") || !t || sscanf(t, "%u", &bit) != 1 ||
	    bit > 31 || strtok_r(NULL, " \t", &rest)) {
		qpx_err("line %d: expected '%s = <bit 0..31>'\n", lineno, key);
		return RC_INVARG;
	}
	into = !strcmp(key, "valid") ? &m->b_valid :
	       !strcmp(key, "run")   ? &m->b_run : &m->b_ready;
	*into = bit;
	return RC_OK;
}

/* "mode = physical|frame" */
static int parse_mode(struct qec_map *m, char *rest, int lineno)
{
	char *eq, *t;

	eq = strtok_r(rest, " \t", &rest);
	t = strtok_r(NULL, " \t", &rest);
	if (!eq || strcmp(eq, "=") || !t || strtok_r(NULL, " \t", &rest))
		goto bad;
	if (!strcmp(t, "frame"))
		m->frame = 1;
	else if (strcmp(t, "physical"))
		goto bad;
	return RC_OK;

bad:
	qpx_err("line %d: expected 'mode = physical' or 'mode = frame'\n",
		lineno);
	return RC_INVARG;
}

/* "rounds = <n>" */
static int parse_rounds(struct qec_map *m, char *rest, int lineno)
{
	unsigned int rounds;
	char *eq, *t;

	eq = strtok_r(rest, " \t", &rest);
	t = strtok_r(NULL, " \t", &rest);
	if (!eq || strcmp(eq, "=") || !t || sscanf(t, "%u", &rounds) != 1 ||
	    !rounds || rounds > INT_MAX || strtok_r(NULL, " \t", &rest)) {
		qpx_err("line %d: expected 'rounds = <n>', at least one\n",
			lineno);
		return RC_INVARG;
	}
	m->rounds = rounds;
	return RC_OK;
}

/* "close = 0|1" */
static int parse_close(struct qec_map *m, char *rest, int lineno)
{
	char *eq, *t;

	eq = strtok_r(rest, " \t", &rest);
	t = strtok_r(NULL, " \t", &rest);
	if (!eq || strcmp(eq, "=") || !t || strtok_r(NULL, " \t", &rest) ||
	    (strcmp(t, "0") && strcmp(t, "1"))) {
		qpx_err("line %d: expected 'close = 0' or 'close = 1'\n",
			lineno);
		return RC_INVARG;
	}
	m->close = t[0] - '0';
	return RC_OK;
}

/* "prob <data|flip|misread> = <p>", each a probability per round */
static int parse_prob(struct qec_map *m, char *rest, int lineno)
{
	static const char *const what[] = { "data", "flip", "misread" };
	double *into[] = { &m->p_data, &m->p_flip, &m->p_misread };
	char *name, *eq, *t, tail;
	double p;
	int i;

	name = strtok_r(rest, " \t", &rest);
	eq = strtok_r(NULL, " \t", &rest);
	t = strtok_r(NULL, " \t", &rest);
	for (i = 0; name && i < 3; i++)
		if (!strcmp(name, what[i]))
			break;
	if (!name || i == 3 || !eq || strcmp(eq, "=") || !t ||
	    sscanf(t, "%lf%c", &p, &tail) != 1 ||
	    strtok_r(NULL, " \t", &rest)) {
		qpx_err("line %d: expected 'prob <data|flip|misread> = <p>'\n",
			lineno);
		return RC_INVARG;
	}
	/* Only a data qubit's probability has to be above zero. */
	if (!(p >= 0 && p < 0.5) || (!i && !(p > 0))) {
		qpx_err("line %d: prob %s takes %s p < 0.5, not '%s'\n",
			lineno, what[i], i ? "0 <=" : "0 <", t);
		return RC_INVARG;
	}
	if (m->has_prob >> i & 1) {
		qpx_err("line %d: prob %s given twice\n", lineno, what[i]);
		return RC_INVARG;
	}
	*into[i] = p;
	m->has_prob |= 1 << i;
	return RC_OK;
}

/* "split <data> = <now> <next>", after the data and stab lines */
static int parse_split(struct qec_map *m, char *rest, int lineno)
{
	char *name, *eq, *t[2];
	int d, s[2], i;

	name = strtok_r(rest, " \t", &rest);
	eq = strtok_r(NULL, " \t", &rest);
	t[0] = strtok_r(NULL, " \t", &rest);
	t[1] = strtok_r(NULL, " \t", &rest);
	if (!name || !eq || strcmp(eq, "=") || !t[0] || !t[1] ||
	    strtok_r(NULL, " \t", &rest)) {
		qpx_err("line %d: expected 'split <data> = <now> <next>'\n",
			lineno);
		return RC_INVARG;
	}
	d = data_of(m, name);
	if (d < 0) {
		qpx_err("line %d: no data qubit '%s'\n", lineno, name);
		return RC_INVARG;
	}
	for (i = 0; i < 2; i++) {
		s[i] = measure_of(m, t[i]);
		if (s[i] < 0) {
			qpx_err("line %d: no stabilizer '%s'\n", lineno, t[i]);
			return RC_INVARG;
		}
		if (!covers(m, s[i], d)) {
			qpx_err("line %d: %s does not cover %s\n", lineno,
				t[i], name);
			return RC_INVARG;
		}
	}
	if (s[0] == s[1] || m->basis[s[0]] != m->basis[s[1]]) {
		qpx_err("line %d: a split is between two stabilizers of one basis, not %s and %s\n",
			lineno, t[0], t[1]);
		return RC_INVARG;
	}
	for (i = 0; i < m->n_split; i++)
		if (m->split[i].data == d &&
		    m->basis[m->split[i].now] == m->basis[s[0]]) {
			qpx_err("line %d: split of %s between %c stabilizers given twice\n",
				lineno, name, m->basis[s[0]]);
			return RC_INVARG;
		}
	/* at most one per data qubit and basis, so the array cannot run over */
	m->split[m->n_split].data = d;
	m->split[m->n_split].now = s[0];
	m->split[m->n_split].next = s[1];
	m->n_split++;
	return RC_OK;
}

int qec_map_parse(struct qec_map *m, const char *text, uint32_t n)
{
	char line[QEC_LINE_MAX], *word, *rest;
	unsigned int len;
	uint32_t at = 0;
	const char *nl;
	int lineno = 0;
	int ret;

	memset(m, 0, sizeof(*m));
	m->b_valid = -1;
	m->b_run = -1;
	m->b_ready = -1;

	while (at < n) {
		nl = memchr(text + at, '\n', n - at);
		len = nl ? (unsigned int)(nl - (text + at)) : n - at;
		lineno++;
		if (len >= sizeof(line)) {
			qpx_err("line %d: longer than %zu characters\n",
				lineno, sizeof(line) - 1);
			return RC_INVARG;
		}
		memcpy(line, text + at, len);
		line[len] = 0;
		at += len + (nl ? 1 : 0);

		rest = line;
		word = strtok_r(rest, " \t", &rest);
		if (!word)
			continue;
		if (!strcmp(word, "data")) {
			ret = parse_data(m, rest, lineno);
		} else if (!strcmp(word, "stab")) {
			ret = parse_stab(m, rest, lineno);
		} else if (!strcmp(word, "mode")) {
			ret = parse_mode(m, rest, lineno);
		} else if (!strcmp(word, "rounds")) {
			ret = parse_rounds(m, rest, lineno);
		} else if (!strcmp(word, "close")) {
			ret = parse_close(m, rest, lineno);
		} else if (!strcmp(word, "valid") || !strcmp(word, "run") ||
			   !strcmp(word, "ready")) {
			ret = parse_bit(m, word, rest, lineno);
		} else if (!strcmp(word, "prob")) {
			ret = parse_prob(m, rest, lineno);
		} else if (!strcmp(word, "split")) {
			ret = parse_split(m, rest, lineno);
		} else {
			qpx_err("line %d: unknown entry '%s' (data, stab, mode, rounds, close, valid, run, ready, prob, split)\n",
				lineno, word);
			ret = RC_INVARG;
		}
		if (ret != RC_OK)
			return ret;
	}

	if (!m->n_data || !m->n_measure) {
		qpx_err("a map with %d data and %d measure qubits decodes nothing\n",
			m->n_data, m->n_measure);
		return RC_INVARG;
	}
	if (m->b_valid < 0 || m->b_run < 0 || m->b_ready < 0) {
		qpx_err("the map does not say where valid, run and ready are\n");
		return RC_INVARG;
	}
	if (!m->rounds) {
		qpx_err("the map does not say how many rounds a shot runs\n");
		return RC_INVARG;
	}
	if (m->close && !m->frame) {
		qpx_err("a closing round reads the uncorrected data qubits, which physical mode has not got\n");
		return RC_INVARG;
	}
	if (m->has_prob && m->has_prob != 7) {
		qpx_err("the map gives some fault probabilities; it takes all three or none (prob data, flip, misread)\n");
		return RC_INVARG;
	}
	return RC_OK;
}
