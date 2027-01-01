// SPDX-License-Identifier: GPL-3.0-or-later
/*
 * mercury-replay: host replay for the production Gate 2 native pipeline
 * (src/xrt/targets/openxr_android/src/main/cpp/mercury_hand_pipeline.cpp).
 *
 * Feeds a CV10 .hvrds capture (40-byte record header + 615,680-byte payload,
 * magic "HVRY8DS2") through the exact MercuryHandPipeline the Android service
 * uses, and reports the same outputs cv10_hand.c receives: tracking, pinch
 * presses/releases, gesture raw/stable and geometry. This replaces the
 * throwaway /tmp harness used while landing Step 2 and gives every later
 * change (frontend, pinch thresholds, gestures, models) one reproducible host
 * baseline before it touches the phone.
 */

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iostream>
#include <string>
#include <vector>

#include "mercury_hand_pipeline.hpp"

namespace {

using hvrg::MercuryHandPipeline;

constexpr std::size_t kRecordHeaderBytes = 40;
constexpr std::size_t kPayloadBytes = MercuryHandPipeline::kFrameBytes;
constexpr std::uint8_t kMagic[8] = {'H', 'V', 'R', 'Y', '8', 'D', 'S', '2'};
constexpr int kGestureCount = 8;

std::uint16_t
read_u16(const std::uint8_t *bytes)
{
	return static_cast<std::uint16_t>(bytes[0]) | (static_cast<std::uint16_t>(bytes[1]) << 8);
}

std::uint32_t
read_u32(const std::uint8_t *bytes)
{
	std::uint32_t value = 0;
	for (int i = 0; i < 4; ++i) {
		value |= static_cast<std::uint32_t>(bytes[i]) << (8 * i);
	}
	return value;
}

std::uint64_t
read_u64(const std::uint8_t *bytes)
{
	std::uint64_t value = 0;
	for (int i = 0; i < 8; ++i) {
		value |= static_cast<std::uint64_t>(bytes[i]) << (8 * i);
	}
	return value;
}

const char *
gesture_name(int gesture)
{
	static const char *const kNames[kGestureCount] = {
	    "None", "Closed_Fist", "Open_Palm", "Pointing_Up", "Thumb_Down", "Thumb_Up", "Victory", "ILoveYou",
	};
	return (gesture >= 0 && gesture < kGestureCount) ? kNames[gesture] : "?";
}

struct Options
{
	std::string clip;
	std::string calibration;
	std::string models;
	std::string json_path;
	std::string csv_path;
	std::string label = "replay";
	std::uint64_t max_frames = 0;
	bool quiet = false;
};

void
print_usage(FILE *out)
{
	std::fprintf(out,
	             "usage: mercury-replay <clip.hvrds> <calibration.bin> [options]\n"
	             "  --models DIR      Mercury models dir (default $MERCURY_MODELS or ~/hvrg/mercury-probe/models)\n"
	             "  --json PATH       write the summary as JSON\n"
	             "  --label NAME      label recorded in the output (default: replay)\n"
	             "  --max-frames N    stop after N records (0 = whole clip)\n"
	             "  --csv PATH        per-bright-frame output: rec,bright,ts_ns,tracked,pinched,pressed,released,"
	             "gap_mm,palm_mm,gesture_raw,gesture_stable\n"
	             "  --quiet           suppress per-event lines (press/release/gesture switch)\n");
}

bool
read_file(const std::string &path, std::vector<std::uint8_t> *bytes)
{
	std::ifstream input(path, std::ios::binary);
	if (!input) {
		return false;
	}
	bytes->assign(std::istreambuf_iterator<char>(input), std::istreambuf_iterator<char>());
	return !bytes->empty();
}

} // namespace

int
main(int argc, char **argv)
{
	Options opt;
	for (int i = 1; i < argc; ++i) {
		const std::string arg = argv[i];
		auto next = [&](const char *what) -> std::string {
			if (i + 1 >= argc) {
				std::fprintf(stderr, "mercury-replay: missing value for %s\n", what);
				std::exit(2);
			}
			return argv[++i];
		};
		if (arg == "-h" || arg == "--help") {
			print_usage(stdout);
			return 0;
		} else if (arg == "--models") {
			opt.models = next("--models");
		} else if (arg == "--json") {
			opt.json_path = next("--json");
		} else if (arg == "--label") {
			opt.label = next("--label");
		} else if (arg == "--max-frames") {
			opt.max_frames = std::strtoull(next("--max-frames").c_str(), nullptr, 10);
		} else if (arg == "--csv") {
			opt.csv_path = next("--csv");
		} else if (arg == "--quiet") {
			opt.quiet = true;
		} else if (!arg.empty() && arg[0] == '-') {
			std::fprintf(stderr, "mercury-replay: unknown option %s\n", arg.c_str());
			print_usage(stderr);
			return 2;
		} else if (opt.clip.empty()) {
			opt.clip = arg;
		} else if (opt.calibration.empty()) {
			opt.calibration = arg;
		} else {
			std::fprintf(stderr, "mercury-replay: unexpected extra argument %s\n", arg.c_str());
			return 2;
		}
	}
	if (opt.clip.empty() || opt.calibration.empty()) {
		print_usage(stderr);
		return 2;
	}
	if (opt.models.empty()) {
		if (const char *env = std::getenv("MERCURY_MODELS"); env != nullptr && *env != '\0') {
			opt.models = env;
		} else if (const char *home = std::getenv("HOME"); home != nullptr) {
			opt.models = std::string(home) + "/hvrg/mercury-probe/models";
		}
	}

	MercuryHandPipeline pipeline;
	std::string error;
	if (!pipeline.init(opt.models, opt.calibration, &error)) {
		std::fprintf(stderr, "mercury-replay: init failed: %s\n", error.c_str());
		return 1;
	}

	std::ifstream input(opt.clip, std::ios::binary);
	if (!input) {
		std::fprintf(stderr, "mercury-replay: cannot open %s\n", opt.clip.c_str());
		return 1;
	}

	std::ofstream csv;
	if (!opt.csv_path.empty()) {
		csv.open(opt.csv_path);
		if (!csv) {
			std::fprintf(stderr, "mercury-replay: cannot write %s\n", opt.csv_path.c_str());
			return 1;
		}
		csv << "rec,bright,ts_ns,tracked,pinched,pressed,released,gap_mm,palm_mm,gesture_raw,gesture_stable\n";
	}

	std::uint8_t header[kRecordHeaderBytes];
	std::vector<std::uint8_t> payload(kPayloadBytes);
	float out[MercuryHandPipeline::kOutSize];

	std::uint64_t records = 0;
	std::uint64_t bright = 0;
	std::uint64_t dark = 0;
	std::uint64_t tracked = 0;
	std::uint64_t presses = 0;
	std::uint64_t releases = 0;
	std::uint64_t pinch_frames = 0;
	std::uint64_t gesture_switches = 0;
	std::int64_t first_tracked_record = -1;
	std::array<int, kGestureCount> gesture_raw{};
	std::array<int, kGestureCount> gesture_stable{};
	int last_stable = 0;
	bool have_last_stable = false;
	const auto started = std::chrono::steady_clock::now();

	while (opt.max_frames == 0 || records < opt.max_frames) {
		if (input.read(reinterpret_cast<char *>(header), kRecordHeaderBytes).gcount() !=
		    static_cast<std::streamsize>(kRecordHeaderBytes)) {
			break;
		}
		const std::uint64_t frame_number = read_u64(header + 8);
		const std::int64_t device_ts = static_cast<std::int64_t>(read_u64(header + 16));
		const std::uint32_t payload_size = read_u32(header + 32);
		const std::uint16_t exposure_us = read_u16(header + 36);

		if (std::memcmp(header, kMagic, sizeof(kMagic)) != 0) {
			std::fprintf(stderr, "mercury-replay: bad magic at record %llu\n",
			             static_cast<unsigned long long>(records));
			break;
		}
		if (payload_size != kPayloadBytes) {
			std::fprintf(stderr, "mercury-replay: payload_size %u != %zu at record %llu\n", payload_size,
			             kPayloadBytes, static_cast<unsigned long long>(records));
			break;
		}
		if (input.read(reinterpret_cast<char *>(payload.data()), static_cast<std::streamsize>(kPayloadBytes))
		        .gcount() != static_cast<std::streamsize>(kPayloadBytes)) {
			std::fprintf(stderr, "mercury-replay: truncated payload at record %llu\n",
			             static_cast<unsigned long long>(records));
			break;
		}

		const int rc = pipeline.process(payload.data(), payload.size(), device_ts, out);
		const std::uint64_t record_index = records;
		records++;
		if (rc < 0) {
			std::fprintf(stderr, "mercury-replay: pipeline error at record %llu\n",
			             static_cast<unsigned long long>(record_index));
			break;
		}
		if (rc == 0) {
			++dark;
			continue;
		}

		++bright;
		const bool is_tracked = out[MercuryHandPipeline::kOutTracked] > 0.5f;
		const bool pinched = out[MercuryHandPipeline::kOutPinched] > 0.5f;
		const bool pressed = out[MercuryHandPipeline::kOutPressed] > 0.5f;
		const bool released = out[MercuryHandPipeline::kOutReleased] > 0.5f;
		const int raw_gesture = static_cast<int>(std::lround(out[MercuryHandPipeline::kOutGestureRaw]));
		const int stable_gesture = static_cast<int>(std::lround(out[MercuryHandPipeline::kOutGestureStable]));

		if (is_tracked) {
			++tracked;
			if (first_tracked_record < 0) {
				first_tracked_record = static_cast<std::int64_t>(record_index);
			}
			gesture_raw[static_cast<std::size_t>(std::clamp(raw_gesture, 0, kGestureCount - 1))]++;
			gesture_stable[static_cast<std::size_t>(std::clamp(stable_gesture, 0, kGestureCount - 1))]++;
		}
		if (pinched) {
			++pinch_frames;
		}
		if (pressed) {
			++presses;
			if (!opt.quiet) {
				const float gap = out[MercuryHandPipeline::kOutGapMm];
				const float palm = out[MercuryHandPipeline::kOutPalmLenMm];
				std::printf("press record=%llu bright=%llu gap=%.1fmm palm=%.1fmm r3=%.3f\n",
				            static_cast<unsigned long long>(record_index),
				            static_cast<unsigned long long>(bright), gap, palm,
				            palm > 0.0f ? gap / palm : 0.0f);
			}
		}
		if (released) {
			++releases;
			if (!opt.quiet) {
				std::printf("release record=%llu bright=%llu\n",
				            static_cast<unsigned long long>(record_index),
				            static_cast<unsigned long long>(bright));
			}
		}
		if (is_tracked && have_last_stable && stable_gesture != last_stable) {
			++gesture_switches;
			if (!opt.quiet) {
				std::printf("gesture record=%llu bright=%llu %s->%s raw=%s\n",
				            static_cast<unsigned long long>(record_index),
				            static_cast<unsigned long long>(bright), gesture_name(last_stable),
				            gesture_name(stable_gesture), gesture_name(raw_gesture));
			}
		}
		if (is_tracked) {
			last_stable = stable_gesture;
			have_last_stable = true;
		}

		if (csv.is_open()) {
			csv << record_index << ',' << bright << ',' << device_ts << ',' << (is_tracked ? 1 : 0) << ','
			    << (pinched ? 1 : 0) << ',' << (pressed ? 1 : 0) << ',' << (released ? 1 : 0) << ','
			    << out[MercuryHandPipeline::kOutGapMm] << ',' << out[MercuryHandPipeline::kOutPalmLenMm] << ','
			    << raw_gesture << ',' << stable_gesture << '\n';
		}
		(void)frame_number;
		(void)exposure_us;
	}

	const double elapsed_ms =
	    std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - started).count();
	const double tracked_pct = bright > 0 ? 100.0 * static_cast<double>(tracked) / static_cast<double>(bright) : 0.0;

	std::printf("SUMMARY label=%s records=%llu bright=%llu dark=%llu tracked=%llu (%.1f%%) presses=%llu "
	            "releases=%llu pinch_frames=%llu first_tracked_record=%lld\n",
	            opt.label.c_str(), static_cast<unsigned long long>(records), static_cast<unsigned long long>(bright),
	            static_cast<unsigned long long>(dark), static_cast<unsigned long long>(tracked), tracked_pct,
	            static_cast<unsigned long long>(presses), static_cast<unsigned long long>(releases),
	            static_cast<unsigned long long>(pinch_frames), static_cast<long long>(first_tracked_record));
	std::printf("GESTURE raw:");
	for (int i = 0; i < kGestureCount; ++i) {
		std::printf(" %s=%d", gesture_name(i), gesture_raw[static_cast<std::size_t>(i)]);
	}
	std::printf(" | stable:");
	for (int i = 0; i < kGestureCount; ++i) {
		std::printf(" %s=%d", gesture_name(i), gesture_stable[static_cast<std::size_t>(i)]);
	}
	std::printf(" | switches=%llu\n", static_cast<unsigned long long>(gesture_switches));

	if (!opt.json_path.empty()) {
		std::ofstream json(opt.json_path);
		if (!json) {
			std::fprintf(stderr, "mercury-replay: cannot write %s\n", opt.json_path.c_str());
			return 1;
		}
		json << "{\n";
		json << "  \"label\": \"" << opt.label << "\",\n";
		json << "  \"clip\": \"" << opt.clip << "\",\n";
		json << "  \"calibration\": \"" << opt.calibration << "\",\n";
		json << "  \"models\": \"" << opt.models << "\",\n";
		json << "  \"records\": " << records << ",\n";
		json << "  \"bright\": " << bright << ",\n";
		json << "  \"dark\": " << dark << ",\n";
		json << "  \"tracked\": " << tracked << ",\n";
		json << "  \"tracked_pct\": " << tracked_pct << ",\n";
		json << "  \"presses\": " << presses << ",\n";
		json << "  \"releases\": " << releases << ",\n";
		json << "  \"pinch_frames\": " << pinch_frames << ",\n";
		json << "  \"first_tracked_record\": " << first_tracked_record << ",\n";
		json << "  \"gesture_switches\": " << gesture_switches << ",\n";
		json << "  \"gesture_raw\": [";
		for (int i = 0; i < kGestureCount; ++i) {
			json << (i > 0 ? ", " : "") << gesture_raw[static_cast<std::size_t>(i)];
		}
		json << "],\n";
		json << "  \"gesture_stable\": [";
		for (int i = 0; i < kGestureCount; ++i) {
			json << (i > 0 ? ", " : "") << gesture_stable[static_cast<std::size_t>(i)];
		}
		json << "],\n";
		json << "  \"wall_ms\": " << elapsed_ms << "\n";
		json << "}\n";
	}

	return 0;
}
