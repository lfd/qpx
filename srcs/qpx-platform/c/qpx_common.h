/* SPDX-License-Identifier: GPL-2.0-only */
/* Small things every qpx C component wants and C does not provide. */

#ifndef QPX_COMMON_H
#define QPX_COMMON_H

#include <stddef.h>

#ifndef ARRAY_SIZE
#define ARRAY_SIZE(a)	(sizeof(a) / sizeof((a)[0]))
#endif

#ifndef DIV_ROUND_UP
#define DIV_ROUND_UP(n, d)	(((n) + (d) - 1) / (d))
#endif

#ifndef container_of
#define container_of(ptr, type, member) \
	((type *)((char *)(ptr) - offsetof(type, member)))
#endif

#endif /* QPX_COMMON_H */
