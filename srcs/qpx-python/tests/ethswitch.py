#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0-only
"""Forwarding rules of qpx.litex.ethswitch, simulated with two internal ports,
and its netlist free of combinational loops."""

import os
import shutil
import subprocess
import sys
import tempfile

from migen import ClockDomain, Signal, run_simulation
from migen.fhdl import verilog
from litex.gen import LiteXModule
from litex.soc.interconnect import stream

from liteeth.common import eth_phy_description
from qpx.litex.ethswitch import DW, FRAME_DEPTH, EthSwitch, _Core

MAC_A = 0x0200000000a1
MAC_B = 0x0200000000b2
MAC_X = 0x0200000000ee
BCAST = 0xffffffffffff
WORD = DW // 8


def frame(da, sa, tag, length=60):
    body = list(da.to_bytes(6, "big")) + list(sa.to_bytes(6, "big"))
    return body + [tag] * (length - len(body))


class Bench:
    def __init__(self):
        self.ins = [stream.Endpoint(eth_phy_description(DW)) for _ in range(3)]
        self.dut = _Core(self.ins, [MAC_A, MAC_B])
        self.got = {"up": [], "a": [], "b": []}


def drive(ep, frames, start=0, idle=0, bad=False):
    """idle: cycles without a word after each word of a frame."""
    for _ in range(start):
        yield
    for f in frames:
        for i in range(0, len(f), WORD):
            chunk = f[i:i + WORD]
            last = i + WORD >= len(f)
            yield ep.valid.eq(1)
            yield ep.data.eq(int.from_bytes(bytes(chunk), "little"))
            yield ep.be.eq((1 << len(chunk)) - 1)
            yield ep.last.eq(last)
            yield ep.error.eq(int(last and bad))
            yield
            while not (yield ep.ready):
                yield
            yield ep.valid.eq(0)
            for _ in range(idle):
                yield
        yield


def collect(ep, out, cycles=4000, slow=False):
    cur = []
    for c in range(cycles):
        yield ep.ready.eq(not slow or c % 2 == 0)
        yield
        if (yield ep.valid) and (yield ep.ready):
            last = (yield ep.last)
            n = (yield ep.be).bit_length() if last else WORD
            cur += list((yield ep.data).to_bytes(WORD, "little")[:n])
            if last:
                out.append(cur)
                cur = []


def run(up_frames, a_frames, b_frames, a_idle=0, slow_up=False, a_takes=True,
        bad_up=False):
    tb = Bench()
    outs = tb.dut.outputs
    gens = [
        drive(tb.ins[0], up_frames, bad=bad_up),
        drive(tb.ins[1], a_frames, idle=a_idle),
        drive(tb.ins[2], b_frames),
        collect(outs[0], tb.got["up"], slow=slow_up),
        collect(outs[2], tb.got["b"]),
    ]
    if a_takes:
        gens.append(collect(outs[1], tb.got["a"]))
    run_simulation(tb.dut, gens)
    return tb


class _LoopPhy:
    dw = 8

    def __init__(self):
        self.sink = stream.Endpoint(eth_phy_description(8))
        self.source = stream.Endpoint(eth_phy_description(8))
        self.link_up = Signal()


class _LoopTop(LiteXModule):
    """Every ready follows its valid, as the PCS's does."""
    def __init__(self):
        self.cd_sys = ClockDomain()
        self.cd_eth_rx = ClockDomain()
        self.cd_eth_tx = ClockDomain()
        self.phy = _LoopPhy()
        self.comb += self.phy.sink.ready.eq(self.phy.sink.valid)
        self.sw = EthSwitch(self.phy, [MAC_A, None], 125e6)
        for port in self.sw.ports:
            self.comb += port.source.ready.eq(port.source.valid)


def loops():
    """The UNOPTFLAT lines Verilator reports, or None without Verilator."""
    if shutil.which("verilator") is None:
        return None
    top = _LoopTop()
    phy = top.phy
    ios = {phy.sink.valid, phy.sink.ready, phy.sink.data, phy.sink.last,
           phy.source.valid, phy.source.data, phy.source.last}
    with tempfile.TemporaryDirectory() as d:
        f_v = os.path.join(d, "top.v")
        verilog.convert(top, ios=ios).write(f_v)
        run = subprocess.run(["verilator", "--lint-only", "-Wno-fatal",
                              "-Wno-lint", "-Wno-style", "-Wwarn-UNOPTFLAT",
                              "--top-module", "top", f_v],
                             capture_output=True, text=True)
    return [l for l in run.stderr.splitlines()
            if l.startswith("%Warning-UNOPTFLAT")]


failed = 0


def check(cond, what):
    global failed
    print(("ok    " if cond else "FAIL  ") + what)
    failed += not cond


def main():
    f = frame(MAC_A, MAC_X, 1)
    tb = run([f], [], [])
    check(tb.got == {"up": [], "a": [f], "b": []}, "uplink unicast to A reaches A alone")

    f = frame(MAC_X, MAC_X, 2)
    tb = run([f], [], [])
    check(tb.got == {"up": [], "a": [], "b": []}, "uplink unicast to an unknown MAC is dropped")

    f = frame(BCAST, MAC_X, 3)
    tb = run([f], [], [])
    check(tb.got == {"up": [], "a": [f], "b": [f]}, "uplink broadcast reaches A and B")

    f = frame(MAC_B, MAC_A, 4)
    tb = run([], [f], [])
    check(tb.got == {"up": [], "a": [], "b": [f]}, "A to B stays inside")

    f = frame(MAC_X, MAC_A, 5)
    tb = run([], [f], [])
    check(tb.got == {"up": [f], "a": [], "b": []}, "A to an unknown MAC leaves by the uplink")

    f = frame(BCAST, MAC_B, 6)
    tb = run([], [], [f])
    check(tb.got == {"up": [f], "a": [f], "b": []}, "B broadcast reaches uplink and A, not B")

    f = frame(MAC_A, MAC_A, 7)
    tb = run([], [f], [])
    check(tb.got == {"up": [], "a": [], "b": []}, "A to its own MAC is dropped")

    f = frame(MAC_A, MAC_X, 8, 61)
    tb = run([f], [], [])
    check(tb.got["a"] == [f], "a frame that ends inside a word keeps its length")

    fu = frame(MAC_A, MAC_X, 9, 200)
    fb = frame(MAC_A, MAC_B, 10, 200)
    tb = run([fu], [], [fb])
    check(sorted(tb.got["a"]) == sorted([fu, fb]) and not tb.got["b"],
          "uplink and B to A at once both arrive whole")

    f = frame(MAC_A, MAC_X, 11)
    tb = run([f], [], [], bad_up=True)
    check(tb.got["a"] == [], "a frame the uplink marks as bad is dropped")

    fa = frame(MAC_X, MAC_A, 12, 200)
    fb = frame(MAC_X, MAC_B, 13, 200)
    tb = run([], [fa], [fb], a_idle=3)
    check(sorted(tb.got["up"]) == sorted([fa, fb]),
          "A a word every fourth cycle and B, both to the uplink, arrive whole")

    fb = [frame(BCAST, MAC_B, 14), frame(BCAST, MAC_B, 15)]
    tb = run([], [], fb, slow_up=True)
    check(tb.got["up"] == fb and tb.got["a"] == fb,
          "B broadcasts with a slow uplink reach uplink and A whole")

    many = [frame(BCAST, MAC_X, 20 + i) for i in range(4)]
    tb = run(many, [], [])
    check(tb.got["a"] == many and tb.got["b"] == many,
          "back-to-back uplink broadcasts all arrive in order")

    fb = [frame(BCAST, MAC_B, 30 + i) for i in range(3)]
    tb = run([], [], fb, a_takes=False)
    check(tb.got["up"] == fb,
          "B broadcasts reach the uplink while A takes nothing")

    fu = [frame(BCAST, MAC_X, 40 + i, 1000) for i in range(6)]
    fb = frame(MAC_X, MAC_B, 50)
    check(sum(len(f) for f in fu) > FRAME_DEPTH * WORD, "six frames exceed a buffer")
    tb = run(fu, [], [fb], a_takes=False)
    check(tb.got["b"] == fu and tb.got["up"] == [fb],
          "uplink broadcasts past A's buffer reach B, and B the uplink")

    found = loops()
    if found is None:
        print("skip  no verilator, no check for combinational loops")
    else:
        check(not found, "no combinational loop with a PHY whose ready follows valid")
        for l in found:
            print("      " + l)

    print(f"{'FAIL' if failed else 'PASS'}: {failed} failed")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
