// mercury_bench CLI: see tools/mercury-bench/CMakeLists.txt for build commands.
#include "mercury_bench.hpp"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <string>

static void
usage(const char *argv0)
{
	std::fprintf(stderr,
	             "usage: %s --models DIR [options]\n"
	             "  --models DIR     folder with grayscale_detection_160x160.onnx + grayscale_keypoint_jan18.onnx\n"
	             "  --frames FILE    raw 640x480 u8 frames (concatenated, e.g. from extract_bright_frames.py)\n"
	             "  --iters N        timed iterations (default 30)\n"
	             "  --warmups N      untimed warmup iterations (default 5)\n"
	             "  --threads N      ORT intra-op threads (0 = ORT default)\n"
	             "  --ep NAME        execution provider: cpu (default) | xnnpack | nnapi | qnn\n"
	             "  --xnn-threads N  XNNPACK internal pool size (default 4)\n"
	             "  --qnn-opt KEY=VAL  QNN EP provider option (repeatable; default backend_type=htp)\n"
	             "  --no-cpu-fallback  set session.disable_cpu_ep_fallback=1 (fail if any node not on EP)\n"
	             "  --no-enhance     skip median3 + CLAHE front-end\n"
	             "  --info           print model I/O names and shapes, then exit\n"
	             "  --verbose        ORT verbose logging (EP node placement diagnostics)\n"
	             "  --profile FILE   enable ORT profiling and write chrome trace JSON\n"
	             "  --label STR      device label for the report (host / android / ...)\n"
	             "  --json FILE      write JSON report\n",
	             argv0);
}

static void
write_json(const std::string &path, const mercury_bench::BenchResult &r, const mercury_bench::BenchOptions &opt)
{
	std::ofstream f(path);
	if (!f) {
		std::fprintf(stderr, "cannot write json: %s\n", path.c_str());
		return;
	}
	f.precision(4);
	f << "{\n";
	f << "  \"label\": \"" << r.label << "\",\n";
	f << "  \"models_dir\": \"" << opt.models_dir << "\",\n";
	f << "  \"frames_loaded\": " << r.frames_loaded << ",\n";
	f << "  \"iters\": " << r.iters << ",\n";
	f << "  \"threads\": " << r.threads << ",\n";
	f << "  \"ep\": \"" << r.ep << "\",\n";
	f << "  \"enhance\": " << (r.enhance ? "true" : "false") << ",\n";
	auto emit = [&](const char *name, const mercury_bench::StageStats &s, bool comma) {
		f << "  \"" << name << "\": {\"p50_ms\": " << s.p50_ms << ", \"p95_ms\": " << s.p95_ms
		  << ", \"mean_ms\": " << s.mean_ms << "}" << (comma ? "," : "") << "\n";
	};
	emit("pre", r.pre, true);
	emit("det", r.det, true);
	emit("kpt_pre", r.kpt_pre, true);
	emit("kpt", r.kpt, true);
	emit("total", r.total, true);
	f << "  \"det_runs\": " << r.det_runs << ",\n";
	f << "  \"det_hits\": " << r.det_hits << ",\n";
	f << "  \"det_max_conf\": " << r.det_max_conf << "\n";
	f << "}\n";
}

int
main(int argc, char **argv)
{
	mercury_bench::BenchOptions opt;
	std::string label;
	for (int i = 1; i < argc; ++i) {
		const std::string a = argv[i];
		auto next = [&]() -> const char * {
			if (i + 1 >= argc) {
				usage(argv[0]);
				std::exit(2);
			}
			return argv[++i];
		};
		if (a == "--models") {
			opt.models_dir = next();
		} else if (a == "--frames") {
			opt.frames_path = next();
		} else if (a == "--iters") {
			opt.iters = std::max(1, std::atoi(next()));
		} else if (a == "--warmups") {
			opt.warmups = std::max(0, std::atoi(next()));
		} else if (a == "--threads") {
			opt.threads = std::max(0, std::atoi(next()));
		} else if (a == "--ep") {
			opt.ep = next();
		} else if (a == "--xnn-threads") {
			opt.xnn_threads = std::max(0, std::atoi(next()));
		} else if (a == "--qnn-opt") {
			std::string kv = next();
			const auto eq = kv.find('=');
			if (eq == std::string::npos || eq == 0) {
				std::fprintf(stderr, "--qnn-opt expects KEY=VALUE, got: %s\n", kv.c_str());
				return 2;
			}
			opt.qnn_opts.emplace_back(kv.substr(0, eq), kv.substr(eq + 1));
		} else if (a == "--no-cpu-fallback") {
			opt.no_cpu_fallback = true;
		} else if (a == "--json") {
			opt.json_out = next();
		} else if (a == "--label") {
			label = next();
		} else if (a == "--no-enhance") {
			opt.enhance = false;
		} else if (a == "--profile") {
			opt.profile_out = next();
		} else if (a == "--verbose") {
			opt.verbose = true;
		} else if (a == "--info") {
			opt.info_only = true;
		} else if (a == "-h" || a == "--help") {
			usage(argv[0]);
			return 0;
		} else {
			std::fprintf(stderr, "unknown arg: %s\n", a.c_str());
			usage(argv[0]);
			return 2;
		}
	}
	if (opt.models_dir.empty()) {
		usage(argv[0]);
		return 2;
	}
	if (opt.info_only) {
		std::string err;
		mercury_bench::BenchResult r;
		const int rc = mercury_bench::run_bench(opt, r, err);
		if (rc != 0) {
			std::fprintf(stderr, "error: %s\n", err.c_str());
		}
		return rc;
	}

	mercury_bench::BenchResult r;
	std::string err;
	const int rc = mercury_bench::run_bench(opt, r, err);
	if (rc != 0) {
		std::fprintf(stderr, "error: %s\n", err.c_str());
		return rc;
	}
	if (!label.empty()) {
		r.label = label;
	}

	std::printf("mercury_bench label=%s frames=%d iters=%d threads=%d ep=%s enhance=%d\n", r.label.c_str(),
	            r.frames_loaded, r.iters, r.threads, r.ep.c_str(), r.enhance ? 1 : 0);
	std::printf("%-8s %9s %9s %9s\n", "stage", "p50_ms", "p95_ms", "mean_ms");
	auto row = [](const char *name, const mercury_bench::StageStats &s) {
		std::printf("%-8s %9.3f %9.3f %9.3f\n", name, s.p50_ms, s.p95_ms, s.mean_ms);
	};
	row("pre", r.pre);
	row("det", r.det);
	row("kpt_pre", r.kpt_pre);
	row("kpt", r.kpt);
	row("total", r.total);
	std::printf("det: hits=%d/%d (>=0.7) max_conf=%.4f\n", r.det_hits, r.det_runs, r.det_max_conf);

	if (!opt.json_out.empty()) {
		write_json(opt.json_out, r, opt);
		std::printf("json -> %s\n", opt.json_out.c_str());
	}
	return 0;
}
