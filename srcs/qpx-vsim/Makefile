include ../../variables.mak
include $(SRC_DIR)/modules/rules.mak

ifeq ($(QPX_GEN_INC),)
$(error QPX_GEN_INC is unset; the qpx Makefile exports it)
endif

# One QCP server and one QAB reader for qpxd and the sim modules alike.
QCP_DIR    := $(EXTRA_MOD_SRC_DIR)/../qcp-generic
COMMON_DIR := $(EXTRA_MOD_SRC_DIR)/../qpx-platform/c
DEC_DIR    := $(EXTRA_MOD_SRC_DIR)/decoder
CFLAGS += -I$(EXTRA_MOD_SRC_DIR) -I$(QCP_DIR) -I$(QPX_GEN_INC) \
          -I$(COMMON_DIR) -I$(DEC_DIR) \
          -Wextra -Wmissing-prototypes -Wunused-macros

OBJS := util.o qpx.o qpxhub.o qpxsim.o qpxlink.o \
        decoder.o lookup.o unionfind.o map.o \
        qcp_server.o qab.o config.o

decoder.o:   $(DEC_DIR)/decoder.c
lookup.o:    $(DEC_DIR)/lookup.c
unionfind.o: $(DEC_DIR)/unionfind.c
map.o:       $(DEC_DIR)/map.c
qcp_server.o: $(QCP_DIR)/qcp_server.c
qab.o: $(COMMON_DIR)/qab.c
config.o: $(COMMON_DIR)/config.c
# These need the sim core's include path, as the %.o rule of rules.mak has it.
decoder.o lookup.o unionfind.o map.o qcp_server.o qab.o config.o:
	$(CC) -c $(CFLAGS) -I$(SRC_DIR) -o $@ $<

$(OBJS): $(wildcard $(EXTRA_MOD_SRC_DIR)/*.h $(DEC_DIR)/*.h $(QCP_DIR)/*.h \
                    $(COMMON_DIR)/*.h $(QPX_GEN_INC)/*.h)

# rules.mak links $< alone; this one is several objects.
qpx-vsim.so: $(OBJS)
	$(CC) $(LDFLAGS) -Wl,-soname,$@ -o $@ $^ -ltomlc17
