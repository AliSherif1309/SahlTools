cmake_minimum_required(VERSION 3.22.1)
project(sahl_net LANGUAGES C ASM)

set(CMAKE_C_STANDARD 11)

set(HEV_DIR ${CMAKE_CURRENT_SOURCE_DIR}/hev-socks5-tunnel)
set(BYEDPI_DIR ${CMAKE_CURRENT_SOURCE_DIR}/byedpi)

# 1. libyaml (static)
file(GLOB YAML_SRCS "${HEV_DIR}/third-part/yaml/src/*.c")
add_library(yaml STATIC ${YAML_SRCS})
target_include_directories(yaml PRIVATE
    ${HEV_DIR}/third-part/yaml/src
    ${HEV_DIR}/third-part/yaml/include
)
target_compile_definitions(yaml PRIVATE
    YAML_VERSION_MAJOR=0
    YAML_VERSION_MINOR=2
    YAML_VERSION_PATCH=5
    YAML_VERSION_STRING="0.2.5"
)
target_compile_options(yaml PRIVATE -fno-stack-clash-protection -O2)

# 2. liblwip (static)
file(GLOB_RECURSE LWIP_SRCS "${HEV_DIR}/third-part/lwip/src/*.c")
add_library(lwip STATIC ${LWIP_SRCS})
target_include_directories(lwip PUBLIC
    ${HEV_DIR}/third-part/lwip/src/include
    ${HEV_DIR}/third-part/lwip/src/ports/include
)
target_compile_definitions(lwip PRIVATE FD_SET_DEFINED SOCKLEN_T_DEFINED)
target_compile_options(lwip PRIVATE -fno-stack-clash-protection -O2)

# 3. libhev-task-system (static)
file(GLOB_RECURSE HEV_TASK_SRCS
    "${HEV_DIR}/third-part/hev-task-system/src/*.c"
)
# Only compile the architecture dispatcher; on case-insensitive filesystems (Windows),
# globbing *.S would also pull in all arch/*/*.s backends.
list(APPEND HEV_TASK_SRCS
    "${HEV_DIR}/third-part/hev-task-system/src/kern/task/hev-task-execute.S"
)
add_library(hev-task-system STATIC ${HEV_TASK_SRCS})
target_include_directories(hev-task-system PUBLIC
    ${HEV_DIR}/third-part/hev-task-system/src
    ${HEV_DIR}/third-part/hev-task-system/include
)
target_compile_definitions(hev-task-system PRIVATE
    ENABLE_STACK_OVERFLOW_DETECTION
    ENABLE_IO_SPLICE_SYSCALL
    CONFIG_STACK_BACKEND=STACK_MMAP
    CONFIG_STACK_OVERFLOW_DETECTION=1
    CONFIG_MEMALLOC_SLICE_ALIGN=16
    CONFIG_MEMALLOC_SLICE_MAX_SIZE=4096
    CONFIG_MEMALLOC_SLICE_MAX_COUNT=1000
    CONFIG_SCHED_CLOCK=CLOCK_NONE
    CONFIG_SCHED_IO_POLL_INTERVAL=50000
)
target_compile_options(hev-task-system PRIVATE -fno-stack-clash-protection -fvisibility=hidden -O2)

# 4. hev-socks5-tunnel (static, excluding hev-jni.c so sahl_net_jni.c owns JNI_OnLoad)
file(GLOB_RECURSE HEV_TUNNEL_SRCS "${HEV_DIR}/src/*.c" "${HEV_DIR}/src/*.S")
list(REMOVE_ITEM HEV_TUNNEL_SRCS "${HEV_DIR}/src/hev-jni.c")
add_library(hev-socks5-tunnel STATIC ${HEV_TUNNEL_SRCS})
target_include_directories(hev-socks5-tunnel PUBLIC
    ${HEV_DIR}/src
    ${HEV_DIR}/src/misc
    ${HEV_DIR}/src/core/include
    ${HEV_DIR}/third-part/yaml/include
    ${HEV_DIR}/third-part/lwip/src/include
    ${HEV_DIR}/third-part/lwip/src/ports/include
    ${HEV_DIR}/third-part/hev-task-system/include
)
target_compile_definitions(hev-socks5-tunnel PRIVATE
    FD_SET_DEFINED
    SOCKLEN_T_DEFINED
    ENABLE_LIBRARY
    COMMIT_ID="sahl"
)
target_compile_options(hev-socks5-tunnel PRIVATE -fno-stack-clash-protection -O2)

# 5. ciadpi / ByeDPI (static, rename main -> ciadpi_entry_main)
set(BYEDPI_SRCS
    ${BYEDPI_DIR}/packets.c
    ${BYEDPI_DIR}/main.c
    ${BYEDPI_DIR}/conev.c
    ${BYEDPI_DIR}/proxy.c
    ${BYEDPI_DIR}/desync.c
    ${BYEDPI_DIR}/mpool.c
    ${BYEDPI_DIR}/extend.c
)
add_library(ciadpi STATIC ${BYEDPI_SRCS})
target_include_directories(ciadpi PUBLIC ${BYEDPI_DIR})
target_compile_definitions(ciadpi PRIVATE _DEFAULT_SOURCE main=ciadpi_entry_main)
target_compile_options(ciadpi PRIVATE -std=c99 -O2 -Wno-unused -Wno-unused-parameter)

# 6. Combined JNI shared library
add_library(sahl_net SHARED sahl_net_jni.c)
target_link_libraries(sahl_net
    PRIVATE
    hev-socks5-tunnel
    ciadpi
    yaml
    lwip
    hev-task-system
    log
)
target_link_options(sahl_net PRIVATE -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384)
