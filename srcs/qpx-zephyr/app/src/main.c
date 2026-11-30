/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * The unit's control plane: it reads the identity blob, puts the unit on
 * the network under it, and then answers QCP for the engine.
 *
 * The blob sits in the page right past this image's RAM, which the overlay
 * withheld from the devicetree; qpx-descriptors wrote it there through the
 * loader. Identity arrives at boot, over the slot, never from the board.
 */

#include <string.h>

#include <zephyr/kernel.h>
#include <zephyr/net/net_if.h>
#include <zephyr/net/net_ip.h>

#include "qcpd.h"
#include "qpx.h"

struct identity {
	uint8_t magic[4];
	uint16_t unit;
	uint16_t prefix;
	uint8_t mac[6];
	uint8_t ip[4];
} __packed;

#define IDENTITY_AT (DT_REG_ADDR(DT_NODELABEL(ram0)) + \
		     DT_REG_SIZE(DT_NODELABEL(ram0)))

/* A simulated board is told its MAC; a real one keeps its own. */
static const uint8_t no_mac[6];

static struct qpx engine;

int main(void)
{
	const struct identity *id = (const void *)IDENTITY_AT;
	struct net_linkaddr *ll;
	struct in_addr ip, mask;
	struct net_if *iface;
	int err;

	printk("qpxd: engine at 0x%lx, identity at %p\n",
	       (unsigned long)DT_REG_ADDR(DT_NODELABEL(qpx0)), (const void *)id);

	if (memcmp(id->magic, "QPXU", 4) != 0) {
		printk("qpxd: no identity at %p, read %02x %02x %02x %02x\n",
		       (const void *)id, id->magic[0], id->magic[1],
		       id->magic[2], id->magic[3]);
		return 0;
	}
	if (id->prefix > 32) {
		printk("qpxd: the identity names a prefix of %u\n", id->prefix);
		return 0;
	}

	err = qpx_init(&engine, DT_REG_ADDR(DT_NODELABEL(qpx0)), id->unit);
	if (err) {
		printk("qpxd: engine init failed: %d\n", err);
		return 0;
	}

	/* The engine is a unit's own; only QCP needs the network. */
	iface = net_if_get_default();
	if (!iface) {
		printk("qpxd: failed to initialise ethernet, aborting\n");
		return 0;
	}

	net_if_down(iface);
	if (memcmp(id->mac, no_mac, 6) != 0)
		net_if_set_link_addr(iface, id->mac, 6, NET_LINK_ETHERNET);
	memcpy(&ip, id->ip, 4);
	mask.s_addr = htonl(id->prefix ? ~0u << (32 - id->prefix) : 0);
	net_if_ipv4_addr_add(iface, &ip, NET_ADDR_MANUAL, 0);
	net_if_ipv4_set_netmask_by_addr(iface, &ip, &mask);
	net_if_up(iface);

	ll = net_if_get_link_addr(iface);
	printk("qpxd: unit %u up at %u.%u.%u.%u/%u, mac %02x:%02x:%02x:%02x:%02x:%02x\n",
	       id->unit, id->ip[0], id->ip[1], id->ip[2], id->ip[3], id->prefix,
	       ll->addr[0], ll->addr[1], ll->addr[2],
	       ll->addr[3], ll->addr[4], ll->addr[5]);

	qcp_run(&engine);
	return 0;
}
