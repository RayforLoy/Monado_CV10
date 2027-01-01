#!/usr/bin/env bash
# Download ONNX Runtime Android QNN AAR + the Qualcomm QNN runtime libraries
# needed for the HTP backend, into third_party/onnxruntime-android-qnn/
# (git-ignored).
#
#   third_party/onnxruntime-android-qnn/headers/            ORT C/C++ headers
#   third_party/onnxruntime-android-qnn/jni/<abi>/libonnxruntime.so
#   third_party/onnxruntime-android-qnn/qnn/<abi>/           HTP runtime libs
#
# The QNN AAR itself does not bundle Qualcomm's proprietary QNN libraries; they
# come from the com.qualcomm.qti:qnn-runtime AAR (Qualcomm AI Hub Model License).
# Only the libraries for one HTP architecture are extracted; the default is
# HTP v73 (Snapdragon 8 Gen 2 / SM8550, the CV10 phone target).
#
# usage: fetch_qnn_android.sh [ort_version=1.22.0] [qnn_runtime_version=2.33.0] [abi=arm64-v8a] [htp_arch=73]
set -euo pipefail

ORT_VERSION="${1:-1.22.0}"
QNN_VERSION="${2:-2.33.0}"
ABI="${3:-arm64-v8a}"
HTP_ARCH="${4:-73}"

HERE="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$HERE/third_party/onnxruntime-android-qnn"
ORT_URL="https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android-qnn/${ORT_VERSION}/onnxruntime-android-qnn-${ORT_VERSION}.aar"
QNN_URL="https://repo1.maven.org/maven2/com/qualcomm/qti/qnn-runtime/${QNN_VERSION}/qnn-runtime-${QNN_VERSION}.aar"

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo "downloading $ORT_URL"
curl -fSL --retry 3 -o "$TMP/ort.aar" "$ORT_URL"
mkdir -p "$DEST/headers" "$DEST/jni/$ABI" "$DEST/qnn/$ABI"
unzip -q -o "$TMP/ort.aar" 'headers/*' "jni/${ABI}/libonnxruntime.so" -d "$TMP/ort"
cp -R "$TMP/ort/headers/." "$DEST/headers/"
cp "$TMP/ort/jni/${ABI}/libonnxruntime.so" "$DEST/jni/$ABI/libonnxruntime.so"

echo "downloading $QNN_URL"
curl -fSL --retry 3 -o "$TMP/qnn.aar" "$QNN_URL"
unzip -q -o "$TMP/qnn.aar" "jni/${ABI}/*" -d "$TMP/qnn"
for lib in libQnnHtp.so libQnnSystem.so "libQnnHtpV${HTP_ARCH}Stub.so" \
           "libQnnHtpV${HTP_ARCH}Skel.so" libQnnHtpPrepare.so; do
    if [ ! -f "$TMP/qnn/jni/${ABI}/$lib" ]; then
        echo "missing $lib in qnn-runtime ${QNN_VERSION} AAR" >&2
        exit 1
    fi
    cp "$TMP/qnn/jni/${ABI}/$lib" "$DEST/qnn/$ABI/$lib"
done

echo "$ORT_VERSION" > "$DEST/ORT_VERSION"
echo "$QNN_VERSION" > "$DEST/QNN_VERSION"
echo "$HTP_ARCH" > "$DEST/HTP_ARCH"

echo "ORT Android QNN ${ORT_VERSION}, qnn-runtime ${QNN_VERSION}, HTP v${HTP_ARCH} (${ABI}) -> $DEST"
ls -l "$DEST/jni/$ABI/libonnxruntime.so" "$DEST/qnn/$ABI/"
