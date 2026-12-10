/* SPDX-License-Identifier: GPL-2.0-only */
#ifndef IDENTITY_H
#define IDENTITY_H

#include <zephyr/devicetree.h>

#include "qpx_identity.h"

/* The page right past ram0, which the overlay withheld from the kernel. */
#define IDENTITY_AT (DT_REG_ADDR(DT_NODELABEL(ram0)) + \
		     DT_REG_SIZE(DT_NODELABEL(ram0)))

#endif
