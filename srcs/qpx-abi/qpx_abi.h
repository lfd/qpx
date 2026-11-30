/* SPDX-License-Identifier: GPL-2.0-only */
/* The engine's C contract that qpx-gen does not generate. */

#ifndef QPX_ABI_H
#define QPX_ABI_H

#include <stdint.h>

#include "qpx_common.h"
#include "qpx_regs.h"

/* One engine snapshot; also the STAT payload on the wire. */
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

const char *qpx_status_name(enum qpx_status status);
const char *qpx_fault_name(enum qpx_fault fault);

#endif /* QPX_ABI_H */
