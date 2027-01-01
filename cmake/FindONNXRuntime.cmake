# Copyright 2021-2022, Collabora, Ltd.
#
# SPDX-License-Identifier: BSL-1.0
#
# Distributed under the Boost Software License, Version 1.0.
# (See accompanying file LICENSE_1_0.txt or copy at
# http://www.boost.org/LICENSE_1_0.txt)
#
# Original Author:
# 2021 Moshi Turner <moshiturner@protonmail.com>
# 2021 Rylie Pavlik <rylie.pavlik@collabora.com>

#.rst:
# FindONNXRuntime
# ---------------
#
# Find the ONNX runtime
#
# Targets
# ^^^^^^^
#
# If successful, the following import target is created.
#
# ``ONNXRuntime::ONNXRuntime``
#
# Cache variables
# ^^^^^^^^^^^^^^^
#
# The following cache variable may also be set to assist/control the operation of this module:
#
# ``ONNXRuntime_ROOT_DIR``
#  The root to search for ONNX runtime.
#

include(FeatureSummary)
set_package_properties(
    ONNXRuntime PROPERTIES
    URL "https://onnxruntime.ai/"
    DESCRIPTION "Machine learning runtime")

set(ONNXRuntime_ROOT_DIR
    "${ONNXRuntime_ROOT_DIR}"
    CACHE PATH "Root to search for ONNXRuntime")

# On Android, find_library/find_path are re-rooted by the NDK toolchain and do
# not see host paths. Look directly in an extracted onnxruntime-android AAR:
#   ${ONNXRuntime_ROOT_DIR}/headers/*.h
#   ${ONNXRuntime_ROOT_DIR}/jni/${ANDROID_ABI}/libonnxruntime.so
if(ANDROID AND ONNXRuntime_ROOT_DIR)
    if(EXISTS "${ONNXRuntime_ROOT_DIR}/headers/onnxruntime_cxx_api.h" AND
       EXISTS "${ONNXRuntime_ROOT_DIR}/jni/${ANDROID_ABI}/libonnxruntime.so")
        set(ONNXRuntime_INCLUDE_DIR "${ONNXRuntime_ROOT_DIR}/headers" CACHE PATH "ONNX Runtime headers" FORCE)
        set(ONNXRuntime_LIBRARY "${ONNXRuntime_ROOT_DIR}/jni/${ANDROID_ABI}/libonnxruntime.so"
            CACHE FILEPATH "ONNX Runtime library" FORCE)
    endif()
endif()

find_package(PkgConfig)
pkg_check_modules(PC_ONNXRuntime QUIET libonnxruntime)

if(NOT ONNXRuntime_LIBRARY)
    find_library(
        ONNXRuntime_LIBRARY
        NAMES onnxruntime
    PATHS ${ONNXRuntime_ROOT_DIR}
        PATH_SUFFIXES lib jni/${ANDROID_ABI} jni/arm64-v8a
        HINTS ${PC_ONNXRuntime_LIBRARY_DIRS})
endif()
if(NOT ONNXRuntime_INCLUDE_DIR)
    find_path(
        ONNXRuntime_INCLUDE_DIR onnxruntime_cxx_api.h
        PATHS ${ONNXRuntime_ROOT_DIR}
        PATH_SUFFIXES onnxruntime include include/onnxruntime onnxruntime/core/session
                      include/onnxruntime/core/session headers
        HINTS ${PC_ONNXRuntime_INCLUDE_DIRS})
endif()

include(FindPackageHandleStandardArgs)
find_package_handle_standard_args(
    ONNXRuntime REQUIRED_VARS ONNXRuntime_INCLUDE_DIR ONNXRuntime_LIBRARY)

if(ONNXRuntime_FOUND)
    set(ONNXRuntime_INCLUDE_DIRS ${ONNXRuntime_INCLUDE_DIR})
    set(ONNXRuntime_LIBRARIES "${ONNXRuntime_LIBRARY}")
    if(NOT TARGET ONNXRuntime::ONNXRuntime)
        add_library(ONNXRuntime::ONNXRuntime UNKNOWN IMPORTED)
    endif()
    set_target_properties(
        ONNXRuntime::ONNXRuntime PROPERTIES INTERFACE_INCLUDE_DIRECTORIES
                                            "${ONNXRuntime_INCLUDE_DIRS}")
    set_target_properties(
        ONNXRuntime::ONNXRuntime
        PROPERTIES IMPORTED_LINK_INTERFACE_LANGUAGES "C"
                   IMPORTED_LOCATION "${ONNXRuntime_LIBRARY}")
    mark_as_advanced(ONNXRuntime_INCLUDE_DIRS ONNXRuntime_LIBRARY)
endif()

mark_as_advanced(ONNXRuntime_ROOT_DIR)
