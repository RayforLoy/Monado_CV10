#!/usr/bin/env bash
# Cross-compile mercury_bench for Android arm64-v8a.
# Prereq: scripts/fetch_ort_android.sh (default) or scripts/fetch_qnn_android.sh (qnn).
# usage: build_android.sh [abi=arm64-v8a] [build_dir] [variant=default|qnn]
#   qnn builds against onnxruntime-android-qnn (QNN EP); libs are NOT bundled,
#   push third_party/onnxruntime-android-qnn/qnn/<abi>/* into the same dir as
#   libonnxruntime.so on device.
set -euo pipefail

ABI="${1:-arm64-v8a}"
HERE="$(cd "$(dirname "$0")/.." && pwd)"
VARIANT="${3:-${ORT_VARIANT:-default}}"

if [ "$VARIANT" = "qnn" ]; then
    BUILD="${2:-$HERE/build-android-qnn}"
    ORT_ROOT="$HERE/third_party/onnxruntime-android-qnn"
else
    BUILD="${2:-$HERE/build-android}"
    ORT_ROOT="$HERE/third_party/onnxruntime-android"
fi
if [ ! -f "$ORT_ROOT/jni/$ABI/libonnxruntime.so" ]; then
    echo "missing $ORT_ROOT/jni/$ABI/libonnxruntime.so; run scripts/fetch_ort_android.sh or fetch_qnn_android.sh" >&2
    exit 1
fi

NDK_DEFAULT="$HOME/Library/Android/sdk/ndk/26.3.11579264"
NDK="${ANDROID_NDK_HOME:-$NDK_DEFAULT}"
if [ ! -d "$NDK" ]; then
    echo "NDK not found: $NDK (set ANDROID_NDK_HOME)" >&2
    exit 1
fi

cmake -S "$HERE" -B "$BUILD" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM=android-29 \
    -DCMAKE_BUILD_TYPE=Release \
    -DORT_ANDROID_ROOT="$ORT_ROOT"
cmake --build "$BUILD" -j
ls -l "$BUILD/mercury_bench"
file "$BUILD/mercury_bench"
