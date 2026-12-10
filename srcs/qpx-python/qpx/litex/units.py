# SPDX-License-Identifier: GPL-2.0-only
"""The units of a board: their SoC, and what a board top gives each of them."""

import os

from migen import ClockDomain, ClockDomainsRenamer, ClockSignal, ResetSignal
from migen.genlib.resetsync import AsyncResetSynchronizer

from litex.gen import LiteXModule
from litex.soc.integration.builder import Builder
from litex.soc.integration.soc import SoCRegion
from litex.soc.integration.soc_core import SoCCore
from litex.soc.interconnect import wishbone
from litex.soc.interconnect.csr import CSRStorage

from litedram.frontend.axi import LiteDRAMAXI2Native
from litedram.frontend.wishbone import LiteDRAMWishbone2Native

from qpx.litex.engine import add_qpx, add_qpx_sources

UNIT_RAM_SIZE = 0x01000000


class UnitSoC(SoCCore):
    def __init__(self, platform, system, board, unit, f_verilog, **kwargs):
        SoCCore.__init__(self, platform, board.sys_clk_hz, ident="QPX unit",
                         **kwargs)

        add_qpx_sources(platform, f_verilog, unit.variant)
        add_qpx(self, system, unit.variant, qpx_cd="qpx")

    # The board top builds the gateware, with the unit in it.
    def build(self, *args, **kwargs):
        pass


def _add_unit_dram(top, unit, i):
    """Unit i's main_ram is the window at i * UNIT_RAM_SIZE of the top's DRAM."""
    crossbar = top.sdram.crossbar
    origin = unit.mem_map["main_ram"]
    base = origin - i * UNIT_RAM_SIZE

    unit.bus.add_region("main_ram", SoCRegion(
        origin=origin, size=UNIT_RAM_SIZE, mode="rwx"))
    unit.cpu.add_memory_buses(address_width=32,
                              data_width=crossbar.controller.data_width)
    for mem_bus in unit.cpu.memory_buses:
        top.submodules += LiteDRAMAXI2Native(
            axi=mem_bus, port=crossbar.get_port(), base_address=base)

    wb = wishbone.Interface(data_width=unit.bus.data_width,
                            address_width=32, addressing="word")
    unit.bus.add_slave(name="main_ram", slave=wb)
    port = crossbar.get_port()
    wide = wishbone.Interface(data_width=port.data_width,
                              address_width=32, addressing="word")
    top.submodules += wishbone.Converter(wb, wide)
    top.submodules += LiteDRAMWishbone2Native(wishbone=wide, port=port,
                                              base_address=base)


def add_units(top, units):
    """Give each unit its reset and its window of the top's DRAM."""
    # Bit i holds unit i in reset until the coprocessor lets it go.
    top.units = LiteXModule()
    top.units.hold = CSRStorage(len(units), reset=2**len(units) - 1,
                                name="hold")
    for i, unit in enumerate(units):
        cd = ClockDomain(f"unit{i}")
        top.clock_domains += cd
        top.comb += cd.clk.eq(ClockSignal("sys"))
        top.specials += AsyncResetSynchronizer(cd,
            ResetSignal("sys") | top.units.hold.storage[i])
        _add_unit_dram(top, unit, i)
        # Unnamed, or the top's CSR scan would take the unit's registers.
        top.submodules += ClockDomainsRenamer(f"unit{i}")(unit)


def builders(top, unit, parser, f_out):
    """The unit builds into f_out, the board top beside it into f_out/board."""
    f_board = os.path.join(f_out, "board")
    unit_builder = Builder(unit, **parser.builder_argdict)
    top_builder = Builder(top, **dict(parser.builder_argdict,
                                      software_dir=f_board,
                                      csr_csv=f"{f_board}/csr.csv",
                                      csr_json=f"{f_board}/csr.json",
                                      csr_svd=None,
                                      memory_x=None))
    return unit_builder, top_builder
