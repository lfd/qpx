/* SPDX-License-Identifier: GPL-2.0-only */
/* The accelerator: the devicetree places it, qpx_ee_regs.h describes it. */

#include <errno.h>
#include <string.h>

#include <zephyr/kernel.h>
#include <zephyr/irq.h>
#include <zephyr/sys/sys_io.h>

#include <qpx_ee_regs.h>
#include <qpx_common.h>

#include "qpx.h"

#define QPX_POLL_LIMIT 1000000

#define QPX_PROG_WORDS	DT_PROP(DT_NODELABEL(qpx0), qpx_prog_words)

/* The one instance; IRQ_CONNECT wants its target at compile time. */
static struct qpx *isr_q;

static uint32_t qpx_r(const struct qpx *q, uint32_t reg)
{
	return sys_read32(q->base + reg);
}

static void qpx_w(const struct qpx *q, uint32_t reg, uint32_t val)
{
	sys_write32(val, q->base + reg);
}

/* A 64-bit value as its _LO register and the _HI one after it. */
static uint64_t qpx_r64(const struct qpx *q, uint32_t reg)
{
	return (uint64_t)qpx_r(q, reg + 4) << 32 | qpx_r(q, reg);
}

static void qpx_w64(const struct qpx *q, uint32_t reg, uint64_t val)
{
	qpx_w(q, reg, (uint32_t)val);
	qpx_w(q, reg + 4, (uint32_t)(val >> 32));
}

static void qpx_ctrl(const struct qpx *q, uint32_t cmd)
{
	qpx_w(q, QPX_REG_CTRL, cmd);
}

static void qpx_irq_set(const struct qpx *q, uint32_t mask)
{
	qpx_w(q, QPX_REG_IRQ_ENABLE, mask);
}

static void qpx_irq_ack(const struct qpx *q, uint32_t mask)
{
	qpx_w(q, QPX_REG_IRQ_STATUS, mask);
}

/* Request a snapshot and wait for it; the captured regs read coherently. */
static bool qpx_snapshot(struct qpx *q)
{
	unsigned int spins;

	qpx_w(q, QPX_REG_SNAPSHOT, 1);
	for (spins = 0; spins < QPX_POLL_LIMIT; spins++) {
		if (qpx_r(q, QPX_REG_SNAPSHOT) & QPX_SNAPSHOT_READY)
			return true;
	}
	return false;
}

int qpx_stat_read(struct qpx *q, struct qpx_stat *s)
{
	uint32_t st;
	bool ret;

	ret = qpx_snapshot(q);
	if (!ret)
		return -EIO;
	st = qpx_r(q, QPX_REG_ENGINE_STAT);
	s->status = FIELD_GET(QPX_STAT_STATUS, st);
	s->fault = FIELD_GET(QPX_STAT_FAULT, st);
	s->t0_held = FIELD_GET(QPX_STAT_T0, st);
	s->stop_pc = qpx_r(q, QPX_REG_STOP_PC);
	s->pulses = qpx_r(q, QPX_REG_PULSE_COUNT);
	s->result = qpx_r(q, QPX_REG_RESULT);
	s->cycles = qpx_r(q, QPX_REG_RUN_CYCLES);
	s->shots_done = qpx_r(q, QPX_REG_SHOTS_DONE);
	s->timebase = qpx_r64(q, QPX_REG_TIMEBASE_LO);
	return 0;
}

/* The interlock: LOAD/ARM only touch a HALTED engine. */
static int qpx_require_halted(struct qpx *q)
{
	struct qpx_stat s;
	int err;

	err = qpx_stat_read(q, &s);
	if (err)
		return err;
	return s.status == QPX_ST_HALTED ? 0 : -EBUSY;
}

static void __qpx_mask(struct qpx *q, uint32_t word, uint32_t val)
{
	qpx_w(q, QPX_REG_UNIT_MASK + 4 * word, val);
}

void qpx_mask(struct qpx *q, uint32_t word, uint32_t val)
{
	if (word < QPX_UNIT_MASK_SIZE / 4)
		__qpx_mask(q, word, val);
}

void qpx_mask_clear(struct qpx *q)
{
	uint32_t i, words;

	words = DIV_ROUND_UP(qpx_r(q, QPX_REG_MAX_UNITS), 32);
	for (i = 0; i < words; i++)
		__qpx_mask(q, i, 0);
}

int qpx_load_program(struct qpx *q, const uint32_t *code, uint32_t n)
{
	uint32_t i;
	int err;

	if (!n || n > QPX_PROG_WORDS)
		return -EINVAL;
	err = qpx_require_halted(q);
	if (err)
		return err;

	qpx_ctrl(q, QPX_CTRL_HALT);
	for (i = 0; i < n; i++)
		qpx_w(q, QPX_REG_PROG_BASE + i * 4, code[i]);
	return 0;
}

/* Arm at tick `lead` for `shots` shots; legal only while T=0 is held. */
int qpx_arm(struct qpx *q, uint32_t lead, uint32_t shots)
{
	struct qpx_stat s;
	unsigned int key;
	int err;

	if (!lead || !shots)
		return -EINVAL;
	err = qpx_require_halted(q);
	if (err)
		return err;
	err = qpx_stat_read(q, &s);
	if (err)
		return err;
	if (!s.t0_held)
		return -EPERM;
	key = irq_lock();
	ring_buf_reset(&q->ring);
	q->sent = 0;
	qpx_irq_ack(q, QPX_IRQ_ALL);
	qpx_irq_set(q, QPX_IRQ_ALL);
	irq_unlock(key);
	qpx_w(q, QPX_REG_SHOT_COUNT, shots);
	qpx_w64(q, QPX_REG_T0_LO, lead);
	qpx_ctrl(q, QPX_CTRL_ARM);
	return 0;
}

void qpx_stop(struct qpx *q)
{
	qpx_ctrl(q, QPX_CTRL_HALT);	/* always allowed, even while active */
}

/* Device queue into the ring while there is room; the rest stays queued. */
static uint32_t qpx_drain(struct qpx *q, bool *dry)
{
	uint32_t moved = 0;
	uint32_t word, got;
	uint32_t level;
	uint8_t *slot;

	level = qpx_r(q, QPX_REG_RESULT_LEVEL);
	*dry = true;
	while (level--) {
		got = ring_buf_put_ptr(&q->ring, &slot, 0);
		if (got < sizeof(word)) {
			*dry = false;
			break;
		}
		word = qpx_r(q, QPX_REG_RESULT_FIFO);
		memcpy(slot, &word, sizeof(word));
		ring_buf_commit(&q->ring, sizeof(word));
		moved++;
	}
	return moved;
}

/* The sendable window: contiguous words, `first` their shot index. */
uint32_t qpx_stream_peek(struct qpx *q, const uint32_t **words,
			 uint32_t *first)
{
	uint8_t *data;
	uint32_t got;

	got = ring_buf_get_ptr(&q->ring, &data, 0);
	*words = (const uint32_t *)data;
	*first = q->sent;
	return got / sizeof(uint32_t);
}

/* Drain into the ring and unmask the watermark once the ring has room. */
void qpx_stream_resume(struct qpx *q)
{
	unsigned int key;
	bool dry;

	key = irq_lock();
	qpx_drain(q, &dry);
	if (ring_buf_space_get(&q->ring) >= sizeof(uint32_t))
		qpx_irq_set(q, QPX_IRQ_ALL);
	irq_unlock(key);
}

/* Hand back n sent words. */
void qpx_stream_take(struct qpx *q, uint32_t n)
{
	ring_buf_consume(&q->ring, n * sizeof(uint32_t));
	q->sent += n;
	qpx_stream_resume(q);
}

/* The watermark asks for a drain mid-run; run done takes the tail. */
static void qpx_isr(const void *arg)
{
	struct qpx *q = isr_q;
	uint32_t pending, moved;
	bool dry;

	ARG_UNUSED(arg);
	pending = qpx_r(q, QPX_REG_IRQ_STATUS) & QPX_IRQ_ALL;
	if (!pending)
		return;

	moved = qpx_drain(q, &dry);
	qpx_irq_ack(q, pending);
	/* A full ring silences the watermark; take() lets it speak again. */
	if (!dry)
		qpx_irq_set(q, QPX_IRQ_DONE);

	if (moved > 0 && q->data_avail)
		q->data_avail(q);
	if ((pending & QPX_IRQ_DONE) && q->run_done)
		q->run_done(q);
}

int qpx_init(struct qpx *q, uintptr_t base, uint16_t unit)
{
	uint32_t magic;

	q->base = base;
	q->unit = unit;
	q->sent = 0;
	q->run_done = NULL;
	q->data_avail = NULL;
	ring_buf_init(&q->ring, sizeof(q->words), (uint8_t *)q->words);

	qpx_ctrl(q, QPX_CTRL_RESET);
	magic = qpx_r(q, QPX_REG_MAGIC);
	if (magic != QPX_MAGIC) {
		printk("qpx: magic %08x, expected %08x\n", magic, QPX_MAGIC);
		return -ENODEV;
	}

	printk("qpx: found at 0x%lx, magic %08x\n", (unsigned long)base, magic);

	qpx_w(q, QPX_REG_UNIT_ID, unit);

	isr_q = q;
	IRQ_CONNECT(DT_IRQN(DT_NODELABEL(qpx0)),
		    DT_IRQ(DT_NODELABEL(qpx0), priority), qpx_isr, NULL, 0);
	irq_enable(DT_IRQN(DT_NODELABEL(qpx0)));
	qpx_irq_set(q, QPX_IRQ_ALL);

	printk("qpx: unit %u of %u, IRQ on %u\n",
	       unit, qpx_r(q, QPX_REG_MAX_UNITS), DT_IRQN(DT_NODELABEL(qpx0)));
	return 0;
}
