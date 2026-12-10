#
# The Ethernet MAC of a unit, derived from LiteX's litex_sim.py.
#
# Copyright (c) 2015-2020 Florent Kermarrec <florent@enjoy-digital.fr>
# SPDX-License-Identifier: BSD-2-Clause

from migen import ClockDomainsRenamer

from litex.soc.integration.soc import SoCRegion

from liteeth.mac import LiteEthMAC


def add_ethernet(unit, phy, phy_cd=None):
    """The MAC of a unit on phy, for its BIOS and its kernel; phy_cd names
    the clock domains of a PHY that are not eth_tx and eth_rx."""
    unit.add_constant("HW_PREAMBLE_CRC")

    ethmac = LiteEthMAC(
        phy        = phy,
        dw         = 32,
        interface  = "wishbone",
        endianness = unit.cpu.endianness,
        nrxslots   = 8,
    )
    if phy_cd is not None:
        ethmac = ClockDomainsRenamer({
            "eth_tx": phy_cd + "_tx",
            "eth_rx": phy_cd + "_rx"})(ethmac)
    unit.ethmac = ethmac

    rx_size = ethmac.rx_slots.constant*ethmac.slot_size.constant
    tx_size = ethmac.tx_slots.constant*ethmac.slot_size.constant
    unit.bus.add_region("ethmac", SoCRegion(
        origin = unit.mem_map.get("ethmac", None),
        size   = rx_size + tx_size,
        linker = True,
        cached = False,
    ))
    # Not linker regions: VexiiRiscv only generates PMAs for regions
    # forwarded to it, and linker regions are filtered out. Without a
    # PMA every buffer access raises a store/load access fault.
    origin = unit.bus.regions["ethmac"].origin
    unit.bus.add_slave(name="ethmac_rx", slave=ethmac.bus_rx, region=SoCRegion(
        origin = origin,
        size   = rx_size,
        cached = False,
    ))
    unit.bus.add_slave(name="ethmac_tx", slave=ethmac.bus_tx, region=SoCRegion(
        origin = origin + rx_size,
        size   = tx_size,
        cached = False,
    ))

    if unit.irq.enabled:
        unit.irq.add("ethmac", use_loc_if_exists=True)

    unit.add_constant("ETH_PHY_NO_RESET")
    unit.add_constant("ETH_UDP_BROADCAST")
    unit.add_constant("ETH_WITH_DHCP")
    unit.add_constant("ETH_DYNAMIC_IP")
