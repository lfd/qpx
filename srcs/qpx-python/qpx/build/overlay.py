# SPDX-License-Identifier: GPL-2.0-only
"""The devicetree overlay a Zephyr build needs for a SoC.

The LiteX generator's output, plus the interrupt controller, the machine
timer, the simulator's finish register, the accelerator's node and a ram0
that ends before the identity page.
"""

import re
import shutil
import subprocess
import tempfile
from pathlib import Path

from qpx.lib import IDENTITY_PAGE, die, read_json

# The LiteX generator, an entry point of the install in .venv.
GEN = "litex_json2dts_zephyr"


def generate(f_csr):
    """The generator's own output."""
    f_gen = shutil.which(GEN)
    if f_gen is None:
        die(f"{GEN} is not on PATH - enter the dev shell first")
    with tempfile.TemporaryDirectory() as tmp:
        f_out = Path(tmp) / "overlay"
        try:
            run = subprocess.run([f_gen, "--dts", str(f_out), str(f_csr)],
                                 capture_output=True, text=True)
        except OSError as err:
            die(f"{f_gen}: {err.strerror}")
        if run.returncode:
            die(f"{f_gen}: {run.stderr.strip() or 'failed'}")
        return f_out.read_text()


def with_qpx(overlay, csr, f_dts):
    """Append the accelerator's node with the SoC's addresses substituted."""
    qpx = csr.get("memories", {}).get("qpx")
    irq = csr.get("constants", {}).get("qpx_irq")
    if qpx is None or irq is None:
        die("csr.json: no qpx memory or qpx_irq; this SoC has no engine?")

    try:
        node = Path(f_dts).read_text()
    except OSError as err:
        die(f"{f_dts}: {err.strerror}")
    for key, value in (("__QPX_BASE__", f'{qpx["base"]:#x}'),
                       ("__QPX_SIZE__", f'{qpx["size"]:#x}'),
                       ("__QPX_IRQ__", str(irq))):
        if key not in node:
            die(f"{f_dts}: no {key} to substitute")
        node = node.replace(key, value)
    return overlay + node


def with_soc_nodes(overlay, csr):
    """Append the nodes the generator has no handler for."""
    memories = csr.get("memories", {})
    plic = memories.get("plic")
    clint = memories.get("clint")
    if plic is None or clint is None:
        die("csr.json: no plic or clint memory; this CPU has none?")

    if "&intc0 {" not in overlay:
        overlay += (f'&intc0 {{\n'
                    f'    reg = <{plic["base"]:#x} {plic["size"]:#x}>;\n'
                    f'}};\n')
    # mtime and mtimecmp sit at fixed offsets into the clint window.
    if "&mtimer {" not in overlay:
        overlay += (f'&mtimer {{\n'
                    f'    reg = <{clint["base"] + 0xbff8:#x} 0x8>,\n'
                    f'          <{clint["base"] + 0x4000:#x} 0x8>;\n'
                    f'    reg-names = "mtime", "mtimecmp";\n'
                    f'}};\n')

    finish = csr.get("csr_registers", {}).get("sim_finish_finish")
    if finish is not None:
        overlay += (f'&finish0 {{\n'
                    f'    reg = <{finish["addr"]:#x} {finish["size"] * 4:#x}>;\n'
                    f'    reg-names = "finish";\n'
                    f'}};\n')
    return overlay


def without_identity_page(overlay, csr):
    """Shorten ram0 by its last page, which holds the unit's identity blob."""
    try:
        ram = csr["memories"]["main_ram"]
        reg = f'reg = <{ram["base"]:#x} {ram["size"] - IDENTITY_PAGE:#x}>;'
    except (KeyError, TypeError):
        die("csr.json: no main_ram with a base and a size")
    overlay, n = re.subn(r"(&ram0 \{\n)\s*reg = <[^>]*>;", f"\\1    {reg}",
                         overlay, count=1)
    if not n:
        die(f"{GEN}: no &ram0 reg in its overlay to shorten")
    return overlay


def write(f_csr, f_dts, f_out, cpu_hz=None):
    """The overlay of the SoC in f_csr, with the accelerator's node f_dts."""
    csr = read_json(f_csr)
    overlay = with_soc_nodes(generate(f_csr), csr)
    overlay = with_qpx(overlay, csr, f_dts)
    overlay = without_identity_page(overlay, csr)
    if cpu_hz:
        # Zephyr derives its tick rate from the timebase of cpu@0.
        overlay += f'&cpu0 {{\n    timebase-frequency = <{cpu_hz}>;\n}};\n'
    # An unchanged overlay keeps its mtime, and with it the kernel's configuration.
    if f_out.exists() and f_out.read_text() == overlay:
        return
    f_out.parent.mkdir(parents=True, exist_ok=True)
    f_out.write_text(overlay)
