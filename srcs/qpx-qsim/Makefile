# The quantum-model services: one binary per model over shared socket and view.

BUILD_DIR  ?= $(abspath $(CURDIR)/../../build/qsim)
LIBQUANTUM ?= $(abspath $(CURDIR)/../../build/libquantum)

OBJ_DIR := $(BUILD_DIR)/obj
C_GENERIC := ../qpx-platform/c

CFLAGS += -Wall -Wextra -Werror -Wmissing-prototypes -Wunused-macros \
          -O2 -g -I. -I$(C_GENERIC) -MMD -MP

COMMON := $(addprefix $(OBJ_DIR)/,qsim.o view.o config.o)

BINS := $(BUILD_DIR)/qpx-qsim-libquantum $(BUILD_DIR)/qpx-qsim-fixed \
        $(BUILD_DIR)/qpx-qsim-qutip $(BUILD_DIR)/qpx-qsim-stim \
        $(BUILD_DIR)/qpx-qsim-clifft

.PHONY: all test clean

all: $(BINS)

$(OBJ_DIR):
	@mkdir -p $@

$(OBJ_DIR)/model-libquantum.o: CFLAGS += -I$(LIBQUANTUM)

$(OBJ_DIR)/%.o: %.c | $(OBJ_DIR)
	$(CC) $(CFLAGS) -c -o $@ $<

$(OBJ_DIR)/config.o: $(C_GENERIC)/config.c | $(OBJ_DIR)
	$(CC) $(CFLAGS) -c -o $@ $<

$(BUILD_DIR)/qpx-qsim-libquantum: $(COMMON) $(OBJ_DIR)/model-libquantum.o $(LIBQUANTUM)/libquantum.a
	$(CC) -o $@ $^ -fopenmp -ltomlc17 -lm

$(LIBQUANTUM)/libquantum.a:
	@echo "qsim: $@ missing, run 'make libquantum' at the top level" >&2; false

$(BUILD_DIR)/qpx-qsim-fixed: $(COMMON) $(OBJ_DIR)/model-fixed.o
	$(CC) -o $@ $^ -ltomlc17 -lm

$(addprefix $(BUILD_DIR)/qpx-qsim-,qutip stim clifft): $(BUILD_DIR)/%: % | $(OBJ_DIR)
	install -m 755 $< $@

test: $(BINS)
	@./test.sh $(BUILD_DIR)/qpx-qsim-libquantum
	@./test.sh $(BUILD_DIR)/qpx-qsim-qutip
	@./test.sh $(BUILD_DIR)/qpx-qsim-stim
	@./test.sh $(BUILD_DIR)/qpx-qsim-clifft

clean:
	rm -rf $(BUILD_DIR)

-include $(wildcard $(OBJ_DIR)/*.d)
