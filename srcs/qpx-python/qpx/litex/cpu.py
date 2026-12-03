# SPDX-License-Identifier: GPL-2.0-only
"""The control plane's CPU: VexiiRiscv with a `qpx` variant."""

from litex.soc.cores import cpu
from litex.soc.cores.cpu.vexiiriscv.core import VexiiRiscv

from qpx.litex.engine import QPX_IRQ

QPX_VEXII_ARGS = " ".join([
    "--with-btb --with-ras --with-gshare",
    "--fetch-l1-ways=4 --fetch-l1-mem-data-width-min=64",
    "--lsu-l1-ways=4 --lsu-l1-mem-data-width-min=64",
    "--pmp-size=8",
])
QPX_ISA = ["a", "u"]


class VexiiRiscvQPX(VexiiRiscv):
    # LiteX takes the CPU's software directory from where its class is defined.
    __module__ = VexiiRiscv.__module__
    variants = VexiiRiscv.variants + ["qpx"]

    @property
    def reserved_interrupts(self):
        return {**super().reserved_interrupts, "qpx": QPX_IRQ}

    @staticmethod
    def args_read(args):
        if args.cpu_variant == "qpx":
            args.isa = args.isa + QPX_ISA
            args.vexii_args = f"{QPX_VEXII_ARGS} {args.vexii_args}"
        VexiiRiscv.args_read(args)


def register():
    """Takes the place of the VexiiRiscv that LiteX collected."""
    cpu.CPUS["vexiiriscv"] = VexiiRiscvQPX
