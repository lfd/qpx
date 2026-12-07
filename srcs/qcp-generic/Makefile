# The QCP server half; this builds the stub the protocol is tested against.

BUILD_DIR ?= $(abspath $(CURDIR)/../../build/qcp-generic)

# The engine's codes, which qcp_util turns into the protocol's words.
GEN_C ?= $(abspath $(CURDIR)/../../build/generated/c)
ifneq ($(filter-out clean,$(or $(MAKECMDGOALS),all)),)
ifeq ($(wildcard $(GEN_C)/qpx_regs.h),)
$(error no qpx_regs.h in $(GEN_C); run make from the top first)
endif
endif

OBJ_DIR := $(BUILD_DIR)/obj
C_GENERIC := ../qpx-platform/c
QCP_DIR := .
QPX_EE_C := ../qpx-abi

CFLAGS += -Wall -Wextra -Werror -O2 -g -I. -I$(QCP_DIR) -I$(QPX_EE_C) -I$(C_GENERIC) -I$(GEN_C) \
          -MMD -MP

.PHONY: all test clean

all: $(BUILD_DIR)/qcp-stub

$(OBJ_DIR):
	@mkdir -p $@

$(OBJ_DIR)/%.o: %.c | $(OBJ_DIR)
	$(CC) $(CFLAGS) -c -o $@ $<

$(OBJ_DIR)/qpx_abi.o: $(QPX_EE_C)/qpx_abi.c | $(OBJ_DIR)
	$(CC) $(CFLAGS) -c -o $@ $<

$(OBJ_DIR)/qcp_server.o: $(QCP_DIR)/qcp_server.c | $(OBJ_DIR)
	$(CC) $(CFLAGS) -c -o $@ $<

$(BUILD_DIR)/qcp-stub: $(addprefix $(OBJ_DIR)/,qcp_server.o qcp_util.o qpx_abi.o qcp-stub.o)
	$(CC) -o $@ $^

test: all
	@$(QCP_DIR)/test.py $(BUILD_DIR)/qcp-stub

clean:
	rm -rf $(BUILD_DIR)

-include $(wildcard $(OBJ_DIR)/*.d)
