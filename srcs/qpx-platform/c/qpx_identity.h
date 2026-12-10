/* SPDX-License-Identifier: GPL-2.0-only */
#ifndef QPX_IDENTITY_H
#define QPX_IDENTITY_H

#include <stdint.h>

#define QPX_UNIT_MAGIC	"QPXU"

/* The identity record of a unit, expected in the last page of its RAM. */
struct qpx_unit_identity {
	uint8_t magic[4];
	uint16_t unit;
	uint8_t mac[6];
} __attribute__((packed));

#endif
