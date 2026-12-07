/* SPDX-License-Identifier: GPL-2.0-only */
#ifndef QPX_H
#define QPX_H

#include <stdint.h>

#include <zephyr/sys/ring_buffer.h>

#include "qpx_ee_abi.h"

/* Slack between the device queue (64 deep) and the session. */
#define QPX_RING_WORDS 1024

struct qpx {
	uintptr_t base;
	uint16_t unit;
	uint32_t sent;				/* shot index of the oldest ring word */
	struct ring_buf ring;
	uint32_t words[QPX_RING_WORDS];
	void (*run_done)(struct qpx *q);	/* ISR context */
	void (*data_avail)(struct qpx *q);	/* ISR context */
};

int qpx_init(struct qpx *q, uintptr_t base, uint16_t unit);
int qpx_load_program(struct qpx *q, const uint32_t *code, uint32_t n);
void qpx_mask(struct qpx *q, uint32_t word, uint32_t val);
void qpx_mask_clear(struct qpx *q);
int qpx_arm(struct qpx *q, uint32_t lead, uint32_t shots);
void qpx_stop(struct qpx *q);
int qpx_stat_read(struct qpx *q, struct qpx_stat *st);
uint32_t qpx_stream_peek(struct qpx *q, const uint32_t **words,
			 uint32_t *first);
void qpx_stream_take(struct qpx *q, uint32_t n);
void qpx_stream_resume(struct qpx *q);

#endif
