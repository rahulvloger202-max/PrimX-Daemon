cmake_minimum_required(VERSION 3.22)
project(primx_adb_pair LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

if(NOT DEFINED BORINGSSL_DIR)
    message(FATAL_ERROR "BORINGSSL_DIR must point to BoringSSL source root")
endif()

set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(OPENSSL_NO_ASM ON CACHE BOOL "" FORCE)

add_subdirectory("${BORINGSSL_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/boringssl" EXCLUDE_FROM_ALL)

add_library(primx_adb_pair SHARED
    primx_adb_pair_jni.cpp
)

target_include_directories(primx_adb_pair PRIVATE
    "${BORINGSSL_DIR}/include"
)

target_compile_options(primx_adb_pair PRIVATE
    -O2
    -ffunction-sections
    -fdata-sections
    -Wall
    -Wextra
)

target_link_libraries(primx_adb_pair PRIVATE
    ssl
    crypto
    log
)

target_link_options(primx_adb_pair PRIVATE
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
    -Wl,--gc-sections
    -Wl,--strip-all
)