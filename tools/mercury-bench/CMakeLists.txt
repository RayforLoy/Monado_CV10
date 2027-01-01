# mercury_bench -- Gate 2 pre-research: standalone Mercury ONNX bench.
#
# Measures the two Mercury models (DetNet 160x160 + KeyNet 128x128) plus the
# CV10 image front-end (median3 + CLAHE + blackbar + normalize) on host or on
# Android arm64, without linking the rest of Monado or OpenCV.
#
# Host build (macOS, ORT from the mercury-probe conda env):
#   cmake -S tools/mercury-bench -B tools/mercury-bench/build -G Ninja \
#     -DONNXRuntime_ROOT_DIR="$HOME/hvrg/mercury-probe/env2"
#   cmake --build tools/mercury-bench/build
#
# Android arm64 build:
#   scripts/fetch_ort_android.sh            # downloads onnxruntime-android AAR
#   scripts/build_android.sh                # uses NDK r26d + extracted ORT
#
# Run:
#   mercury_bench --models DIR --frames bright.gray --iters 50 --json out.json
#   scripts/extract_bright_frames.py <clip.hvrds> bright.gray --limit 60

cmake_minimum_required(VERSION 3.20)
project(mercury_bench VERSION 0.1.0 LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
endif()

# ---- ONNX Runtime -----------------------------------------------------------
# Host:    -DONNXRuntime_ROOT_DIR=<prefix with include/ and lib/ (or conda env)>
# Android: -DORT_ANDROID_ROOT=<dir extracted from onnxruntime-android AAR:
#          headers/*.h + jni/<abi>/libonnxruntime.so>
if(ANDROID)
    set(ORT_ANDROID_ROOT
        "${CMAKE_CURRENT_SOURCE_DIR}/third_party/onnxruntime-android"
        CACHE PATH "Extracted onnxruntime-android AAR (headers/, jni/)")
    set(_ort_header "${ORT_ANDROID_ROOT}/headers/onnxruntime_cxx_api.h")
    set(_ort_lib "${ORT_ANDROID_ROOT}/jni/${ANDROID_ABI}/libonnxruntime.so")
    if(NOT EXISTS "${_ort_header}" OR NOT EXISTS "${_ort_lib}")
        message(FATAL_ERROR
            "ONNX Runtime Android not found under ${ORT_ANDROID_ROOT}\n"
            "Run scripts/fetch_ort_android.sh first (ABI=${ANDROID_ABI}).")
    endif()
    add_library(onnxruntime SHARED IMPORTED)
    set_target_properties(onnxruntime PROPERTIES
        IMPORTED_LOCATION "${_ort_lib}"
        INTERFACE_INCLUDE_DIRECTORIES "${ORT_ANDROID_ROOT}/headers")
else()
    set(ONNXRuntime_ROOT_DIR "$ENV{HOME}/hvrg/mercury-probe/env2"
        CACHE PATH "Prefix containing ONNX Runtime headers and libonnxruntime")
    find_path(_ort_inc onnxruntime_cxx_api.h
        PATHS "${ONNXRuntime_ROOT_DIR}"
        PATH_SUFFIXES include include/onnxruntime/core/session headers)
    find_library(_ort_lib NAMES onnxruntime
        PATHS "${ONNXRuntime_ROOT_DIR}"
        PATH_SUFFIXES lib)
    if(NOT _ort_inc OR NOT _ort_lib)
        message(FATAL_ERROR
            "ONNX Runtime not found under ONNXRuntime_ROOT_DIR=${ONNXRuntime_ROOT_DIR} "
            "(include=${_ort_inc} lib=${_ort_lib})")
    endif()
    add_library(onnxruntime UNKNOWN IMPORTED)
    set_target_properties(onnxruntime PROPERTIES
        IMPORTED_LOCATION "${_ort_lib}"
        INTERFACE_INCLUDE_DIRECTORIES "${_ort_inc}")
endif()

message(STATUS "mercury_bench: ORT lib = ${_ort_lib}")

# ---- bench executable -------------------------------------------------------
add_executable(mercury_bench
    src/main.cpp
    src/mercury_bench.cpp
    src/image_ops.cpp)

target_include_directories(mercury_bench PRIVATE src)
target_link_libraries(mercury_bench PRIVATE onnxruntime)
target_compile_options(mercury_bench PRIVATE -Wall -Wextra)

if(ANDROID)
    # libonnxruntime.so is pushed next to the binary (adb push dir /data/local/tmp/mercury-bench).
    set_target_properties(mercury_bench PROPERTIES
        BUILD_RPATH "\$ORIGIN"
        INSTALL_RPATH "\$ORIGIN")
    # The QNN AAR's libonnxruntime.so has no NNAPI EP (and no legacy NNAPI C shim).
    if(ORT_ANDROID_ROOT MATCHES "qnn")
        target_compile_definitions(mercury_bench PRIVATE MERBENCH_NO_NNAPI=1)
    endif()
endif()

# Front-end-only micro bench (median3 + CLAHE), no ORT dependency: small binary
# for quick adb push to the phone.
add_executable(imgbench src/imgbench_main.cpp src/image_ops.cpp)
target_include_directories(imgbench PRIVATE src)
target_compile_options(imgbench PRIVATE -Wall -Wextra)
if(ANDROID)
    set_target_properties(imgbench PROPERTIES
        BUILD_RPATH "\$ORIGIN"
        INSTALL_RPATH "\$ORIGIN")
endif()
