# SPDX-License-Identifier: GPL-2.0-only
"""The steps of a build, in the order they run."""

import json
import shutil
import struct
import sys

from qpx.build import overlay as dt_overlay
from qpx.build.platform import make, run
from qpx.lib import IDENTITY_PAGE, die, read_json, say

ZEPHYR_MANIFEST_URL = "https://github.com/zephyrproject-rtos/zephyr"
ZEPHYR_MANIFEST_REV = "e912f812199b9baa4e5b72b7edcf6a9c6064d841"


def tools(tree, system):
    """qpx-ee and qpx, staged into the build directory."""
    make("-C", tree.SRC_ENGINE, f"BUILD_DIR={tree.f_qpx.resolve()}")


def generate(tree, system):
    """The headers, the Python modules, the dts node and the netlists."""
    f_system = system.f_system
    tree.f_stamp.parent.mkdir(parents=True, exist_ok=True)
    stamp = f"{f_system.resolve()}\n"
    if not tree.f_stamp.exists() or tree.f_stamp.read_text() != stamp:
        tree.f_stamp.write_text(stamp)

    run(tree.qpx, "gen", "python", "-o", f"{tree.f_gen_py}/")
    run(tree.qpx_ee, "gen", "python", "-o", f"{tree.f_gen_py}/")
    run(tree.qpx, "gen", "cheaders", "-o", tree.f_gen_c)
    run(tree.qpx_ee, "gen", "cheaders", "--system", f_system,
        "-o", tree.f_gen_c)
    run(tree.qpx_ee, "gen", "dts", "--system", f_system, "-o", tree.f_dts)
    run(tree.qpx_ee, "gen", "verilog", "--system", f_system,
        "-o", tree.f_verilog)


def qsim(tree, system):
    """libquantum and the quantum model services."""
    if not (tree.f_libquantum / "build.ninja").exists():
        run("meson", "setup", tree.f_libquantum, tree.SRC_LIBQUANTUM)
    run("ninja", "-C", tree.f_libquantum)
    make("-C", tree.SRC_QSIM, f"BUILD_DIR={tree.f_qsim.resolve()}",
         f"LIBQUANTUM={tree.f_libquantum.resolve()}")


def demos(tree, system):
    """The bundle's demo programs, assembled."""
    make("-f", tree.DEMOS_MK,
         f"QPX_SYSTEM={system.f_system}",
         f"QPX_LAYOUT={system.f_layout or ''}",
         f"QPX_CALIB={system.f_calib or ''}",
         f"QPX_DIR={tree.f_qpx}",
         f"SYSTEM_STAMP={tree.f_stamp}")


def setup(tree):
    """What a checkout needs once: LiteX, QEMU and Zephyr's workspace."""
    say("setup: litex")
    run(sys.executable, "litex/litex_setup.py", "--init", "--install",
        cwd=tree.SRC_LITEX)

    say("setup: qemu")
    run(sys.executable, tree.QEMU_BUILD)

    say("setup: zephyr")
    if shutil.which("west") is None:
        run("pip", "install", "west")
    # An existing manifest repository is adopted as it is; a fresh clone is pinned.
    if not (tree.ZEPHYR_WS / ".west" / "config").exists():
        shutil.rmtree(tree.ZEPHYR_WS / ".west", ignore_errors=True)
        if (tree.ZEPHYR_SRC / ".git").exists():
            run("west", "init", "-l", tree.ZEPHYR_SRC)
        else:
            run("west", "init", "-m", ZEPHYR_MANIFEST_URL, tree.ZEPHYR_WS)
            run("git", "-C", tree.ZEPHYR_SRC, "checkout", "--detach",
                ZEPHYR_MANIFEST_REV)
    run("west", "update", cwd=tree.ZEPHYR_WS)
    run("pip", "install", "-r",
        tree.ZEPHYR_SRC / "scripts" / "requirements.txt")


def check(tree):
    """A build needs what setup leaves behind."""
    try:
        import litex  # noqa: F401
    except ImportError:
        die("no litex in this Python - enter the dev shell (direnv allow, "
            "or: nix develop) and run 'make setup'")
    if not (tree.ZEPHYR_WS / ".west" / "config").exists():
        die(f"no west workspace in {tree.ZEPHYR_WS} - run 'make setup'")


def soc(p):
    """The SoC without its compile: the csr.json everything else reads."""
    p.soc()


def overlay(p):
    dt_overlay.write(p.f_csr, p.tree.f_dts, p.f_overlay, p.cpu_hz)


def zephyr(p):
    """The control-plane kernel; west decides what is out of date."""
    tree = p.tree
    # A configured build keeps its arguments; passing them again reconfigures.
    if (p.f_zephyr / "build" / "CMakeCache.txt").exists():
        run("west", "build", "-d", p.f_zephyr / "build")
        return
    run("west", "build", "-b", tree.ZEPHYR_BOARD,
        "-d", p.f_zephyr / "build", tree.ZEPHYR_APP, "--",
        f"-DBOARD_ROOT={tree.ZEPHYR_ROOT.resolve()}",
        f"-DDTS_ROOT={tree.ZEPHYR_ROOT.resolve()}",
        f"-DDTC_OVERLAY_FILE={p.f_overlay.resolve()}",
        f"-DQPX_GENERATED={tree.f_gen_c}")


def main_ram(p):
    try:
        ram = read_json(p.f_csr)["memories"]["main_ram"]
        return ram["base"], ram["size"]
    except (KeyError, TypeError):
        die(f"{p.f_csr}: no main_ram with a base and a size")


def tftp(p):
    """The kernel and its boot.json, for netboot."""
    base, _ = main_ram(p)
    p.f_tftp.mkdir(parents=True, exist_ok=True)
    shutil.copy(p.f_kernel, p.f_tftp / "zephyr.bin")
    (p.f_tftp / "boot.json").write_text(
        json.dumps({"zephyr.bin": f"{base:#010x}"}) + "\n")


def identity(p):
    """Each unit's identity blob, and the map that preloads it."""
    base, size = main_ram(p)
    at = base + size - IDENTITY_PAGE
    for u in p.units():
        try:
            mac = bytes(int(b, 16) for b in u.mac.split(":"))
        except (AttributeError, ValueError):
            mac = b""
        if len(mac) != 6:
            die(f"{p.system.f_system}: unit {u.id}: {u.mac!r} is not a MAC")
        f_blob = p.f_dir / f"identity_{u.id}.bin"
        f_blob.write_bytes(struct.pack("<4sH6s", b"QPXU", u.id, mac))
        if p.PRELOAD:
            u.images(p.f_dir).write_text(json.dumps({
                str(f_blob.resolve()): hex(at),
            }, indent=2) + "\n")
    p.say(f"{len(p.units())} identity blobs, placed at {at:#x}")


COMMON = (tools, generate, qsim, demos)
PLATFORM = (soc, overlay, zephyr, tftp, identity)


def common(tree, system, only=None):
    for step in COMMON:
        if only in (None, step.__name__):
            say(f"common: {step.__name__}")
            step(tree, system)


def platform(p, only=None):
    for step in PLATFORM:
        if only in (None, step.__name__):
            p.say(step.__name__)
            step(p)
