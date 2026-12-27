#!/usr/bin/env python3
"""Prepare calibration/test tensors for Mercury DetNet + KeyNet quantization.

Input:  --frames DIR  with <clip>_<bi>_{L,R}.gray (640x480 enhanced frames, uint8)
                      and (optional) <clip>_<bi>_L_det.f32 (160x160 float32, for
                      checking the Python replica of imgops::prepare_detector_input).
                      Produce them with dump_enhanced.cpp.
Output: --out DIR     det_X.npy [N,1,160,160], det_meta.json (clip, bi, eye),
                      det_fp32_out.npy [N,8], kpt_X.npy [M,1,128,128],
                      kpt_meta.json (conf, side added).

The KeyNet crops here are the axis-aligned ROI approximation used by
tools/mercury-bench (NOT the production stereographic crop in hg_sync), so
calibration ranges for KeyNet are approximate; the L3 host replay
(tools/mercury-replay) is the authoritative regression on production crops.
"""
import argparse, glob, json, os
import numpy as np
import onnxruntime as ort

W, H, DET, KPT = 640, 480, 160, 128


def det_input_from_enhanced(enh: np.ndarray):
    """Exact replica of imgops::prepare_detector_input (orientation 0):
    4:1 center-2x2 box average -> 160x160 letterbox (ty=20) -> mean/std normalize."""
    e = enh.astype(np.uint16)
    r0 = e[1::4][:120]
    r1 = e[2::4][:120]
    s = (r0[:, 1::4][:, :DET] + r0[:, 2::4][:, :DET] +
         r1[:, 1::4][:, :DET] + r1[:, 2::4][:, :DET] + 2) >> 2
    binned = np.zeros((DET, DET), dtype=np.uint8)
    binned[20:140, :] = s.astype(np.uint8)
    v = binned.astype(np.float64) / 255.0
    mean = v.mean()
    std = np.sqrt(max(0.0, (v * v).mean() - mean * mean))
    scale = np.float32(np.float32(0.25 / std) * np.float32(1.0 / 255.0))
    shift = np.float32(0.5 - mean * 0.25 / std)
    return (binned.astype(np.float32) * scale + shift).astype(np.float32), binned


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--frames", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--models", required=True)
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)
    F = args.frames

    files = sorted(glob.glob(os.path.join(F, "*_L.gray")))
    maxdiff = 0.0
    checked = 0
    for f in files[:5]:
        base = os.path.basename(f)[:-len("_L.gray")]
        enh = np.fromfile(f, dtype=np.uint8).reshape(H, W)
        mine, _ = det_input_from_enhanced(enh)
        ref_path = os.path.join(F, base + "_L_det.f32")
        if os.path.exists(ref_path):
            ref = np.fromfile(ref_path, dtype=np.float32).reshape(DET, DET)
            maxdiff = max(maxdiff, float(np.abs(mine - ref).max()))
            checked += 1
    if checked:
        print(f"python vs C++ det input max abs diff: {maxdiff}")
        assert maxdiff == 0.0, "Python det preprocessing does not match imgops"

    det_X, meta = [], []
    for f in files:
        base = os.path.basename(f)[:-len("_L.gray")]
        clip, bi = base.rsplit("_", 1)
        for eye in ("L", "R"):
            enh = np.fromfile(os.path.join(F, f"{base}_{eye}.gray"), dtype=np.uint8).reshape(H, W)
            x, _ = det_input_from_enhanced(enh)
            det_X.append(x)
            meta.append({"clip": clip, "bi": int(bi), "eye": eye})
    det_X = np.stack(det_X)[:, None, :, :].astype(np.float32)
    np.save(os.path.join(args.out, "det_X.npy"), det_X)
    json.dump(meta, open(os.path.join(args.out, "det_meta.json"), "w"))
    print("det dataset", det_X.shape)

    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    det = ort.InferenceSession(os.path.join(args.models, "grayscale_detection_160x160.onnx"), so,
                               providers=["CPUExecutionProvider"])
    names = ["hand_exists", "cx", "cy", "size"]
    kpt_X, kmeta, det_out = [], [], []
    kScale = 160.0 / W
    kBar = (160.0 - H * kScale) * 0.5
    for i in range(len(meta)):
        o = det.run(names, {"inputImg": det_X[i:i + 1]})
        det_out.append(np.concatenate([a[0] for a in o]))
        he, cx, cy, size = [a[0] for a in o]
        best = int(np.argmax(he))
        if float(he[best]) < 0.3:
            continue
        m = meta[i]
        enh = np.fromfile(os.path.join(F, f"{m['clip']}_{m['bi']:04d}_{m['eye']}.gray"),
                          dtype=np.uint8).reshape(H, W)
        x160 = (np.clip(cx[best], -1, 1) * 0.5 + 0.5) * 160.0
        y160 = (np.clip(cy[best], -1, 1) * 0.5 + 0.5) * 160.0
        cx_full = float(np.clip(x160 / kScale, 0, W - 1))
        cy_full = float(np.clip((y160 - kBar) / kScale, 0, H - 1))
        half = float(np.clip(abs(size[best]) * 160.0 / kScale, 48.0, 240.0))
        side = int(np.clip(2.0 * half, 16.0, 480.0))
        x0 = int(np.clip(cx_full - half, 0, W - 1))
        y0 = int(np.clip(cy_full - half, 0, H - 1))
        x1 = min(x0 + side, W)
        y1 = min(y0 + side, H)
        cw, ch = max(1, x1 - x0), max(1, y1 - y0)
        ys = np.clip(y0 + (np.arange(KPT) * ch) // KPT, 0, H - 1)
        xs = np.clip(x0 + (np.arange(KPT) * cw) // KPT, 0, W - 1)
        roi = enh[np.ix_(ys, xs)]
        v = roi.astype(np.float64) / 255.0
        mean = v.mean()
        var = (v * v).mean() - mean * mean
        if var <= 0:
            continue
        std = np.sqrt(var)
        scale = np.float32(np.float32(0.25 / std) * np.float32(1.0 / 255.0))
        shift = np.float32(0.5 - mean * 0.25 / std)
        kpt_X.append((roi.astype(np.float32) * scale + shift).astype(np.float32))
        kmeta.append({**m, "conf": float(he[best]), "side": side})
    kpt_X = np.stack(kpt_X)[:, None, :, :].astype(np.float32)
    np.save(os.path.join(args.out, "kpt_X.npy"), kpt_X)
    json.dump(kmeta, open(os.path.join(args.out, "kpt_meta.json"), "w"))
    np.save(os.path.join(args.out, "det_fp32_out.npy"), np.stack(det_out))
    print("kpt crops", kpt_X.shape, "skipped", len(meta) - len(kpt_X))


if __name__ == "__main__":
    main()
