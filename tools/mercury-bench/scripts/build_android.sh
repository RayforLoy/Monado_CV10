#!/usr/bin/env bash
# Cross-compile mercury_bench for Android arm64-v8a.
# Prereq: scripts/fetch_ort_android.sh (extracts ORT AAR into third_party/).
# usage: build_android.sh [abi=arm64-v8a] [build_dir=tools/mercury-bench/build-android]
set -euo pipefail

ABI="${1:-arm64-v8a}"
HERE="$(cd "$(dirname "$0")/.." && pwd)"
BUILD="${2:-$HERE/build-android}"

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
    -DCMAKE_BUILD_TYPE=Release
cmake --build "$BUILD" -j
ls -l "$BUILD/mercury_bench"
file "$BUILD/mercury_bench"
