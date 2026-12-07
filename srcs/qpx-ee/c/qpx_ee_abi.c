/* SPDX-License-Identifier: GPL-2.0-only */
/* The codes under the ISA's own words, indexed so a renumbering moves them. */

#include <stdio.h>

#include "qpx_ee_abi.h"

static const char *const status_name[] = {
	[QPX_ST_HALTED] = "halted",
	[QPX_ST_ARMED] = "armed",
	[QPX_ST_RUN] = "run",
	[QPX_ST_FAULTED] = "faulted",
};

static const char *const fault_name[] = {
	[QPX_FAULT_NONE] = "none",
	[QPX_FAULT_UNDERRUN] = "underrun",
	[QPX_FAULT_BADOPCODE] = "badopcode",
	[QPX_FAULT_WRDENIED] = "wrdenied",
	[QPX_FAULT_NOTREADY] = "notready",
	[QPX_FAULT_OVERFLOW] = "overflow",
	[QPX_FAULT_BUSY] = "busy",
};

static const char *name_of(const char *const *names, size_t n, unsigned int v)
{
	return v < n && names[v] ? names[v] : "?";
}

const char *qpx_ee_status_name(enum qpx_status status)
{
	return name_of(status_name, ARRAY_SIZE(status_name), status);
}

const char *qpx_ee_fault_name(enum qpx_fault fault)
{
	return name_of(fault_name, ARRAY_SIZE(fault_name), fault);
}

/* The snapshot's fields, in the order QCP's STAT gives them. */
void qpx_ee_stat_line(const struct qpx_stat *s, char *buf, size_t n)
{
	snprintf(buf, n,
		 "timebase %llu status %s fault %s pc %u pulses %u cycles %u t0 %u result 0x%x shots %u",
		 (unsigned long long)s->timebase,
		 qpx_ee_status_name(s->status), qpx_ee_fault_name(s->fault),
		 s->stop_pc, s->pulses, s->cycles, s->t0_held, s->result,
		 s->shots_done);
}
