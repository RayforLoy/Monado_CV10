#!/usr/bin/env bash
# Replay clips through mercury-replay and print a compact baseline table.
# Usage:
#   scripts/run_l3_suite.sh <calibration.bin> <out-dir> <clip.hvrds|dir>...
# A directory argument expands to its *.hvrds files, skipping names containing
# REJECTED or ABORTED (the L3 capture directory keeps failed takes alongside
# the 12 suite clips).
# Env: MERCURY_MODELS overrides the default models directory.
#      MERCURY_WORKER_THREADS defaults to 1 here for deterministic replay; the
#      tracker's multi-view worker threads otherwise make results run-to-run
#      nondeterministic under load (set to 4 to reproduce production threading).
set -euo pipefail
export MERCURY_WORKER_THREADS="${MERCURY_WORKER_THREADS:-1}"

if [ "$#" -lt 3 ]; then
    echo "usage: $0 <calibration.bin> <out-dir> <clip.hvrds|dir>..." >&2
    exit 2
fi

here="$(cd "$(dirname "$0")/.." && pwd)"
bin="$here/build/mercury-replay"
if [ ! -x "$bin" ]; then
    echo "missing $bin; run scripts/build_host.sh first" >&2
    exit 1
fi

calib="$1"
out_dir="$2"
shift 2

clips=()
for arg in "$@"; do
    if [ -d "$arg" ]; then
        found=0
        for f in "$arg"/*.hvrds; do
            [ -f "$f" ] || continue
            case "$(basename "$f")" in
                *REJECTED*|*ABORTED*) continue ;;
            esac
            clips+=("$f")
            found=1
        done
        if [ "$found" -eq 0 ]; then
            echo "no usable .hvrds files in $arg" >&2
            exit 1
        fi
    else
        clips+=("$arg")
    fi
done

mkdir -p "$out_dir"

for clip in "${clips[@]}"; do
    name="$(basename "$clip" .hvrds)"
    echo "== $name"
    "$bin" "$clip" "$calib" --label "$name" --quiet \
        --json "$out_dir/$name.json" --csv "$out_dir/$name.csv"
done

python3 - "$out_dir" <<'EOF'
import glob, json, os, sys
out = sys.argv[1]
rows = []
for path in sorted(glob.glob(os.path.join(out, "*.json"))):
    d = json.load(open(path))
    rows.append((d["label"], d["bright"], d["tracked"], d["tracked_pct"], d["presses"], d["releases"], d["gesture_stable"], d["gesture_switches"]))
print()
print(f"{'clip':28} {'bright':>6} {'tracked':>7} {'pct':>6} {'press':>5} {'rel':>3} {'gesture_stable[None..ILoveYou]':>34} {'sw':>3}")
for r in rows:
    print(f"{r[0]:28} {r[1]:>6} {r[2]:>7} {r[3]:>5.1f} {r[4]:>5} {r[5]:>3} {str(r[6]):>34} {r[7]:>3}")
EOF
