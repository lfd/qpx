// SPDX-License-Identifier: GPL-2.0-only
/* What the coprocessor does for its board: its units and its Etherbone. */

#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <generated/csr.h>
#include <generated/mem.h>
#include <generated/soc.h>
#include <libbase/console.h>
#include <libbase/crc.h>
#include <system.h>

#include <bios/boot.h>
#include <bios/command.h>

#include "qpx_identity.h"

#define CONSOLE_ESCAPE	0x1d
#define DHCP_TRIES	10
#define DHCP_DONE	(1 << CSR_ETHERBONE_ADDRESS_STATUS_DONE_OFFSET)
#define DHCP_TIMEOUT	(1 << CSR_ETHERBONE_ADDRESS_STATUS_TIMEOUT_OFFSET)
/* Ahead of the serial boot; the BIOS goes on with its sequence after it. */
#define BOOT_PRIORITY	-10
#define BOOT_CONTINUE	1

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

/* The record of the board in its flash, NULL if it is not to be trusted. */
static const struct qpx_board_identity *board_identity(void)
{
	const struct qpx_board_identity *board = (const void *)SPIFLASH_BASE;
	unsigned int crc;
	int differs;

	differs = memcmp(board->magic, QPX_BOARD_MAGIC, sizeof(board->magic));
	if (differs) {
		printf("units: no record at 0x%08lx, read %02x %02x %02x %02x\n",
		       (unsigned long)SPIFLASH_BASE, board->magic[0],
		       board->magic[1], board->magic[2], board->magic[3]);
		return NULL;
	}
	if (board->version != QPX_BOARD_VERSION) {
		printf("units: record of version %u, not %u\n",
		       board->version, QPX_BOARD_VERSION);
		return NULL;
	}
	if (board->units != QPX_UNITS) {
		printf("units: record of %u units, the board has %d\n",
		       board->units, QPX_UNITS);
		return NULL;
	}
	crc = crc32(board->eb_mac, sizeof(board->eb_mac) +
		    board->units * sizeof(board->unit[0]));
	if (crc != board->crc) {
		printf("units: crc %08x, the record states %08x\n",
		       crc, (unsigned int)board->crc);
		return NULL;
	}
	printf("units: record of version %u, %u units, crc %08x\n",
	       board->version, board->units, crc);
	return board;
}

/* The MAC registers of the ports of the switch follow one another. */
static void port_mac_write(unsigned int port, const uint8_t *mac)
{
	unsigned long at;

	at = CSR_ETHSWITCH_PORT0_MAC_ADDR + port * 2 * sizeof(uint32_t);
	csr_write_simple((uint32_t)mac[0] << 8 | mac[1], at);
	csr_write_simple((uint32_t)mac[2] << 24 | (uint32_t)mac[3] << 16 |
			 (uint32_t)mac[4] << 8 | mac[5], at + sizeof(uint32_t));
}

/*
 * Every unit gets its record at the end of its RAM and its MAC on its port
 * of the switch, then all are let go.
 */
static void units_up(const struct qpx_board_identity *board)
{
	const struct qpx_unit_identity *id;
	unsigned long at;
	unsigned int i;

	units_hold_write((1 << QPX_UNITS) - 1);
	for (i = 0; i < board->units; i++) {
		id = &board->unit[i];
		at = MAIN_RAM_BASE + (i + 1) * QPX_UNIT_RAM_SIZE -
		     QPX_IDENTITY_PAGE;
		memcpy((void *)at, id, sizeof(*id));
		port_mac_write(i, id->mac);
		printf("units: unit %u is node %u, %02x:%02x:%02x:%02x:%02x:%02x, record at 0x%08lx\n",
		       i, id->unit, id->mac[0], id->mac[1], id->mac[2],
		       id->mac[3], id->mac[4], id->mac[5], at);
	}
	flush_cpu_dcache();
	flush_l2_cache();

	units_hold_write(0);
	printf("units: %u released\n", board->units);
}

/* Etherbone gets the MAC of the record and asks DHCP for its address. */
static int etherbone_up(const struct qpx_board_identity *board)
{
	const uint8_t *mac = board->eb_mac;
	unsigned int try;
	uint32_t status;
	uint64_t value;
	unsigned int i;
	uint32_t ip;

	value = 0;
	for (i = 0; i < sizeof(board->eb_mac); i++)
		value = value << 8 | mac[i];
	etherbone_address_mac_write(value);
	printf("etherbone: %02x:%02x:%02x:%02x:%02x:%02x asks for an address\n",
	       mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]);

	for (try = 1; try <= DHCP_TRIES; try++) {
		etherbone_address_start_write(1);
		do {
			status = etherbone_address_status_read();
		} while (!(status & DHCP_DONE));
		if (!(status & DHCP_TIMEOUT))
			break;
		printf("etherbone: no answer, try %u of %u\n", try, DHCP_TRIES);
	}
	if (status & DHCP_TIMEOUT) {
		printf("etherbone: no address\n");
		return -ETIMEDOUT;
	}

	ip = etherbone_address_ip_read();
	printf("etherbone: %u.%u.%u.%u\n", (unsigned int)(ip >> 24),
	       (unsigned int)(ip >> 16) & 0xff, (unsigned int)(ip >> 8) & 0xff,
	       (unsigned int)ip & 0xff);
	return 0;
}

/* The board is set up from its record; without one nothing is touched. */
static int board_up(void)
{
	const struct qpx_board_identity *board;
	int err;

	board = board_identity();
	if (!board)
		return -ENOENT;
	units_up(board);
	err = etherbone_up(board);
	return err;
}

static int board_boot(void)
{
	board_up();
	return BOOT_CONTINUE;
}

static void board_up_handler(int nb_params, char **params)
{
	board_up();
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

define_boot_method(board, board_boot, BOOT_PRIORITY);

define_command_args(board_up, board_up_handler,
		    "Set the board up from its flash", "", 0, 0, SYSTEM_CMDS);
define_command_args(unit_hold, unit_hold_handler,
		    "Hold units in reset", "<unit>...|all", 1, MAX_PARAM,
		    SYSTEM_CMDS);
define_command_args(unit_release, unit_release_handler,
		    "Let units out of reset", "<unit>...|all", 1, MAX_PARAM,
		    SYSTEM_CMDS);
define_command_args(unit_console, unit_console_handler,
		    "Connect to the console of a unit", "<unit>", 1, 1, SYSTEM_CMDS);
