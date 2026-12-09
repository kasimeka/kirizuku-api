cmake_minimum_required(VERSION 3.22.1)
project(kish LANGUAGES C)

# kish's natives, this directory's crate: Corrosion runs cargo for this ABI with the workspace's own
# .cargo/config.toml and profiles, and the crate's static library is linked into libkish.so. AGP packages only
# CMake's own library targets, so a cdylib Corrosion builds would not reach the APK.
# From the dev shell (Corrosion_ROOT), which is the host's, so the NDK's re-rooting of package searches is off for it.
find_package(Corrosion REQUIRED NO_CMAKE_FIND_ROOT_PATH)
corrosion_import_crate(MANIFEST_PATH ../../../../Cargo.toml CRATES kish LOCKED NO_STD)

# CMake wants a source for every library, so it gets an empty one. JNI_OnLoad is the one symbol kept from the crate,
# and the only one exported (libkish.map).
file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/kish.c" "")
add_library(kish-jni SHARED "${CMAKE_CURRENT_BINARY_DIR}/kish.c")
set(KISH_EXPORTS "${CMAKE_CURRENT_LIST_DIR}/libkish.map")
set_target_properties(kish-jni PROPERTIES OUTPUT_NAME kish LINK_DEPENDS "${KISH_EXPORTS}")
target_link_libraries(kish-jni PRIVATE kish log)
target_link_options(kish-jni PRIVATE
    -Wl,--undefined=JNI_OnLoad
    "-Wl,--version-script=${KISH_EXPORTS}"
    -Wl,--gc-sections
    -Wl,--as-needed
)
