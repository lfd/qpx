# The board states structure, the generated overlay states the addresses,
# and a node name cannot carry a unit address that is decided per build.
list(APPEND EXTRA_DTC_FLAGS "-Eno-unit_address_vs_reg")
