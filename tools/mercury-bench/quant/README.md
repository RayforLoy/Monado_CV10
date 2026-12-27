# Mercury quantization pre-research (host-side)

QNN (Hexagon HTP) 量化预研脚本：把 DetNet / KeyNet 做成 QDQ（a8w8 / a16w8），
在主机上评估精度退化，并用 `tools/mercury-replay` 做 12 段 L3 回放回归。
结论与数据见 `hand-pointer/docs/l3-quant-preresearch-2026-12-27.md`。

## 流程

```sh
# 0) ORT Python venv（x86/arm64 主机任一；onnx + onnxruntime）
python3 -m venv venv && ./venv/bin/pip install onnx onnxruntime numpy

# 1) 抽取 12 段套件每段前 24 个亮帧，median3+CLAHE 后保存 640x480 增强帧
clang++ -O2 -std=c++17 \
  -I../../src/xrt/tracking/hand/mercury \
  dump_enhanced.cpp ../../src/xrt/tracking/hand/mercury/hg_image_ops.cpp \
  -o dump_enhanced
./dump_enhanced frames 24 /path/to/captures/l3-*.hvrds

# 2) 构造 DetNet / KeyNet 标定+测试张量（标定 l3_01..08，测试 l3_09..12）
./venv/bin/python prep_data.py --frames frames --out data --models /path/to/mercury/models

# 3) QNN 推荐配置 QDQ 量化（QUInt8/QUInt16 激活 + QUInt8 逐通道权重）
./venv/bin/python quantize_qnn.py --data data --models /path/to/mercury/models --out models_qnn

# 4) 测试集逐输出误差（FP32 vs QDQ，ORT CPU 模拟）
./venv/bin/python evaluate.py --data data --models /path/to/mercury/models --quant models_qnn

# 5) 生产路径回放：把模型按原名放进目录后跑 mercury-replay / run_l3_suite.sh
mkdir -p pipe_a16w8
cp models_qnn/det_a16w8.onnx pipe_a16w8/grayscale_detection_160x160.onnx
cp models_qnn/kpt_a16w8.onnx pipe_a16w8/grayscale_keypoint_jan18.onnx
MERCURY_MODELS=$PWD/pipe_a16w8 \
  ../../../tools/mercury-replay/scripts/run_l3_suite.sh \
  /path/to/calibration.bin out_dir /path/to/captures/l3-20261221
```

设备侧 QNN bench：`scripts/fetch_qnn_android.sh` + `scripts/build_android.sh arm64-v8a "" qnn`，
运行加 `--ep qnn`（`--qnn-opt KEY=VAL`、`--no-cpu-fallback`）。

## 注意

- KeyNet 的 `lastKeypoints` 输入也会被量化；标定时必须喂真实范围（[-1,1]）的值，
  若全 0 标定其 scale 会退化为 1.0，跟踪模式下直接毁掉时间先验。脚本用均匀随机 [-1,1]。
- `prep_data.py` 的 KeyNet crop 是 bench 的轴对齐 ROI 近似；生产 `hg_sync` 是 stereographic 采样。
  因此标定范围是近似值，精度结论以 `mercury-replay`（生产 crop）12 段回放为准。
- QNN AAR 本身不带 Qualcomm QNN 库；`fetch_qnn_android.sh` 另取 `com.qualcomm.qti:qnn-runtime`
  （Qualcomm AI Hub Model License，非 MIT），只抽 HTP v73 所需 5 个库（约 65 MB raw / 26 MB gz）。
