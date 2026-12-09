# SPDX-License-Identifier: GPL-2.0-only
"""One board of a system through the LiteX target of its type.

Options this module does not know go to the target, as --build and --load do.
"""

import argparse
import importlib
import sys
from pathlib import Path

from qpx.lib import add_system_arg, die, note, read_system


def main():
    p = argparse.ArgumentParser(
        description=__doc__, allow_abbrev=False,
        formatter_class=argparse.RawDescriptionHelpFormatter)
    add_system_arg(p)
    p.add_argument("--board", required=True,
                   help="a [board.<name>] of the system")
    p.add_argument("--build-dir", default="build",
                   help="where the netlists are and the board lands")
    args, rest = p.parse_known_args()

    system = read_system(args.system)
    board = system.boards.get(args.board)
    if board is None:
        die(f"{args.system}: no board '{args.board}' "
            f"({', '.join(system.boards)})")
    if board.qpx_clk_hz != system.tick_hz:
        note(f"{board.name}: the engine runs at {board.qpx_clk_hz} Hz, "
             f"tick_hz is {system.tick_hz}")

    f_build = Path(args.build_dir)
    sys.argv[1:] = ["--output-dir", str(f_build / board.name), *rest]
    top = importlib.import_module(f"qpx.litex.{board.type}")
    top.main(system, board, f_build / "qpx" / "verilog")
    return 0


if __name__ == "__main__":
    sys.exit(main())
