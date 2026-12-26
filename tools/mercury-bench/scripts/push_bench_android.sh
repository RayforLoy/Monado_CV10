#!/usr/bin/env bash
# Push the arm64 Gate 2 bench bundle to the phone in resumable gzip chunks.
# Used when the adb link goes over Tailscale DERP and may drop mid-transfer.
#
# usage: push_bench_android.sh <local_dir> [serial=192.168.1.103:5555] [remote_dir=/data/local/tmp/mb/gate2]
# <local_dir> holds gzip files:
#   mercury_bench.gz, libonnxruntime.so.gz, grayscale_detection_160x160.onnx.gz,
#   grayscale_keypoint_jan18.onnx.gz, bright3.gray.gz
set -uo pipefail

LOCAL="${1:?local_dir required}"
SERIAL="${2:-192.168.1.103:5555}"
REMOTE="${3:-/data/local/tmp/mb/gate2}"
CHUNK_BYTES="${CHUNK_BYTES:-524288}"
RETRIES=30

FILES=(
    "mercury_bench.gz:mercury_bench"
    "libonnxruntime.so.gz:libonnxruntime.so"
    "grayscale_detection_160x160.onnx.gz:models/grayscale_detection_160x160.onnx"
    "grayscale_keypoint_jan18.onnx.gz:models/grayscale_keypoint_jan18.onnx"
    "bright3.gray.gz:bright3.gray"
)

local_md5() { md5 -q "$1"; }

# macOS has no timeout(1); use perl alarm wrapper.
timeout_cmd() {
    local secs="$1"
    shift
    perl -e 'alarm shift; exec @ARGV' "$secs" "$@"
}

ensure_device() {
    for _ in $(seq 1 $RETRIES); do
        if timeout_cmd 8 adb -s "$SERIAL" shell true >/dev/null 2>&1; then
            return 0
        fi
        adb disconnect "$SERIAL" >/dev/null 2>&1 || true
        timeout_cmd 10 adb connect "$SERIAL" >/dev/null 2>&1 || true
        sleep 3
    done
    return 1
}

remote_md5() {
    timeout_cmd 20 adb -s "$SERIAL" shell "md5sum '$1' 2>/dev/null" 2>/dev/null | awk '{print $1}' | tr -d '\r'
}

push_one_chunk() {
    local src="$1" dst="$2" want="$3"
    local try
    for try in $(seq 1 $RETRIES); do
        if [ "$(remote_md5 "$dst")" = "$want" ]; then
            return 0
        fi
        ensure_device || continue
        if timeout_cmd 180 adb -s "$SERIAL" push "$src" "$dst" >/dev/null 2>&1 &&
           [ "$(remote_md5 "$dst")" = "$want" ]; then
            return 0
        fi
        echo "  retry $try for $(basename "$dst")" >&2
        sleep 2
    done
    return 1
}

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

ensure_device || { echo "cannot reach device $SERIAL" >&2; exit 1; }
timeout_cmd 20 adb -s "$SERIAL" shell "mkdir -p '$REMOTE/models' '$REMOTE/chunks'" || exit 1

for entry in "${FILES[@]}"; do
    gz="${entry%%:*}"
    final="${entry##*:}"
    src="$LOCAL/$gz"
    [ -f "$src" ] || { echo "missing $src" >&2; exit 1; }
    gz_md5="$(local_md5 "$src")"

    if [ "$(timeout_cmd 20 adb -s "$SERIAL" shell "cat '$REMOTE/$final.gzmd5' 2>/dev/null" | tr -d '\r\n')" = "$gz_md5" ]; then
        echo "skip $final (already present)"
        continue
    fi

    rm -f "$WORK"/"$gz".part*
    split -b "$CHUNK_BYTES" -a 3 "$src" "$WORK/$gz.part"
    nparts=$(ls "$WORK"/"$gz".part* | wc -l | tr -d ' ')
    echo "$final: pushing $nparts chunk(s) ($(du -h "$src" | awk '{print $1}') gz)"
    for part in "$WORK"/"$gz".part*; do
        pname="$(basename "$part")"
        if ! push_one_chunk "$part" "$REMOTE/chunks/$pname" "$(local_md5 "$part")"; then
            echo "failed chunk $pname" >&2
            exit 1
        fi
    done
    cmd="cd '$REMOTE' && mkdir -p \"\$(dirname '$final')\" && cat chunks/$gz.part* | gzip -dc > '$final.tmp' && mv '$final.tmp' '$final' && echo '$gz_md5' > '$final.gzmd5' && rm -f chunks/$gz.part*"
    ok=0
    for try in $(seq 1 $RETRIES); do
        ensure_device || continue
        if timeout_cmd 60 adb -s "$SERIAL" shell "$cmd" >/dev/null 2>&1; then
            ok=1
            break
        fi
        sleep 2
    done
    if [ "$ok" = "1" ]; then
        echo "  $final ready"
    else
        echo "failed to reassemble $final" >&2
        exit 1
    fi
done
echo "push complete -> $REMOTE"
