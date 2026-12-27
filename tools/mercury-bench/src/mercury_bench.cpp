#include "mercury_bench.hpp"
#include "image_ops.hpp"

#include <onnxruntime_cxx_api.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <numeric>
#include <sstream>
#include <stdexcept>
#include <unordered_map>
#include <vector>

#ifdef __ANDROID__
// NNAPI is deprecated in ORT 1.21+; the C++ wrapper dropped it but the Android
// lib still exports the C entry point. Declared here so we can A/B it.
#ifndef MERBENCH_NO_NNAPI
extern "C" OrtStatus *OrtSessionOptionsAppendExecutionProvider_Nnapi(OrtSessionOptions *options,
                                                                    uint32_t nnapi_flags);
#endif
#endif

namespace mercury_bench {

namespace {

using Clock = std::chrono::steady_clock;

double
ms_since(Clock::time_point t0)
{
	return std::chrono::duration<double, std::milli>(Clock::now() - t0).count();
}

StageStats
stats_from(const std::vector<double> &v)
{
	StageStats s;
	if (v.empty()) {
		return s;
	}
	std::vector<double> sorted = v;
	std::sort(sorted.begin(), sorted.end());
	auto pct = [&](double p) {
		const double idx = p * (sorted.size() - 1);
		const std::size_t lo = static_cast<std::size_t>(std::floor(idx));
		const std::size_t hi = std::min(lo + 1, sorted.size() - 1);
		const double f = idx - lo;
		return sorted[lo] * (1.0 - f) + sorted[hi] * f;
	};
	s.p50_ms = pct(0.50);
	s.p95_ms = pct(0.95);
	s.mean_ms = std::accumulate(v.begin(), v.end(), 0.0) / v.size();
	return s;
}

std::string
shape_str(const std::vector<int64_t> &shape)
{
	std::ostringstream os;
	os << "[";
	for (std::size_t i = 0; i < shape.size(); ++i) {
		os << (i ? "," : "") << shape[i];
	}
	os << "]";
	return os.str();
}

void
print_model_io(const char *tag, Ort::Session &session)
{
	Ort::AllocatorWithDefaultOptions alloc;
	std::printf("%s inputs:\n", tag);
	for (std::size_t i = 0; i < session.GetInputCount(); ++i) {
		auto name = session.GetInputNameAllocated(i, alloc);
		auto shape = session.GetInputTypeInfo(i).GetTensorTypeAndShapeInfo().GetShape();
		std::printf("  %s %s\n", name.get(), shape_str(shape).c_str());
	}
	std::printf("%s outputs:\n", tag);
	for (std::size_t i = 0; i < session.GetOutputCount(); ++i) {
		auto name = session.GetOutputNameAllocated(i, alloc);
		auto shape = session.GetOutputTypeInfo(i).GetTensorTypeAndShapeInfo().GetShape();
		std::printf("  %s %s\n", name.get(), shape_str(shape).c_str());
	}
}

bool
read_frames(const std::string &path, std::vector<std::vector<std::uint8_t>> &frames, std::string &err)
{
	constexpr std::size_t kBytes = static_cast<std::size_t>(kFrameW) * kFrameH;
	std::ifstream f(path, std::ios::binary | std::ios::ate);
	if (!f) {
		err = "cannot open frames file: " + path;
		return false;
	}
	const std::streamsize size = f.tellg();
	if (size <= 0 || size % static_cast<std::streamsize>(kBytes) != 0) {
		err = "frames file size is not a multiple of 640*480: " + path;
		return false;
	}
	f.seekg(0);
	const int n = static_cast<int>(size / static_cast<std::streamsize>(kBytes));
	frames.assign(n, std::vector<std::uint8_t>(kBytes));
	for (int i = 0; i < n; ++i) {
		f.read(reinterpret_cast<char *>(frames[i].data()), static_cast<std::streamsize>(kBytes));
		if (!f) {
			err = "short read in frames file";
			return false;
		}
	}
	return true;
}

void
make_synthetic_frames(std::vector<std::vector<std::uint8_t>> &frames, int n = 4)
{
	constexpr std::size_t kBytes = static_cast<std::size_t>(kFrameW) * kFrameH;
	frames.assign(n, std::vector<std::uint8_t>(kBytes));
	for (int k = 0; k < n; ++k) {
		std::uint32_t state = 0x1234567u + static_cast<std::uint32_t>(k) * 7919u;
		for (int y = 0; y < kFrameH; ++y) {
			for (int x = 0; x < kFrameW; ++x) {
				state = state * 1664525u + 1013904223u;
				const int grad = (x * 255) / kFrameW;
				const int noise = static_cast<int>((state >> 24) & 0x3f) - 32;
				frames[k][static_cast<std::size_t>(y) * kFrameW + x] =
				    static_cast<std::uint8_t>(std::clamp(grad + noise + k * 8, 0, 255));
			}
		}
	}
}

const char *
default_label()
{
#if defined(__ANDROID__)
	return "android";
#else
	return "host";
#endif
}

} // namespace

int
run_bench(const BenchOptions &opt, BenchResult &out, std::string &err)
{
	if (opt.models_dir.empty()) {
		err = "--models DIR is required";
		return 2;
	}
	const std::string det_path = opt.models_dir + "/grayscale_detection_160x160.onnx";
	const std::string kpt_path = opt.models_dir + "/grayscale_keypoint_jan18.onnx";
	for (const auto &p : {det_path, kpt_path}) {
		if (!std::filesystem::exists(p)) {
			err = "model not found: " + p;
			return 2;
		}
	}

	try {
		Ort::Env env(opt.verbose ? ORT_LOGGING_LEVEL_VERBOSE : ORT_LOGGING_LEVEL_WARNING, "mercury_bench");
		{
			const auto provs = Ort::GetAvailableProviders();
			std::printf("ort providers:");
			for (const auto &p : provs) {
				std::printf(" %s", p.c_str());
			}
			std::printf("\n");
		}
		Ort::SessionOptions opts;
		opts.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
		if (opt.threads > 0 && opt.ep != "qnn") {
			opts.SetIntraOpNumThreads(opt.threads);
			opts.SetInterOpNumThreads(1);
		}
		if (!opt.profile_out.empty()) {
			opts.EnableProfiling(opt.profile_out.c_str());
		}
		if (opt.no_cpu_fallback) {
			opts.AddConfigEntry("session.disable_cpu_ep_fallback", "1");
		}
		if (opt.ep == "xnnpack") {
			// XNNPACK owns a pthread pool; disable ORT's intra-op spinning to avoid contention.
			opts.AddConfigEntry("session.intra_op.allow_spinning", "0");
			const int xnn_threads = opt.xnn_threads > 0 ? opt.xnn_threads : 4;
			opts.AppendExecutionProvider("XNNPACK", {{"intra_op_num_threads", std::to_string(xnn_threads)}});
		} else if (opt.ep == "nnapi") {
#if defined(__ANDROID__) && !defined(MERBENCH_NO_NNAPI)
			OrtStatus *st = OrtSessionOptionsAppendExecutionProvider_Nnapi(opts, 0);
			if (st != nullptr) {
				Ort::Status status(st);
				throw std::runtime_error("NNAPI EP append failed: " + status.GetErrorMessage());
			}
#else
			throw std::runtime_error("--ep nnapi is not available in this build (needs the standard ORT AAR)");
#endif
		} else if (opt.ep == "qnn") {
#ifdef __ANDROID__
			bool has_qnn = false;
			for (const auto &p : Ort::GetAvailableProviders()) {
				if (p == "QNNExecutionProvider") {
					has_qnn = true;
				}
			}
			if (!has_qnn) {
				throw std::runtime_error(
				    "--ep qnn requires libonnxruntime with QNN EP (onnxruntime-android-qnn AAR)");
			}
			std::unordered_map<std::string, std::string> qnn;
			for (const auto &kv : opt.qnn_opts) {
				qnn[kv.first] = kv.second;
			}
			if (qnn.find("backend_type") == qnn.end()) {
				qnn["backend_type"] = "htp";
			}
			opts.AppendExecutionProvider("QNN", qnn);
#else
			throw std::runtime_error("--ep qnn is only available in the Android build");
#endif
		} else if (opt.ep != "cpu" && !opt.ep.empty()) {
			throw std::runtime_error("unsupported --ep: " + opt.ep);
		}

		Ort::Session det(env, det_path.c_str(), opts);
		Ort::Session kpt(env, kpt_path.c_str(), opts);

		if (opt.info_only) {
			print_model_io("det", det);
			print_model_io("kpt", kpt);
			return 0;
		}

		// ---- inputs ----
		std::vector<std::vector<std::uint8_t>> frames;
		if (!opt.frames_path.empty()) {
			if (!read_frames(opt.frames_path, frames, err)) {
				return 2;
			}
		} else {
			make_synthetic_frames(frames);
		}

		const auto mem_info = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);

		std::vector<float> det_in(static_cast<std::size_t>(kDetSize) * kDetSize, 0.0f);
		const int64_t det_dims[4] = {1, 1, kDetSize, kDetSize};
		Ort::Value det_in_val = Ort::Value::CreateTensor<float>(
		    mem_info, det_in.data(), det_in.size(), det_dims, 4);

		std::vector<float> kpt_img(static_cast<std::size_t>(kKptSize) * kKptSize, 0.0f);
		std::vector<float> kpt_last(42, 0.0f);
		float kpt_use_last[1] = {0.0f};
		const int64_t kpt_img_dims[4] = {1, 1, kKptSize, kKptSize};
		const int64_t kpt_last_dims[2] = {1, 42};
		const int64_t kpt_use_dims[1] = {1};
		// Ort::Value is move-only; keep the three keypoint inputs in one vector so
		// Run() gets the contiguous const Value* it expects.
		std::vector<Ort::Value> kpt_inputs;
		kpt_inputs.reserve(3);
		kpt_inputs.push_back(Ort::Value::CreateTensor<float>(
		    mem_info, kpt_img.data(), kpt_img.size(), kpt_img_dims, 4));
		kpt_inputs.push_back(Ort::Value::CreateTensor<float>(
		    mem_info, kpt_last.data(), kpt_last.size(), kpt_last_dims, 2));
		kpt_inputs.push_back(Ort::Value::CreateTensor<float>(
		    mem_info, kpt_use_last, 1, kpt_use_dims, 1));

		const char *det_in_names[] = {"inputImg"};
		const char *det_out_names[] = {"hand_exists", "cx", "cy", "size"};
		const char *kpt_in_names[] = {"inputImg", "lastKeypoints", "useLastKeypoints"};
		const char *kpt_out_names[] = {"heatmap_xy", "heatmap_depth", "scalar_extras", "curls"};

		// Scratch buffers reused across iterations (like the real pipeline).
		std::vector<std::uint8_t> blur(static_cast<std::size_t>(kFrameW) * kFrameH);
		std::vector<std::uint8_t> enh(static_cast<std::size_t>(kFrameW) * kFrameH);
		std::vector<std::uint8_t> det_u8(static_cast<std::size_t>(kDetSize) * kDetSize);
		std::vector<std::uint8_t> roi_u8(static_cast<std::size_t>(kKptSize) * kKptSize);

		BenchResult res;
		res.label = default_label();
		res.frames_loaded = static_cast<int>(frames.size());
		res.iters = opt.iters;
		res.threads = opt.threads;
		res.ep = opt.ep.empty() ? "cpu" : opt.ep;
		res.enhance = opt.enhance;

		std::vector<double> t_pre, t_det, t_kpt_pre, t_kpt, t_total;
		const int total_runs = opt.warmups + opt.iters;

		for (int i = 0; i < total_runs; ++i) {
			const bool record = i >= opt.warmups;
			const std::uint8_t *frame = frames[static_cast<std::size_t>(i) % frames.size()].data();
			const auto t_iter = Clock::now();

			// --- pre: CV10 front-end + detector input ---
			const auto t0 = Clock::now();
			const std::uint8_t *src_full = frame;
			if (opt.enhance) {
				median_blur_3(frame, blur.data(), kFrameW, kFrameH);
				clahe(blur.data(), enh.data(), kFrameW, kFrameH, 8, 8, 3.0f);
				src_full = enh.data();
			}
			blackbar(src_full, kFrameW, kFrameH, det_u8.data(), kDetSize, kDetSize);
			normalize_grayscale(det_u8.data(), det_in.data(), kDetSize * kDetSize);
			const double d_pre = ms_since(t0);

			// --- DetNet ---
			const auto t1 = Clock::now();
			auto det_out = det.Run(Ort::RunOptions{nullptr}, det_in_names, &det_in_val, 1, det_out_names, 4);
			const double d_det = ms_since(t1);

			float *hand_exists = det_out[0].GetTensorMutableData<float>();
			float *cx = det_out[1].GetTensorMutableData<float>();
			float *cy = det_out[2].GetTensorMutableData<float>();
			float *size = det_out[3].GetTensorMutableData<float>();
			const std::size_t n_hands = det_out[0].GetTensorTypeAndShapeInfo().GetElementCount();
			float conf = 0.0f;
			int best = 0;
			for (std::size_t h = 0; h < n_hands; ++h) {
				if (hand_exists[h] > conf) {
					conf = hand_exists[h];
					best = static_cast<int>(h);
				}
			}

			// --- keypoint input (approximation: axis-aligned ROI crop, not the
			// stereographic projection Mercury uses; okay for timing only) ---
			const auto t2 = Clock::now();
			{
				// Detector sees a 160x160 letterbox of 640x480: scale 0.25, top bar 20 px.
				constexpr float kScale = 160.0f / 640.0f;
				constexpr float kBar = (160.0f - 480.0f * kScale) * 0.5f;
				const float x160 = (std::clamp(cx[best], -1.0f, 1.0f) * 0.5f + 0.5f) * 160.0f;
				const float y160 = (std::clamp(cy[best], -1.0f, 1.0f) * 0.5f + 0.5f) * 160.0f;
				const float cx_full = std::clamp(x160 / kScale, 0.0f, static_cast<float>(kFrameW - 1));
				const float cy_full =
				    std::clamp((y160 - kBar) / kScale, 0.0f, static_cast<float>(kFrameH - 1));
				// Mercury: size_px = sizee * 160 * 2 / kScale -> half side = sizee / kScale * 160.
				const float half = std::clamp(
				    std::fabs(size[best]) * 160.0f / kScale, 48.0f, 240.0f);
				const int side = static_cast<int>(std::clamp(2.0f * half, 16.0f, 480.0f));
				const int x0 = static_cast<int>(std::clamp(cx_full - half, 0.0f, kFrameW - 1.0f));
				const int y0 = static_cast<int>(std::clamp(cy_full - half, 0.0f, kFrameH - 1.0f));
				const int x1 = std::min(x0 + side, kFrameW);
				const int y1 = std::min(y0 + side, kFrameH);
				const int cw = std::max(1, x1 - x0);
				const int ch = std::max(1, y1 - y0);
				for (int oy = 0; oy < kKptSize; ++oy) {
					const int sy = std::min(y1 - 1, y0 + (oy * ch) / kKptSize);
					for (int ox = 0; ox < kKptSize; ++ox) {
						const int sx = std::min(x1 - 1, x0 + (ox * cw) / kKptSize);
						roi_u8[static_cast<std::size_t>(oy) * kKptSize + ox] =
						    src_full[static_cast<std::size_t>(sy) * kFrameW + sx];
					}
				}
				normalize_grayscale(roi_u8.data(), kpt_img.data(), kKptSize * kKptSize);
			}
			const double d_kpt_pre = ms_since(t2);

			// --- KeyNet ---
			const auto t3 = Clock::now();
			auto kpt_out =
			    kpt.Run(Ort::RunOptions{nullptr}, kpt_in_names, kpt_inputs.data(), 3, kpt_out_names, 4);
			const double d_kpt = ms_since(t3);
			(void) kpt_out;

			const double d_total = ms_since(t_iter);
			if (record) {
				t_pre.push_back(d_pre);
				t_det.push_back(d_det);
				t_kpt_pre.push_back(d_kpt_pre);
				t_kpt.push_back(d_kpt);
				t_total.push_back(d_total);
				res.det_runs++;
				if (conf >= 0.7f) {
					res.det_hits++;
				}
				res.det_max_conf = std::max(res.det_max_conf, static_cast<double>(conf));
			}
		}

		res.pre = stats_from(t_pre);
		res.det = stats_from(t_det);
		res.kpt_pre = stats_from(t_kpt_pre);
		res.kpt = stats_from(t_kpt);
		res.total = stats_from(t_total);
		out = res;
		return 0;
	} catch (const Ort::Exception &e) {
		err = std::string("ONNX Runtime error: ") + e.what();
		return 1;
	} catch (const std::exception &e) {
		err = e.what();
		return 1;
	}
}

} // namespace mercury_bench
