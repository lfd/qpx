# QPX build and simulation entry points; every knob is above QPX_BUNDLE.

# sim, or one of SUPPORTED_BOARDS further down.
TARGET ?= sim
#TARGET ?= vcu118

CPU_TYPE    := vexiiriscv
CPU_VARIANT := qpx
#CPU_TYPE    := qemu
#CPU_VARIANT := rv32

# One machine per bundle: configs/<name>/ holds system, layout, calib, demos.
#QPX_CONFIG ?= single
#QPX_CONFIG ?= demo
QPX_CONFIG ?= surface17
# Follows from QPX_CONFIG; set it to reach a system outside configs/.
QPX_SYSTEM ?= configs/$(QPX_CONFIG)/system.toml

# Boards only: the variant of unit a bitstream is for, as the system names it.
VARIANT ?= 2q2c

# Verilator threads for the simulation.
SIM_THREADS ?= 1

# SDRAM chip of a simulated unit; main_ram at 32 bits:
#   EM638325     8 MiB (0x00800000)
#   MT48LC4M16   16 MiB (0x01000000)
#   W9812G6JB    32 MiB (0x02000000)
#   MT48LC16M16  64 MiB (0x04000000)
#   MT48LC32M8   128 MiB (0x08000000)
SIM_SDRAM := MT48LC4M16
QEMU_RAM_SIZE := 0x01000000

# The sys clock is the system's tick_hz over this. 4 is a board, 1 is cheap.
QPX_CLK_RATIO ?= 1

# What the kernel is told its clock is; empty leaves it the SoC's rate.
ifeq ($(TARGET),sim)
ZEPHYR_CPU_HZ ?= 1000000
endif

EXTRA_ARGS ?=
BUILD_DIR  ?= build
PYTHON     ?= python

# The tools' fallback for --system, inherited by a shell under `make sim-tmux`.
export QPX_SYSTEM
QPX_BUNDLE  = $(dir $(QPX_SYSTEM))
conf := tools/qpx-conf --system $(QPX_SYSTEM)

# Goals that run without reading the system.
NO_CONF_GOALS := clean setup qemu check-env check-taps tap-create tap-destroy
ifneq ($(filter-out $(NO_CONF_GOALS),$(or $(MAKECMDGOALS),sim)),)
# Prerequisites only; simply expanded, so the system is read once per run.
QPX_LAYOUT := $(shell $(conf) layout)
QPX_CALIB := $(shell $(conf) calib 2>/dev/null)
$(if $(QPX_LAYOUT),,$(error tools/qpx-conf names no layout for $(QPX_SYSTEM); enter the dev shell (direnv allow, or: nix develop) and check the system))
endif

# Holds the active system; its mtime moves only when the system changes.
SYSTEM_STAMP := $(BUILD_DIR)/.system

QPX_SRC := srcs/qpx-ee
QPX_DIR := $(BUILD_DIR)/qpx
QPX_V    := $(QPX_DIR)/verilog
QPX_DTS  := $(QPX_DIR)/qpx.dtsi
QPX_GEN := $(QPX_DIR)/stage/bin/qpx-gen
QPX_STAMP := $(QPX_DIR)/.staged

QPX_GEN_INC := $(abspath $(QPX_DIR)/generated)

# qpx-gen rewrites only outputs whose content changed, so stamps carry the mtime.
QPX_DTS_STAMP := $(QPX_DIR)/.dts
QPX_HDR_STAMP := $(QPX_DIR)/.cheaders
QPX_PY_STAMP := $(QPX_DIR)/.python

QEMU_BUILD := srcs/litex/litex/litex/build/sim/qemu/build_qemu_litex.py

MAKEFLAGS += -j$(shell nproc)

COMMON_ARGS := --cpu-type $(CPU_TYPE) --cpu-variant $(CPU_VARIANT) \
               --qpx-config $(abspath $(QPX_SYSTEM)) \
               --qpx-verilog $(abspath $(QPX_V))

# Per-target flags ARGS_<t>; a board also needs BOARD_<t> and SUPPORTED_BOARDS.
ARGS_sim    := --with-ethernet \
                --threads $(SIM_THREADS) \
                --qpx-clk-ratio $(QPX_CLK_RATIO) \
                --qpx-vsim $(abspath srcs/qpx-vsim) \
                --uart-tcp \
                --sim-speed \
                --sim-speed-interval 5
ifeq ($(CPU_TYPE),qemu)
ARGS_sim     += --integrated-main-ram-size $(QEMU_RAM_SIZE)
else
ARGS_sim     += --with-sdram \
                --sdram-module $(SIM_SDRAM)
endif
ARGS_vcu118  :=
BOARD_vcu118 := xilinx_vcu118

# What this tree can build; TARGET picks.
SUPPORTED_BOARDS := vcu118

$(if $(or $(filter sim,$(TARGET)),$(filter $(TARGET),$(SUPPORTED_BOARDS))),,$(error Unknown TARGET '$(TARGET)'; selectable: sim $(SUPPORTED_BOARDS)))

ifeq ($(TARGET),sim)
  SOC_DIR := $(BUILD_DIR)/$(TARGET)
  SOC_SCRIPT := srcs/litex/litex/litex/tools/litex_sim.py
  # Absolute, so `make sim-cmd` yields a command that runs outside the dev shell.
  LITEX_SIM := $(shell command -v litex_sim 2>/dev/null || echo litex_sim)
  SOC_CMD := $(LITEX_SIM) $(COMMON_ARGS) $(ARGS_$(TARGET)) $(EXTRA_ARGS) --output-dir $(SOC_DIR)
  SOC_GEN := $(SOC_CMD) --no-compile
else
  # A bitstream is for one variant of unit; the node comes from SDRAM.
  SYSTEM_VARIANTS := $(shell $(conf) variants)
  $(if $(filter $(VARIANT),$(SYSTEM_VARIANTS)),,$(error VARIANT '$(VARIANT)' is not a variant $(QPX_CONFIG) holds: $(SYSTEM_VARIANTS)))

  SOC_DIR := $(BUILD_DIR)/$(TARGET)-$(VARIANT)
  SOC_SCRIPT := srcs/litex/litex-boards/litex_boards/targets/$(BOARD_$(TARGET)).py
  SOC_CMD := $(PYTHON) -m litex_boards.targets.$(BOARD_$(TARGET)) $(COMMON_ARGS) \
             --qpx-variant $(VARIANT) \
             $(ARGS_$(TARGET)) $(EXTRA_ARGS) --output-dir $(SOC_DIR)
  SOC_GEN := $(SOC_CMD) --build --no-compile
endif

CSR_JSON := $(SOC_DIR)/csr.json

# Zephyr on the control plane; the workspace is west's, not a submodule.
ZEPHYR_WS      := srcs/zephyr
ZEPHYR_SRC      := $(ZEPHYR_WS)/zephyr
ZEPHYR_ROOT     := srcs/qpx-zephyr
ZEPHYR_BOARD    := qpx
ZEPHYR_APP      := $(ZEPHYR_ROOT)/app
ZEPHYR_DIR      := $(BUILD_DIR)/zephyr
ZEPHYR_OVERLAY  := $(ZEPHYR_DIR)/qpx.overlay
ZEPHYR_BIN      := $(ZEPHYR_DIR)/build/zephyr/zephyr.bin

ZEPHYR_MANIFEST_URL := https://github.com/zephyrproject-rtos/zephyr
ZEPHYR_MANIFEST_REV := e912f812199b9baa4e5b72b7edcf6a9c6064d841

.venv/bin/west:
	pip install west

# An existing manifest repository is adopted as it is; a fresh clone is pinned.
$(ZEPHYR_WS)/.west/config: | .venv/bin/west
	rm -rf $(ZEPHYR_WS)/.west
	if [ -e $(ZEPHYR_SRC)/.git ]; then \
		west init -l $(ZEPHYR_SRC); \
	else \
		west init -m $(ZEPHYR_MANIFEST_URL) $(ZEPHYR_WS) && \
		git -C $(ZEPHYR_SRC) checkout --detach $(ZEPHYR_MANIFEST_REV); \
	fi
	cd $(ZEPHYR_WS) && west update

# The tree names its Python deps; a moved tree or a fresh venv reinstalls.
ZEPHYR_REQS := .venv/.zephyr-requirements
$(ZEPHYR_REQS): $(wildcard $(ZEPHYR_SRC)/scripts/requirements*.txt) | $(ZEPHYR_WS)/.west/config .venv/bin/west
	pip install -r $(ZEPHYR_SRC)/scripts/requirements.txt
	@touch $@

$(SYSTEM_STAMP): FORCE
	@mkdir -p $(dir $@)
	@echo $(abspath $(QPX_SYSTEM)) > $@.new
	@cmp -s $@.new $@ && rm -f $@.new || mv $@.new $@

$(QPX_DTS_STAMP): $(QPX_SYSTEM) $(SYSTEM_STAMP) $(QPX_STAMP)
	@$(QPX_GEN) dts --system $(QPX_SYSTEM) -o $(QPX_DTS)
	@touch $@

$(ZEPHYR_OVERLAY): $(CSR_JSON) $(QPX_DTS_STAMP) tools/qpx-zephyr-overlay
	@mkdir -p $(dir $@)
	tools/qpx-zephyr-overlay --csr $(CSR_JSON) --qpx-dts $(QPX_DTS) -o $@ \
	  $(if $(ZEPHYR_CPU_HZ),--cpu-hz $(ZEPHYR_CPU_HZ))

# west decides for itself what is out of date, so this always runs.
zephyr: $(ZEPHYR_OVERLAY) $(QPX_HDR_STAMP) $(ZEPHYR_WS)/.west/config $(ZEPHYR_REQS)
	west build -b $(ZEPHYR_BOARD) -d $(ZEPHYR_DIR)/build $(ZEPHYR_APP) \
	  -- -DBOARD_ROOT=$(abspath $(ZEPHYR_ROOT)) \
	  -DDTS_ROOT=$(abspath $(ZEPHYR_ROOT)) \
	  -DDTC_OVERLAY_FILE=$(abspath $(ZEPHYR_OVERLAY)) \
	  -DQPX_GENERATED=$(abspath $(QPX_GEN_INC))

# The SoC's SDRAM base, where the kernel runs.
KERNEL_LOAD := 0x40000000

descriptors: zephyr tools/qpx-descriptors $(QPX_SYSTEM) $(CSR_JSON)
	tools/qpx-descriptors --system $(QPX_SYSTEM) --csr $(CSR_JSON) \
	  --kernel $(ZEPHYR_BIN) --kernel-load $(KERNEL_LOAD) \
	  --out-dir $(SOC_DIR)

$(QPX_PY_STAMP): $(QPX_STAMP)
	@$(QPX_GEN) python -o $(QPX_DIR)/python/
	@touch $@

qpx: $(QPX_STAMP) $(QPX_PY_STAMP)

# The tool build moves the stamp only when it staged anew.
$(QPX_STAMP): FORCE
	$(MAKE) -C $(QPX_SRC) BUILD_DIR=$(abspath $(QPX_DIR))

FORCE:

# libquantum, the state vector behind qpx-qsim-libquantum.
LIBQUANTUM_SRC := srcs/libquantum
LIBQUANTUM_DIR := $(BUILD_DIR)/libquantum

libquantum:
	@test -f $(LIBQUANTUM_DIR)/build.ninja \
	  || meson setup $(LIBQUANTUM_DIR) $(LIBQUANTUM_SRC)
	@ninja -C $(LIBQUANTUM_DIR)

# The out-of-process quantum model
qsim: libquantum
	$(MAKE) -C srcs/qpx-qsim BUILD_DIR=$(abspath $(BUILD_DIR)/qsim) \
	  LIBQUANTUM=$(abspath $(LIBQUANTUM_DIR))

# qpx-tmux runs sim-build itself before it opens the panes.
sim-tmux:
	@tools/qpx-tmux $(QPX_SYSTEM)

QPX_ASM   := $(QPX_DIR)/stage/bin/qpx-asm
QPX_DEMOS := $(QPX_BUNDLE)demos

DEMO_QAS_GEN := $(patsubst $(QPX_DEMOS)/qgs/%.qgs,$(QPX_DIR)/demos/%.qas,$(wildcard $(QPX_DEMOS)/qgs/*.qgs))
DEMO_QAB     := $(patsubst $(QPX_DEMOS)/qas/%.qas,$(QPX_DIR)/demos/%.qab,$(wildcard $(QPX_DEMOS)/qas/*.qas)) \
                $(patsubst $(QPX_DEMOS)/qgs/%.qgs,$(QPX_DIR)/demos/%.qab,$(wildcard $(QPX_DEMOS)/qgs/*.qgs))

-include $(QPX_BUNDLE)demos.mk

DEMO_QAS_GEN += $(DEMO_GEN:.qgs=.qas)
DEMO_QAB     += $(DEMO_GEN:.qgs=.qab)

$(DEMO_GEN:.qgs=.qas): $(QPX_DIR)/demos/%.qas: $(QPX_DIR)/demos/%.qgs $(QPX_STAMP)
	$(QPX_ASM) lower $< --system $(QPX_SYSTEM) -o $@

.SECONDARY: $(DEMO_QAS_GEN) $(DEMO_GEN)

demos: $(DEMO_QAB)

$(QPX_DIR)/demos/%.qas: $(QPX_DEMOS)/qgs/%.qgs $(QPX_SYSTEM) $(QPX_LAYOUT) $(QPX_CALIB) $(SYSTEM_STAMP) $(QPX_STAMP)
	@mkdir -p $(dir $@)
	$(QPX_ASM) lower $< --system $(QPX_SYSTEM) -o $@

$(QPX_DIR)/demos/%.qab: $(QPX_DIR)/demos/%.qas $(QPX_STAMP)
	$(QPX_ASM) assemble $< -o $@

$(QPX_DIR)/demos/%.qab: $(QPX_DEMOS)/qas/%.qas $(SYSTEM_STAMP) $(QPX_STAMP)
	@mkdir -p $(dir $@)
	$(QPX_ASM) assemble $< -o $@

# One netlist per variant of unit; an unchanged netlist keeps its mtime.
qpx-verilog: qpx $(QPX_SYSTEM)
	$(QPX_GEN) verilog --system $(QPX_SYSTEM) -o $(QPX_V)

# LiteX runs the sim modules' make; sim-cmd must carry the path itself.
SIM_RUN := QPX_GEN_INC=$(QPX_GEN_INC) $(SOC_CMD) --sdram-init $(SOC_DIR)/images_{unit}.json

.DEFAULT_GOAL := sim
.PHONY: sim sim-build sim-cmd sim-tmux bitstream load descriptors zephyr qpx qpx-verilog libquantum qsim demos setup qemu clean check-env check-taps tap-create tap-destroy FORCE

ifeq ($(TARGET),sim)
# Everything the run needs, stopping short of launching it.
sim-build: descriptors $(QPX_PY_STAMP) $(QPX_HDR_STAMP) demos qsim \
           | check-env qpx-verilog
	@$(MAKE) --no-print-directory -s check-taps

# The launch line on its own, for a pane without the dev shell.
sim-cmd:
	@echo '$(SIM_RUN)'

sim: sim-build
	$(SIM_RUN)

bitstream load:
	@echo "'$@' needs an FPGA TARGET (e.g. TARGET=vcu118), not sim" >&2; exit 1
else
sim:
	@echo "'sim' needs TARGET=sim (current: $(TARGET)); use 'make bitstream' / 'make load'" >&2; exit 1

bitstream: | check-env qpx-verilog
	$(SOC_CMD) --build

load: | check-env
	$(SOC_CMD) --load
endif

$(CSR_JSON): Makefile $(SOC_SCRIPT) $(QPX_SYSTEM) $(QPX_LAYOUT) $(SYSTEM_STAMP) | check-env qpx-verilog
	$(SOC_GEN)

$(QPX_HDR_STAMP): $(QPX_SYSTEM) $(QPX_LAYOUT) $(SYSTEM_STAMP) $(QPX_STAMP)
	@$(QPX_GEN) cheaders --system $(QPX_SYSTEM) -o $(QPX_GEN_INC)
	@touch $@

setup:
	cd srcs/litex && $(PYTHON) litex/litex_setup.py --init --install
	$(PYTHON) $(QEMU_BUILD) --no-build

qemu:
	$(PYTHON) $(QEMU_BUILD) --no-clone --no-update --no-patch

clean:
	rm -rf $(BUILD_DIR)

check-env:
	@command -v litex_sim >/dev/null 2>&1 || { \
		echo "litex_sim not found - enter the dev shell first (direnv allow, or: nix develop)"; \
		exit 1; }

check-taps:
	tools/qpx-net --system $(QPX_SYSTEM) status

tap-create:
	tools/qpx-net --system $(QPX_SYSTEM) create

tap-destroy:
	tools/qpx-net --system $(QPX_SYSTEM) destroy
