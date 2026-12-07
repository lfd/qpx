cmake_minimum_required(VERSION 3.20.0)

find_package(Zephyr REQUIRED HINTS $ENV{ZEPHYR_BASE})
project(qpxd)

set(C_GENERIC ../../qpx-platform/c)
set(QCP_DIR ../../qcp-generic)
set(QPX_EE_C ../../qpx-abi)

target_sources(app PRIVATE src/main.c src/qpx.c src/qcp.c
                          ${QCP_DIR}/qcp_server.c
                          ${QCP_DIR}/qcp_util.c
                          ${QPX_EE_C}/qpx_abi.c
                          ${C_GENERIC}/qab.c)
target_sources_ifdef(CONFIG_QPX_IDENTITY_ENTROPY app PRIVATE src/entropy.c)

# qpx-gen's register layout, generated from the system; the Makefile says
# where. Beside it the protocol's home and the engine's hand-written ABI.
target_include_directories(app PRIVATE ${QPX_GENERATED} ${QCP_DIR} ${QPX_EE_C} ${C_GENERIC})
