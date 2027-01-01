#!/usr/bin/env bash
# Build the host mercury-replay tool against the current Monado_CV10 tree.
# Usage: scripts/build_host.sh [build-dir]
# Env:   MERCURY_ENV_DIR  conda env with OpenCV / ONNX Runtime / Eigen3 / glslangValidator
#                           (default: ~/hvrg/mercury-probe/env2)
set -euo pipefail

here="$(cd "$(dirname "$0")/.." && pwd)"
build="${1:-$here/build}"

args=(-S "$here" -B "$build" -G Ninja)
if [ -n "${MERCURY_ENV_DIR:-}" ]; then
    args+=("-DMERCURY_ENV_DIR=$MERCURY_ENV_DIR")
fi
cmake "${args[@]}"
cmake --build "$build" --target mercury-replay
echo "built: $build/mercury-replay"
