/* SPDX-License-Identifier: GPL-2.0-only */
#ifndef IDENTITY_H
#define IDENTITY_H

#include <stdint.h>

#include <zephyr/devicetree.h>
#include <zephyr/toolchain.h>

/* The page right past ram0, which the overlay withheld from the kernel. */
#define IDENTITY_AT (DT_REG_ADDR(DT_NODELABEL(ram0)) + \
		     DT_REG_SIZE(DT_NODELABEL(ram0)))

struct identity {
	uint8_t magic[4];
	uint16_t unit;
	uint16_t prefix;
	uint8_t mac[6];
	uint8_t ip[4];
} __packed;

#endif
