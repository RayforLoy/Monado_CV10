#!/usr/bin/env python3
"""Compare quantized DetNet/KeyNet (ORT CPU, QDQ-simulated) against FP32.

Test split = clips l3_09..l3_12 (calibration used l3_01..l3_08).
DetNet metrics: hit rate (>=0.7), max confidence, |d cx/cy/size|.
KeyNet metrics (realistic random lastKeypoints): heatmap_xy centroid error,
depth/extras/curls mean abs error.
"""
import argparse, json, os
import numpy as np
import onnxruntime as ort


def clip_id(m):
    return int(m["clip"].split("_")[1])


def softmax_centroid(h):
    x = h - h.max(axis=(-2, -1), keepdims=True)
    e = np.exp(x)
    p = e / e.sum(axis=(-2, -1), keepdims=True)
    xs = (p.sum(axis=1) * np.arange(h.shape[-1])).sum(axis=1)
    ys = (p.sum(axis=2) * np.arange(h.shape[-2])).sum(axis=1)
    return np.stack([xs, ys], axis=1)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True)
    ap.add_argument("--models", required=True)
    ap.add_argument("--quant", required=True)
    ap.add_argument("--tags", nargs="+", default=["a8w8", "a16w8"])
    args = ap.parse_args()
    det_X = np.load(os.path.join(args.data, "det_X.npy"))
    kpt_X = np.load(os.path.join(args.data, "kpt_X.npy"))
    det_meta = json.load(open(os.path.join(args.data, "det_meta.json")))
    kpt_meta = json.load(open(os.path.join(args.data, "kpt_meta.json")))
    det_te = [i for i, m in enumerate(det_meta) if clip_id(m) > 8]
    kpt_te = [i for i, m in enumerate(kpt_meta) if clip_id(m) > 8]
    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    rng = np.random.default_rng(7)
    LKs = [rng.uniform(-1, 1, (1, 42)).astype(np.float32) for _ in kpt_te]

    def run_det(path):
        s = ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])
        r = []
        for i in det_te:
            o = s.run(["hand_exists", "cx", "cy", "size"], {"inputImg": det_X[i:i + 1]})
            r.append(np.concatenate([a[0] for a in o]).astype(np.float64))
        return np.stack(r)

    ref = run_det(os.path.join(args.models, "grayscale_detection_160x160.onnx"))
    print("det test frames", len(det_te),
          "fp32 hits>=0.7", int((ref[:, :2].max(axis=1) >= 0.7).sum()),
          "mean maxconf %.4f" % ref[:, :2].max(axis=1).mean())

    def run_kpt(path):
        s = ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])
        r = []
        for i, lk in zip(kpt_te, LKs):
            o = s.run(["heatmap_xy", "heatmap_depth", "scalar_extras", "curls"],
                      {"inputImg": kpt_X[i:i + 1], "lastKeypoints": lk,
                       "useLastKeypoints": np.array([1.0], np.float32)})
            r.append([a[0] for a in o])
        return r

    refk = run_kpt(os.path.join(args.models, "grayscale_keypoint_jan18.onnx"))
    for tag in args.tags:
        q = run_det(os.path.join(args.quant, f"det_{tag}.onnx"))
        he = q[:, :2].max(axis=1)
        print(f"det {tag}: hits {int((he >= 0.7).sum())}/{len(he)} maxconf mean={he.mean():.4f} "
              f"min={he.min():.4f} conf maxabs={np.abs(q[:, :2] - ref[:, :2]).max():.4f} "
              f"cx mean={np.abs(q[:, 2:4] - ref[:, 2:4]).mean():.5f} "
              f"p95={np.percentile(np.abs(q[:, 2:4] - ref[:, 2:4]), 95):.5f} "
              f"max={np.abs(q[:, 2:4] - ref[:, 2:4]).max():.5f} "
              f"size mean={np.abs(q[:, 6:8] - ref[:, 6:8]).mean():.5f} "
              f"max={np.abs(q[:, 6:8] - ref[:, 6:8]).max():.5f}")
        qk = run_kpt(os.path.join(args.quant, f"kpt_{tag}.onnx"))
        dxy, dd, ds, dc, dcx, dmax = [], [], [], [], [], 0.0
        for a, b in zip(refk, qk):
            dxy.append(np.abs(a[0] - b[0]).mean())
            dmax = max(dmax, float(np.abs(a[0] - b[0]).max()))
            dd.append(np.abs(a[1] - b[1]).mean())
            ds.append(np.abs(a[2] - b[2]).mean())
            dc.append(np.abs(a[3] - b[3]).mean())
            dcx.append(np.linalg.norm(softmax_centroid(a[0]) - softmax_centroid(b[0]), axis=1))
        c = np.concatenate(dcx)
        print(f"kpt {tag}: xy meanabs={np.mean(dxy):.6f} maxabs={dmax:.4f} | centroid mean={c.mean():.4f}px "
              f"p95={np.percentile(c, 95):.4f} max={c.max():.4f} | depth {np.mean(dd):.6f} | "
              f"extras {np.mean(ds):.6f} | curls {np.mean(dc):.6f}")


if __name__ == "__main__":
    main()
