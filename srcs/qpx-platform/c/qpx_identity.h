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

#define QPX_BOARD_MAGIC		"QPXB"
#define QPX_BOARD_VERSION	1

/* The identity record of a board, expected at the start of its flash. */
struct qpx_board_identity {
	uint8_t magic[4];
	uint16_t version;
	uint16_t units;
	uint32_t crc;	/* CRC-32 of all that follows */
	uint8_t eb_mac[6];
	struct qpx_unit_identity unit[];
} __attribute__((packed));

#endif
