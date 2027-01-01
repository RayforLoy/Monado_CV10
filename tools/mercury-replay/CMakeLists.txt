cmake_minimum_required(VERSION 3.22)
# Standalone host build for mercury-replay. Wraps the Monado repository as a
# subproject so the replay binary links the real t_ht_mercury + the production
# MercuryHandPipeline.cpp from the Android target directory, with no Android
# or Gradle involved.
project(mercury_replay VERSION 25.1.0 LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release CACHE STRING "" FORCE)
endif()

# Host dependencies (OpenCV, ONNX Runtime, Eigen3, glslangValidator) come from
# the conda-forge env used by mercury-probe; override with -DMERCURY_ENV_DIR=
if(NOT DEFINED MERCURY_ENV_DIR OR MERCURY_ENV_DIR STREQUAL "")
    if(DEFINED ENV{MERCURY_ENV_DIR} AND NOT "$ENV{MERCURY_ENV_DIR}" STREQUAL "")
        set(MERCURY_ENV_DIR "$ENV{MERCURY_ENV_DIR}")
    else()
        set(MERCURY_ENV_DIR "$ENV{HOME}/hvrg/mercury-probe/env2")
    endif()
endif()
if(NOT EXISTS "${MERCURY_ENV_DIR}/lib/cmake/opencv4/OpenCVConfig.cmake")
    message(FATAL_ERROR "MERCURY_ENV_DIR=${MERCURY_ENV_DIR} has no OpenCV cmake package; "
                        "pass -DMERCURY_ENV_DIR=<conda env with opencv, onnxruntime, eigen>")
endif()
set(OpenCV_DIR "${MERCURY_ENV_DIR}/lib/cmake/opencv4" CACHE PATH "" FORCE)
set(ONNXRuntime_ROOT_DIR "${MERCURY_ENV_DIR}" CACHE PATH "" FORCE)
set(Eigen3_DIR "${MERCURY_ENV_DIR}/share/eigen3/cmake" CACHE PATH "" FORCE)

find_program(GLSLANGVALIDATOR_COMMAND glslangValidator HINTS "${MERCURY_ENV_DIR}/bin")
if(NOT GLSLANGVALIDATOR_COMMAND)
    message(FATAL_ERROR "glslangValidator not found in ${MERCURY_ENV_DIR}/bin; Monado's SPIR-V.cmake requires it even for host tools")
endif()

# AppleClang 14's libc++ has no <source_location>; compat/ provides a stub.
include_directories(BEFORE "${CMAKE_CURRENT_SOURCE_DIR}/compat")

# Trim Monado down to the tracking/ONNX libraries the replay needs. Cache
# options land before Monado's own option() calls.
set(XRT_MODULE_COMPOSITOR OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_COMPOSITOR_MULTI OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_COMPOSITOR_NULL OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_COMPOSITOR_UTIL OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_COMPOSITOR_MOCK OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_IPC OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_MONADO_CLI OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_MONADO_GUI OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_OPENVR_STATE_TRACKER OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_OPENXR_STATE_TRACKER OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_MONADO_SERVICE OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_CONSTELLATION_TRACKING OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_AUX_HTC OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_AUX_VIVE OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_AUX_SHADERS OFF CACHE BOOL "" FORCE)
set(XRT_BUILD_SAMPLES OFF CACHE BOOL "" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(XRT_FEATURE_DEBUG_GUI OFF CACHE BOOL "" FORCE)
set(XRT_FEATURE_CLIENT_DEBUG_GUI OFF CACHE BOOL "" FORCE)
set(XRT_BUILD_DRIVER_HANDTRACKING OFF CACHE BOOL "" FORCE)
set(XRT_MODULE_MERCURY_HANDTRACKING ON CACHE BOOL "" FORCE)

set(MONADO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../..")
add_subdirectory("${MONADO_ROOT}" monado)

add_executable(mercury-replay
    replay_main.cpp
    "${MONADO_ROOT}/src/xrt/targets/openxr_android/src/main/cpp/mercury_hand_pipeline.cpp")
target_include_directories(mercury-replay PRIVATE
    "${MONADO_ROOT}/src/xrt/targets/openxr_android/src/main/cpp"
    "${MONADO_ROOT}/src/xrt/tracking/hand/mercury")
target_link_libraries(mercury-replay PRIVATE t_ht_mercury)
set_target_properties(mercury-replay PROPERTIES
    BUILD_RPATH "${MERCURY_ENV_DIR}/lib"
    INSTALL_RPATH "${MERCURY_ENV_DIR}/lib")

# Pure header test for hg_gesture.hpp (same synthetic-hand checks as
# hand-pointer's gesture classifier tests, no Monado link needed).
add_executable(mercury-gesture-test gesture_test.cpp)
target_include_directories(mercury-gesture-test PRIVATE
    "${MONADO_ROOT}/src/xrt/tracking/hand/mercury")

# Pure header test for hg_pinch.hpp (front gate + optional side-view gate).
add_executable(mercury-pinch-test pinch_gate_test.cpp)
target_include_directories(mercury-pinch-test PRIVATE
    "${MONADO_ROOT}/src/xrt/tracking/hand/mercury")
