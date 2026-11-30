/* SPDX-License-Identifier: GPL-2.0-only */
/* One module is the system; the library carries it. */

#include <stddef.h>
#include <string.h>

#include "error.h"
#include "util.h"

int litex_sim_ext_module_init(int (*reg)(struct ext_module_s *));

static struct ext_module_s *modules[] = {
	&qpx_mod,
};

/* Every LiteX module writes this one out; ours write it once. */
void *qpx_pads_get(struct pad_s *pads, const char *name)
{
	int i;

	for (i = 0; pads[i].name; i++)
		if (!strcmp(pads[i].name, name))
			return pads[i].signal;
	return NULL;
}

int litex_sim_ext_module_init(int (*reg)(struct ext_module_s *))
{
	size_t i;
	int err;

	for (i = 0; i < ARRAY_SIZE(modules); i++) {
		err = reg(modules[i]);
		if (err != RC_OK)
			return err;
	}
	return RC_OK;
}
