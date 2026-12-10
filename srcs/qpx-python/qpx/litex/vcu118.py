# SPDX-License-Identifier: GPL-2.0-only
"""The VCU118: a board top with a coprocessor, and one unit beside it."""

from migen import Case, ClockDomain, If, Instance, Signal
from migen.fhdl.specials import Tristate
from migen.genlib.cdc import MultiReg
from migen.genlib.resetsync import AsyncResetSynchronizer

from litex.build.generic_platform import IOStandard, Misc, Pins, Subsignal
from litex.build.parser import LiteXArgumentParser
from litex.build.xilinx import VivadoProgrammer, XilinxUSPPlatform
from litex.gen import LiteXModule
from litex.soc.cores.clock import USIDELAYCTRL, USMMCM
from litex.soc.cores.led import LedChaser
from litex.soc.integration.soc_core import SoCCore
from litex.soc.interconnect.csr import CSRField, CSRStatus, CSRStorage
from litex_boards.platforms import xilinx_vcu118

from litedram.modules import EDY4016A
from litedram.phy import usddrphy
from liteeth.phy.serial.basex.wrappers.us_lvds import US_LVDS_1000BASEX

from litespi.modules import MT25QU01G
from litespi.opcodes import SpiNorFlashOpCodes
from litespi.phy.generic import LiteSPIXilinxUSPHY

from qpx.lib import die
from qpx.litex import cpu as qpx_cpu
from qpx.litex.etherbone import DHCP_CLIENT_PORT, EtherboneAddress
from qpx.litex.ethswitch import EthSwitch
from qpx.litex.units import UnitSoC, add_units, builders

IODELAY_HZ = 500e6
DRAM_SIZE = 0x40000000
ETH_PHY_ADDR = 3
# The primary flash, as Vivado names it.
FLASH_PART = "mt25qu01g-spi-x1_x2_x4"

# The DP83867 speaks SGMII over LVDS SelectIO in an HP bank.
_eth_io = [
    ("eth_clocks", 0,
        Subsignal("p", Pins("AT22")),
        Subsignal("n", Pins("AU22")),
        IOStandard("LVDS"),
        Misc("DIFF_TERM=TRUE"),
    ),
    ("eth", 0,
        Subsignal("rst_n", Pins("BA21"), IOStandard("LVCMOS18")),
        Subsignal("int_n", Pins("AR24"), IOStandard("LVCMOS18")),
        Subsignal("mdio", Pins("AR23"), IOStandard("LVCMOS18")),
        Subsignal("mdc", Pins("AV23"), IOStandard("LVCMOS18")),
        Subsignal("rx_p", Pins("AU24"), IOStandard("LVDS"), Misc("DIFF_TERM=TRUE")),
        Subsignal("rx_n", Pins("AV24"), IOStandard("LVDS"), Misc("DIFF_TERM=TRUE")),
        Subsignal("tx_p", Pins("AU21"), IOStandard("LVDS")),
        Subsignal("tx_n", Pins("AV21"), IOStandard("LVDS")),
    ),
]


class Platform(xilinx_vcu118.Platform):
    def __init__(self, toolchain="vivado"):
        io = [e for e in xilinx_vcu118._io if e[0] not in ("eth_clocks", "eth")]
        XilinxUSPPlatform.__init__(self, "xcvu9p-flga2104-2-e", io + _eth_io,
                                   xilinx_vcu118._connectors,
                                   toolchain=toolchain)

    def do_finalize(self, fragment):
        xilinx_vcu118.Platform.do_finalize(self, fragment)
        self.add_period_constraint(
            self.lookup_request("eth_clocks", loose=True), 1e9/625e6)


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


def _mdio_write(reg, data):
    return ((0xffffffff << 32) | (0b01 << 30) | (0b01 << 28) |
            (ETH_PHY_ADDR << 23) | (reg << 18) | (0b10 << 16) | data)


class _MDIO(LiteXModule):
    """LiteEthPHYMDIO's CSRs, after enabling the DP83867's 625 MHz clock."""

    def __init__(self, pads, phy_reset, sys_clk_freq, wait_time=0.25,
                 mdc_freq=1e6):
        self._w = CSRStorage(name="w", fields=[
            CSRField("mdc", size=1),
            CSRField("oe", size=1),
            CSRField("w", size=1)])
        self._r = CSRStatus(name="r", fields=[CSRField("r", size=1)])

        # SGMIICTL1 (0xD3) bit 14, through REGCR/ADDAR.
        frames = [_mdio_write(reg, val) for reg, val in [
            (0x0d, 0x001f),
            (0x0e, 0x00d3),
            (0x0d, 0x401f),
            (0x0e, 0x4000),
        ]]
        half = max(1, int(sys_clk_freq/(2*mdc_freq)))
        wait_cycles = int(wait_time*sys_clk_freq)

        # Reset-less: the clock this enables resets the SoC.
        timer = Signal(max=wait_cycles + 1, reset_less=True)
        done = Signal(reset_less=True)
        active = Signal(reset_less=True)
        idx = Signal(max=len(frames) + 1, reset_less=True)
        bitcnt = Signal(7, reset_less=True)
        div = Signal(max=half + 1, reset_less=True)
        mdc = Signal(reset_less=True)
        shreg = Signal(64, reset_less=True)
        own = Signal()

        self.comb += own.eq(~phy_reset & (timer == wait_cycles) & ~done)
        self.sync += [
            If(~phy_reset & (timer != wait_cycles), timer.eq(timer + 1)),
            If(own,
                If(~active,
                    Case(idx, {i: shreg.eq(f) for i, f in enumerate(frames)}),
                    bitcnt.eq(64),
                    div.eq(half - 1),
                    mdc.eq(0),
                    active.eq(1)
                ).Elif(div == 0,
                    div.eq(half - 1),
                    mdc.eq(~mdc),
                    If(mdc,
                        shreg.eq(shreg << 1),
                        bitcnt.eq(bitcnt - 1),
                        If(bitcnt == 1,
                            active.eq(0),
                            idx.eq(idx + 1),
                            If(idx == len(frames) - 1, done.eq(1))
                        )
                    )
                ).Else(
                    div.eq(div - 1)
                )
            )
        ]

        data_w = Signal()
        data_oe = Signal()
        data_r = Signal()
        self.comb += If(own,
            pads.mdc.eq(mdc),
            data_oe.eq(active),
            data_w.eq(shreg[63]),
        ).Else(
            pads.mdc.eq(self._w.fields.mdc),
            data_oe.eq(self._w.fields.oe),
            data_w.eq(self._w.fields.w),
        )
        self.specials += MultiReg(data_r, self._r.fields.r)
        self.specials += Tristate(pads.mdio, data_w, data_oe, data_r)


class _PadsWithout:
    def __init__(self, pads, exclude):
        for f in pads.layout:
            if f[0] not in exclude:
                setattr(self, f[0], getattr(pads, f[0]))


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

        eth_pads = platform.request("eth")
        self.ethphy = US_LVDS_1000BASEX(
            pads=_PadsWithout(eth_pads, ["mdio", "mdc"]),
            refclk_or_clk_pads=platform.request("eth_clocks"),
            sys_clk_freq=board.sys_clk_hz,
            speedgrade=-2,
            usp=True,
            iodelay_clk_freq=IODELAY_HZ,
            pcs_kwargs={"sgmii": True})
        self.ethphy.mdio = _MDIO(eth_pads, self.ethphy.phy_reset,
                                 board.sys_clk_hz)
        platform.add_false_path_constraints(self.crg.cd_sys.clk,
                                            self.ethphy.crg.cd_eth_rx.clk,
                                            self.ethphy.crg.cd_eth_tx.clk)
        # A port per unit, then Etherbone's.
        self.etherbone_address = address = EtherboneAddress("sw")
        self.ethswitch = EthSwitch(self.ethphy,
                                   [None] * len(units) + [address.mac],
                                   board.sys_clk_hz)
        # A UDP port that takes nothing loses its packets and stalls no other.
        port = self.ethswitch.ports[len(units)]
        port.with_store_and_forward = True
        self.add_etherbone(phy=port, phy_cd="sw",
                           mac_address=address.mac, ip_address=address.ip,
                           with_timing_constraints=False)
        address.add_dhcp(self.ethcore_etherbone.udp.crossbar.get_port(
            DHCP_CLIENT_PORT, dw=32, cd="etherbone"), board.sys_clk_hz)

        self.leds = LedChaser(pads=platform.request_all("user_led"),
                              sys_clk_freq=board.sys_clk_hz)

        add_units(self, units, self.ethswitch.ports, "sw")


def main(system, board, f_verilog):
    qpx_cpu.register()
    parser = LiteXArgumentParser(platform=Platform, description=__doc__)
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

    platform = Platform()
    unit = UnitSoC(platform, system, board, board.units[0], f_verilog,
                   **parser.soc_argdict)
    top = BoardSoC(platform, board, [unit])

    unit_builder, top_builder = builders(top, unit, parser, args.output_dir)
    if args.build:
        unit_builder.build()
        top_builder.build(**parser.toolchain_argdict)
    if args.load:
        prog = platform.create_programmer()
        prog.load_bitstream(top_builder.get_bitstream_filename(mode="sram"))
