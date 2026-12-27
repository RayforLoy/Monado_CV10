// Gate 2 pre-research bench: Mercury DetNet + KeyNet through ONNX Runtime.
// Skeleton: timings only, no Monado/OpenCV dependency so the same source
// builds for host (smoke test) and Android arm64 (device-side target).
#pragma once

#include <string>
#include <utility>
#include <vector>

namespace mercury_bench {

struct BenchOptions {
	std::string models_dir;  // contains grayscale_detection_160x160.onnx + grayscale_keypoint_jan18.onnx
	std::string frames_path; // optional raw 640x480 u8 frames (concatenated)
	std::string json_out;    // optional JSON report path
	int iters = 30;
	int warmups = 5;
	int threads = 0; // 0 = ORT default
	std::string ep = "cpu"; // cpu | xnnpack | nnapi | qnn
	int xnn_threads = 0;    // XNNPACK internal pool (0 = 4)
	// QNN EP provider options (KEY=VALUE); e.g. backend_path, htp_performance_mode.
	std::vector<std::pair<std::string, std::string>> qnn_opts;
	bool no_cpu_fallback = false; // session.disable_cpu_ep_fallback=1 (verify full EP coverage)
	bool enhance = true;
	bool info_only = false; // print model I/O info and exit
	bool verbose = false;   // ORT verbose logging (EP node placement diagnostics)
	std::string profile_out; // optional ORT profiling JSON path (see kernel providers)
};

struct StageStats {
	double p50_ms = 0.0;
	double p95_ms = 0.0;
	double mean_ms = 0.0;
};

struct BenchResult {
	std::string label;
	int frames_loaded = 0;
	int iters = 0;
	int threads = 0;
	std::string ep;
	bool enhance = true;
	StageStats pre;     // median3 + CLAHE + blackbar + normalize (detector input)
	StageStats det;     // DetNet Run()
	StageStats kpt_pre; // ROI crop/resize + normalize + input fill (approximate, see note)
	StageStats kpt;     // KeyNet Run()
	StageStats total;   // pre + det + kpt_pre + kpt per iteration
	int det_runs = 0;
	int det_hits = 0; // max hand_exists >= 0.7
	double det_max_conf = 0.0;
};

// Returns 0 on success; on failure fills err and returns non-zero.
int run_bench(const BenchOptions &opt, BenchResult &out, std::string &err);

} // namespace mercury_bench
