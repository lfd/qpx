/* SPDX-License-Identifier: GPL-2.0-only */
/* Module types and the pad lookup, shared by every part of the system. */

#ifndef QPX_VSIM_UTIL_H
#define QPX_VSIM_UTIL_H

#include "modules.h"
#include "qpx_common.h"

extern struct ext_module_s qpx_mod;

void *qpx_pads_get(struct pad_s *pads, const char *name);

#endif /* QPX_VSIM_UTIL_H */
