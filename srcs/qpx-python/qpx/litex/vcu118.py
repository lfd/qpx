# SPDX-License-Identifier: GPL-2.0-only
"""The VCU118: a board top with a coprocessor, and one unit beside it."""

from migen import ClockDomain, Instance, Signal
from migen.genlib.resetsync import AsyncResetSynchronizer

from litex.build.parser import LiteXArgumentParser
from litex.build.xilinx import VivadoProgrammer
from litex.gen import LiteXModule
from litex.soc.cores.clock import USIDELAYCTRL, USMMCM
from litex.soc.cores.led import LedChaser
from litex.soc.integration.soc_core import SoCCore
from litex_boards.platforms import xilinx_vcu118

from litedram.modules import EDY4016A
from litedram.phy import usddrphy

from litespi.modules import MT25QU01G
from litespi.opcodes import SpiNorFlashOpCodes
from litespi.phy.generic import LiteSPIXilinxUSPHY

from qpx.lib import die
from qpx.litex import cpu as qpx_cpu
from qpx.litex.units import UnitSoC, add_units, builders

IODELAY_HZ = 500e6
DRAM_SIZE = 0x40000000
# The primary flash, as Vivado names it.
FLASH_PART = "mt25qu01g-spi-x1_x2_x4"


class _CRG(LiteXModule):
    def __init__(self, platform, board):
        self.rst = Signal()
        self.cd_sys = ClockDomain()
        self.cd_sys4x = ClockDomain()
        self.cd_pll4x = ClockDomain()
        self.cd_idelay = ClockDomain()
        self.cd_qpx = ClockDomain()

        self.pll = pll = USMMCM(speedgrade=-2)
        self.comb += pll.reset.eq(platform.request("cpu_reset") | self.rst)
        pll.register_clkin(platform.request("clk300"), 300e6)
        pll.create_clkout(self.cd_pll4x, board.sys_clk_hz*4, buf=None,
                          with_reset=False)
        pll.create_clkout(self.cd_idelay, IODELAY_HZ, with_reset=False)
        pll.create_clkout(self.cd_qpx, board.qpx_clk_hz)
        platform.add_false_path_constraints(self.cd_sys.clk, pll.clkin)
        platform.add_false_path_constraints(self.cd_sys.clk, self.cd_qpx.clk)

        self.specials += [
            Instance("BUFGCE_DIV",
                p_BUFGCE_DIVIDE=4,
                i_CE=1, i_I=self.cd_pll4x.clk, o_O=self.cd_sys.clk),
            Instance("BUFGCE",
                i_CE=1, i_I=self.cd_pll4x.clk, o_O=self.cd_sys4x.clk),
            AsyncResetSynchronizer(self.cd_idelay, ~pll.locked),
        ]
        # The serialisers of the DDR4 PHY take both; they arrive together.
        platform.add_platform_command(
            "set_property CLOCK_DELAY_GROUP ddr_clks [get_nets {{{ser} {div}}}]",
            ser=self.cd_sys4x.clk, div=self.cd_sys.clk)

        self.idelayctrl = USIDELAYCTRL(cd_ref=self.cd_idelay, cd_sys=self.cd_sys)


class BoardSoC(SoCCore):
    def __init__(self, platform, board, units):
        self.crg = _CRG(platform, board)
        SoCCore.__init__(self, platform, board.sys_clk_hz,
                         ident="QPX board VCU118",
                         cpu_type="vexriscv", cpu_variant="lite",
                         integrated_rom_size=0x20000,
                         integrated_sram_size=0x2000)

        self.ddrphy = usddrphy.USPDDRPHY(platform.request("ddram"),
                                         memtype="DDR4",
                                         sys_clk_freq=board.sys_clk_hz,
                                         iodelay_clk_freq=IODELAY_HZ)
        self.add_sdram("sdram",
                       phy=self.ddrphy,
                       module=EDY4016A(board.sys_clk_hz, "1:4"),
                       size=DRAM_SIZE,
                       l2_cache_size=0)

        # The primary configuration flash, through STARTUPE3.
        flash = MT25QU01G(SpiNorFlashOpCodes.READ_1_1_1)
        self.add_spi_flash(mode="1x", module=flash,
                           phy=LiteSPIXilinxUSPHY(flash))

        self.leds = LedChaser(pads=platform.request_all("user_led"),
                              sys_clk_freq=board.sys_clk_hz)

        add_units(self, units)


def main(system, board, f_verilog):
    qpx_cpu.register()
    parser = LiteXArgumentParser(platform=xilinx_vcu118.Platform,
                                 description=__doc__)
    parser.set_defaults(cpu_type="vexiiriscv", cpu_variant="qpx")
    parser.add_target_argument("--flash", metavar="FILE",
                               help="Write FILE to the primary flash.")
    args = parser.parse_args()

    # Vivado loads a bitstream of its own to reach the flash.
    if args.flash:
        VivadoProgrammer(flash_part=FLASH_PART).flash(0, args.flash)
        return

    if len(board.units) != 1:
        die(f"{board.name}: the board top carries one unit, "
            f"nodes names {len(board.units)}")

    platform = xilinx_vcu118.Platform()
    # The UART of the board is the coprocessor's.
    unit = UnitSoC(platform, system, board, board.units[0], f_verilog,
                   **dict(parser.soc_argdict, uart_name="stub"))
    top = BoardSoC(platform, board, [unit])

    unit_builder, top_builder = builders(top, unit, parser, args.output_dir)
    if args.build:
        unit_builder.build()
        top_builder.build(**parser.toolchain_argdict)
    if args.load:
        prog = platform.create_programmer()
        prog.load_bitstream(top_builder.get_bitstream_filename(mode="sram"))
