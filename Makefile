# The short commands of a QPX tree; tools/qpx-build does the work.
# `make help` lists what QPX_CONFIG, BOARD and CPU_TYPE take.

# One machine per bundle: configs/<name>/ holds system, layout, calib, demos.
QPX_CONFIG ?= surface17
# Follows from QPX_CONFIG; set it to reach a system outside configs/.
QPX_SYSTEM ?= configs/$(QPX_CONFIG)/system.toml

# A [board.<name>] of the system; empty is all of them.
BOARD ?=

# The CPU of a simulated unit: vexiiriscv or qemu.
CPU_TYPE ?= vexiiriscv

# Passed to the LiteX target of the platform.
EXTRA_ARGS ?=
BUILD_DIR  ?= build
PYTHON     ?= python

BUILD := tools/qpx-build --system $(QPX_SYSTEM) --build-dir $(BUILD_DIR) \
         --cpu-type $(CPU_TYPE) $(if $(BOARD),--board $(BOARD))
NET   := tools/qpx-net --system $(QPX_SYSTEM) --build-dir $(BUILD_DIR)

QEMU_BUILD := srcs/litex/litex/litex/build/sim/qemu/build_qemu_litex.py

.DEFAULT_GOAL := all
.PHONY: all sim bitstream load help setup qemu clean check-taps tap-create tap-destroy

# all stops short of compiling the simulator; sim compiles and runs it.
all sim bitstream load help:
	@$(BUILD) $@ -- $(EXTRA_ARGS)

setup:
	cd srcs/litex && $(PYTHON) litex/litex_setup.py --init --install
	$(PYTHON) $(QEMU_BUILD) --no-build

qemu:
	$(PYTHON) $(QEMU_BUILD) --no-clone --no-update --no-patch

clean:
	rm -rf $(BUILD_DIR)

check-taps:
	$(NET) status

tap-create:
	$(NET) create

tap-destroy:
	$(NET) destroy
