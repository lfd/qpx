# SPDX-License-Identifier: GPL-2.0-only
"""The units of a board: their SoC, and what a board top gives each of them."""

import os

from migen import (Array, ClockDomain, ClockDomainsRenamer, ClockSignal,
                   ResetSignal, bits_for)
from migen.genlib.resetsync import AsyncResetSynchronizer

from litex.gen import LiteXModule
from litex.soc.cores.uart import UART
from litex.soc.integration.builder import Builder
from litex.soc.integration.common import get_mem_data
from litex.soc.integration.soc import SoCRegion
from litex.soc.integration.soc_core import SoCCore
from litex.soc.interconnect import stream, wishbone
from litex.soc.interconnect.csr import CSR, CSRStatus, CSRStorage

from litedram.frontend.axi import LiteDRAMAXI2Native
from litedram.frontend.wishbone import LiteDRAMWishbone2Native

from qpx.lib import IDENTITY_PAGE, die
from qpx.litex.engine import add_qpx, add_qpx_sources
from qpx.litex.ethernet import add_ethernet
from qpx.litex.firmware import add_firmware

UNIT_ROM_SIZE = 0x00020000
UNIT_RAM_SIZE = 0x01000000
UNIT_LOG_SIZE = 4096


class UnitSoC(SoCCore):
    def __init__(self, platform, system, board, unit, f_verilog, **kwargs):
        # The ROM is the board top's, one for all its units.
        SoCCore.__init__(self, platform, board.sys_clk_hz, ident="QPX unit",
                         **dict(kwargs, with_uart=False,
                                integrated_rom_size=0))

        # The console has no pins; the board top takes it into its consoles.
        self.add_module(name="uart", module=UART())
        self.irq.add("uart", use_loc_if_exists=True)
        self.add_config("BIOS_PROMPT", "unit")

        add_qpx_sources(platform, f_verilog, unit.variant)
        add_qpx(self, system, unit.variant, qpx_cd="qpx")

    # The board top builds the gateware, with the unit in it.
    def build(self, *args, **kwargs):
        pass


class UnitConsoles(LiteXModule):
    """The consoles of a board's units, behind one set of registers."""

    def __init__(self, uarts, depth):
        self.select = CSRStorage(max(1, bits_for(len(uarts) - 1)))
        self.rxtx = CSR(8)
        self.rxempty = CSRStatus()
        self.txfull = CSRStatus()

        fifos = []
        for i, uart in enumerate(uarts):
            chosen = self.select.storage == i
            fifo = stream.SyncFIFO([("data", 8)], depth, buffered=True)
            self.submodules += fifo
            fifos.append(fifo)
            self.comb += [
                # A unit never waits for its console: what does not fit is dropped.
                fifo.sink.valid.eq(uart.source.valid),
                fifo.sink.data.eq(uart.source.data),
                uart.source.ready.eq(1),
                # A read of rxtx takes a byte from the buffer of the chosen unit.
                fifo.source.ready.eq(chosen & self.rxtx.we),
                # A write to rxtx is a byte for the chosen unit.
                uart.sink.valid.eq(chosen & self.rxtx.re),
                uart.sink.data.eq(self.rxtx.r),
            ]

        sel = self.select.storage
        self.comb += [
            self.rxtx.w.eq(Array(f.source.data for f in fifos)[sel]),
            self.rxempty.status.eq(~Array(f.source.valid for f in fifos)[sel]),
            self.txfull.status.eq(~Array(u.sink.ready for u in uarts)[sel]),
        ]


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


def _add_unit_rom(top, units):
    """One ROM holds the BIOS of all units; each reaches it over a bus of its own."""
    top.unit_rom = wishbone.SRAM(UNIT_ROM_SIZE, read_only=True)
    buses = []
    for unit in units:
        bus = wishbone.Interface(data_width=unit.bus.data_width,
                                 address_width=32, addressing="word")
        unit.bus.add_slave(name="rom", slave=bus, region=SoCRegion(
            origin=unit.mem_map["rom"], size=UNIT_ROM_SIZE, mode="rx"))
        buses.append(bus)
    top.submodules += wishbone.Arbiter(buses, top.unit_rom.bus)


def add_units(top, units, ports, ports_cd):
    """Give each unit its reset, the ROM, its window of the top's DRAM, its
    console and its port of the top's switch, whose clock domains ports_cd
    names."""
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
        ram = unit.bus.regions["main_ram"]
        unit.add_constant("QPX_IDENTITY_ADDR",
                          ram.origin + ram.size - IDENTITY_PAGE)
        add_ethernet(unit, ports[i], ports_cd)
        # Unnamed, or the top's CSR scan would take the unit's registers.
        top.submodules += ClockDomainsRenamer(f"unit{i}")(unit)

    _add_unit_rom(top, units)
    top.unit_console = UnitConsoles([u.uart for u in units], UNIT_LOG_SIZE)
    top.add_config("BIOS_PROMPT", "board")
    top.add_constant("QPX_UNITS", len(units))
    top.add_constant("QPX_UNIT_RAM_SIZE", UNIT_RAM_SIZE)
    top.add_constant("QPX_IDENTITY_PAGE", IDENTITY_PAGE)


class UnitBuilder(Builder):
    """Builds the BIOS of a board's units into the ROM they share."""

    def __init__(self, unit, rom, **kwargs):
        Builder.__init__(self, unit, **kwargs)
        self.rom = rom

    def build(self, **kwargs):
        Builder.build(self, **kwargs)
        if not self.compile_software:
            return
        f_bios = os.path.join(self.software_dir, "bios", "bios.bin")
        bios = get_mem_data(f_bios, data_width=self.soc.bus.data_width,
                            endianness=self.soc.cpu.endianness)
        if len(bios) > self.rom.mem.depth:
            die(f"the BIOS of a unit has {len(bios)} words, "
                f"its ROM {self.rom.mem.depth}")
        self.rom.mem.init = bios


def builders(top, unit, parser, f_out):
    """A unit builds into f_out for all, the board top beside it into
    f_out/board."""
    f_board = os.path.join(f_out, "board")
    unit_builder = UnitBuilder(unit, top.unit_rom, **parser.builder_argdict)
    add_firmware(unit_builder, "unit")
    top_builder = Builder(top, **dict(parser.builder_argdict,
                                      software_dir=f_board,
                                      csr_csv=f"{f_board}/csr.csv",
                                      csr_json=f"{f_board}/csr.json",
                                      csr_svd=None,
                                      memory_x=None))
    add_firmware(top_builder, "board")
    return unit_builder, top_builder
