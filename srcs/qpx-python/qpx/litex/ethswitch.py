# SPDX-License-Identifier: GPL-2.0-only
"""An Ethernet switch behind the MAC of a board's PHY: it forwards frames
without preamble and FCS, every internal port looks like a PHY that wants
neither to LiteEth."""

from migen import Cat, ClockDomain, ClockSignal, If, ResetSignal, Signal

from litex.gen import LiteXModule
from litex.soc.interconnect import packet, stream
from litex.soc.interconnect.csr import CSRStorage

from liteeth.common import eth_phy_description
from liteeth.fifo import PacketDropFIFO
from liteeth.mac.core import LiteEthMACCore

DW = 32
FRAME_DEPTH = 1024
FRAMES = 16


class SwitchPort:
    """A port as LiteEth sees a PHY: it sends into sink, receives from source."""
    dw = DW
    rx_clk_freq = 125e6
    tx_clk_freq = 125e6
    with_preamble_crc = False
    with_padding = False
    with_store_and_forward = False
    integrated_ifg_inserter = True

    def __init__(self, link_up):
        self.sink = stream.Endpoint(eth_phy_description(DW))
        self.source = stream.Endpoint(eth_phy_description(DW))
        self.link_up = link_up


class _Core(LiteXModule):
    """inputs[0] and outputs[0] are the uplink, the others the ports of macs."""
    def __init__(self, inputs, macs):
        layout = eth_phy_description(DW)
        self.outputs = []

        # One frame at a time, from the inputs in turn; it never waits.
        frame = stream.Endpoint(layout)
        self.arbiter = arbiter = packet.Arbiter(list(inputs), frame)
        self.comb += frame.ready.eq(1)

        # The destination MAC is complete in the second word of a frame.
        first = Signal(reset=1)
        second = Signal()
        low = Signal(32)
        self.sync += If(frame.valid,
            If(first, low.eq(frame.data)),
            second.eq(first & ~frame.last),
            first.eq(frame.last),
        )
        wire = Cat(low, frame.data[:16])
        da = Cat(*[wire[8*(5 - i):8*(6 - i)] for i in range(6)])
        mcast = low[0]
        hits = [da == mac for mac in macs]

        # Every output takes the frame and discards the one not for it.
        for e in range(len(macs) + 1):
            fifo = PacketDropFIFO(layout, FRAME_DEPTH, FRAMES)
            self.submodules += fifo
            self.outputs.append(fifo.source)
            keep = mcast | ((Cat(*hits) == 0) if e == 0 else hits[e - 1])
            self.comb += [
                frame.connect(fifo.sink, omit={"ready"}),
                fifo.discard.eq((arbiter.grant == e) | (frame.error != 0) |
                                (second & ~keep) | (first & frame.last)),
            ]


class EthSwitch(LiteXModule):
    """macs: per internal port, a fixed MAC or None for one the host writes to a CSR."""
    def __init__(self, phy, macs, sys_clk_freq):
        self.ports = [SwitchPort(phy.link_up) for _ in macs]

        # The clock domains of the ports are sys.
        self.cd_sw_rx = ClockDomain()
        self.cd_sw_tx = ClockDomain()
        self.comb += [
            self.cd_sw_rx.clk.eq(ClockSignal("sys")),
            self.cd_sw_rx.rst.eq(ResetSignal("sys")),
            self.cd_sw_tx.clk.eq(ClockSignal("sys")),
            self.cd_sw_tx.rst.eq(ResetSignal("sys")),
        ]

        mac_sigs = []
        for i, mac in enumerate(macs):
            if mac is None:
                csr = CSRStorage(48, name=f"port{i}_mac")
                setattr(self, f"port{i}_mac", csr)
                mac = csr.storage
            mac_sigs.append(mac)

        self.uplink = uplink = LiteEthMACCore(phy, DW,
                                              with_store_and_forward=True,
                                              sys_clk_freq=sys_clk_freq)
        self.core = core = _Core([uplink.source] +
                                 [port.sink for port in self.ports], mac_sigs)
        self.comb += core.outputs[0].connect(uplink.sink)
        for port, out in zip(self.ports, core.outputs[1:]):
            self.comb += out.connect(port.source)
