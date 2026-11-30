/* SPDX-License-Identifier: GPL-2.0-only */
/* What a QCP endpoint says about its engine. */

#ifndef QCP_UTIL_H
#define QCP_UTIL_H

#include <stddef.h>

#include "qpx_abi.h"

void qcp_stat_line(const struct qpx_stat *s, char *buf, size_t n);

#endif /* QCP_UTIL_H */
