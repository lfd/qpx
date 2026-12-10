# What the BIOS of a unit does with its identity, a package of the LiteX BIOS.

include ../include/generated/variables.mak
include $(SOC_DIRECTORY)/software/common.mak

OBJECTS = identity.o

CFLAGS += -I$(LIBQPXUNIT_DIRECTORY)/../c

all: libqpxunit.a

libqpxunit.a: $(OBJECTS)
	$(AR) crs libqpxunit.a $(OBJECTS)

-include $(OBJECTS:.o=.d)

%.o: $(LIBQPXUNIT_DIRECTORY)/%.c
	$(compile)

.PHONY: all clean

clean:
	$(RM) $(OBJECTS) libqpxunit.a
