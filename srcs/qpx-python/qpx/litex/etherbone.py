# SPDX-License-Identifier: GPL-2.0-only
"""The address of a board's Etherbone: a MAC the coprocessor writes, an IP DHCP assigns."""

from migen import If, Signal
from migen.genlib.cdc import MultiReg

from litex.gen import LiteXModule
from litex.soc.interconnect.csr import CSR, CSRField, CSRStatus, CSRStorage

from liteeth.core.dhcp import LiteEthDHCP

DHCP_CLIENT_PORT = 68


class EtherboneAddress(LiteXModule):
    """mac and ip are in the clock domains of the switch; cd is "sw"."""

    def __init__(self, cd):
        self._mac = CSRStorage(48, name="mac")
        self._start = CSR(name="start")
        self._status = CSRStatus(name="status", fields=[
            CSRField("done", size=1),
            CSRField("timeout", size=1)])
        self._ip = CSRStatus(32, name="ip")

        self.mac = Signal(48)
        self.ip = Signal(32)
        self.cd = cd
        self.specials += MultiReg(self._mac.storage, self.mac,
                                  odomain=f"{cd}_tx")

    def add_dhcp(self, udp_port, sys_clk_freq):
        """A write to start asks for an address through udp_port."""
        self.dhcp = dhcp = LiteEthDHCP(udp_port, sys_clk_freq)
        timeout = Signal()
        self.comb += [
            dhcp.mac_address.eq(self._mac.storage),
            dhcp.start.eq(self._start.re),
            self._status.fields.done.eq(dhcp.done),
            self._status.fields.timeout.eq(timeout),
            self._ip.status.eq(dhcp.ip_address),
            # With its address, the client takes what its port receives and drops it.
            If(dhcp.done, dhcp.rx.ack.eq(1)),
        ]
        self.sync += [
            If(dhcp.timeout, timeout.eq(1)),
            If(self._start.re, timeout.eq(0)),
        ]
        self.specials += MultiReg(dhcp.ip_address, self.ip,
                                  odomain=f"{self.cd}_rx")
