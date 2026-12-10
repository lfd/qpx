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

BUILD := tools/qpx-build --system $(QPX_SYSTEM) --build-dir $(BUILD_DIR) \
         --cpu-type $(CPU_TYPE) $(if $(BOARD),--board $(BOARD))

.DEFAULT_GOAL := all
.PHONY: all sim bitstream load flash help setup clean

# setup is once per checkout: LiteX, QEMU and Zephyr's workspace.
# all stops short of compiling the simulator; sim compiles it, sets up the
# host network with sudo, runs the simulator and takes the network down.
all sim bitstream load flash help setup:
	@$(BUILD) $@ -- $(EXTRA_ARGS)

clean:
	rm -rf $(BUILD_DIR)
