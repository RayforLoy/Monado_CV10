#!/usr/bin/env python3
"""Static partition ledger for Mercury models on ORT XNNPACK EP (v1.22 rules).

XNNPACK EP natively supports (NodeSupportChecker, ORT v1.22):
  Conv, ConvTranspose, AveragePool, MaxPool, Resize, Gemm, MatMul, Softmax
and fuses Clip/Relu ONLY when the producer is a supported Conv/MaxPool/
AveragePool (ClipReluChecker). Everything else falls back to CPU EP.

This is an analytical approximation (host has no XNNPACK EP): no-op Pad is
treated as pass-through (ORT level-1 removes it), and partitions are computed
as connected components of same-class nodes. It reports partitions and the
total number of tensor elements crossing XNNPACK<->CPU boundaries as a
cost proxy; real device verbose logs remain authoritative.
"""
import argparse, os
from collections import Counter, defaultdict
import numpy as np
import onnx
from onnx import shape_inference

NATIVE = {"Conv", "ConvTranspose", "AveragePool", "MaxPool", "Resize", "Gemm", "MatMul", "Softmax"}
FUSABLE_ACT = {"Clip", "Relu"}
FUSE_INTO = {"Conv", "MaxPool", "AveragePool"}


def is_noop_pad(node):
    if node.op_type != "Pad":
        return False
    # opset 13 Pad(input, pads[, constant_value]); all-zero pads initializer
    return False  # resolved separately below


class UF:
    def __init__(self, n):
        self.p = list(range(n))
    def find(self, x):
        while self.p[x] != x:
            self.p[x] = self.p[self.p[x]]
            x = self.p[x]
        return x
    def union(self, a, b):
        a, b = self.find(a), self.find(b)
        if a != b:
            self.p[b] = a


def ledger(path, verbose=False):
    m = onnx.load(path)
    try:
        m = shape_inference.infer_shapes(m)
    except Exception as e:
        print("shape inference warn:", e)
    g = m.graph
    inits = {i.name for i in g.initializer}
    consts = {}
    for n in g.node:
        if n.op_type == "Constant" and n.attribute and n.attribute[0].name == "value":
            consts[n.output[0]] = onnx.numpy_helper.to_array(n.attribute[0].t)
    nodes = [n for n in g.node if n.op_type != "Constant"]
    shapes = {}
    for vi in list(g.value_info) + list(g.input) + list(g.output):
        t = vi.type.tensor_type
        shapes[vi.name] = [d.dim_value for d in t.shape.dim]
    # resolve no-op pads (all-zero pads) as pass-through aliases
    alias = {}
    for n in nodes:
        if n.op_type == "Pad" and n.input[1] in consts and np.all(consts[n.input[1]] == 0):
            alias[n.output[0]] = n.input[0]
    def resolve(x):
        while x in alias:
            x = alias[x]
        return x
    nodes = [n for n in nodes if not (n.op_type == "Pad" and np.all(consts.get(n.input[1], [1]) == 0))]
    # producer map on resolved tensors
    prod = {}
    for i, n in enumerate(nodes):
        for o in n.output:
            prod[o] = i
    kind = {}
    fused_act = 0
    for i, n in enumerate(nodes):
        if n.op_type in NATIVE:
            kind[i] = 0
        elif n.op_type in FUSABLE_ACT:
            src = resolve(n.input[0])
            p = prod.get(src)
            if p is not None and nodes[p].op_type in FUSE_INTO and kind[p] == 0:
                kind[i] = 0  # fused activation joins native partition
                fused_act += 1
            else:
                kind[i] = 1
        else:
            kind[i] = 1
    uf = UF(len(nodes))
    edges = []  # (tensor, producer_idx, consumer_idx)
    for j, n in enumerate(nodes):
        for x in n.input:
            x = resolve(x)
            if x in prod:
                i = prod[x]
                edges.append((x, i, j))
                if kind[i] == kind[j]:
                    uf.union(i, j)
    comps = defaultdict(list)
    for i in range(len(nodes)):
        comps[uf.find(i)].append(i)
    cpu_comps = {r: ns for r, ns in comps.items() if kind[ns[0]] == 1}
    xnn_comps = {r: ns for r, ns in comps.items() if kind[ns[0]] == 0}
    b_edges = []
    b_elems = 0
    for x, i, j in edges:
        if kind[i] != kind[j]:
            shp = shapes.get(x, [])
            n = int(np.prod(shp)) if shp and all(d > 0 for d in shp) else 0
            b_edges.append((x, nodes[i].op_type, nodes[j].op_type, shp, n))
            b_elems += n
    res = dict(nodes=len(nodes), native_nodes=sum(1 for k in kind.values() if k == 0),
               fallback_nodes=sum(1 for k in kind.values() if k == 1), fused_act=fused_act,
               xnn_partitions=len(xnn_comps), cpu_partitions=len(cpu_comps),
               boundary_edges=len(b_edges), boundary_elements=b_elems,
               fallback_ops=dict(Counter(nodes[i].op_type for i in range(len(nodes)) if kind[i] == 1)))
    if verbose:
        print(f"== {os.path.basename(path)}")
        print("  nodes={nodes} native={native_nodes} (+{fused_act} fused Clip/Relu) fallback={fallback_nodes}".format(**res))
        print("  XNNPACK partitions={xnn_partitions}  CPU partitions={cpu_partitions}  boundary edges={boundary_edges}  boundary elems={boundary_elements}".format(**res))
        print("  fallback op counts:", res["fallback_ops"])
        for r, ns in sorted(cpu_comps.items(), key=lambda kv: -len(kv[1])):
            ops = [f"{nodes[i].op_type}" for i in ns]
            print("   CPU part:", ", ".join(ops))
    return res


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("models", nargs="+")
    args = ap.parse_args()
    for p in args.models:
        ledger(p, verbose=True)
