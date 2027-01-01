# XNNPACK EP Add kernel for ONNX Runtime v1.22.0

Host pre-research (2026-12-27): teach the ORT XNNPACK EP to run float `Add` in
its internal NHWC domain, so the 22 residual Add nodes in the Mercury DetNet /
KeyNet models stay inside the XNNPACK partition instead of bouncing to the CPU
EP with layout transposes.

- `xnnpack-add.patch` — unified diff against ORT v1.22.0 (`patch -p1` in the
  ORT source root). It adds:
  - `onnxruntime/core/providers/xnnpack/math/add.{h,cc}` (uses
    `xnn_create_binary_elementwise_nd(xnn_binary_add, ...)`, registered in
    `kMSInternalNHWCDomain` for opsets 13 and 14+; float32 rank-4 Add only)
  - XNNPACK checker + kernel table entries
  - internal NHWC `Add` schemas 13/14
  - `layout_transformation.cc`: convert XNNPACK-assigned rank-4 `Add` to NHWC
    (both operands and output share the same permutation)
- `scripts/build_host.sh`, `scripts/build_android.sh` — reproduce the patched
  shared library with offline dependency trees (`ORT_SRC`, `ORT_DEPS`).
- Full findings, placement logs, numeric diffs and replay A/B:
  `hand-pointer/docs/l3-xnnpack-add-kernel-2026-12-27.md`.

## Results (host macOS x86_64, ORT v1.22.0)

| Model | XNNPACK nodes (Add) | CPU nodes | Boundary elems (static) |
|---|---:|---:|---:|
| DetNet 160 | 64 (10 Add) | 9 | 102,800 → 3,440 (-96.7%) |
| KeyNet 128 | 63 (12 Add) | 24 | 904,654 → 52,686 (-94.2%) |

- Numeric vs CPU EP (64 frames): DetNet max abs diff 5.4e-6; KeyNet heatmap
  2.3e-6, extras 1.3e-5; 21-joint soft-argmax centroid diff 0.00000 px.
- Replay A/B: XNNPACK with Add on XNNPACK vs Add forced back to CPU is
  bit-identical in pipeline outputs on 4 representative clips (Δgap = 0 mm,
  tracked/pinched/gesture diffs 0). Differences vs pure CPU EP come from
  XNNPACK convolution numerics (~1e-5 perturbation amplified by the LM solver),
  not from Add. Replay is deterministic at the production default worker count
  (4) now that the `MERCURY_ENHANCE` once-init race is fixed
  (`hand-pointer/docs/l3-worker-race-2026-12-28.md`).

## Build notes

`ORT_DEPS` layout used for the offline build (see build scripts for the
`FETCHCONTENT_SOURCE_DIR_*` mapping):

```
re2/ abseil_cpp/ protobuf/ date/ mp11/ nlohmann_json/ pytorch_cpuinfo/ GSL/
safeint/ flatbuffers/ onnx/ dlpack/ cxxopts/ fp16/ fxdiv/ pthreadpool/ eigen/
googlexnnpack/ kleidiai/ protoc_dir/bin/protoc
```

`--skip_tests` only skips running tests; the scripts also pass
`onnxruntime_BUILD_UNIT_TESTS=OFF` to avoid building them. Patches from
`cmake/patches/{onnx,protobuf,flatbuffers,gsl}` must be applied to the
extracted sources when using `FETCHCONTENT_SOURCE_DIR_*` (FetchContent skips
PATCH_COMMAND in that mode).

## Notes / limits

- Add support is float32 + rank-4 + static positive dims + numpy broadcast
  compatible, opset 13+ only; no QDQ/int8/fp16/rank-variable Add, no Clip
  fusion yet.
- `MERCURY_WORKER_THREADS` (in `src/xrt/tracking/hand/mercury/hg_sync.cpp`,
  default 4) is a diagnostic override; the previous non-determinism was the
  `DEBUG_GET_ONCE_BOOL_OPTION(mercury_enable_enhance, ...)` lazy-init race, fixed
  on 2026-12-28 (`hand-pointer/docs/l3-worker-race-2026-12-28.md`).
- On-device measurement (PGM10 / Android 16, `mercury_bench --ep xnnpack`):
  with the Add kernel, ORT/xnn 4 threads gives total p50 4.01–4.14 ms
  (det 1.20–1.23, kpt 2.25–2.34) vs 7.08–7.97 ms best on the stock lib and
  11.77 ms CPU EP; t>=6 regresses sharply. Profile confirms 10 DetNet Adds execute
  on `XnnpackExecutionProvider`. Details in
  `hand-pointer/docs/l3-xnnpack-add-kernel-2026-12-27.md` §5.
- Android APK packaging: `src/xrt/targets/openxr_android/build.gradle` prefers
  `tools/mercury-bench/third_party/onnxruntime-android-add` (built
  `libonnxruntime.so` + headers) over the stock AAR and
  `src/xrt/auxiliary/onnx/onnx_wrapper.cpp` now uses XNNPACK with 4 threads.
