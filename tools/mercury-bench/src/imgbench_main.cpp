// imgbench: tiny standalone profiler for the CV10 image front-end (median3 + CLAHE).
// No ONNX Runtime / models: fast to push to the phone over adb.
#include "image_ops.hpp"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <string>
#include <vector>

using Clock = std::chrono::steady_clock;
using namespace mercury_bench;

static double
ms_since(Clock::time_point t0)
{
	return std::chrono::duration<double, std::milli>(Clock::now() - t0).count();
}

struct Pcts {
	double p50 = 0, p95 = 0, mean = 0;
};

static Pcts
pcts_of(std::vector<double> v)
{
	Pcts p;
	if (v.empty()) {
		return p;
	}
	std::sort(v.begin(), v.end());
	auto at = [&](double q) {
		const double idx = q * (v.size() - 1);
		const std::size_t lo = static_cast<std::size_t>(std::floor(idx));
		const std::size_t hi = std::min(lo + 1, v.size() - 1);
		const double f = idx - lo;
		return v[lo] * (1.0 - f) + v[hi] * f;
	};
	p.p50 = at(0.5);
	p.p95 = at(0.95);
	double sum = 0;
	for (double x : v) {
		sum += x;
	}
	p.mean = sum / v.size();
	return p;
}

static bool
load_frames(const std::string &path, std::vector<std::vector<std::uint8_t>> &frames)
{
	constexpr std::size_t kBytes = static_cast<std::size_t>(kFrameW) * kFrameH;
	std::ifstream f(path, std::ios::binary | std::ios::ate);
	if (!f) {
		std::fprintf(stderr, "cannot open %s\n", path.c_str());
		return false;
	}
	const std::streamsize size = f.tellg();
	if (size <= 0 || size % static_cast<std::streamsize>(kBytes) != 0) {
		std::fprintf(stderr, "frames size %lld not a multiple of 640*480\n", static_cast<long long>(size));
		return false;
	}
	f.seekg(0);
	const int n = static_cast<int>(size / static_cast<std::streamsize>(kBytes));
	frames.assign(n, std::vector<std::uint8_t>(kBytes));
	for (int i = 0; i < n; ++i) {
		f.read(reinterpret_cast<char *>(frames[i].data()), static_cast<std::streamsize>(kBytes));
	}
	return true;
}

struct RunStats {
	Pcts median;
	Pcts clahe_total;
	double hist_ms = 0;
	double interp_ms = 0;
};

static RunStats
run_variant(const std::vector<std::vector<std::uint8_t>> &frames, Variant v, int warmups, int iters,
            std::vector<std::uint8_t> *median_out, std::vector<std::uint8_t> *clahe_out)
{
	constexpr std::size_t kBytes = static_cast<std::size_t>(kFrameW) * kFrameH;
	std::vector<double> t_med, t_clahe;
	double hist_sum = 0, interp_sum = 0;
	std::vector<std::uint8_t> med(kBytes), cla(kBytes);
	for (int i = 0; i < warmups + iters; ++i) {
		const auto &frame = frames[static_cast<std::size_t>(i) % frames.size()];
		const auto t0 = Clock::now();
		median_blur_3(frame.data(), med.data(), kFrameW, kFrameH, v);
		const double dm = ms_since(t0);
		ClaheBreakdown bd;
		const auto t1 = Clock::now();
		clahe(med.data(), cla.data(), kFrameW, kFrameH, 8, 8, 3.0f, v, &bd);
		const double dc = ms_since(t1);
		if (i >= warmups) {
			t_med.push_back(dm);
			t_clahe.push_back(dc);
			hist_sum += bd.hist_ms;
			interp_sum += bd.interp_ms;
		}
	}
	if (median_out != nullptr) {
		*median_out = std::move(med);
	}
	if (clahe_out != nullptr) {
		*clahe_out = std::move(cla);
	}
	RunStats s;
	s.median = pcts_of(t_med);
	s.clahe_total = pcts_of(t_clahe);
	s.hist_ms = iters > 0 ? hist_sum / iters : 0;
	s.interp_ms = iters > 0 ? interp_sum / iters : 0;
	return s;
}

static void
print_diff(const char *what, const std::vector<std::uint8_t> &a, const std::vector<std::uint8_t> &b)
{
	int maxdiff = 0;
	long ndiff = 0;
	for (std::size_t i = 0; i < a.size(); ++i) {
		const int d = std::abs(int(a[i]) - int(b[i]));
		if (d != 0) {
			++ndiff;
		}
		maxdiff = std::max(maxdiff, d);
	}
	std::printf("  %s vs scalar: maxdiff=%d ndiff=%ld / %zu\n", what, maxdiff, ndiff, a.size());
}

static void
print_row(const char *tag, const RunStats &s)
{
	std::printf("%-7s median p50 %6.2f  p95 %6.2f | clahe p50 %6.2f  p95 %6.2f  (hist %.2f, interp %.2f)\n",
	            tag, s.median.p50, s.median.p95, s.clahe_total.p50, s.clahe_total.p95, s.hist_ms,
	            s.interp_ms);
}

int
main(int argc, char **argv)
{
	std::string frames_path;
	int iters = 30;
	int warmups = 3;
	bool test = false;
	bool compare = true;
	bool legacy = false;
	bool force_scalar = false, force_neon = false;
	for (int i = 1; i < argc; ++i) {
		const std::string a = argv[i];
		auto next = [&]() -> const char * {
			if (i + 1 >= argc) {
				std::exit(2);
			}
			return argv[++i];
		};
		if (a == "--frames") {
			frames_path = next();
		} else if (a == "--iters") {
			iters = std::max(1, std::atoi(next()));
		} else if (a == "--warmups") {
			warmups = std::max(0, std::atoi(next()));
		} else if (a == "--test") {
			test = true;
		} else if (a == "--legacy") {
			legacy = true;
		} else if (a == "--scalar") {
			compare = false;
			force_scalar = true;
		} else if (a == "--neon") {
			compare = false;
			force_neon = true;
		} else if (a == "-h" || a == "--help") {
			std::printf("usage: %s --frames FILE.gray [--iters N] [--warmups N] [--test] "
			            "[--scalar|--neon]\n",
			            argv[0]);
			return 0;
		} else {
			std::fprintf(stderr, "unknown arg %s\n", a.c_str());
			return 2;
		}
	}
	if (frames_path.empty()) {
		std::fprintf(stderr, "--frames FILE.gray is required\n");
		return 2;
	}
	std::vector<std::vector<std::uint8_t>> frames;
	if (!load_frames(frames_path, frames)) {
		return 2;
	}

	std::printf("imgbench: frames=%zu iters=%d warmups=%d neon_available=%d\n", frames.size(), iters,
	            warmups, neon_available() ? 1 : 0);

	constexpr std::size_t kBytes = static_cast<std::size_t>(kFrameW) * kFrameH;
	std::vector<std::uint8_t> scalar_med(kBytes), scalar_cla(kBytes), tmp(kBytes);

	if (test) {
		const auto &frame = frames[0];
		std::vector<std::uint8_t> ref_cla(kBytes), tst(kBytes);
		median_blur_3_reference(frame.data(), tmp.data(), kFrameW, kFrameH);
		median_blur_3(frame.data(), scalar_med.data(), kFrameW, kFrameH, Variant::Scalar);
		print_diff("scalar median vs reference", scalar_med, tmp);
		if (neon_available()) {
			median_blur_3(frame.data(), tst.data(), kFrameW, kFrameH, Variant::Neon);
			print_diff("neon median vs scalar", tst, scalar_med);
		}
		clahe_reference(scalar_med.data(), ref_cla.data(), kFrameW, kFrameH, 8, 8, 3.0f);
		clahe(scalar_med.data(), tst.data(), kFrameW, kFrameH, 8, 8, 3.0f, Variant::Scalar);
		print_diff("scalar clahe vs float ref", tst, ref_cla);
		scalar_cla = tst; // keep optimized scalar CLAHE as the 2nd comparison base
		if (neon_available()) {
			clahe(scalar_med.data(), tst.data(), kFrameW, kFrameH, 8, 8, 3.0f, Variant::Neon);
			print_diff("neon clahe vs float ref", tst, ref_cla);
			print_diff("neon clahe vs scalar", tst, scalar_cla);
		}
	}

	if (force_scalar || compare) {
		RunStats s = run_variant(frames, Variant::Scalar, warmups, iters, &scalar_med, &scalar_cla);
		print_row("scalar", s);
	}
	if (force_neon || compare) {
		if (!neon_available()) {
			std::printf("neon: not available on this build/host\n");
		} else {
			std::vector<std::uint8_t> neon_med, neon_cla;
			RunStats s = run_variant(frames, Variant::Neon, warmups, iters, &neon_med, &neon_cla);
			print_row("neon", s);
			if (!scalar_med.empty()) {
				print_diff("neon median", neon_med, scalar_med);
				print_diff("neon clahe", neon_cla, scalar_cla);
			}
		}
	}
	if (legacy) {
		// Original naive median + float bilinear CLAHE (pre-optimization baselines).
		std::vector<std::uint8_t> med(kBytes), out(kBytes);
		std::vector<double> t_med_ref, times;
		for (int i = 0; i < warmups + iters; ++i) {
			const auto &frame = frames[static_cast<std::size_t>(i) % frames.size()];
			const auto tm = Clock::now();
			median_blur_3_reference(frame.data(), med.data(), kFrameW, kFrameH);
			const double dm = ms_since(tm);
			const auto t0 = Clock::now();
			clahe_reference(med.data(), out.data(), kFrameW, kFrameH, 8, 8, 3.0f);
			const double d = ms_since(t0);
			if (i >= warmups) {
				t_med_ref.push_back(dm);
				times.push_back(d);
			}
		}
		const Pcts pm = pcts_of(t_med_ref);
		const Pcts p = pcts_of(times);
		std::printf("legacy  median(ref) p50 %6.2f  p95 %6.2f | clahe(float ref) p50 %6.2f  p95 %6.2f\n",
		            pm.p50, pm.p95, p.p50, p.p95);
	}
	return 0;
}
