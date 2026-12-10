# SPDX-License-Identifier: GPL-2.0-only
"""Where a build lands, and the platforms of a system: one LiteX SoC each."""

import os
import subprocess
import sys
from pathlib import Path

from qpx.build import net
from qpx.lib import die, say

NPROC = os.cpu_count() or 1


def run(*cmd, env=None, cwd=None, check=True):
    """Run a command of the build; a failure ends the build."""
    cmd = [str(c) for c in cmd]
    try:
        ret = subprocess.run(cmd, env=env, cwd=cwd).returncode
    except OSError as err:
        die(f"{cmd[0]}: {err.strerror}")
    if check and ret:
        die(f"{' '.join(cmd)}: failed with {ret}")
    return ret


def make(*args):
    """A make of its own, outside the jobserver of a make that called us."""
    env = {k: v for k, v in os.environ.items()
           if k not in ("MAKEFLAGS", "MFLAGS", "MAKELEVEL")}
    run("make", f"-j{NPROC}", *args, env=env)


def mcs(data, at=0):
    """data at an address of a flash, as the Intel HEX records of an .mcs."""
    def record(kind, addr, payload):
        body = bytes([len(payload), addr >> 8, addr & 0xff, kind]) + payload
        return f":{body.hex().upper()}{-sum(body) & 0xff:02X}\n"

    out = ""
    for k in range(0, len(data), 16):
        addr = at + k
        if k == 0 or not addr & 0xffff:
            out += record(4, 0, (addr >> 16).to_bytes(2, "big"))
        out += record(0, addr & 0xffff, data[k:k + 16])
    return out + record(1, 0, b"")


class Tree:
    """The build directory and the sources it is made from."""

    SRC_ENGINE = Path("srcs/qpx-ee/scala")
    SRC_QSIM = Path("srcs/qpx-qsim")
    SRC_VSIM = Path("srcs/qpx-vsim")
    SRC_LIBQUANTUM = Path("srcs/libquantum")
    DEMOS_MK = Path("configs/Makefile")
    SRC_LITEX = Path("srcs/litex")
    QEMU_BUILD = SRC_LITEX / "litex/litex/build/sim/qemu/build_qemu_litex.py"

    ZEPHYR_WS = Path("srcs/zephyr")
    ZEPHYR_SRC = ZEPHYR_WS / "zephyr"
    ZEPHYR_ROOT = Path("srcs/qpx-zephyr")
    ZEPHYR_APP = ZEPHYR_ROOT / "app"
    ZEPHYR_BOARD = "qpx"

    def __init__(self, f_build):
        self.f_build = Path(f_build)
        self.f_stamp = self.f_build / ".system"
        self.f_qpx = self.f_build / "qpx"
        self.f_verilog = self.f_qpx / "verilog"
        self.f_dts = self.f_qpx / "qpx.dtsi"
        self.f_demos = self.f_qpx / "demos"
        self.qpx = self.f_qpx / "stage" / "bin" / "qpx"
        self.qpx_ee = self.f_qpx / "stage" / "bin" / "qpx-ee"
        self.f_gen_c = (self.f_build / "generated" / "c").resolve()
        self.f_gen_py = self.f_build / "generated" / "python"
        self.f_libquantum = self.f_build / "libquantum"
        self.f_qsim = self.f_build / "qsim"


class Platform:
    """One LiteX SoC of the system and what is built against its csr.json."""

    # What the kernel is told its clock is; the SoC's own rate if None.
    cpu_hz = None
    # Whether a unit's memory is preloaded with its identity blob.
    PRELOAD = False

    def __init__(self, tree, system, name):
        self.tree = tree
        self.system = system
        self.name = name
        self.f_dir = tree.f_build / name
        self.f_csr = self.f_dir / "csr.json"
        self.f_zephyr = self.f_dir / "zephyr"
        self.f_overlay = self.f_zephyr / "qpx.overlay"
        self.f_kernel = self.f_zephyr / "build" / "zephyr" / "zephyr.bin"
        self.f_tftp = self.f_dir / "tftp"

    def say(self, msg):
        say(f"{self.name}: {msg}")

    def litex(self, *args, check=True):
        """The platform's LiteX target, one SoC per process."""
        env = dict(os.environ, GEN_C=str(self.tree.f_gen_c))
        return run(sys.executable, "-m", self.MODULE,
                   "--system", self.system.f_system,
                   "--build-dir", self.tree.f_build,
                   *self.litex_args(), *args, env=env, check=check)


class Sim(Platform):
    """Every unit of the system in one Verilator simulation."""

    MODULE = "qpx.litex.sim"
    PRELOAD = True
    CPUS = {"vexiiriscv": "qpx", "qemu": "rv32"}

    QEMU_RAM_SIZE = 0x01000000

    def __init__(self, tree, system, cpu_type, extra):
        super().__init__(tree, system, "sim")
        if cpu_type not in self.CPUS:
            die(f"no CPU type '{cpu_type}' ({', '.join(self.CPUS)})")
        if system.sim is None:
            die(f"{system.f_system}: no [sim] to simulate the system with")
        self.cpu_type = cpu_type
        self.extra = extra
        # QEMU keeps time by itself; the verilated CPU is told a kernel clock.
        if cpu_type != "qemu":
            self.cpu_hz = system.sim_cpu_hz

    def units(self):
        return self.system.units

    def litex_args(self):
        args = ["--cpu-type", self.cpu_type,
                "--cpu-variant", self.CPUS[self.cpu_type],
                "--with-ethernet",
                "--qpx-vsim", self.tree.SRC_VSIM.resolve(),
                "--uart-tcp",
                "--sim-speed",
                "--sim-speed-interval", 5,
                "--jobs", NPROC]
        if self.cpu_type == "qemu":
            args += ["--integrated-main-ram-size", hex(self.QEMU_RAM_SIZE)]
        else:
            args += ["--with-sdram", "--sdram-module", self.system.sim_sdram,
                     "--cpu-hz", self.system.sim_cpu_hz]
        return args + self.extra

    def soc(self):
        self.litex("--no-compile")

    def start(self):
        """Compile the simulator and run it on a host network of its own."""
        images = self.f_dir / "images_{unit}.json"
        f_net = self.f_dir / "net"
        try:
            net.up(self.system, f_net, self.f_tftp)
            return self.litex("--sdram-init", images, check=False)
        finally:
            net.down(self.system, f_net)


class Board(Platform):
    """A [board.<name>] of the system."""

    MODULE = "qpx.litex.board"

    def __init__(self, tree, system, board, extra):
        super().__init__(tree, system, board.name)
        self.board = board
        self.extra = extra

    def units(self):
        return self.board.units

    def litex_args(self):
        return ["--board", self.name, *self.extra]

    def soc(self):
        self.litex("--build", "--no-compile")

    def bitstream(self):
        self.litex("--build")

    def load(self):
        self.litex("--load")

    def flash(self):
        """Write the board's identity record to its flash."""
        f_mcs = self.f_dir / "identity.mcs"
        f_mcs.parent.mkdir(parents=True, exist_ok=True)
        f_mcs.write_text(mcs(self.board.identity()))
        self.litex("--flash", f_mcs)
