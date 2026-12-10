// SPDX-License-Identifier: GPL-2.0-only
/* The identity of a unit in its BIOS: the MAC it boots from the net under. */

#include <stdio.h>
#include <string.h>

#include <generated/csr.h>
#include <generated/soc.h>

#include <bios/boot.h>

#include "qpx_identity.h"

#if defined(CSR_ETHMAC_BASE) && defined(QPX_IDENTITY_ADDR)

/* Ahead of the net boot, which a unit without a record does not reach. */
#define BOOT_PRIORITY	45
#define BOOT_CONTINUE	1
#define BOOT_STOP	0

static int identity_boot(void)
{
	const struct qpx_unit_identity *id = (const void *)QPX_IDENTITY_ADDR;
	static const char hex[] = "0123456789abcdef";
	char mac[3 * sizeof(id->mac)];
	unsigned int i;
	int differs;

	differs = memcmp(id->magic, QPX_UNIT_MAGIC, sizeof(id->magic));
	if (differs) {
		printf("No identity at 0x%08lx\n",
		       (unsigned long)QPX_IDENTITY_ADDR);
		return BOOT_STOP;
	}
	/* The BIOS takes a MAC as aa:bb:cc:dd:ee:ff. */
	for (i = 0; i < sizeof(id->mac); i++) {
		mac[3 * i] = hex[id->mac[i] >> 4];
		mac[3 * i + 1] = hex[id->mac[i] & 0xf];
		mac[3 * i + 2] = ':';
	}
	mac[sizeof(mac) - 1] = '\0';
	set_mac_addr(mac);
	return BOOT_CONTINUE;
}

define_boot_method(identity, identity_boot, BOOT_PRIORITY);

#endif
