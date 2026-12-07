/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * qpxsim - what sits behind the system's channels, outside Verilator. One
 * instance binds every unit, so the played-pulse stream is ordered across
 * the system. Outward it logs and replays each fire into the model; inward
 * it drives back the readout bits the engine does not discriminate itself:
 * a capture's fire is its arm, and D_ro later its results go valid. The
 * machine comes from qpx_ee_layout.h, generated from the system the programs
 * are lowered against.
 */

#include <inttypes.h>
#include <math.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <unistd.h>
#include <arpa/inet.h>
#include <netdb.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <json-c/json.h>
#include "error.h"
#include "util.h"
#define QPX_LOG_TAG "qpxsim"
#include "qpxlog.h"
#include "qpx.h"
#include "qab.h"
#include "bitmap.h"
#include "qpx_slots.h"
#include "qpx_ee_layout.h"
#include "qpx_ee_qab.h"
#include "qpx_ee_regs.h"

#define QPX_MAX_TONES	32

/* An armed fault; tick is absolute for round 0, else past a round's anchor. */
struct fault {
	struct list_head link;
	uint64_t tick;
	unsigned int round;
	unsigned int id;
	uint16_t qubit;
	uint8_t pauli;
};

/* A phase frame is a 16-bit fraction of a turn. */
#define FRAME_TURN	65536.0
#define FRAME_HALF	((uint16_t)(FRAME_TURN / 2))

#define QSIM_LINE_MAX		256
#define QSIM_REPLY_TIMEOUT_S	60
#define QSIM_RETRY_S		2
#define QSIM_NAG_TRIES		5
#define QSIM_FAULTS_MAX		128
#define QSIM_FAULT_LINE		48
/* A fault id wears its list's letter. */
#define QSIM_FAULT_ABS		"A"
#define QSIM_FAULT_ABS_FMT	QSIM_FAULT_ABS "%u"
#define QSIM_FAULT_DEC		"D"
#define QSIM_FAULT_DEC_FMT	QSIM_FAULT_DEC "%u"
/* The round of a fault armed with @*. */
#define QSIM_FAULT_EVERY	0xffffffffu

/* install_note: mapped, not ours, or a pulse the register never sees. */
#define N_OK		0
#define N_WRONG		(-1)
#define N_UNMODELLED	1

#define PROF_TYPE(rec, n)	{ .size = sizeof(rec), .name = (n) }

/* Which gate a profile is; the qubits come from the channel. */
enum qgate_op { G_NONE, G_XY, G_CZ };
struct qgate {
	enum qgate_op op;
	double theta;
	uint16_t axis;			/* the profile's phase, added to the frame */
};

/* What a channel is wired to, from the layout; constant after startup. */
enum chan_role { R_NONE, R_XY, R_Z, R_CZ, R_RO_O, R_RO_I };
struct chan_map {
	enum chan_role role;
	int q;			/* R_XY, R_Z; R_CZ uses q and q2 */
	int q2;
	int tone_q[QPX_MAX_TONES];	/* tone -> qubit, -1 if none */
};

/* One channel's profile memory, from a forwarded QAB. */
struct chan_prof {
	enum qab_profile_type type;	/* valid when rec != NULL */
	uint32_t count;
	uint8_t *rec;			/* count records, 8-byte aligned */
	struct qgate *gate;		/* count entries, from PROFILE_NOTES */
	uint64_t *span;			/* count entries, ticks, from the calib */
};

static const struct {
	size_t size;
	const char *name;
} prof_types[] = {
	[QAB_PT_XY]   = PROF_TYPE(struct qab_xy_profile,   "xy"),
	[QAB_PT_RO_O] = PROF_TYPE(struct qab_ro_o_profile, "ro_o"),
	[QAB_PT_FLUX] = PROF_TYPE(struct qab_flux_profile, "flux"),
};

static uint32_t rd32(const uint8_t *p)
{
	return (uint32_t)p[0] | (uint32_t)p[1] << 8 |
	       (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24;
}

/* The frame counts in 16-bit fractions of a turn; only these two leave it. */
static double degrees(uint16_t angle)
{
	return angle * (360.0 / FRAME_TURN);
}

static double radians(uint16_t angle)
{
	return angle * (2.0 * M_PI / FRAME_TURN);
}

static size_t prof_stride(enum qab_profile_type pt)
{
	return (size_t)pt < ARRAY_SIZE(prof_types) ? prof_types[pt].size : 0;
}

static const char *prof_type_name(enum qab_profile_type pt)
{
	return prof_stride(pt) ? prof_types[pt].name : "?";
}

static const char *slot_name(uint32_t t)
{
	if (t >= ARRAY_SIZE(qpx_slot_names) || !qpx_slot_names[t])
		return "?";
	return qpx_slot_names[t];
}

/* The engine's timebase, which the RTL hands over in halves. */
static uint64_t unit_tick(const struct qpx_unit *u)
{
	return (uint64_t)*u->tick_hi << 32 | *u->tick_lo;
}

static int qsim_connect(struct qpx_sim *s);

/* qpx-memory's ticks(): round to the microtick, then the ceiling. */
static uint64_t span_ticks(double seconds, uint64_t tick_hz)
{
	return (uint64_t)ceil(nearbyint(seconds * (double)tick_hz * 1e6) / 1e6);
}

int qpx_sim_init(struct qpx *q, const char *backend, unsigned int seed,
		 int d_ro, uint64_t tick_hz)
{
	struct qpx_sim *s = &q->sim;
	double ro;
	int ret;

	if (!backend) {
		qpx_err("no qsim_backend in the system\n");
		return RC_INVARG;
	}
	s->d_ro = d_ro;
	s->qsim = -1;
	s->seed = seed;
	s->tick_hz = tick_hz;
	ro = qpx_config_readout_duration(q->config);
	if (ro >= 0)
		s->ro_span = span_ticks(ro, tick_hz);
	INIT_LIST_HEAD(&s->fault.spec);
	INIT_LIST_HEAD(&s->fault.dec);
	INIT_LIST_HEAD(&s->fault.live);
	snprintf(s->url, sizeof(s->url), "%s", backend);
	/* Not fatal: the run waits for a model when a pulse needs one. */
	ret = qsim_connect(s);
	if (ret)
		qpx_print("no model on %s yet; the first pulse will wait for one\n",
			  s->url);
	return RC_OK;
}

/* A channel of this unit, or NULL if the layout row belongs elsewhere. */
static struct chan_map *claim(struct qpx_unit *u,
			      int unit, int row_unit, int ch,
			      enum chan_role role)
{
	if (row_unit != unit)
		return NULL;
	if (ch >= u->n_channels) {
		qpx_err("unit %d: the layout wires ch %d, the machine has %d\n",
			unit, ch, u->n_channels);
		return NULL;
	}
	u->cmap[ch].role = role;
	return &u->cmap[ch];
}

/* A unit's channels as the layout wires them, settled before the first tick. */
static void layout_map(struct qpx_unit *u, int unit)
{
	const struct qpx_layout_drive *drives[] = { qpx_layout_xy, qpx_layout_z };
	const size_t ndrives[] = { ARRAY_SIZE(qpx_layout_xy), ARRAY_SIZE(qpx_layout_z) };
	const struct qpx_layout_tone *tones[] = { qpx_layout_ro_o, qpx_layout_ro_i };
	const size_t ntones[] = { ARRAY_SIZE(qpx_layout_ro_o), ARRAY_SIZE(qpx_layout_ro_i) };
	const enum chan_role drive_role[] = { R_XY, R_Z };
	const enum chan_role tone_role[] = { R_RO_O, R_RO_I };
	const struct qpx_layout_coupler *e;
	const struct qpx_layout_drive *d;
	const struct qpx_layout_tone *o;
	struct chan_map *m;
	size_t i, k;
	int c, t;

	for (c = 0; c < u->n_channels; c++) {
		u->cmap[c].role = R_NONE;
		u->cmap[c].q = -1;
		u->cmap[c].q2 = -1;
		for (t = 0; t < QPX_MAX_TONES; t++)
			u->cmap[c].tone_q[t] = -1;
	}

	for (k = 0; k < ARRAY_SIZE(drives); k++)
		for (i = 0; i < ndrives[k]; i++) {
			d = &drives[k][i];
			m = claim(u, unit, d->unit, d->ch, drive_role[k]);
			if (m)
				m->q = d->q;
		}

	for (i = 0; i < ARRAY_SIZE(qpx_layout_cz); i++) {
		e = &qpx_layout_cz[i];
		m = claim(u, unit, e->unit, e->ch, R_CZ);
		if (m) {
			m->q = e->q;
			m->q2 = e->q2;
		}
	}

	for (k = 0; k < ARRAY_SIZE(tones); k++)
		for (i = 0; i < ntones[k]; i++) {
			o = &tones[k][i];
			if (o->tone >= QPX_MAX_TONES)
				continue;
			m = claim(u, unit, o->unit, o->ch, tone_role[k]);
			if (m)
				m->tone_q[o->tone] = o->q;
		}
}

int qpx_sim_pads(struct qpx *q, int node, struct pad_s *pads)
{
	const struct qpx_layout_variant *variant;
	struct qpx_unit *u;
	int c, k, unit = node;
	char name[32];
	void *spare;

	if (!qpx_unit(q, node))
		return RC_ERROR;
	u = qpx_unit(q, node);
	if (unit >= QPX_LAYOUT_UNITS) {
		qpx_err("unit %d is wired, the layout holds %d\n", unit,
			QPX_LAYOUT_UNITS);
		return RC_ERROR;
	}
	variant = &qpx_layout_variants[qpx_unit_variant[unit]];
	u->n_channels = variant->channels;
	u->slot = variant->slot;

	u->prof = calloc(u->n_channels, sizeof(*u->prof));
	u->frame = calloc(u->n_channels, sizeof(*u->frame));
	u->ptab = calloc(u->n_channels, sizeof(*u->ptab));
	u->cmap = calloc(u->n_channels, sizeof(*u->cmap));
	u->result = calloc(QPX_MAX_RO, sizeof(*u->result));
	u->ro_valid = calloc(QPX_MAX_RO, sizeof(*u->ro_valid));
	if (!u->prof || !u->frame || !u->ptab || !u->cmap ||
	    !u->result || !u->ro_valid)
		return RC_NOENMEM;
	layout_map(u, unit);

	u->valid = qpx_pads_get(pads, "valid");
	u->tick_lo = qpx_pads_get(pads, "tick_lo");
	u->tick_hi = qpx_pads_get(pads, "tick_hi");
	u->busy = qpx_pads_get(pads, "busy");
	if (!u->valid || !u->tick_lo || !u->tick_hi || !u->busy)
		return RC_ERROR;
	u->busy_until = calloc(u->n_channels, sizeof(*u->busy_until));
	if (!u->busy_until)
		return RC_NOENMEM;
	for (c = 0; c < u->n_channels; c++) {
		snprintf(name, sizeof(name), "prof_%d", c);
		u->prof[c] = qpx_pads_get(pads, name);
		snprintf(name, sizeof(name), "frame_%d", c);
		u->frame[c] = qpx_pads_get(pads, name);
		if (!u->prof[c] || !u->frame[c])
			return RC_ERROR;
	}
	/* A pad past the end would go unplayed instead of being caught. */
	snprintf(name, sizeof(name), "prof_%d", u->n_channels);
	spare = qpx_pads_get(pads, name);
	if (spare) {
		qpx_err("unit %d has more channels than the layout's %s\n",
			unit, variant->name);
		return RC_ERROR;
	}

	/* However many ports the machine has: probe until one is missing. */
	for (k = 0; k < QPX_MAX_RO; k++) {
		snprintf(name, sizeof(name), "ro_result_%d", k);
		u->result[k] = qpx_pads_get(pads, name);
		if (!u->result[k])
			break;
		snprintf(name, sizeof(name), "ro_valid_%d", k);
		u->ro_valid[k] = qpx_pads_get(pads, name);
		if (!u->ro_valid[k])
			return RC_ERROR;
		u->ready_at[k] = -1;
	}
	u->n_ro = k;
	return RC_OK;
}

/* What the layout hangs off a channel: the qubit, the edge, or the tones. */
static const char *chan_detail(struct qpx_unit *u, int c, char *buf,
			       size_t n)
{
	struct chan_map *m = &u->cmap[c];
	size_t at = 0;
	int d;

	switch (m->role) {
	case R_XY:
		snprintf(buf, n, "%s drive", qpx_qubit_name[m->q]);
		break;
	case R_Z:
		snprintf(buf, n, "%s flux bias", qpx_qubit_name[m->q]);
		break;
	case R_CZ:
		snprintf(buf, n, "coupler %s,%s",
			 qpx_qubit_name[m->q], qpx_qubit_name[m->q2]);
		break;
	case R_RO_O:
	case R_RO_I:
		for (d = 0; d < QPX_MAX_TONES && at + 1 < n; d++)
			if (m->tone_q[d] >= 0)
				at += snprintf(buf + at, n - at, "%s%s/%d",
					       at ? " " : "",
					       qpx_qubit_name[m->tone_q[d]], d);
		break;
	case R_NONE:
		snprintf(buf, n, "spare");
		break;
	}
	return buf;
}

static int qpx_map(struct qpx *q)
{
	char what[QPX_TEXT_MAX];
	struct qpx_unit *u;
	int i, c, k, t;

	qpx_print("layout %s: %d qubits over %d units, d_ro=%d\n",
		  QPX_LAYOUT_NAME, QPX_LAYOUT_QUBITS, QPX_LAYOUT_UNITS,
		  q->sim.d_ro);
	for_each_unit(q, i, u) {
		if (!u->valid)
			continue;
		qpx_print("unit %d is a %s, %d channels\n", i,
			  qpx_layout_variants[qpx_unit_variant[i]].name,
			  u->n_channels);
		k = 0;
		for (c = 0; c < u->n_channels; c++) {
			t = u->slot[c];
			qpx_print("unit %d ch %2d %-10s %s\n", i, c,
				  slot_name(t),
				  chan_detail(u, c, what, sizeof(what)));
			if (t != QPX_SLOT_SIM_RO_IN)
				continue;
			if (k >= u->n_ro) {
				qpx_err("unit %d has more captures than result ports\n", i);
				return RC_ERROR;
			}
			u->ro_ch[k] = c;
			qpx_print("unit %d ro port %d = ch %d\n", i, k, c);
			k++;
		}
		if (k != u->n_ro) {
			qpx_err("unit %d has %d result ports but %d captures\n",
				i, u->n_ro, k);
			return RC_ERROR;
		}
	}
	q->sim.mapped = 1;
	return RC_OK;
}

/* A load throws away the program a pending capture belongs to. */
static void captures_reset(struct qpx_unit *u)
{
	int k;

	for (k = 0; k < u->n_ro; k++) {
		u->ready_at[k] = -1;
		u->pending[k] = 0;
		*u->ro_valid[k] = 0;
	}
}

static void profiles_free(struct qpx_unit *u)
{
	int c;

	for (c = 0; c < u->n_channels; c++) {
		free(u->ptab[c].rec);
		free(u->ptab[c].gate);
		free(u->ptab[c].span);
		u->ptab[c].rec = NULL;
		u->ptab[c].gate = NULL;
		u->ptab[c].span = NULL;
		u->ptab[c].count = 0;
	}
}

static void waveforms_free(struct qpx_unit *u)
{
	uint32_t i;

	for (i = 0; i < u->n_waves; i++)
		free(u->wave[i]);
	free(u->wave);
	u->wave = NULL;
	u->n_waves = 0;
}

/* Fields may append, so the record size comes from the section. */
static void install_waveforms(struct qpx_unit *u, const uint8_t *body,
			      uint32_t n)
{
	char name[sizeof(((struct qab_waveform *)0)->name) + 1];
	const struct qab_waveform *w;
	uint32_t cnt, stride, p, i;

	waveforms_free(u);
	if (n < 4)
		return;
	cnt = rd32(body);
	if (!cnt)
		return;
	stride = (n - 4) / cnt;
	if (stride < sizeof(*w))
		return;
	u->wave = calloc(cnt, sizeof(*u->wave));
	if (!u->wave)
		return;
	u->n_waves = cnt;
	for (i = 0, p = 4; i < cnt && p + stride <= n; i++, p += stride) {
		w = (const void *)(body + p);
		memcpy(name, w->name, sizeof(name) - 1);
		name[sizeof(name) - 1] = 0;
		if (w->id < cnt)
			u->wave[w->id] = strdup(name);
	}
}

/* A profile's span on its channel: wave_id -> name -> calibrated duration. */
static void install_spans(struct qpx *q, struct qpx_unit *u)
{
	struct chan_prof *cp;
	const char *name;
	uint32_t wid, i;
	double dur;
	int c;

	if (!q->config)
		return;
	for (c = 0; c < u->n_channels; c++) {
		cp = &u->ptab[c];
		if (!cp->rec ||
		    (cp->type != QAB_PT_XY && cp->type != QAB_PT_FLUX))
			continue;
		cp->span = calloc(cp->count, sizeof(*cp->span));
		if (!cp->span)
			continue;
		for (i = 0; i < cp->count; i++) {
			wid = rd32(cp->rec + i * prof_stride(cp->type));
			name = wid < u->n_waves ? u->wave[wid] : NULL;
			dur = name ? qpx_config_waveform_duration(q->config,
								  name) : -1.0;
			if (dur >= 0)
				cp->span[i] = span_ticks(dur, q->sim.tick_hz);
			else
				qpx_print("  ch %d prof %u: wave %u names nothing the calibration times; its occupation is not modelled\n",
					  c, i, wid);
		}
	}
}

/* The qubit a note opens with, by longest match; rest is left after it. */
static int parse_qubit(const char *t, const char **rest)
{
	size_t q, n, len = 0;
	int found = -1;

	for (q = 0; q < ARRAY_SIZE(qpx_qubit_name); q++) {
		n = strlen(qpx_qubit_name[q]);
		if (n > len && !strncmp(t, qpx_qubit_name[q], n)) {
			len = n;
			found = (int)q;
		}
	}
	if (found >= 0 && rest)
		*rest = t + len;
	return found;
}

static int note_bad(uint32_t ch, uint32_t prof, const char *note,
		    const char *why)
{
	qpx_print("  ch %u prof %u: '%s' not understood (%s)\n",
		  ch, prof, note, why);
	return N_WRONG;
}

static int note_elsewhere(uint32_t ch, uint32_t prof, const char *note,
			  int q, int q2)
{
	char to[64];

	if (q < 0)
		snprintf(to, sizeof(to), "no qubit");
	else if (q2 >= 0)
		snprintf(to, sizeof(to), "%s,%s",
			 qpx_qubit_name[q], qpx_qubit_name[q2]);
	else
		snprintf(to, sizeof(to), "%s", qpx_qubit_name[q]);
	qpx_print("  ch %u prof %u: '%s' is wired to %s - the image does not match the layout\n",
		  ch, prof, note, to);
	return N_WRONG;
}

/* A PROFILE_NOTES entry is "q.xy <g>", "cz qA,qB" or "q resonator". */
static int install_note(struct qpx_unit *u, uint32_t ch, uint32_t prof,
			const char *note)
{
	const struct qab_flux_profile *fl;
	const struct qab_xy_profile *xy;
	struct chan_prof *cp = &u->ptab[ch];
	struct chan_map *m = &u->cmap[ch];
	const char *rest = "";
	const char *pair;
	struct qgate *g;
	int q, q2;

	if (!cp->rec)
		return note_bad(ch, prof, note, "the channel carries no profiles");
	if (prof >= cp->count)
		return note_bad(ch, prof, note, "no such profile on the channel");
	g = &cp->gate[prof];
	q = parse_qubit(note, &rest);

	switch (cp->type) {
	case QAB_PT_XY:
		if (q < 0 || strncmp(rest, ".xy ", 4))
			return note_bad(ch, prof, note, "xy: expected 'q.xy <gate>'");
		if (m->role != R_XY || m->q != q)
			return note_elsewhere(ch, prof, note, m->q, -1);
		/* The note says which qubit; what the pulse does is the record's. */
		xy = (const struct qab_xy_profile *)
			(cp->rec + prof * prof_stride(cp->type));
		if (!xy->turn) {
			qpx_print("  ch %u prof %u: '%s' turns through nothing; its fires leave the state alone\n",
				  ch, prof, note);
			return N_UNMODELLED;
		}
		g->theta = radians(xy->turn);
		g->axis = xy->phase;
		g->op = G_XY;
		break;
	case QAB_PT_FLUX:
		pair = strchr(note, ' ');
		if (!pair)
			return note_bad(ch, prof, note,
					"flux: expected '<gate> qA,qB'");
		q = parse_qubit(pair + 1, &rest);
		if (q < 0 || *rest != ',')
			return note_bad(ch, prof, note, "flux: needs two qubits");
		q2 = parse_qubit(rest + 1, NULL);
		if (q2 < 0)
			return note_bad(ch, prof, note, "flux: needs two qubits");
		/* An edge is unordered; the note may name it either way round. */
		if (m->role != R_CZ ||
		    ((m->q != q || m->q2 != q2) && (m->q != q2 || m->q2 != q)))
			return note_elsewhere(ch, prof, note, m->q, m->q2);
		/* The fSim angles decide the gate; the model has only CZ. */
		fl = (const struct qab_flux_profile *)
			(cp->rec + prof * prof_stride(cp->type));
		if (fl->swap || fl->cphase != FRAME_HALF) {
			qpx_print("  ch %u prof %u: '%s' is fSim(%g, %g), which the model has no gate for; its fires leave the state alone\n",
				  ch, prof, note,
				  degrees(fl->swap), degrees(fl->cphase));
			return N_UNMODELLED;
		}
		g->op = G_CZ;
		break;
	case QAB_PT_RO_O:
		if (q < 0 || strcmp(rest, " resonator"))
			return note_bad(ch, prof, note, "ro_o: expected 'q resonator'");
		if (prof >= ARRAY_SIZE(m->tone_q))
			return note_bad(ch, prof, note, "ro_o: tone beyond the tone table");
		if (m->role != R_RO_O || m->tone_q[prof] != q)
			return note_elsewhere(ch, prof, note, m->tone_q[prof], -1);
		break;
	default:
		return note_bad(ch, prof, note, "the channel takes no notes");
	}
	return N_OK;
}

/* A lost connection is survivable, an answer the protocol forbids is not. */
static void qsim_die(const char *what)
{
	qpx_err("model %s\n", what);
	exit(1);
}

static void qsim_drop(struct qpx_sim *s, const char *why)
{
	qpx_print("model %s; waiting for another\n", why);
	close(s->qsim);
	s->qsim = -1;
}

/* Holds the whole simulation until a model answers. */
static void qsim_ensure(struct qpx_sim *s)
{
	unsigned int tries = 0;
	int ret;

	while (s->qsim < 0) {
		ret = qsim_connect(s);
		if (!ret)
			return;
		if (tries++ % QSIM_NAG_TRIES == 0)
			qpx_print("no model on %s - start one\n", s->url);
		sleep(QSIM_RETRY_S);
	}
}

__attribute__((format(printf, 2, 3)))
static int qsim_send(struct qpx_sim *s, const char *fmt, ...)
{
	char line[QSIM_LINE_MAX];
	va_list ap;
	ssize_t w;
	char *p;
	int n;

	va_start(ap, fmt);
	n = vsnprintf(line, sizeof(line), fmt, ap);
	va_end(ap);
	if (n < 0 || n >= (int)sizeof(line))
		qsim_die("request too long");
	qsim_ensure(s);
	/* MSG_NOSIGNAL: a dead peer as a return value, not as a SIGPIPE. */
	for (p = line; n; p += w, n -= w) {
		w = send(s->qsim, p, n, MSG_NOSIGNAL);
		if (w < 0 && errno == EINTR) {
			w = 0;
		} else if (w < 0) {
			qsim_drop(s, "went away mid-request");
			return -1;
		}
	}
	return 0;
}

/* What the line says is the caller's business. */
static int qsim_reply(struct qpx_sim *s, char *buf, size_t n)
{
	size_t len = 0;
	ssize_t r;

	if (s->qsim < 0)
		return -1;
	for (;;) {
		r = read(s->qsim, buf + len, 1);
		if (r < 0 && errno == EINTR)
			continue;
		if (r < 0) {
			qsim_drop(s, "stopped answering");
			return -1;
		}
		if (!r) {
			qsim_drop(s, "closed the connection");
			return -1;
		}
		if (buf[len] == '\n')
			break;
		if (++len == n - 1)
			qsim_die("answered with an over-long line");
	}
	buf[len] = 0;
	return 0;
}

/*
 * The tick as absolute nanoseconds, rounded; split so the product never
 * overflows. Deltas of these telescope, so rounding cannot drift.
 */
static uint64_t tick_ns(const struct qpx_sim *s, uint64_t tick)
{
	return tick / s->tick_hz * 1000000000ull +
	       (tick % s->tick_hz * 1000000000ull + s->tick_hz / 2) / s->tick_hz;
}

/*
 * Once before the first operation of a tick: the model's clock moves to
 * now. A smaller now is a restarted timebase, which re-anchors at zero.
 */
static void qsim_stamp(struct qpx_sim *s)
{
	uint64_t ns;
	int ret;

	if (!s->tick_hz)
		return;
	qsim_ensure(s);
	ns = tick_ns(s, s->now);
	if (ns < s->ns_sent)
		s->ns_sent = 0;
	if (ns == s->ns_sent)
		return;
	ret = qsim_send(s, "dt %" PRIu64 "\n", ns - s->ns_sent);
	if (!ret)
		s->ns_sent = ns;
}

/* Its own buffer: the caller's holds the model name from the hello. */
static void qsim_reset(struct qpx_sim *s)
{
	char buf[QSIM_LINE_MAX];
	int ret;

	ret = qsim_send(s, "reset\n");
	if (ret)
		return;
	ret = qsim_reply(s, buf, sizeof(buf));
	if (ret)
		return;
	if (strncmp(buf, "ok", 2))
		qsim_die(buf);
}

static void qsim_seed(struct qpx_sim *s, unsigned int seed)
{
	char buf[QSIM_LINE_MAX];
	int ret;

	ret = qsim_send(s, "seed %u\n", seed);
	if (ret)
		return;
	ret = qsim_reply(s, buf, sizeof(buf));
	if (ret)
		return;
	if (strncmp(buf, "ok", 2))
		qsim_die(buf);
}

/* A lost gate is simply lost; a measurement has to come back with something. */
static int qsim_measure(struct qpx_sim *s, int q)
{
	char buf[QSIM_LINE_MAX];
	int bit, ret;

	for (;;) {
		ret = qsim_send(s, "measure %s\n", qpx_qubit_name[q]);
		if (ret)
			continue;
		ret = qsim_reply(s, buf, sizeof(buf));
		if (ret)
			continue;
		if (sscanf(buf, "bit %d", &bit) != 1)
			qsim_die(buf);
		return bit;
	}
}

static int qsim_connect(struct qpx_sim *s)
{
	struct timeval tv = { .tv_sec = QSIM_REPLY_TIMEOUT_S };
	char host[QPX_TEXT_MAX], buf[QSIM_LINE_MAX];
	const char *url = s->url, *path;
	char what[QPX_TEXT_MAX], *impl, *sysname;
	struct addrinfo hints, *res;
	struct sockaddr_un a;
	int fd, ret;
	char *port;

	if (!strncmp(url, "unix:", 5)) {
		path = url + 5;
		if (strlen(path) >= sizeof(a.sun_path))
			return -1;
		memset(&a, 0, sizeof(a));
		a.sun_family = AF_UNIX;
		memcpy(a.sun_path, path, strlen(path) + 1);
		fd = socket(AF_UNIX, SOCK_STREAM, 0);
		if (fd < 0)
			return -1;
		ret = connect(fd, (struct sockaddr *)&a, sizeof(a));
		if (ret < 0) {
			close(fd);
			return -1;
		}
	} else if (!strncmp(url, "tcp:", 4)) {
		snprintf(host, sizeof(host), "%s", url + 4);
		port = strrchr(host, ':');
		if (!port)
			return -1;
		*port++ = 0;
		memset(&hints, 0, sizeof(hints));
		hints.ai_family = AF_UNSPEC;
		hints.ai_socktype = SOCK_STREAM;
		ret = getaddrinfo(host, port, &hints, &res);
		if (ret)
			return -1;
		fd = socket(res->ai_family, res->ai_socktype, 0);
		if (fd >= 0) {
			ret = connect(fd, res->ai_addr, res->ai_addrlen);
			if (ret < 0) {
				close(fd);
				fd = -1;
			}
		}
		freeaddrinfo(res);
		if (fd < 0)
			return -1;
	} else {
		return -1;
	}

	setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
	s->qsim = fd;
	ret = qsim_send(s, "hello\n");
	if (ret)
		return -1;
	ret = qsim_reply(s, buf, sizeof(buf));
	if (ret)
		return -1;
	/* `err busy` from a service on its last client: come back later. */
	if (strncmp(buf, "ok", 2)) {
		qsim_drop(s, buf);
		return -1;
	}
	impl = strtok(buf + 2, " ");
	sysname = strtok(NULL, " ");
	if (!impl || !sysname) {
		qsim_drop(s, "greeted without naming its system");
		return -1;
	}
	if (strcmp(sysname, QPX_LAYOUT_NAME)) {
		snprintf(what, sizeof(what), "is on system %s, this one is %s",
			 sysname, QPX_LAYOUT_NAME);
		qsim_die(what);
	}
	/* The register is the machine's, so a load never disturbs it. */
	qsim_seed(s, s->seed);
	qsim_reset(s);
	/* reset zeroed the model's clock with the register. */
	s->ns_sent = 0;
	qpx_print("model on %s: %s, system %s, %d qubits\n", url, impl, sysname,
		  QPX_LAYOUT_QUBITS);
	return 0;
}

/* Axis phi = profile phase + frame: R_phi(t) = Rz(phi) Rx(t) Rz(-phi). */
static void twin_xy(struct qpx_sim *s, int q, const struct qgate *g,
		    uint32_t frame)
{
	double phi;

	phi = radians((uint16_t)(frame + g->axis));
	qsim_send(s, "rz %s %a\n", qpx_qubit_name[q], -phi);
	qsim_send(s, "rx %s %a\n", qpx_qubit_name[q], g->theta);
	qsim_send(s, "rz %s %a\n", qpx_qubit_name[q], phi);
}

/*
 * The channel says which qubits, the profile says which gate; a spare or
 * unmodelled channel fires without reaching the register.
 */
static void twin_fire(struct qpx_sim *s, struct qpx_unit *u, int c,
		      uint32_t prof, uint32_t frame)
{
	struct chan_prof *cp = &u->ptab[c];
	struct chan_map *m = &u->cmap[c];
	struct qgate *g;

	if (!cp->gate || prof >= cp->count)
		return;
	qsim_stamp(s);
	g = &cp->gate[prof];
	switch (g->op) {
	case G_XY:
		twin_xy(s, m->q, g, frame);
		break;
	case G_CZ:
		qsim_send(s, "cz %s %s\n", qpx_qubit_name[m->q],
			  qpx_qubit_name[m->q2]);
		break;
	case G_NONE:
		break;
	}
}

/* Which unit drives a qubit, from the layout the channel map came out of. */
static int unit_of(struct qpx *q, int qubit)
{
	struct qpx_unit *u;
	int i, c;

	for_each_unit(q, i, u) {
		if (!u->cmap)
			continue;
		for (c = 0; c < u->n_channels; c++)
			if (u->cmap[c].role == R_XY && u->cmap[c].q == qubit)
				return i;
	}
	return -1;
}

static unsigned int faults_free(struct list_head *head)
{
	struct fault *e, *n;
	unsigned int k = 0;

	list_for_each_entry_safe(e, n, head, link) {
		list_del(&e->link);
		free(e);
		k++;
	}
	return k;
}

/* A resolved copy of a spec into the live list, sorted and stable. */
static void live_add(struct qpx_sim *s, const struct fault *spec,
		     uint64_t tick)
{
	struct list_head *at;
	struct fault *e, *o;

	e = malloc(sizeof(*e));
	if (!e) {
		qpx_err("inject: no memory, a fault goes unarmed\n");
		return;
	}
	*e = *spec;
	e->tick = tick;
	at = &s->fault.live;
	list_for_each_entry(o, &s->fault.live, link) {
		if (o->tick > tick)
			break;
		at = &o->link;
	}
	list_add(&e->link, at);
}

/* The live list from the absolute specs; mid-run changes wait for a restart. */
static void inject_rebuild(struct qpx_sim *s)
{
	struct fault *e;

	faults_free(&s->fault.live);
	s->fault.round.done = 0;
	list_for_each_entry(e, &s->fault.spec, link)
		live_add(s, e, e->tick);
}

/* Fires the faults due at this tick; the specs stay armed across every T=0. */
static void inject_due(struct qpx_sim *s, uint64_t tick)
{
	const char *letter;
	struct fault *e;

	/*
	 * The hub said T=0, but the pad takes edges to zero the counters;
	 * rebuilding before the restart is visible would burn the fresh
	 * live list at the old tick.
	 */
	if (s->fault.rearm && tick < s->fault.seen) {
		inject_rebuild(s);
		s->fault.rearm = 0;
	}
	s->fault.seen = tick;

	while (!list_empty(&s->fault.live)) {
		e = list_first_entry(&s->fault.live, struct fault, link);
		if (e->tick > tick)
			break;
		list_del(&e->link);
		if (e->round)
			letter = QSIM_FAULT_DEC;
		else
			letter = QSIM_FAULT_ABS;
		qpx_print("inject %s%u: %c on %s at tick %" PRIu64 "\n",
			  letter, e->id, e->pauli, qpx_qubit_name[e->qubit],
			  tick);
		qsim_stamp(s);
		qsim_ensure(s);
		if (e->pauli == 'X' || e->pauli == 'Y')
			qsim_send(s, "rx %s %a\n", qpx_qubit_name[e->qubit],
				  M_PI);
		if (e->pauli == 'Y' || e->pauli == 'Z')
			qsim_send(s, "rz %s %a\n", qpx_qubit_name[e->qubit],
				  M_PI);
		free(e);
	}
}

void qpx_sim_t0(struct qpx *q)
{
	struct qpx_unit *u;
	int i;

	q->sim.fault.rearm = 1;
	/* The timebase restarts; the old occupation would lie ahead of it. */
	for_each_unit(q, i, u) {
		if (!u->busy)
			continue;
		memset(u->busy_until, 0,
		       u->n_channels * sizeof(*u->busy_until));
		*u->busy = 0;
	}
}

/* At a shot's first parity, from qec: unfired decoder faults are dropped. */
void qpx_sim_shot(struct qpx *q)
{
	struct qpx_sim *s = &q->sim;
	struct fault *e, *n;

	s->fault.round.done = 0;
	list_for_each_entry_safe(e, n, &s->fault.live, link) {
		if (!e->round)
			continue;
		qpx_print("inject " QSIM_FAULT_DEC_FMT ": outlived its shot, not fired\n",
			  e->id);
		list_del(&e->link);
		free(e);
	}
}

/* From qec as a round's handshake completes; decoder faults count from here. */
void qpx_sim_round(struct qpx *q)
{
	struct qpx_sim *s = &q->sim;
	struct fault *e;

	s->fault.round.done++;
	s->fault.round.anchor = s->fault.seen;
	list_for_each_entry(e, &s->fault.dec, link)
		if (e->round == s->fault.round.done ||
		    e->round == QSIM_FAULT_EVERY)
			live_add(s, e, s->fault.round.anchor + e->tick);
}

/* The mask indexes the capture channel, not the comb that probed it. */
static uint32_t twin_sample(struct qpx_sim *s, struct qpx_unit *u, int ch,
			    uint32_t mask)
{
	struct chan_map *m = &u->cmap[ch];
	uint32_t bits = 0;
	int d, q;

	qsim_stamp(s);
	for (d = 0; d < QPX_MAX_TONES; d++) {
		q = m->tone_q[d];
		if (!(mask & (1u << d)) || q < 0)
			continue;
		bits |= (uint32_t)qsim_measure(s, q) << d;
	}
	return bits;
}

/* One PROFILES section into the unit's table, replacing what was there. */
static void install_profiles(struct qpx_unit *u,
			     uint32_t uid, const uint8_t *body, uint32_t n)
{
	uint32_t p, end, nchan = 0, ch, size;
	enum qab_profile_type pt;
	size_t stride;

	profiles_free(u);
	captures_reset(u);
	if (n < 4)
		return;
	/* total_size, held to the section bound the reader checked. */
	end = rd32(body);
	if (end > n - 4)
		end = n - 4;
	end += 4;
	for (p = 4; end - p >= 12; p += 12 + size) {
		ch = rd32(body + p);
		pt = rd32(body + p + 4);
		size = rd32(body + p + 8);
		stride = prof_stride(pt);

		if (size > end - p - 12)
			break;
		if (ch >= (uint32_t)u->n_channels || !size || !stride)
			continue;
		if (u->ptab[ch].rec) {
			qpx_print("  ch %u: a second block in the same section, ignored\n",
				  ch);
			continue;
		}
		u->ptab[ch].rec = malloc(size);
		u->ptab[ch].gate = calloc(size / stride,
					  sizeof(*u->ptab[ch].gate));
		if (!u->ptab[ch].rec || !u->ptab[ch].gate)
			continue;
		memcpy(u->ptab[ch].rec, body + p + 12, size);
		u->ptab[ch].type = pt;
		u->ptab[ch].count = size / stride;
		nchan++;
		qpx_print("  ch %u: %s, %u profile(s), %u bytes\n",
			  ch, prof_type_name(pt), u->ptab[ch].count, size);
	}
	qpx_print("unit %u: profiles loaded on %u channel(s)\n", uid, nchan);
}

/* One PROFILE_NOTES section against the layout, counted into the tallies. */
static void install_notes(struct qpx_unit *u,
			  const uint8_t *body, uint32_t n,
			  uint32_t *notes, uint32_t *wrong, uint32_t *dark)
{
	uint32_t p, ch, prof, len, cnt, e;
	char note[QPX_TEXT_MAX];
	int ret;

	if (n < 4)
		return;
	cnt = rd32(body);
	p = 4;
	for (e = 0; e < cnt && p + 12 <= n; e++) {
		ch = rd32(body + p);
		prof = rd32(body + p + 4);
		len = rd32(body + p + 8);

		if (len > n - p - 12)
			break;
		(*notes)++;
		if (ch >= (uint32_t)u->n_channels || len >= sizeof(note)) {
			qpx_print("  ch %u prof %u: unusable note entry (%u bytes)\n",
				  ch, prof, len);
			(*wrong)++;
		} else {
			memcpy(note, body + p + 12, len);
			note[len] = 0;
			ret = install_note(u, ch, prof, note);
			switch (ret) {
			case N_WRONG:
				(*wrong)++;
				break;
			case N_UNMODELLED:
				(*dark)++;
				break;
			}
		}
		p = (p + 12 + len + 3) & ~3u;
	}
}

/* A forwarded unit image into its unit's tables. */
static void install_unit(struct qpx *q, const struct qab_view *v)
{
	uint32_t at, type, size, notes = 0, wrong = 0, dark = 0;
	struct qpx_unit *u;
	const uint8_t *body;
	char tail[32] = "";

	u = qpx_unit(q, (int)v->unit);
	if (!u || !u->ptab) {
		qpx_print("dropped a QAB for unit %u: no board on that segment\n",
			  v->unit);
		return;
	}
	if (!qab_machine_is(v, QAB_MACHINE)) {
		qpx_print("dropped a QAB for unit %u: machine %s is not %s\n",
			  v->unit, v->machine, QAB_MACHINE);
		return;
	}
	qpx_print("unit %u: loading a forwarded QAB (%u bytes)\n",
		  v->unit, v->len);

	at = 0;
	while (qab_section(v, &at, &type, &body, &size))
		if (type == QAB_SEC_PROFILES)
			install_profiles(u, v->unit, body, size);

	at = 0;
	while (qab_section(v, &at, &type, &body, &size))
		if (type == QAB_SEC_WAVEFORMS)
			install_waveforms(u, body, size);

	/* The notes follow their PROFILES in the image. */
	at = 0;
	while (qab_section(v, &at, &type, &body, &size))
		if (type == QAB_SEC_PROFILE_NOTES)
			install_notes(u, body, size, &notes, &wrong, &dark);

	install_spans(q, u);

	if (dark)
		snprintf(tail, sizeof(tail), ", %u not modelled", dark);
	qpx_print("unit %u: %u of %u notes mapped%s\n", v->unit,
		  notes - wrong - dark, notes, tail);

	/* A partly placed image answers with a state that looks like an answer. */
	if (wrong) {
		qpx_err("unit %u: %u note(s) do not belong to this machine; "
			"the model would answer about a different one\n",
			v->unit, wrong);
		exit(1);
	}
}

/* A DECODER chunk: u32 segment, the model, then the map, which is passed on. */
static int install_decoder(struct qpx *q, const uint8_t *body, uint32_t n)
{
	uint32_t at, segment, klen, tlen;
	char model[32];

	if (n < 12)
		goto truncated;
	segment = rd32(body);
	klen = rd32(body + 4);
	at = 8 + ((klen + 3) & ~3u);
	if (klen >= sizeof(model) || at + 4 > n)
		goto truncated;
	memcpy(model, body + 8, klen);
	model[klen] = 0;

	tlen = rd32(body + at);
	at += 4;
	if (tlen > n - at)
		goto truncated;

	return qpx_decoder_load(q, (int)segment, model,
				(const char *)body + at, tlen);

truncated:
	qpx_err("a DECODER chunk of %u bytes does not hold a map\n", n);
	return RC_INVARG;
}

/* A system image installs the units the mask names, a unit image its own. */
static int install_qab(struct qpx *q, const uint8_t *img, size_t n,
		       const unsigned long *mask)
{
	uint32_t at = 0, type, size;
	struct qab_view v, u;
	const uint8_t *body;
	int ret = RC_OK;
	int err;

	err = qab_open(&v, img, n);
	if (err) {
		qpx_print("dropped a forwarded datagram: not a QAB\n");
		return RC_INVARG;
	}
	if (!qab_is_container(&v)) {
		install_unit(q, &v);
		return RC_OK;
	}

	/* A stale decoder map would keep driving the injector's shot clock. */
	qpx_decoder_forget(q);

	while (qab_unit(&v, &at, &u))
		if (qpx_unit(q, (int)u.unit) && test_bit(u.unit, mask))
			install_unit(q, &u);

	/* A decoder is on the mirror, not a board, so no mask bit covers it. */
	at = 0;
	while (qab_section(&v, &at, &type, &body, &size)) {
		if (type != QAB_SYS_DECODER)
			continue;
		err = install_decoder(q, body, size);
		if (err != RC_OK)
			ret = RC_ERROR;
	}
	return ret;
}

void qpx_sim_op_seed(struct qcp_req *r)
{
	struct qpx *q = r->ctx;
	struct qpx_sim *s = &q->sim;
	unsigned int seed;

	if (sscanf(r->argv[1], "%u", &seed) != 1) {
		qcp_err(r, "EINVAL", "%s is not a seed", r->argv[1]);
		return;
	}
	qsim_ensure(s);
	qsim_seed(s, seed);
	qsim_reset(s);
	qpx_print("reseeded %u, register cleared\n", seed);
	qcp_ok(r, NULL);
}

/* "@<round>[+<off>]" or "@*[+<off>]"; rounds count from 1. */
static int parse_at(const char *t, unsigned int *round, uint64_t *off)
{
	unsigned long v;
	char *end;

	t++;
	if (*t == '*') {
		*round = QSIM_FAULT_EVERY;
		end = (char *)t + 1;
	} else {
		if (*t < '0' || *t > '9')
			return -1;
		v = strtoul(t, &end, 10);
		if (!v || v >= QSIM_FAULT_EVERY)
			return -1;
		*round = (unsigned int)v;
	}
	*off = 0;
	if (!*end)
		return 0;
	if (end[0] != '+' || end[1] < '0' || end[1] > '9')
		return -1;
	*off = strtoull(end + 1, &end, 10);
	if (*end)
		return -1;
	return 0;
}

/* The spot a decoder fault names, the way add spelled it. */
static const char *at_text(const struct fault *e, char *buf, size_t n)
{
	size_t at;

	if (e->round == QSIM_FAULT_EVERY)
		at = (size_t)snprintf(buf, n, "@*");
	else
		at = (size_t)snprintf(buf, n, "@%u", e->round);
	if (e->tick)
		snprintf(buf + at, n - at, "+%" PRIu64, e->tick);
	return buf;
}

/* Answers with the id the fault got, so remove can name it later. */
static void inject_add(struct qcp_req *r)
{
	struct qpx *q = r->ctx;
	struct qpx_sim *s = &q->sim;
	char spot[QSIM_FAULT_LINE];
	struct list_head *at;
	unsigned int round = 0;
	struct fault *e, *o;
	unsigned int qubit;
	uint64_t tick;
	int unit, ret;
	char pauli;

	if (r->argc != 5) {
		qcp_err(r, "EINVAL",
			"inject add <tick>|@<round>[+<off>] <qubit> <X|Y|Z>");
		return;
	}
	if (r->argv[2][0] == '@') {
		ret = parse_at(r->argv[2], &round, &tick);
		if (ret) {
			qcp_err(r, "EINVAL",
				"%s is not @<round>[+<off>] or @*[+<off>], rounds counting from 1",
				r->argv[2]);
			return;
		}
	} else {
		ret = sscanf(r->argv[2], "%" SCNu64, &tick);
		if (ret != 1) {
			qcp_err(r, "EINVAL", "%s is not a tick", r->argv[2]);
			return;
		}
	}
	ret = sscanf(r->argv[3], "%u", &qubit);
	if (ret != 1) {
		qcp_err(r, "EINVAL", "%s is not a qubit", r->argv[3]);
		return;
	}
	pauli = r->argv[4][0];
	if (pauli != 'X' && pauli != 'Y' && pauli != 'Z') {
		qcp_err(r, "EINVAL", "%s is not X, Y or Z", r->argv[4]);
		return;
	}
	unit = unit_of(q, (int)qubit);
	if (unit < 0) {
		qcp_err(r, "EINVAL", "no unit drives q%u", qubit);
		return;
	}
	if (s->fault.count >= QSIM_FAULTS_MAX) {
		qcp_err(r, "ENOSPC", "%u faults armed already", s->fault.count);
		return;
	}
	e = calloc(1, sizeof(*e));
	if (!e) {
		qcp_err(r, "ENOMEM", "no room for another fault");
		return;
	}
	e->tick = tick;
	e->round = round;
	if (round)
		e->id = s->fault.dids++;
	else
		e->id = s->fault.ids++;
	e->qubit = (uint16_t)qubit;
	e->pauli = (uint8_t)pauli;
	s->fault.count++;

	if (round) {
		/* Round, then offset; @* sorts last by its value. */
		at = &s->fault.dec;
		list_for_each_entry(o, &s->fault.dec, link) {
			if (o->round > e->round ||
			    (o->round == e->round && o->tick > e->tick))
				break;
			at = &o->link;
		}
		list_add(&e->link, at);
		qpx_print("inject " QSIM_FAULT_DEC_FMT ": %c on %s (q%u, u%d) armed for %s\n",
			  e->id, e->pauli,
			  qpx_qubit_name[e->qubit], e->qubit, unit,
			  at_text(e, spot, sizeof(spot)));
		qcp_ok(r, QSIM_FAULT_DEC_FMT, e->id);
		return;
	}

	/* Sorted and stable: equal ticks fire in the order they were armed. */
	at = &s->fault.spec;
	list_for_each_entry(o, &s->fault.spec, link) {
		if (o->tick > e->tick)
			break;
		at = &o->link;
	}
	list_add(&e->link, at);

	qpx_print("inject " QSIM_FAULT_ABS_FMT ": %c on %s (q%u, u%d) armed for tick %" PRIu64 "\n",
		  e->id, e->pauli,
		  qpx_qubit_name[e->qubit], e->qubit, unit, e->tick);
	qcp_ok(r, QSIM_FAULT_ABS_FMT, e->id);
}

static void inject_list(struct qcp_req *r)
{
	char text[QSIM_FAULTS_MAX * QSIM_FAULT_LINE];
	char spot[QSIM_FAULT_LINE];
	struct qpx *q = r->ctx;
	struct qpx_sim *s = &q->sim;
	struct fault *e;
	size_t at = 0;

	list_for_each_entry(e, &s->fault.spec, link) {
		if (at >= sizeof(text))
			break;
		at += snprintf(text + at, sizeof(text) - at,
			       QSIM_FAULT_ABS_FMT " %" PRIu64 " %s %c\n",
			       e->id, e->tick, qpx_qubit_name[e->qubit],
			       e->pauli);
	}
	list_for_each_entry(e, &s->fault.dec, link) {
		if (at >= sizeof(text))
			break;
		at += snprintf(text + at, sizeof(text) - at,
			       QSIM_FAULT_DEC_FMT " %s %s %c\n", e->id,
			       at_text(e, spot, sizeof(spot)),
			       qpx_qubit_name[e->qubit], e->pauli);
	}
	if (at >= sizeof(text))
		at = sizeof(text) - 1;
	qcp_ok_body(r, text, at, "%zu", at);
}

/* One fault by id, one list by its letter, everything with nothing. */
static void inject_remove(struct qcp_req *r)
{
	struct qpx *q = r->ctx;
	struct qpx_sim *s = &q->sim;
	struct list_head *head;
	const char *arg, *letter;
	struct fault *e;
	unsigned int id;
	int ret;

	if (r->argc == 2) {
		faults_free(&s->fault.spec);
		faults_free(&s->fault.dec);
		s->fault.count = 0;
		qpx_print("inject: disarmed\n");
		qcp_ok(r, NULL);
		return;
	}
	if (r->argc != 3) {
		qcp_err(r, "EINVAL", "inject remove [id|list]");
		return;
	}
	arg = r->argv[2];
	if (!strncmp(arg, QSIM_FAULT_ABS, strlen(QSIM_FAULT_ABS))) {
		head = &s->fault.spec;
		letter = QSIM_FAULT_ABS;
	} else if (!strncmp(arg, QSIM_FAULT_DEC, strlen(QSIM_FAULT_DEC))) {
		head = &s->fault.dec;
		letter = QSIM_FAULT_DEC;
	} else {
		qcp_err(r, "EINVAL", "%s is not a fault id", arg);
		return;
	}
	arg += strlen(letter);
	if (!*arg) {
		s->fault.count -= faults_free(head);
		qpx_print("inject: every %s fault disarmed\n", letter);
		qcp_ok(r, NULL);
		return;
	}
	ret = sscanf(arg, "%u", &id);
	if (ret != 1) {
		qcp_err(r, "EINVAL", "%s is not a fault id", r->argv[2]);
		return;
	}
	list_for_each_entry(e, head, link) {
		if (e->id != id)
			continue;
		list_del(&e->link);
		free(e);
		s->fault.count--;
		qpx_print("inject %s%u: disarmed\n", letter, id);
		qcp_ok(r, NULL);
		return;
	}
	qcp_err(r, "ENOENT", "no fault %s%u", letter, id);
}

void qpx_sim_op_inject(struct qcp_req *r)
{
	const char *sub;

	if (r->argc < 2) {
		qcp_err(r, "EINVAL", "inject add|list|remove");
		return;
	}
	sub = r->argv[1];
	if (!strcmp(sub, "add"))
		inject_add(r);
	else if (!strcmp(sub, "list"))
		inject_list(r);
	else if (!strcmp(sub, "remove"))
		inject_remove(r);
	else
		qcp_err(r, "EINVAL", "inject add|list|remove");
}

/* "load <bytes> [i,j,...]": the container and the units loaded, default all. */
void qpx_sim_op_load(struct qcp_req *r)
{
	struct qpx *q = r->ctx;
	DECLARE_BITMAP(mask, QPX_UNIT_MASK_BITS);
	const char *t;
	unsigned int id;
	int n, ret;

	if (r->argc > 3) {
		qcp_err(r, "EINVAL", "load <bytes> [units]");
		return;
	}
	bitmap_fill(mask, QPX_UNIT_MASK_BITS);
	if (r->argc == 3) {
		bitmap_zero(mask, QPX_UNIT_MASK_BITS);
		for (t = r->argv[2]; *t; t += n) {
			ret = sscanf(t, "%u%n", &id, &n);
			if (ret != 1) {
				qcp_err(r, "EINVAL", "%s is not a unit list",
					r->argv[2]);
				return;
			}
			if (id >= (unsigned int)q->segments ||
			    !qpx_unit(q, (int)id)) {
				qcp_err(r, "EINVAL", "no unit %u in this system",
					id);
				return;
			}
			set_bit(id, mask);
			if (t[n] == ',')
				n++;
		}
	}
	ret = install_qab(q, r->body, r->body_len, mask);
	if (ret != RC_OK) {
		qcp_err(r, "EINVAL", "the container was not installed");
		return;
	}
	qcp_ok(r, NULL);
}

/* The profile's values for the fire line, or "" if the channel has none. */
static void profile_text(const struct chan_prof *cp, uint32_t prof,
			 char *buf, size_t n)
{
	const struct qab_ro_o_profile *ro;
	const struct qab_flux_profile *fl;
	const struct qab_xy_profile *xy;
	const uint8_t *r;

	buf[0] = 0;
	if (!cp->rec || prof >= cp->count)
		return;
	r = cp->rec + prof * prof_stride(cp->type);
	switch (cp->type) {
	case QAB_PT_XY:
		xy = (const struct qab_xy_profile *)r;
		snprintf(buf, n, "  wave=%u amp=%g freq=%g phase=%g",
			 xy->wave_id, xy->amplitude, xy->frequency,
			 degrees(xy->phase));
		break;
	case QAB_PT_FLUX:
		fl = (const struct qab_flux_profile *)r;
		snprintf(buf, n, "  wave=%u amp=%g dur=%g swap=%g cphase=%g",
			 fl->wave_id, fl->amplitude, fl->duration,
			 degrees(fl->swap), degrees(fl->cphase));
		break;
	case QAB_PT_RO_O:
		ro = (const struct qab_ro_o_profile *)r;
		snprintf(buf, n, "  freq=%g gain=%g", ro->frequency, ro->gain);
		break;
	}
}

/* A tone's prof is its mask, so a feedline's span is the channel's. */
static uint64_t fire_span(const struct qpx_sim *s, const struct qpx_unit *u,
			  int c, uint32_t prof)
{
	const struct chan_prof *cp = &u->ptab[c];

	if (u->cmap[c].role == R_RO_O)
		return s->ro_span;
	if (!cp->span || prof >= cp->count)
		return 0;
	return cp->span[prof];
}

int qpx_sim_tick(struct qpx *q)
{
	struct qpx_sim *s = &q->sim;
	uint64_t tick, span;
	char what[QPX_TEXT_MAX];
	struct qpx_unit *u;
	int i, c, k, ret;
	uint32_t busy;

	if (!s->mapped) {
		ret = qpx_map(q);
		if (ret != RC_OK)
			return ret;
	}

	u = NULL;
	for (i = 0; i < q->segments && !u; i++)
		u = qpx_unit(q, i);
	if (!u)
		return RC_OK;

	/* All units restart on the same T=0: the first one's count is everyone's. */
	tick = unit_tick(u);
	s->now = tick;
	inject_due(s, tick);

	for_each_unit(q, i, u) {
		if (!u->valid)
			continue;
		if (unit_tick(u) != tick) {
			qpx_err("unit %d is at tick %" PRIu64 " and the first unit at %" PRIu64 ": the system has lost its timebase\n",
				i, unit_tick(u), tick);
			exit(1);
		}

		/* The edge ending this tick latches the pad against its fires. */
		busy = 0;
		for (c = 0; c < u->n_channels; c++)
			if (tick < u->busy_until[c])
				busy |= 1u << c;
		*u->busy = busy;

		for (c = 0; c < u->n_channels; c++)
			if (*u->valid & (1u << c)) {
				profile_text(&u->ptab[c], *u->prof[c],
					     what, sizeof(what));
				qpx_print("tick=%" PRIu64 " unit=%d ch=%d %s prof=%u frame=%u%s\n",
					  tick, i, c, slot_name(u->slot[c]),
					  *u->prof[c], *u->frame[c], what);
				twin_fire(s, u, c, *u->prof[c], *u->frame[c]);
				span = fire_span(s, u, c, *u->prof[c]);
				if (span)
					u->busy_until[c] = tick + span;
			}

		for (k = 0; k < u->n_ro; k++) {
			/* A fire on a capture channel is its arm. */
			if (*u->valid & (1u << u->ro_ch[k])) {
				*u->ro_valid[k] = 0;
				u->ready_at[k] = (int64_t)tick + s->d_ro;
				u->pending[k] = twin_sample(s, u, u->ro_ch[k],
							    *u->prof[u->ro_ch[k]]);
			}
			if (u->ready_at[k] >= 0 && (int64_t)tick >= u->ready_at[k]) {
				*u->result[k] = u->pending[k];
				*u->ro_valid[k] = ~0u;
				u->ready_at[k] = -1;
			}
		}
	}
	return RC_OK;
}

