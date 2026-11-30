/* SPDX-License-Identifier: GPL-2.0-only */
/* The snapshot's fields, in the order the protocol gives them. */

#include <stdio.h>

#include "qcp_util.h"

void qcp_stat_line(const struct qpx_stat *s, char *buf, size_t n)
{
	snprintf(buf, n,
		 "timebase %llu status %s fault %s pc %u pulses %u cycles %u t0 %u result 0x%x shots %u",
		 (unsigned long long)s->timebase,
		 qpx_status_name(s->status), qpx_fault_name(s->fault),
		 s->stop_pc, s->pulses, s->cycles, s->t0_held, s->result,
		 s->shots_done);
}
