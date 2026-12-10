/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * The unit's control plane: it reads the identity blob, configures the MAC,
 * then DHCP, and then answers QCP for the engine.
 *
 * The blob sits in the page right past this image's RAM, which the overlay
 * withheld from the devicetree; qpx-descriptors wrote it there through the
 * loader. Identity arrives at boot, over the slot, never from the board.
 */

#include <string.h>

#include <zephyr/kernel.h>
#include <zephyr/net/net_if.h>
#include <zephyr/net/dhcpv4.h>
#include <zephyr/net/net_ip.h>
#include <zephyr/net/net_mgmt.h>

#include "identity.h"
#include "qcpd.h"
#include "qpx.h"

/* A simulated board is told its MAC; a real one keeps its own. */
static const uint8_t no_mac[6];

static struct qpx engine;

int main(void)
{
	const struct qpx_unit_identity *id = (const void *)IDENTITY_AT;
	struct net_linkaddr *ll;
	struct net_in_addr *ip;
	struct net_in_addr mask;
	struct net_if *iface;
	int err;

	printk("qpxd: engine at 0x%lx, identity at %p\n",
	       (unsigned long)DT_REG_ADDR(DT_NODELABEL(qpx0)), (const void *)id);

	if (memcmp(id->magic, QPX_UNIT_MAGIC, sizeof(id->magic)) != 0) {
		printk("qpxd: no identity at %p, read %02x %02x %02x %02x\n",
		       (const void *)id, id->magic[0], id->magic[1],
		       id->magic[2], id->magic[3]);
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
	net_if_up(iface);

	net_dhcpv4_start(iface);
	err = net_mgmt_event_wait_on_iface(iface, NET_EVENT_IPV4_DHCP_BOUND,
					   NULL, NULL, NULL, K_FOREVER);
	if (err) {
		printk("qpxd: no DHCP lease: %d\n", err);
		return 0;
	}
	ip = net_if_ipv4_get_global_addr(iface, NET_ADDR_PREFERRED);
	if (!ip) {
		printk("qpxd: DHCP bound, but no address on the interface\n");
		return 0;
	}
	mask = net_if_ipv4_get_netmask_by_addr(iface, ip);

	ll = net_if_get_link_addr(iface);
	printk("qpxd: unit %u up at %u.%u.%u.%u/%u, mac %02x:%02x:%02x:%02x:%02x:%02x\n",
	       id->unit, ip->s4_addr[0], ip->s4_addr[1], ip->s4_addr[2],
	       ip->s4_addr[3], __builtin_popcount(mask.s_addr),
	       ll->addr[0], ll->addr[1], ll->addr[2],
	       ll->addr[3], ll->addr[4], ll->addr[5]);

	qcp_run(&engine);
	return 0;
}
