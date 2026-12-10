# SPDX-License-Identifier: GPL-2.0-only
"""Our packages of a LiteX BIOS."""

import os

# libqpx<who> is built from the directory <who> of this one.
F_FIRMWARE = "srcs/qpx-platform"


def add_firmware(builder, who):
    """Link our package for the BIOS of <who> into the BIOS a builder makes."""
    f_src = os.path.abspath(os.path.join(F_FIRMWARE, who))
    builder.add_software_package(f"libqpx{who}", f_src)
    builder.add_software_library(f"libqpx{who}", always_link=True)
