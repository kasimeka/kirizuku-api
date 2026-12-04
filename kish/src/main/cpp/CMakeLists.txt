cmake_minimum_required(VERSION 3.22.1)
project(kish LANGUAGES CXX)

# Strict C++23, warnings as errors; optimised with ThinLTO in release builds, frame pointers always so simpleperf and
# crash unwinding walk optimised code. Only JNI_OnLoad is exported (libkish.map).
add_library(kish SHARED kish.cpp host.cpp terminal.cpp)
set_target_properties(kish PROPERTIES CXX_STANDARD 23 CXX_STANDARD_REQUIRED ON CXX_EXTENSIONS OFF)
set(KISH_OPTIMISED "$<CONFIG:Release,RelWithDebInfo>")
target_compile_options(kish PRIVATE
    -Wall
    -Wextra
    -Wpedantic
    -Werror
    -Wconversion
    -Wsign-conversion
    -Wshadow
    -Wold-style-cast
    -Wcast-qual
    -Wnull-dereference
    -Wimplicit-fallthrough
    -Wundef
    "$<${KISH_OPTIMISED}:-O3;-flto=thin>"
    -fno-omit-frame-pointer
    -ffunction-sections
    -fdata-sections
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -fno-exceptions
    -fno-rtti
)
set(KISH_EXPORTS "${CMAKE_CURRENT_LIST_DIR}/libkish.map")
target_link_options(kish PRIVATE
    "$<${KISH_OPTIMISED}:-flto=thin;-Wl,--icf=safe;-Wl,-O3>"
    -Wl,--gc-sections
    -Wl,--as-needed
    -Wl,--exclude-libs,ALL
    "-Wl,--version-script=${KISH_EXPORTS}"
)
set_target_properties(kish PROPERTIES LINK_DEPENDS "${KISH_EXPORTS}")
target_link_libraries(kish PRIVATE log)
