#!/usr/bin/env bash
# Download and extract the ONNX Runtime Android AAR (headers + libonnxruntime.so)
# into tools/mercury-bench/third_party/onnxruntime-android (git-ignored).
#
# usage: fetch_ort_android.sh [version=1.22.0] [abi=arm64-v8a]
set -euo pipefail

VERSION="${1:-1.22.0}"
ABI="${2:-arm64-v8a}"
HERE="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$HERE/third_party/onnxruntime-android"
URL="https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/${VERSION}/onnxruntime-android-${VERSION}.aar"

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo "downloading $URL"
curl -fSL --retry 3 -o "$TMP/ort.aar" "$URL"
mkdir -p "$DEST/headers" "$DEST/jni/$ABI"
unzip -q -o "$TMP/ort.aar" 'headers/*' "jni/${ABI}/libonnxruntime.so" -d "$TMP/x"
cp -R "$TMP/x/headers/." "$DEST/headers/"
cp "$TMP/x/jni/${ABI}/libonnxruntime.so" "$DEST/jni/$ABI/libonnxruntime.so"
echo "$VERSION" > "$DEST/VERSION"

echo "ORT Android ${VERSION} (${ABI}) -> $DEST"
ls -l "$DEST/jni/$ABI/libonnxruntime.so"
