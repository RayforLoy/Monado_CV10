#!/usr/bin/env bash
# Build patched ONNX Runtime v1.22.0 for host (macOS x86_64/arm64, Linux, ...)
# with the XNNPACK EP and the Add kernel from ../xnnpack-add.patch.
#
# Usage:
#   ORT_SRC=/path/to/onnxruntime-1.22.0 ORT_DEPS=/path/to/deps_src \
#     scripts/build_host.sh [build_dir]
#
# ORT_DEPS must contain the dependency source trees (see README.md):
#   re2 abseil_cpp protobuf date mp11 nlohmann_json pytorch_cpuinfo GSL
#   safeint flatbuffers onnx dlpack cxxopts fp16 fxdiv pthreadpool eigen
#   googlexnnpack kleidiai protoc_dir (protoc binary at bin/protoc)
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
ORT_SRC="${ORT_SRC:?set ORT_SRC to the extracted ORT v1.22.0 tree}"
ORT_DEPS="${ORT_DEPS:?set ORT_DEPS to the dependency sources directory}"
BUILD_DIR="${1:-$HERE/../../../../ort-src/build_host}"
PROTOC="${PROTOC:-$ORT_DEPS/protoc_dir/bin/protoc}"
PYTHON_BIN="${PYTHON_BIN:-python3}"

# apply patch if not already applied (idempotent dry-run)
if patch -d "$ORT_SRC" -p1 --dry-run -s < "$HERE/xnnpack-add.patch" >/dev/null 2>&1; then
    patch -d "$ORT_SRC" -p1 --forward < "$HERE/xnnpack-add.patch"
fi

cd "$ORT_SRC"
PATH="$(dirname "$PYTHON_BIN"):$PATH" ./build.sh --config Release \
  --build_dir "$BUILD_DIR" --build_shared_lib --skip_tests --use_xnnpack \
  --parallel "${JOBS:-4}" --skip_submodule_sync \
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
