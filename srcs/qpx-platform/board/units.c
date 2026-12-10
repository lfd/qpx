// SPDX-License-Identifier: GPL-2.0-only
/* The units of a board at the coprocessor's console: reset and console. */

#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <generated/csr.h>
#include <generated/soc.h>
#include <libbase/console.h>

#include <bios/command.h>

#define CONSOLE_ESCAPE	0x1d

static int unit_of(const char *arg)
{
	unsigned long unit;
	char *end;

	unit = strtoul(arg, &end, 0);
	if (*end || unit >= QPX_UNITS) {
		printf("no unit %s, the board has %d\n", arg, QPX_UNITS);
		return -EINVAL;
	}
	return unit;
}

/* The units a command names, as a mask; "all" names every one, 0 is an error. */
static uint32_t units_of(int nb_params, char **params)
{
	uint32_t mask;
	int differs;
	int unit;
	int i;

	mask = 0;
	for (i = 0; i < nb_params; i++) {
		differs = strncmp(params[i], "all", sizeof("all"));
		if (!differs) {
			mask |= (1 << QPX_UNITS) - 1;
			continue;
		}
		unit = unit_of(params[i]);
		if (unit < 0)
			return 0;
		mask |= 1 << unit;
	}
	return mask;
}

static void unit_hold_handler(int nb_params, char **params)
{
	uint32_t hold;
	uint32_t mask;

	mask = units_of(nb_params, params);
	hold = units_hold_read();
	units_hold_write(hold | mask);
}

static void unit_release_handler(int nb_params, char **params)
{
	uint32_t hold;
	uint32_t mask;

	mask = units_of(nb_params, params);
	hold = units_hold_read();
	units_hold_write(hold & ~mask);
}

static void unit_console_handler(int nb_params, char **params)
{
	int empty;
	int typed;
	int full;
	int unit;
	int c;

	unit = unit_of(params[0]);
	if (unit < 0)
		return;
	unit_console_select_write(unit);
	printf("unit %d, ^] leaves\n", unit);

	for (;;) {
		typed = readchar_nonblock();
		if (typed) {
			c = getchar();
			if (c == CONSOLE_ESCAPE)
				break;
			/* A unit that takes no input loses it. */
			full = unit_console_txfull_read();
			if (!full)
				unit_console_rxtx_write(c);
		}
		empty = unit_console_rxempty_read();
		if (!empty) {
			c = unit_console_rxtx_read();
			putchar(c);
		}
	}
	putchar('\n');
}

define_command_args(unit_hold, unit_hold_handler,
		    "Hold units in reset", "<unit>...|all", 1, MAX_PARAM,
		    SYSTEM_CMDS);
define_command_args(unit_release, unit_release_handler,
		    "Let units out of reset", "<unit>...|all", 1, MAX_PARAM,
		    SYSTEM_CMDS);
define_command_args(unit_console, unit_console_handler,
		    "Connect to the console of a unit", "<unit>", 1, 1, SYSTEM_CMDS);
