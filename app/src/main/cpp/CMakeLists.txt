# S21FE: builds a small JNI library that losslessly re-optimizes JPEG files with mozjpeg
# (optimized Huffman tables + progressive scans). mozjpeg is fetched and built from source.
cmake_minimum_required(VERSION 3.22.1)
project(mozjpeg_jni C)

include(FetchContent)

# Build only what we need: a static libjpeg (mozjpeg), no shared lib, no turbojpeg wrapper,
# no PNG tooling, and no SIMD (so we don't need NASM/YASM in CI).
set(ENABLE_SHARED OFF CACHE BOOL "" FORCE)
set(ENABLE_STATIC ON CACHE BOOL "" FORCE)
set(WITH_SIMD OFF CACHE BOOL "" FORCE)
set(WITH_TURBOJPEG OFF CACHE BOOL "" FORCE)
set(PNG_SUPPORTED OFF CACHE BOOL "" FORCE)

FetchContent_Declare(
    mozjpeg
    GIT_REPOSITORY https://github.com/mozilla/mozjpeg.git
    GIT_TAG v4.1.1
)
FetchContent_MakeAvailable(mozjpeg)

add_library(mozjpeg_jni SHARED mozjpeg_jni.c)

target_include_directories(mozjpeg_jni PRIVATE
    ${mozjpeg_SOURCE_DIR}
    ${mozjpeg_BINARY_DIR}
)

target_link_libraries(mozjpeg_jni jpeg-static)
