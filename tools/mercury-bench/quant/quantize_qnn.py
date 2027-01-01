#!/usr/bin/env python3
"""Static QDQ quantization with ONNX Runtime's official QNN config helper.

Activation QUInt8 (a8w8) and QUInt16 (a16w8), weights QUInt8, per-channel.
Calibration clips = l3_01..l3_08; clips l3_09..l3_12 are held out for eval.

KeyNet (a16w8) requires realistic lastKeypoints calibration values: the input
is quantized too, and calibrating it at all-zero collapses its range to scale
1.0 (destroys the temporal prior in tracking mode). We feed uniform [-1, 1]
coordinates, matching make_projection_instructions' normalized coordinate.
"""
import argparse, json, os
import numpy as np
from onnxruntime.quantization import CalibrationDataReader, QuantType as QT, quantize
from onnxruntime.quantization.execution_providers.qnn import get_qnn_qdq_config


def clip_id(m):
    return int(m["clip"].split("_")[1])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True)
    ap.add_argument("--models", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)
    det_X = np.load(os.path.join(args.data, "det_X.npy"))
    kpt_X = np.load(os.path.join(args.data, "kpt_X.npy"))
    det_meta = json.load(open(os.path.join(args.data, "det_meta.json")))
    kpt_meta = json.load(open(os.path.join(args.data, "kpt_meta.json")))
    det_cal = [i for i, m in enumerate(det_meta) if clip_id(m) <= 8]
    kpt_cal = [i for i, m in enumerate(kpt_meta) if clip_id(m) <= 8]

    class DetReader(CalibrationDataReader):
        def __init__(self, idxs):
            self.it = iter([{"inputImg": det_X[i:i + 1]} for i in idxs])
        def get_next(self):
            return next(self.it, None)

    class KptReader(CalibrationDataReader):
        def __init__(self, idxs, seed=99):
            rng = np.random.default_rng(seed)
            self.it = iter([{
                "inputImg": kpt_X[i:i + 1],
                "lastKeypoints": rng.uniform(-1, 1, (1, 42)).astype(np.float32),
                "useLastKeypoints": np.array([1.0], np.float32),
            } for i in idxs])
        def get_next(self):
            return next(self.it, None)

    for tag, act in [("a8w8", QT.QUInt8), ("a16w8", QT.QUInt16)]:
        for name, src, reader in [
            ("det", "grayscale_detection_160x160.onnx", DetReader(det_cal)),
            ("kpt", "grayscale_keypoint_jan18.onnx", KptReader(kpt_cal)),
        ]:
            cfg = get_qnn_qdq_config(os.path.join(args.models, src), reader,
                                     activation_type=act, weight_type=QT.QUInt8,
                                     per_channel=True, activation_symmetric=False)
            dst = os.path.join(args.out, f"{name}_{tag}.onnx")
            quantize(os.path.join(args.models, src), dst, quant_config=cfg)
            print("done", name, tag, os.path.getsize(dst), flush=True)


if __name__ == "__main__":
    main()
