#!/usr/bin/env python3
"""Mercury XNNPACK graph surgery (host pre-research).

Rewrites the two Mercury ONNX models to remove XNNPACK-EP-unfriendly
fragments without changing outputs (FP32 error ~1e-6):

  DetNet
    - FC tail Flatten/Gemm/BN/Clip/Gemm/BN/Clip/Gemm -> Conv3x3 + Conv1x1 +
      Conv1x1 with BN folded and Clip placed directly after Conv (XNNPACK
      fuses Conv+Clip in GetCapability); final 4D->2D Reshape before the
      existing Slice/Sigmoid output tail.
  KeyNet
    - no-op Pad nodes (pads all zero) removed;
    - Unsqueeze chain before the scalar Mul(useLastKeypoints, prior) removed
      (OPset 13 broadcasting: [1] * [1,32,16,16]);
    - extras/curls heads AvgPool -> Flatten/Gemm/BN/Clip/Gemm converted to
      Conv2x2 + Conv1x1 with BN folded + Clip fused, Reshape to [1,N].

The residual Adds (10 + 12) remain: XNNPACK EP (ORT 1.22) supports neither
Add nor standalone elementwise ops, so they are untouched fallback nodes.

Usage: graph_surgery.py --models IN_DIR --out OUT_DIR [--suffix _surg]
"""
import argparse, os
import numpy as np
import onnx
from onnx import helper, numpy_helper, TensorProto


def get_const(graph, name):
    for init in graph.initializer:
        if init.name == name:
            return numpy_helper.to_array(init)
    for n in graph.node:
        if n.op_type == "Constant" and name in n.output:
            for a in n.attribute:
                if a.name == "value":
                    return numpy_helper.to_array(a.t)
    raise KeyError(f"constant not found: {name}")


def add_init(graph, name, arr):
    graph.initializer.append(numpy_helper.from_array(np.asarray(arr, dtype=np.float32), name))


def fold_bn_params(w, b, bn_scale, bn_bias, bn_mean, bn_var, eps):
    s = bn_scale / np.sqrt(bn_var + eps)
    w2 = w * s.reshape((-1,) + (1,) * (w.ndim - 1))
    b2 = (b - bn_mean) * s + bn_bias
    return w2.astype(np.float32), b2.astype(np.float32)


def conv_node(name, x, w, b, out, k, pads=None):
    kh, kw = k
    attrs = dict(kernel_shape=list(k), strides=[1, 1], dilations=[1, 1], group=1,
                 pads=pads if pads is not None else [0, 0, 0, 0])
    return helper.make_node("Conv", [x, w, b], [out], name=name, **attrs)


def reshape_node(name, x, shape, out, shape_name="surg_reshape_shape"):
    return helper.make_node("Reshape", [x, shape_name], [out], name=name)


def replace_input(nodes, old, new):
    for n in nodes:
        for i, x in enumerate(n.input):
            if x == old:
                n.input[i] = new


def cleanup(graph):
    used = {i.name for i in graph.input}
    for n in graph.node:
        used.update(x for x in n.input if x)
    # drop unused initializers
    keep = [i for i in graph.initializer if i.name in used]
    del graph.initializer[:]
    graph.initializer.extend(keep)
    # drop unused Constant nodes
    keep_nodes = []
    for n in graph.node:
        if n.op_type == "Constant" and not any(o in used for o in n.output):
            continue
        keep_nodes.append(n)
    del graph.node[:]
    graph.node.extend(keep_nodes)
    del graph.value_info[:]


def surgery_det(m):
    g = m.graph
    nodes = {n.name: n for n in g.node}
    inits = {i.name: numpy_helper.to_array(i) for i in g.initializer}
    C = lambda nm: get_const(g, nm)
    eps = 9.999999747378752e-06
    # ---- FC head 1: Conv3x3 160->256 folding BN_165 ----
    w1 = inits["fc.1.weight"].reshape(256, 160, 3, 3)
    b1 = inits["fc.1.bias"]
    w1, b1 = fold_bn_params(w1, b1, C("fc.2.weight"), C("fc.2.bias"), C("fc.2.running_mean"), C("fc.2.running_var"), eps)
    add_init(g, "surg_det_fc1_w", w1); add_init(g, "surg_det_fc1_b", b1)
    # ---- FC head 2: Conv1x1 256->8 folding BN_170 ----
    w2 = inits["fc.4.weight"].reshape(8, 256, 1, 1)
    b2 = inits["fc.4.bias"]
    w2, b2 = fold_bn_params(w2, b2, C("fc.5.weight"), C("fc.5.bias"), C("fc.5.running_mean"), C("fc.5.running_var"), eps)
    add_init(g, "surg_det_fc2_w", w2); add_init(g, "surg_det_fc2_b", b2)
    # ---- FC head 3: Conv1x1 8->8 ----
    add_init(g, "surg_det_fc3_w", inits["fc.7.weight"].reshape(8, 8, 1, 1))
    add_init(g, "surg_det_fc3_b", inits["fc.7.bias"])
    g.initializer.append(numpy_helper.from_array(np.array([1, 8], dtype=np.int64), "surg_det_out_shape"))

    drop = {"Flatten_163", "Gemm_164", "BatchNormalization_165", "Gemm_169",
            "BatchNormalization_170", "Gemm_174"}
    # rewire Clip inputs to folded conv outputs
    nodes["Clip_168"].input[0] = "surg_det_fc1_out"
    nodes["Clip_173"].input[0] = "surg_det_fc2_out"
    out = []
    for n in g.node:
        if n.name in drop:
            if n.name == "Flatten_163":
                out.append(conv_node("surg_det_fc1", "onnx::Flatten_721", "surg_det_fc1_w",
                                     "surg_det_fc1_b", "surg_det_fc1_out", (3, 3)))
            elif n.name == "Gemm_169":
                out.append(conv_node("surg_det_fc2", "onnx::Gemm_543", "surg_det_fc2_w",
                                     "surg_det_fc2_b", "surg_det_fc2_out", (1, 1)))
            elif n.name == "Gemm_174":
                out.append(conv_node("surg_det_fc3", "onnx::Gemm_548", "surg_det_fc3_w",
                                     "surg_det_fc3_b", "surg_det_fc3_out4d", (1, 1)))
                out.append(helper.make_node("Reshape", ["surg_det_fc3_out4d", "surg_det_out_shape"],
                                            ["onnx::Slice_549"], name="surg_det_fc3_reshape"))
            continue
        out.append(n)
    del g.node[:]
    g.node.extend(out)
    cleanup(g)


def surgery_kpt(m, arithmetic=True):
    """arithmetic=False keeps only the bit-exact cleanups (no-op Pad removal and
    Unsqueeze-chain removal via broadcasting); output is bit-identical."""
    g = m.graph
    nodes = {n.name: n for n in g.node}
    inits = {i.name: numpy_helper.to_array(i) for i in g.initializer}
    C = lambda nm: get_const(g, nm)
    eps = 9.999999747378752e-06
    nodes["Mul_70"].input[0] = "useLastKeypoints"  # broadcast: [1] * [1,32,16,16]
    if not arithmetic:
        drop = {"Pad_141", "Pad_150", "Pad_169",
                "Unsqueeze_65", "Unsqueeze_67", "Unsqueeze_69"}
        for pad, out in [("Pad_141", "onnx::AveragePool_477"),
                         ("Pad_150", "onnx::AveragePool_486"),
                         ("Pad_169", "onnx::AveragePool_507")]:
            replace_input(g.node, out, nodes[pad].input[0])
        keep = [n for n in g.node if n.name not in drop]
        del g.node[:]
        g.node.extend(keep)
        cleanup(g)
        return

    # extras head: Conv2x2 160->128 (fold BN_154) + Conv1x1 128->8 -> reshape [1,8]
    w = inits["network_extras.2.weight"].reshape(128, 160, 2, 2)
    b = inits["network_extras.2.bias"]
    w, b = fold_bn_params(w, b, C("network_extras.3.weight"), C("network_extras.3.bias"),
                          C("network_extras.3.running_mean"), C("network_extras.3.running_var"), eps)
    add_init(g, "surg_extras_fc1_w", w); add_init(g, "surg_extras_fc1_b", b)
    add_init(g, "surg_extras_fc2_w", inits["network_extras.5.weight"].reshape(8, 128, 1, 1))
    add_init(g, "surg_extras_fc2_b", inits["network_extras.5.bias"])
    g.initializer.append(numpy_helper.from_array(np.array([1, 8], dtype=np.int64), "surg_extras_shape"))

    # curls head
    w = inits["network_curls.2.weight"].reshape(128, 160, 2, 2)
    b = inits["network_curls.2.bias"]
    w, b = fold_bn_params(w, b, C("network_curls.3.weight"), C("network_curls.3.bias"),
                          C("network_curls.3.running_mean"), C("network_curls.3.running_var"), eps)
    add_init(g, "surg_curls_fc1_w", w); add_init(g, "surg_curls_fc1_b", b)
    add_init(g, "surg_curls_fc2_w", inits["network_curls.5.weight"].reshape(10, 128, 1, 1))
    add_init(g, "surg_curls_fc2_b", inits["network_curls.5.bias"])
    g.initializer.append(numpy_helper.from_array(np.array([1, 10], dtype=np.int64), "surg_curls_shape"))

    nodes["Clip_157"].input[0] = "surg_extras_fc1_out"
    nodes["Clip_176"].input[0] = "surg_curls_fc1_out"

    drop = {"Pad_141", "Pad_150", "Pad_169",
            "Unsqueeze_65", "Unsqueeze_67", "Unsqueeze_69",
            "Flatten_152", "Gemm_153", "BatchNormalization_154", "Gemm_158",
            "Flatten_171", "Gemm_172", "BatchNormalization_173", "Gemm_177"}
    # bypass no-op pads
    for pad, out in [("Pad_141", "onnx::AveragePool_477"),
                     ("Pad_150", "onnx::AveragePool_486"),
                     ("Pad_169", "onnx::AveragePool_507")]:
        replace_input(g.node, out, nodes[pad].input[0])
    out = []
    for n in g.node:
        if n.name in drop:
            if n.name == "Flatten_152":
                out.append(conv_node("surg_extras_fc1", "onnx::Flatten_487", "surg_extras_fc1_w",
                                     "surg_extras_fc1_b", "surg_extras_fc1_out", (2, 2)))
            elif n.name == "Gemm_158":
                out.append(conv_node("surg_extras_fc2", "onnx::Gemm_493", "surg_extras_fc2_w",
                                     "surg_extras_fc2_b", "surg_extras_out4d", (1, 1)))
                out.append(reshape_node("surg_extras_reshape", "surg_extras_out4d",
                                        None, "scalar_extras", "surg_extras_shape"))
            elif n.name == "Flatten_171":
                out.append(conv_node("surg_curls_fc1", "onnx::Flatten_508", "surg_curls_fc1_w",
                                     "surg_curls_fc1_b", "surg_curls_fc1_out", (2, 2)))
            elif n.name == "Gemm_177":
                out.append(conv_node("surg_curls_fc2", "onnx::Gemm_514", "surg_curls_fc2_w",
                                     "surg_curls_fc2_b", "surg_curls_out4d", (1, 1)))
                out.append(reshape_node("surg_curls_reshape", "surg_curls_out4d",
                                        None, "curls", "surg_curls_shape"))
            continue
        out.append(n)
    del g.node[:]
    g.node.extend(out)
    cleanup(g)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--models", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--suffix", default="_surg")
    ap.add_argument("--det-mode", choices=["full", "skip"], default="full")
    ap.add_argument("--kpt-mode", choices=["full", "exact", "skip"], default="full",
                    help="full: BN fold + FC-to-Conv; exact: bit-exact Pad/Unsqueeze only")
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)
    jobs = [("grayscale_detection_160x160", surgery_det if args.det_mode == "full" else None),
            ("grayscale_keypoint_jan18",
             surgery_kpt if args.kpt_mode == "full" else
             (lambda m: surgery_kpt(m, arithmetic=False)) if args.kpt_mode == "exact" else None)]
    for name, fn in jobs:
        m = onnx.load(os.path.join(args.models, name + ".onnx"))
        if fn is None:
            onnx.save(m, os.path.join(args.out, name + ".onnx"))
            print("copied (unchanged)", os.path.join(args.out, name + ".onnx"))
            continue
        fn(m)
        onnx.checker.check_model(m, full_check=True)
        dst = os.path.join(args.out, name + args.suffix + ".onnx")
        onnx.save(m, dst)
        # make the plain-name copy for mercury-replay
        onnx.save(m, os.path.join(args.out, name + ".onnx"))
        print("wrote", dst, os.path.getsize(dst))


if __name__ == "__main__":
    main()
