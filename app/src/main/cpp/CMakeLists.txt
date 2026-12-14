cmake_minimum_required(VERSION 3.22.1)
project(huaweipods_l2hc LANGUAGES C CXX)

set(XZ_DIR "${CMAKE_CURRENT_SOURCE_DIR}/xz-embedded")
add_library(xz_embedded STATIC
    ${XZ_DIR}/linux/lib/xz/xz_crc32.c
    ${XZ_DIR}/linux/lib/xz/xz_crc64.c
    ${XZ_DIR}/linux/lib/xz/xz_dec_stream.c
    ${XZ_DIR}/linux/lib/xz/xz_dec_lzma2.c)
target_include_directories(xz_embedded PUBLIC
    ${XZ_DIR}/linux/include/linux
    ${XZ_DIR}/userspace)
target_compile_definitions(xz_embedded PUBLIC XZ_USE_CRC64 XZ_DEC_ANY_CHECK)
set_target_properties(xz_embedded PROPERTIES
    POSITION_INDEPENDENT_CODE ON
    C_VISIBILITY_PRESET hidden)

add_library(huaweipods_l2hc SHARED
    core/stack.cpp
    core/codec_registry.cpp
    core/factory.cpp
    core/registration.cpp
    core/vendor_dispatch.cpp
    core/elf_symbols.cpp
    l2hc/codecs.cpp
    l2hc/l2hc_codec.cpp
    l2hc/l2hc_codec_info.cpp
    l2hc/l2hc_codec_state.cpp
    l2hc/l2hc_codec_table.cpp
    l2hc/l2hc_vendor.cpp
    l2hc/l2hc_interface.cpp
    l2hc/l2hc_packet.cpp
    l2hc/l2c_echo_protocol.cpp
    l2hc/l2c_echo_state.cpp
    l2hc/l2c_echo_rsp.cpp
    l2hc/l2c_echo_hook.cpp
    l2hc/l2c_sdp_forge.cpp
    l2hc/jni_l2hc.cpp)

target_include_directories(huaweipods_l2hc PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/core
    ${CMAKE_CURRENT_SOURCE_DIR}/l2hc)
target_compile_features(huaweipods_l2hc PRIVATE cxx_std_20)
target_compile_options(huaweipods_l2hc PRIVATE
    -Wall -Wextra -fno-exceptions -fno-rtti
    -fvisibility=hidden -fvisibility-inlines-hidden)
target_link_options(huaweipods_l2hc PRIVATE
    -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map)
target_link_libraries(huaweipods_l2hc PRIVATE xz_embedded log dl)
