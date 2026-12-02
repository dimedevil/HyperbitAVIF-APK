cmake_minimum_required(VERSION 3.22.1)
project(hyperbit_avif_jni LANGUAGES C CXX)

include(FetchContent)

# Ensure Position Independent Code (-fPIC) for static libaom/libavif linked into shared .so
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CONFIG_PIC 1 CACHE STRING "" FORCE)

# Explicit Android ABI -> libaom CPU mapping
# Keep runtime CPU detection enabled (uses getauxval on Android) and disable SVE/SVE2
# so devices without SVE hardware never hit SIGILL during AV1 encoding.
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(AOM_TARGET_CPU "arm64" CACHE STRING "" FORCE)
    set(ENABLE_NASM OFF CACHE BOOL "" FORCE)
    set(ENABLE_SVE OFF CACHE BOOL "" FORCE)
    set(ENABLE_SVE2 OFF CACHE BOOL "" FORCE)
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(AOM_TARGET_CPU "generic" CACHE STRING "" FORCE)
    set(ENABLE_NASM OFF CACHE BOOL "" FORCE)
endif()

# Trim libaom build to library-only for faster & cleaner CI compilation
set(ENABLE_APPS OFF CACHE BOOL "" FORCE)
set(ENABLE_DOCS OFF CACHE BOOL "" FORCE)
set(ENABLE_EXAMPLES OFF CACHE BOOL "" FORCE)
set(ENABLE_TESTDATA OFF CACHE BOOL "" FORCE)
set(ENABLE_TESTS OFF CACHE BOOL "" FORCE)
set(ENABLE_TOOLS OFF CACHE BOOL "" FORCE)

# Configure libavif v1.4.1 (bundles libaom v3.13.2)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(AVIF_CODEC_AOM LOCAL CACHE STRING "" FORCE)
set(AVIF_CODEC_AOM_ENCODE ON CACHE BOOL "" FORCE)
set(AVIF_CODEC_AOM_DECODE ON CACHE BOOL "" FORCE)
set(AVIF_LIBYUV OFF CACHE BOOL "" FORCE)
set(AVIF_LIBSHARPYUV OFF CACHE BOOL "" FORCE)
set(AVIF_JPEG OFF CACHE STRING "" FORCE)
set(AVIF_ZLIBPNG OFF CACHE STRING "" FORCE)
set(AVIF_LIBXML2 OFF CACHE STRING "" FORCE)
set(AVIF_BUILD_APPS OFF CACHE BOOL "" FORCE)
set(AVIF_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(AVIF_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(AVIF_BUILD_MAN_PAGES OFF CACHE BOOL "" FORCE)
set(AVIF_ENABLE_WERROR OFF CACHE BOOL "" FORCE)
set(AVIF_ENABLE_GTEST OFF CACHE BOOL "" FORCE)

FetchContent_Declare(
    libavif
    GIT_REPOSITORY https://github.com/AOMediaCodec/libavif.git
    GIT_TAG v1.4.1
    GIT_SHALLOW TRUE
)
FetchContent_MakeAvailable(libavif)

add_library(hyperbit_avif_jni SHARED
    avif_jni.cpp
)

target_link_libraries(hyperbit_avif_jni
    PRIVATE
    avif
    jnigraphics
    log
)
