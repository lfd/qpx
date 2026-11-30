/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * One Bloch sphere per qubit, pinned to the foot of the terminal while the
 * log scrolls above. A qubit of an entangled register is mixed, so its vector
 * sits inside the sphere: every qubit of a GHZ state reads (0,0,0). The
 * colour carries what the geometry then cannot - the tip and the meter run
 * from green to magenta as |r| collapses.
 *
 * ANSI only, the sphere drawn in braille. A scroll region holds the log, the
 * panel below it is redrawn in place.
 */

#include <math.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/ioctl.h>

#include "qpx_common.h"
#include "qsim.h"
#include "view.h"

#define TERMS_MAX	4096	/* past this the maths costs more than the picture is worth */
#define LOG_MIN		6

#define TERM_ROWS	24	/* until TIOCGWINSZ answers */
#define TERM_COLS	80

#define DOT_COLS	2	/* a braille cell is 2x4 dots */
#define DOT_ROWS	4

#define CIRCLE_H(r)	(2 * (r) + 1)
#define CIRCLE_W(r)	(4 * (r) + 1)
#define BLOCK_H(r)	(CIRCLE_H(r) + 4)	/* label, circle, XY, Zr, meter */
#define BLOCK_W(r)	(CIRCLE_W(r) + 2)

#define DOTS_H		(CIRCLE_H(QSIM_RADIUS_MAX) * DOT_ROWS)
#define DOTS_W		(CIRCLE_W(QSIM_RADIUS_MAX) * DOT_COLS)

#define ELLIPSE_STEPS	360
#define SPHERE_PAD	2	/* dots between the circle and the cell edge */
#define EQUATOR_RY	0.28	/* the equator seen from just above */
#define MIXED_BELOW	0.05	/* below this |r| there is no vector to draw */

/* X is foreshortened on both screen axes, so the circle reads as a sphere. */
#define PROJ_X_SX	(-0.55)
#define PROJ_X_SY	0.32

#define METER_W(r)	(2 * (r))
#define METER_READ	5	/* " 0.00" beside it */

#define LINE_METER_COL	24	/* the one-line fallback: prefix width, */
#define LINE_METER_W	10	/* then the meter, then the reading */

#define BRAILLE		0x2800
#define GLYPH_TIP	0x25CF		/* filled circle */
#define GLYPH_MIXED	0x25CC		/* dotted circle */
#define GLYPH_BAR	0x2501		/* heavy horizontal */
#define GLYPH_GAP	0x2500		/* light horizontal */

#define STR_(x)		#x
#define STR(x)		STR_(x)

#define CSI		"\033["
#define SGR(a)		CSI a "m"
#define SGR_RESET	SGR("0")
#define FG(n)		SGR("38;5;" #n)		/* 256-colour foreground */
#define FG_BOLD(n)	SGR("1;38;5;" #n)

#define CUR_SAVE	"\0337"
#define CUR_RESTORE	"\0338"
#define CUR_ROW(r)	CSI STR(r) ";1H"
#define CUR_ROW_FMT	CSI "%d;1H"
#define ERASE_LINE	CSI "2K"
#define ERASE_BELOW	CSI "J"
#define SCROLL_ALL	CSI "r"
#define SCROLL_FMT	CSI "1;%dr"

#define ROW_LAST	999	/* past any terminal; the cursor clamps */

/* Worst case per cell: one colour switch and one glyph, plus a tail. */
#define CELL_BYTES	24
#define LINE_TAIL	32

#define TEXT_MAX	80	/* scratch for a label or a reading */

struct term {
	unsigned long long basis;
	double re;
	double im;
};

struct cell {
	unsigned int cp;
	const char *colour;
};

static const char *c_wire = FG(238);
static const char *c_equator = FG(236);
static const char *c_vector = FG(45);
static const char *c_label = FG_BOLD(252);
static const char *c_key = FG(242);
static const char *c_value = FG(250);

/* |r| from pure to maximally mixed. */
static const struct {
	double from;
	const char *colour;
} ramp[] = {
	{ 0.95, FG(48)       },
	{ 0.75, FG(50)       },
	{ 0.50, FG(220)      },
	{ 0.20, FG(208)      },
	{ 0.00, FG_BOLD(201) },
};

static int enabled, plain, radius = QSIM_RADIUS_DEFAULT;
static int rows = TERM_ROWS, cols = TERM_COLS, panel_h;
static volatile sig_atomic_t pending, resized;

static struct term *terms;
static int terms_cap;

static struct cell *canvas;
static int canvas_cells;
static int canvas_h;

static unsigned char wire[DOTS_H / DOT_ROWS * (DOTS_W / DOT_COLS)];
static unsigned char vec[sizeof(wire)];

static char *line;
static int line_cap;

static const char *purity(double len)
{
	size_t i;

	if (plain)
		return NULL;
	for (i = 0; i < ARRAY_SIZE(ramp); i++) {
		if (len >= ramp[i].from)
			return ramp[i].colour;
	}
	return ramp[ARRAY_SIZE(ramp) - 1].colour;
}

static int cmp_term(const void *a, const void *b)
{
	const struct term *x = a, *y = b;

	return x->basis < y->basis ? -1 : x->basis > y->basis;
}

static int collect(void)
{
	struct term *t;
	int n, i;

	n = model_state_terms();
	if (n > TERMS_MAX)
		return -1;
	if (n > terms_cap) {
		t = realloc(terms, n * sizeof(*t));
		if (!t)
			return -1;
		terms = t;
		terms_cap = n;
	}
	for (i = 0; i < n; i++)
		model_state_term(i, &terms[i].basis, &terms[i].re, &terms[i].im);
	qsort(terms, n, sizeof(*terms), cmp_term);
	return n;
}

static const struct term *find(int n, unsigned long long basis)
{
	int lo = 0, hi = n - 1, mid;

	while (lo <= hi) {
		mid = (lo + hi) / 2;
		if (terms[mid].basis == basis)
			return &terms[mid];
		if (terms[mid].basis < basis)
			lo = mid + 1;
		else
			hi = mid - 1;
	}
	return NULL;
}

/* One qubit's reduced state, pairing each basis state with its partner in q. */
static void bloch(int n, int q, double r[3])
{
	unsigned long long bit = 1ULL << q;
	const struct term *a, *b;
	double p;
	int i;

	r[0] = 0;
	r[1] = 0;
	r[2] = 0;
	for (i = 0; i < n; i++) {
		a = &terms[i];
		p = a->re * a->re + a->im * a->im;
		if (a->basis & bit) {
			r[2] -= p;
			continue;
		}
		r[2] += p;
		b = find(n, a->basis | bit);
		if (!b)
			continue;
		r[0] += 2 * (a->re * b->re + a->im * b->im);
		r[1] += 2 * (a->re * b->im - a->im * b->re);
	}
}

static void put(int row, int col, unsigned int cp, const char *colour)
{
	struct cell *c;

	if (row < 0 || row >= canvas_h || col < 0 || col >= cols)
		return;
	c = &canvas[row * cols + col];
	c->cp = cp;
	c->colour = colour;
}

static void put_str(int row, int col, const char *s, const char *colour)
{
	for (; *s; s++, col++)
		put(row, col, (unsigned char)*s, colour);
}

static void put_centred(int row, int cx, const char *s, const char *colour)
{
	put_str(row, cx - (int)strlen(s) / 2, s, colour);
}

static int blank(int row, int col)
{
	if (row < 0 || row >= canvas_h || col < 0 || col >= cols)
		return 0;
	return canvas[row * cols + col].cp == ' ';
}

static void put_run(int row, int col, int n, unsigned int cp,
		    const char *colour)
{
	for (; n > 0; n--, col++)
		put(row, col, cp, colour);
}

static void dot(unsigned char *layer, int dr, int dc, int y, int x)
{
	static const unsigned char bits[DOT_ROWS][DOT_COLS] = {
		{ 0x01, 0x08 }, { 0x02, 0x10 }, { 0x04, 0x20 }, { 0x40, 0x80 },
	};
	int r = y / DOT_ROWS, c = x / DOT_COLS;

	if (y < 0 || x < 0 || r >= dr || c >= dc)
		return;
	layer[r * dc + c] |= bits[y % DOT_ROWS][x % DOT_COLS];
}

static void ellipse(unsigned char *layer, int dr, int dc,
		    double cy, double cx, double ry, double rx)
{
	double a;
	int i;

	for (i = 0; i < ELLIPSE_STEPS; i++) {
		a = i * 2 * M_PI / ELLIPSE_STEPS;
		dot(layer, dr, dc, (int)lround(cy + ry * sin(a)),
		    (int)lround(cx + rx * cos(a)));
	}
}

static void ray(unsigned char *layer, int dr, int dc,
		double y0, double x0, double y1, double x1)
{
	double dy = y1 - y0, dx = x1 - x0;
	int n, i;

	n = (int)(fabs(dy) > fabs(dx) ? fabs(dy) : fabs(dx)) + 1;
	for (i = 0; i <= n; i++)
		dot(layer, dr, dc, (int)lround(y0 + dy * i / n),
		    (int)lround(x0 + dx * i / n));
}

/* Z up, Y to the right, X out of the screen towards the lower left. */
static void project(const double r[3], double *sx, double *sy)
{
	*sx = PROJ_X_SX * r[0] + r[1];
	*sy = PROJ_X_SY * r[0] - r[2];
}

static void block(int top, int left, int q, const double r[3])
{
	double len, dy, dx, rad, sx = 0, sy = 0;
	int dr, dc, cx, cy, row, col, n;
	unsigned char v, w;
	char buf[TEXT_MAX];
	const char *hot;

	dr = CIRCLE_H(radius);
	dc = CIRCLE_W(radius);
	cx = left + 1 + dc / 2;
	cy = top + 1 + radius;
	len = sqrt(r[0] * r[0] + r[1] * r[1] + r[2] * r[2]);
	hot = purity(len);
	dy = dr * DOT_ROWS / 2.0;
	dx = dc * DOT_COLS / 2.0;
	rad = (dy < dx ? dy : dx) - SPHERE_PAD;

	snprintf(buf, sizeof(buf), "q%d", q);
	put_centred(top, cx, buf, c_label);

	memset(wire, 0, (size_t)dr * dc);
	memset(vec, 0, (size_t)dr * dc);
	ellipse(wire, dr, dc, dy, dx, rad, rad);
	if (len >= MIXED_BELOW) {
		project(r, &sx, &sy);
		ray(vec, dr, dc, dy, dx, dy + sy * rad, dx + sx * rad);
	}

	for (row = 0; row < dr; row++) {
		for (col = 0; col < dc; col++) {
			v = vec[row * dc + col];
			w = wire[row * dc + col];
			if (v)
				put(top + 1 + row, left + 1 + col,
				    BRAILLE + (v | w), c_vector);
			else if (w)
				put(top + 1 + row, left + 1 + col,
				    BRAILLE + w, c_wire);
		}
	}

	/* The equator goes on last and underneath: it is scenery, not data. */
	memset(wire, 0, (size_t)dr * dc);
	ellipse(wire, dr, dc, dy, dx, rad * EQUATOR_RY, rad);
	for (row = 0; row < dr; row++) {
		for (col = 0; col < dc; col++) {
			if (wire[row * dc + col] &&
			    blank(top + 1 + row, left + 1 + col))
				put(top + 1 + row, left + 1 + col,
				    BRAILLE + wire[row * dc + col], c_equator);
		}
	}

	if (len < MIXED_BELOW)
		put(cy, cx, GLYPH_MIXED, hot);
	else
		put(cy + (int)lround(sy * rad / DOT_ROWS),
		    cx + (int)lround(sx * rad / DOT_COLS), GLYPH_TIP, hot);

	snprintf(buf, sizeof(buf), "X%+.2f Y%+.2f", r[0], r[1]);
	put_centred(top + dr + 1, cx, buf, c_value);
	put(top + dr + 1, cx - 6, 'X', c_key);
	put(top + dr + 1, cx + 1, 'Y', c_key);

	snprintf(buf, sizeof(buf), "Z%+.2f", r[2]);
	put_centred(top + dr + 2, cx, buf, c_value);
	put(top + dr + 2, cx - 3, 'Z', c_key);

	/* meter and reading as one centred group */
	n = (int)lround(len * METER_W(radius));
	col = cx - (METER_W(radius) + METER_READ) / 2;
	put_run(top + dr + 3, col, n, GLYPH_BAR, hot);
	put_run(top + dr + 3, col + n, METER_W(radius) - n, GLYPH_GAP, c_wire);
	snprintf(buf, sizeof(buf), " %.2f", len);
	put_str(top + dr + 3, col + METER_W(radius), buf, hot);
}

static void line_block(int row, int q, const double r[3])
{
	char buf[TEXT_MAX];
	const char *hot;
	double len;
	int n;

	len = sqrt(r[0] * r[0] + r[1] * r[1] + r[2] * r[2]);
	hot = purity(len);
	snprintf(buf, sizeof(buf), "q%-2d X%+.2f Y%+.2f Z%+.2f ",
		 q, r[0], r[1], r[2]);
	put_str(row, 0, buf, c_value);
	n = (int)lround(len * LINE_METER_W);
	put_run(row, LINE_METER_COL, n, GLYPH_BAR, hot);
	put_run(row, LINE_METER_COL + n, LINE_METER_W - n, GLYPH_GAP, c_wire);
	snprintf(buf, sizeof(buf), " %.2f", len);
	put_str(row, LINE_METER_COL + LINE_METER_W, buf, hot);
}

static void term_size(void)
{
	struct winsize ws;

	if (!ioctl(STDOUT_FILENO, TIOCGWINSZ, &ws) && ws.ws_row && ws.ws_col) {
		rows = ws.ws_row;
		cols = ws.ws_col;
	}
}

static void cursor_row(int row)
{
	printf(CUR_ROW_FMT, row);
}

/* The scroll region is the log; a bottom of 0 gives the screen back. */
static void scroll_rows(int bottom)
{
	if (bottom)
		printf(SCROLL_FMT, bottom);
	else
		fputs(SCROLL_ALL, stdout);
}

/* Clears from the taller panel, so a shrinking one leaves nothing behind. */
static void set_region(int h)
{
	int top = rows - (h > panel_h ? h : panel_h) + 1;

	panel_h = h;
	scroll_rows(0);
	cursor_row(top < 1 ? 1 : top);
	fputs(ERASE_BELOW, stdout);
	if (h)
		scroll_rows(rows - h);
	cursor_row(rows - h);
	fflush(stdout);
}

/* Runs from a signal handler, so the sequence goes out in one write(). */
static void restore(void)
{
	static const char seq[] = SGR_RESET SCROLL_ALL CUR_ROW(ROW_LAST) "\n";

	if (enabled && panel_h) {
		panel_h = 0;
		(void)!write(STDOUT_FILENO, seq, sizeof(seq) - 1);
	}
}

static void on_signal(int sig)
{
	if (sig == SIGWINCH) {
		resized = 1;
		pending = 1;
		return;
	}
	restore();
	signal(sig, SIG_DFL);
	raise(sig);
}

static char *encode(char *p, unsigned int cp)
{
	if (cp < 0x80) {
		*p++ = (char)cp;
	} else if (cp < 0x800) {
		*p++ = (char)(0xc0 | (cp >> 6));
		*p++ = (char)(0x80 | (cp & 0x3f));
	} else {
		*p++ = (char)(0xe0 | (cp >> 12));
		*p++ = (char)(0x80 | ((cp >> 6) & 0x3f));
		*p++ = (char)(0x80 | (cp & 0x3f));
	}
	return p;
}

static void emit(void)
{
	int top = rows - panel_h + 1, want = cols * CELL_BYTES + LINE_TAIL;
	const struct cell *row;
	const char *last;
	int r, c, end;
	char *p;

	if (want > line_cap) {
		p = realloc(line, want);
		if (!p)
			return;
		line = p;
		line_cap = want;
	}

	fputs(CUR_SAVE, stdout);
	for (r = 0; r < panel_h; r++) {
		row = &canvas[r * cols];
		last = NULL;
		p = line;
		end = cols;

		while (end > 0 && row[end - 1].cp == ' ')
			end--;
		for (c = 0; c < end; c++) {
			if (row[c].colour != last) {
				last = row[c].colour;
				p += sprintf(p, "%s", last ? last : SGR_RESET);
			}
			p = encode(p, row[c].cp);
		}
		if (!plain)
			p += sprintf(p, SGR_RESET);
		cursor_row(top + r);
		printf(ERASE_LINE "%.*s", (int)(p - line), line);
	}
	fputs(CUR_RESTORE, stdout);
	fflush(stdout);
}

static int fit(int width, int *per_row)
{
	int lanes = cols / BLOCK_W(radius), need;

	*per_row = lanes < 1 ? 1 : lanes;
	need = (width + *per_row - 1) / *per_row * BLOCK_H(radius);
	if (need <= rows - LOG_MIN)
		return need;
	/* No room for spheres: one line per qubit, as many as fit. */
	*per_row = 0;
	need = rows - LOG_MIN;
	if (need < 0)
		need = 0;
	return width < need ? width : need;
}

static void draw(void)
{
	int width, n, per_row, need, q, slot;
	struct cell *c;
	double r[3];

	width = model_state_width();
	if (resized) {
		resized = 0;
		term_size();
		if (panel_h)
			set_region(panel_h);
	}
	if (width <= 0) {
		if (panel_h)
			set_region(0);
		return;
	}

	n = collect();
	need = fit(width, &per_row);
	if (need != panel_h)
		set_region(need);

	if (need * cols > canvas_cells) {
		c = realloc(canvas, (size_t)need * cols * sizeof(*c));
		if (!c)
			return;
		canvas = c;
		canvas_cells = need * cols;
	}
	canvas_h = need;
	for (q = 0; q < need * cols; q++) {
		canvas[q].cp = ' ';
		canvas[q].colour = NULL;
	}

	if (n < 0) {
		put_str(0, 0, "[qsim] state too large to show", c_key);
		emit();
		return;
	}

	for (q = 0; q < width; q++) {
		bloch(n, q, r);
		if (per_row) {
			slot = q / per_row;
			if ((slot + 1) * BLOCK_H(radius) > need)
				break;
			block(slot * BLOCK_H(radius), q % per_row * BLOCK_W(radius),
			      q, r);
		} else {
			if (q >= need)
				break;
			line_block(q, q, r);
		}
	}
	emit();
}

void view_init(enum view_mode mode, int r)
{
	if (mode == VIEW_OFF || model_state_width() < 0)
		return;
	if (mode == VIEW_AUTO && !isatty(STDOUT_FILENO))
		return;
	if (getenv("NO_COLOR")) {
		plain = 1;
		c_wire = NULL;
		c_equator = NULL;
		c_vector = NULL;
		c_label = NULL;
		c_key = NULL;
		c_value = NULL;
	}

	radius = r;
	enabled = 1;
	term_size();
	atexit(restore);
	signal(SIGWINCH, on_signal);
	signal(SIGINT, on_signal);
	signal(SIGTERM, on_signal);
}

void view_tick(int force)
{
	static struct timespec last;
	struct timespec now;
	long ms;

	if (!enabled)
		return;
	clock_gettime(CLOCK_MONOTONIC, &now);
	ms = (now.tv_sec - last.tv_sec) * 1000 +
	     (now.tv_nsec - last.tv_nsec) / 1000000;
	if (!force && ms < QSIM_REDRAW_MS) {
		pending = 1;
		return;
	}
	last = now;
	pending = 0;
	draw();
}

int view_pending(void)
{
	return pending;
}
