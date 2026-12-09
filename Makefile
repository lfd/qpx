# QPX build and simulation entry points; every knob is above QPX_BUNDLE.

# A [board.<name>] of the system; empty is all of them.
BOARD ?=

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

# Kernel clock on the verilated CPU.
ZEPHYR_SIM_CPU_HZ ?= 160000

EXTRA_ARGS ?=
BUILD_DIR  ?= build
PYTHON     ?= python

# The tools' fallback for --system.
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

QPX_SRC := srcs/qpx-ee/scala
QPX_DIR := $(BUILD_DIR)/qpx
QPX_V    := $(QPX_DIR)/verilog
QPX_DTS  := $(QPX_DIR)/qpx.dtsi
QPX_EE := $(QPX_DIR)/stage/bin/qpx-ee
QPX := $(QPX_DIR)/stage/bin/qpx
QPX_STAMP := $(QPX_DIR)/.staged

GEN_DIR := $(BUILD_DIR)/generated

# LiteX runs the sim modules' make, which takes the path from the environment.
export GEN_C := $(abspath $(GEN_DIR)/c)

# The generators rewrite only outputs whose content changed, so stamps carry the mtime.
QPX_DTS_STAMP := $(QPX_DIR)/.dts
QPX_HDR_STAMP := $(GEN_C)/.cheaders
QPX_PY_STAMP := $(GEN_DIR)/python/.python
PLATFORM_HDR_STAMP := $(GEN_C)/.platform-cheaders
PLATFORM_PY_STAMP := $(GEN_DIR)/python/.platform-python

QEMU_BUILD := srcs/litex/litex/litex/build/sim/qemu/build_qemu_litex.py

NPROC := $(shell nproc)

MAKEFLAGS += -j$(NPROC)

ARGS_sim    := --cpu-type $(CPU_TYPE) --cpu-variant $(CPU_VARIANT) \
                --with-ethernet \
                --qpx-clk-ratio $(QPX_CLK_RATIO) \
                --qpx-vsim $(abspath srcs/qpx-vsim) \
                --uart-tcp \
                --sim-speed \
                --sim-speed-interval 5 \
                --jobs $(NPROC)
ifeq ($(CPU_TYPE),qemu)
ARGS_sim     += --integrated-main-ram-size $(QEMU_RAM_SIZE)
else
ARGS_sim     += --with-sdram \
                --sdram-module $(SIM_SDRAM) \
                --cpu-hz $(ZEPHYR_SIM_CPU_HZ)
ARGS_overlay := --cpu-hz $(ZEPHYR_SIM_CPU_HZ)
endif

SIM_DIR := $(BUILD_DIR)/sim
SIM_SCRIPT := tools/qpx-sim $(wildcard srcs/qpx-python/qpx/litex/*.py)
SIM_CMD := tools/qpx-sim --system $(QPX_SYSTEM) --build-dir $(BUILD_DIR) \
           $(ARGS_sim) $(EXTRA_ARGS)
CSR_JSON := $(SIM_DIR)/csr.json

BOARD_CMD := tools/qpx-board --system $(QPX_SYSTEM) --build-dir $(BUILD_DIR) \
             $(if $(BOARD),--board $(BOARD)) $(EXTRA_ARGS)

NET_CMD := tools/qpx-net --system $(QPX_SYSTEM) --build-dir $(BUILD_DIR)

# Zephyr on the control plane; the workspace is west's, not a submodule.
ZEPHYR_WS      := srcs/zephyr
ZEPHYR_SRC      := $(ZEPHYR_WS)/zephyr
ZEPHYR_ROOT     := srcs/qpx-zephyr
ZEPHYR_BOARD    := qpx
ZEPHYR_APP      := $(ZEPHYR_ROOT)/app
ZEPHYR_DIR      := $(SIM_DIR)/zephyr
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
	@$(QPX_EE) gen dts --system $(QPX_SYSTEM) -o $(QPX_DTS)
	@touch $@

# The SoC's SDRAM base, where the kernel runs.
KERNEL_LOAD := 0x40000000

$(ZEPHYR_OVERLAY): $(CSR_JSON) $(QPX_DTS_STAMP) tools/qpx-zephyr-overlay
	@mkdir -p $(dir $@)
	tools/qpx-zephyr-overlay --csr $(CSR_JSON) --qpx-dts $(QPX_DTS) -o $@ $(ARGS_overlay)

# west decides for itself what is out of date, so this always runs.
zephyr: $(ZEPHYR_OVERLAY) $(QPX_HDR_STAMP) $(ZEPHYR_WS)/.west/config $(ZEPHYR_REQS)
	west build -b $(ZEPHYR_BOARD) -d $(ZEPHYR_DIR)/build $(ZEPHYR_APP) \
	  -- -DBOARD_ROOT=$(abspath $(ZEPHYR_ROOT)) \
	  -DDTS_ROOT=$(abspath $(ZEPHYR_ROOT)) \
	  -DDTC_OVERLAY_FILE=$(abspath $(ZEPHYR_OVERLAY)) \
	  -DQPX_GENERATED=$(GEN_C)

TFTP_DIR := $(SIM_DIR)/tftp

tftp: zephyr
	@mkdir -p $(TFTP_DIR)
	cp $(ZEPHYR_BIN) $(TFTP_DIR)/zephyr.bin
	printf '{"zephyr.bin": "$(KERNEL_LOAD)"}\n' > $(TFTP_DIR)/boot.json

descriptors: tools/qpx-descriptors $(QPX_SYSTEM) $(CSR_JSON)
	tools/qpx-descriptors --system $(QPX_SYSTEM) --csr $(CSR_JSON) \
	  --out-dir $(SIM_DIR)

$(PLATFORM_PY_STAMP): $(QPX_STAMP)
	@$(QPX) gen python -o $(GEN_DIR)/python/
	@touch $@

$(QPX_PY_STAMP): $(QPX_STAMP) $(PLATFORM_PY_STAMP)
	@$(QPX_EE) gen python -o $(GEN_DIR)/python/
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

QPX_DEMOS := $(QPX_BUNDLE)demos

DEMO_QAS_GEN := $(patsubst $(QPX_DEMOS)/qgs/%.qgs,$(QPX_DIR)/demos/%.qas,$(wildcard $(QPX_DEMOS)/qgs/*.qgs))
DEMO_QAB     := $(patsubst $(QPX_DEMOS)/qas/%.qas,$(QPX_DIR)/demos/%.qab,$(wildcard $(QPX_DEMOS)/qas/*.qas)) \
                $(patsubst $(QPX_DEMOS)/qgs/%.qgs,$(QPX_DIR)/demos/%.qab,$(wildcard $(QPX_DEMOS)/qgs/*.qgs))

-include $(QPX_BUNDLE)demos.mk

DEMO_QAS_GEN += $(DEMO_GEN:.qgs=.qas)
DEMO_QAB     += $(DEMO_GEN:.qgs=.qab)

$(DEMO_GEN:.qgs=.qas): $(QPX_DIR)/demos/%.qas: $(QPX_DIR)/demos/%.qgs $(QPX_STAMP)
	$(QPX_EE) asm lower $< --system $(QPX_SYSTEM) -o $@

.SECONDARY: $(DEMO_QAS_GEN) $(DEMO_GEN)

demos: $(DEMO_QAB)

$(QPX_DIR)/demos/%.qas: $(QPX_DEMOS)/qgs/%.qgs $(QPX_SYSTEM) $(QPX_LAYOUT) $(QPX_CALIB) $(SYSTEM_STAMP) $(QPX_STAMP)
	@mkdir -p $(dir $@)
	$(QPX_EE) asm lower $< --system $(QPX_SYSTEM) -o $@

$(QPX_DIR)/demos/%.qab: $(QPX_DIR)/demos/%.qas $(QPX_STAMP)
	$(QPX_EE) asm assemble $< -o $@

$(QPX_DIR)/demos/%.qab: $(QPX_DEMOS)/qas/%.qas $(SYSTEM_STAMP) $(QPX_STAMP)
	@mkdir -p $(dir $@)
	$(QPX_EE) asm assemble $< -o $@

# One netlist per variant of unit; an unchanged netlist keeps its mtime.
qpx-verilog: qpx $(QPX_SYSTEM)
	$(QPX_EE) gen verilog --system $(QPX_SYSTEM) -o $(QPX_V)

.DEFAULT_GOAL := sim
.PHONY: sim sim-build bitstream load descriptors tftp zephyr qpx qpx-verilog libquantum qsim demos setup qemu clean check-env check-taps tap-create tap-destroy FORCE

# Everything the run needs, stopping short of launching it.
sim-build: descriptors tftp $(QPX_PY_STAMP) $(QPX_HDR_STAMP) demos qsim \
           | check-env qpx-verilog
	@$(MAKE) --no-print-directory -s check-taps

sim: sim-build
	$(SIM_CMD) --sdram-init $(SIM_DIR)/images_{unit}.json

bitstream: | check-env qpx-verilog
	$(BOARD_CMD) --build

load: | check-env
	$(BOARD_CMD) --load

$(CSR_JSON): Makefile $(SIM_SCRIPT) $(QPX_SYSTEM) $(QPX_LAYOUT) $(SYSTEM_STAMP) | check-env qpx-verilog
	$(SIM_CMD) --no-compile

$(PLATFORM_HDR_STAMP): $(QPX_STAMP)
	@$(QPX) gen cheaders -o $(GEN_C)
	@touch $@

$(QPX_HDR_STAMP): $(QPX_SYSTEM) $(QPX_LAYOUT) $(SYSTEM_STAMP) $(QPX_STAMP) $(PLATFORM_HDR_STAMP)
	@$(QPX_EE) gen cheaders --system $(QPX_SYSTEM) -o $(GEN_C)
	@touch $@

setup:
	cd srcs/litex && $(PYTHON) litex/litex_setup.py --init --install
	$(PYTHON) $(QEMU_BUILD) --no-build

qemu:
	$(PYTHON) $(QEMU_BUILD) --no-clone --no-update --no-patch

clean:
	rm -rf $(BUILD_DIR)

check-env:
	@$(PYTHON) -c "import litex, qpx" 2>/dev/null || { \
		echo "no litex or qpx in $(PYTHON) - enter the dev shell first (direnv allow, or: nix develop)"; \
		exit 1; }

check-taps:
	$(NET_CMD) status

tap-create:
	$(NET_CMD) create

tap-destroy:
	$(NET_CMD) destroy
