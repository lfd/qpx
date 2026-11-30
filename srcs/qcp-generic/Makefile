# The QCP server half; this builds the stub the protocol is tested against.

BUILD_DIR ?= $(abspath $(CURDIR)/../../build/qcp-generic)

# The engine's codes, which qcp_util turns into the protocol's words.
QPX_GEN_INC ?= $(abspath $(CURDIR)/../../build/qpx/generated)
ifneq ($(filter-out clean,$(or $(MAKECMDGOALS),all)),)
ifeq ($(wildcard $(QPX_GEN_INC)/qpx_regs.h),)
$(error no qpx_regs.h in $(QPX_GEN_INC); run make from the top first)
endif
endif

OBJ_DIR := $(BUILD_DIR)/obj

CFLAGS += -Wall -Wextra -Werror -O2 -g -I. -I../qpx-abi -I../qpx-platform/c -I$(QPX_GEN_INC) \
          -MMD -MP

.PHONY: all test clean

all: $(BUILD_DIR)/qcp-stub

$(OBJ_DIR):
	@mkdir -p $@

$(OBJ_DIR)/%.o: %.c | $(OBJ_DIR)
	$(CC) $(CFLAGS) -c -o $@ $<

$(OBJ_DIR)/qpx_abi.o: ../qpx-abi/qpx_abi.c | $(OBJ_DIR)
	$(CC) $(CFLAGS) -c -o $@ $<

$(BUILD_DIR)/qcp-stub: $(addprefix $(OBJ_DIR)/,qcp_server.o qcp_util.o qpx_abi.o qcp-stub.o)
	$(CC) -o $@ $^

test: all
	@./test.py $(BUILD_DIR)/qcp-stub

clean:
	rm -rf $(BUILD_DIR)

-include $(wildcard $(OBJ_DIR)/*.d)
