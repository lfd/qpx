/* SPDX-License-Identifier: GPL-2.0-only */
/* The engine's C contract that qpx-ee gen does not generate. */

#ifndef QPX_EE_ABI_H
#define QPX_EE_ABI_H

#include <stddef.h>
#include <stdint.h>

#include "qpx_common.h"
#include "qpx_ee_regs.h"

/* One engine snapshot; QCP's STAT line spells its fields. */
struct qpx_stat {
	uint64_t timebase;
	enum qpx_status status;
	enum qpx_fault fault;
	uint32_t stop_pc;
	uint32_t pulses;
	uint32_t cycles;
	uint32_t t0_held;
	uint32_t result;
	uint32_t shots_done;
};

const char *qpx_ee_status_name(enum qpx_status status);
const char *qpx_ee_fault_name(enum qpx_fault fault);
void qpx_ee_stat_line(const struct qpx_stat *s, char *buf, size_t n);

#endif /* QPX_EE_ABI_H */
