# QPX accelerator tools.

BUILD_DIR      ?= $(abspath $(CURDIR)/../../../build/qpx)
SPINALHDL_PATH ?= $(abspath $(CURDIR)/../../vexiiriscv/ext/SpinalHDL)

SBT := SPINALHDL_PATH=$(SPINALHDL_PATH) QPX_BUILD_DIR=$(BUILD_DIR) sbt

# SpinalHDL counts by its commit; edits inside its tree do not.
STAMP   := $(BUILD_DIR)/.staged
REV     := $(BUILD_DIR)/.spinalhdl-rev
SOURCES := $(shell find src isa ../../qpx-platform/scala -name '*.scala' 2>/dev/null) \
           build.sbt $(wildcard project/*) \
           $(wildcard ../../../configs/demo/demos/qas/*.qas) \
           $(wildcard ../../../configs/demo/demos/qgs/*.qgs)

.PHONY: all tools clean FORCE

all: tools

tools: $(STAMP)

$(STAMP): $(SOURCES) $(REV)
	$(SBT) stageTools
	@touch $@

# Replaced only when the commit moves, so the stamp survives.
$(REV): FORCE
	@mkdir -p $(dir $@)
	@git -C $(SPINALHDL_PATH) rev-parse HEAD > $@.new 2>/dev/null || echo none > $@.new
	@cmp -s $@.new $@ && rm -f $@.new || mv $@.new $@

clean:
	rm -rf $(BUILD_DIR)
