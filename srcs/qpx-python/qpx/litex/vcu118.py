# SPDX-License-Identifier: GPL-2.0-only
"""A unit on the VCU118: the board's LiteX SoC with the engine on its bus."""

from migen import ClockDomain

from litex.build.parser import LiteXArgumentParser
from litex.soc.integration.builder import Builder
from litex_boards.platforms import xilinx_vcu118 as platform
from litex_boards.targets import xilinx_vcu118 as target

from qpx.lib import die
from qpx.litex import cpu as qpx_cpu
from qpx.litex.engine import add_qpx, add_qpx_sources


class UnitSoC(target.BaseSoC):
    def __init__(self, system, board, f_verilog, **kwargs):
        target.BaseSoC.__init__(self, sys_clk_freq = board.sys_clk_hz,
                                **kwargs)

        # The engine's clock is the board's, for every unit on it.
        self.cd_qpx = ClockDomain()
        self.crg.pll.create_clkout(self.cd_qpx, board.qpx_clk_hz)
        self.platform.add_false_path_constraints(self.crg.cd_sys.clk,
                                                 self.cd_qpx.clk)

        variant = board.units[0].variant
        add_qpx_sources(self.platform, f_verilog, variant)
        add_qpx(self, system, variant, qpx_cd = "qpx")


def main(system, board, f_verilog):
    qpx_cpu.register()
    parser = LiteXArgumentParser(platform = platform.Platform,
                                 description = __doc__)
    parser.set_defaults(cpu_type = "vexiiriscv", cpu_variant = "qpx")
    args = parser.parse_args()

    if len(board.units) != 1:
        die(f"{board.name}: the board carries one unit, "
            f"nodes names {len(board.units)}")

    soc = UnitSoC(system, board, f_verilog, **parser.soc_argdict)
    builder = Builder(soc, **parser.builder_argdict)
    if args.build:
        builder.build(**parser.toolchain_argdict)
    if args.load:
        prog = soc.platform.create_programmer()
        prog.load_bitstream(builder.get_bitstream_filename(mode = "sram"))
