#!/usr/bin/env bash
# Cross-compile patched ONNX Runtime v1.22.0 for Android arm64-v8a.
# Usage:
#   ORT_SRC=... ORT_DEPS=... ANDROID_NDK=... ANDROID_SDK=... \
#     scripts/build_android.sh [build_dir] [abi=arm64-v8a] [api=29]
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
ORT_SRC="${ORT_SRC:?set ORT_SRC to the extracted ORT v1.22.0 tree}"
ORT_DEPS="${ORT_DEPS:?set ORT_DEPS to the dependency sources directory}"
BUILD_DIR="${1:-$HERE/../../../../ort-src/build_android}"
ABI="${2:-arm64-v8a}"
API="${3:-29}"
NDK="${ANDROID_NDK:?set ANDROID_NDK to the NDK root (e.g. .../ndk/26.3.11579264)}"
SDK="${ANDROID_SDK:?set ANDROID_SDK to the Android SDK root}"
PROTOC="${PROTOC:-$ORT_DEPS/protoc_dir/bin/protoc}"
PYTHON_BIN="${PYTHON_BIN:-python3}"

if patch -d "$ORT_SRC" -p1 --dry-run -s < "$HERE/xnnpack-add.patch" >/dev/null 2>&1; then
    patch -d "$ORT_SRC" -p1 --forward < "$HERE/xnnpack-add.patch"
fi

cd "$ORT_SRC"
PATH="$(dirname "$PYTHON_BIN"):$PATH" ./build.sh --config Release \
  --build_dir "$BUILD_DIR" --build_shared_lib --skip_tests --use_xnnpack \
  --parallel "${JOBS:-4}" --skip_submodule_sync \
  --android --android_abi "$ABI" --android_api "$API" \
  --android_sdk_path "$SDK" --android_ndk_path "$NDK" \
  --cmake_extra_defines \
  ONNX_CUSTOM_PROTOC_EXECUTABLE="$PROTOC" \
  onnxruntime_BUILD_UNIT_TESTS=OFF \
  FETCHCONTENT_FULLY_DISCONNECTED=ON \
  FETCHCONTENT_SOURCE_DIR_RE2="$ORT_DEPS/re2" \
  FETCHCONTENT_SOURCE_DIR_ABSEIL_CPP="$ORT_DEPS/abseil_cpp" \
  FETCHCONTENT_SOURCE_DIR_PROTOBUF="$ORT_DEPS/protobuf" \
  FETCHCONTENT_SOURCE_DIR_DATE="$ORT_DEPS/date" \
  FETCHCONTENT_SOURCE_DIR_MP11="$ORT_DEPS/mp11" \
  FETCHCONTENT_SOURCE_DIR_NLOHMANN_JSON="$ORT_DEPS/nlohmann_json" \
  FETCHCONTENT_SOURCE_DIR_PYTORCH_CPUINFO="$ORT_DEPS/pytorch_cpuinfo" \
  FETCHCONTENT_SOURCE_DIR_GSL="$ORT_DEPS/GSL" \
  FETCHCONTENT_SOURCE_DIR_SAFEINT="$ORT_DEPS/safeint" \
  FETCHCONTENT_SOURCE_DIR_FLATBUFFERS="$ORT_DEPS/flatbuffers" \
  FETCHCONTENT_SOURCE_DIR_ONNX="$ORT_SRC/cmake/external/onnx" \
  FETCHCONTENT_SOURCE_DIR_DLPACK="$ORT_DEPS/dlpack" \
  FETCHCONTENT_SOURCE_DIR_CXXOPTS="$ORT_DEPS/cxxopts" \
  FETCHCONTENT_SOURCE_DIR_FP16="$ORT_DEPS/fp16" \
  FETCHCONTENT_SOURCE_DIR_FXDIV="$ORT_DEPS/fxdiv" \
  FETCHCONTENT_SOURCE_DIR_PTHREADPOOL="$ORT_DEPS/pthreadpool" \
  FETCHCONTENT_SOURCE_DIR_EIGEN3="$ORT_DEPS/eigen" \
  FETCHCONTENT_SOURCE_DIR_GOOGLEXNNPACK="$ORT_DEPS/googlexnnpack" \
  FETCHCONTENT_SOURCE_DIR_KLEIDIAI="$ORT_DEPS/kleidiai" \
  CMAKE_POLICY_VERSION_MINIMUM=3.5
