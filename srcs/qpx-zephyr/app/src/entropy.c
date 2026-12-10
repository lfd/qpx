/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * The seed of the kernel's PRNG, hashed from the identity blob: distinct per
 * unit, the same on every run.
 */

#define DT_DRV_COMPAT qpx_identity_entropy

#include <string.h>

#include <zephyr/device.h>
#include <zephyr/drivers/entropy.h>

#include "identity.h"

/* FNV-1a over the blob, one hash per word */
static int identity_get_entropy(const struct device *dev, uint8_t *buf,
				uint16_t len)
{
	const uint8_t *id = (const void *)IDENTITY_AT;
	uint32_t word;
	uint32_t h;
	uint16_t n;
	size_t i;

	ARG_UNUSED(dev);

	for (word = 0; len; word++) {
		h = 0x811c9dc5u ^ word;
		for (i = 0; i < sizeof(struct qpx_unit_identity); i++)
			h = (h ^ id[i]) * 0x01000193u;
		n = MIN(len, sizeof(h));
		memcpy(buf, &h, n);
		buf += n;
		len -= n;
	}
	return 0;
}

static DEVICE_API(entropy, identity_entropy_api) = {
	.get_entropy = identity_get_entropy,
};

DEVICE_DT_INST_DEFINE(0, NULL, NULL, NULL, NULL,
		      PRE_KERNEL_1, CONFIG_ENTROPY_INIT_PRIORITY,
		      &identity_entropy_api);
