# Mercury XNNPACK graph surgery (host pre-research)

Scripts: `graph_surgery.py` (model rewrites), `partition_ledger.py` (static
XNNPACK-EP partition/boundary ledger for ORT v1.22 rules). Results and
interpretation: `hand-pointer/docs/l3-graph-surgery-2026-12-27.md`.

```sh
# full surgery (BN fold + FC-to-Conv tails + KeyNet Pad/Unsqueeze cleanup)
python graph_surgery.py --models /path/to/models --out models_surg

# bit-exact cleanups only (KeyNet no-op Pad removal + broadcast Mul)
python graph_surgery.py --models /path/to/models --out models_exact \
  --det-mode skip --kpt-mode exact

# static partition ledger
python partition_ledger.py /path/to/models/*.onnx models_surg/grayscale_*.onnx

# host number check + L3 replay with production pipeline
MERCURY_MODELS=$PWD/models_surg \
  ../../mercury-replay/scripts/run_l3_suite.sh /path/to/calibration.bin out_dir /path/to/l3-captures
```

Key results (2026-12-27): full surgery is numerically equivalent (det max abs
diff 3.6e-7 over 576 frames; kpt extras/curls <=3.8e-6, heatmap bit-exact),
cuts partitions (DetNet XNN 14->11, CPU 12->6; KeyNet 18->14, 11->9), but
boundary tensor volume barely moves (102.8k->99.4k, 904.7k->901.6k; 96-97% is
residual Add, which XNNPACK EP does not support) and host L3 replay flips 5/12
clips at that rounding noise via downstream tracker branch selection.
Bit-exact cleanups keep replay identical but do not change partitions.
See the report for the full table and verdict.
