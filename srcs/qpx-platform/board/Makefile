# The commands of the coprocessor's console, a package of the LiteX BIOS.

include ../include/generated/variables.mak
include $(SOC_DIRECTORY)/software/common.mak

OBJECTS = units.o

CFLAGS += -I$(LIBQPXBOARD_DIRECTORY)/../c

all: libqpxboard.a

libqpxboard.a: $(OBJECTS)
	$(AR) crs libqpxboard.a $(OBJECTS)

-include $(OBJECTS:.o=.d)

%.o: $(LIBQPXBOARD_DIRECTORY)/%.c
	$(compile)

.PHONY: all clean

clean:
	$(RM) $(OBJECTS) libqpxboard.a
