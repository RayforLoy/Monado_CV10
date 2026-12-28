// Copyright 2022, Collabora, Ltd.
// Copyright 2026, Beyley Cardellio
// SPDX-License-Identifier: BSL-1.0
/*!
 * @file
 * @brief  onnxruntime wrapper objects and functions.
 * @author Beyley Cardellio <ep1cm1n10n123@gmail.com>
 * @author Moshi Turner <moshiturner@protonmail.com>
 * @author Jakob Bornecrantz <jakob@collabora.com>
 * @ingroup aux_onnxruntime
 */

#include "onnx_wrapper.hpp"

#include <cstdlib>
#include <string>


namespace xrt::auxiliary::onnx {

OnnxWrapper::OnnxWrapper(enum u_logging_level log_level, std::string path, std::string env_name)
{
	this->log_level = log_level;

	this->api = OrtGetApiBase()->GetApi(ORT_API_VERSION);
	OrtSessionOptions *opts = nullptr;

	ORT_SAFE(*this, CreateSessionOptions(&opts));

	ORT_SAFE(*this, SetSessionGraphOptimizationLevel(opts, ORT_ENABLE_ALL));

	// Gate 2 (hand-pointer docs/l3-xnnpack-add-kernel-2026-12-27.md §5): with
	// the XNNPACK EP Add kernel on the Android arm64 device, 4 threads is the
	// best config (total p50 ~4.0 ms vs ~7.5 ms best on the old lib, where Add
	// fell back to CPU and 4 threads regressed). XNNPACK owns its own pool, so
	// ORT spinning is disabled to avoid contention when it is selected.
	// MERCURY_ORT_EP=cpu switches back; MERCURY_ORT_THREADS overrides threads.
	const char *ep_env = std::getenv("MERCURY_ORT_EP");
	bool use_xnnpack = false;
#ifdef __ANDROID__
	use_xnnpack = ep_env == nullptr || std::strcmp(ep_env, "cpu") != 0;
#else
	use_xnnpack = ep_env != nullptr && std::strcmp(ep_env, "xnnpack") == 0;
#endif
	int threads = use_xnnpack ? 4 : 1;
	if (const char *threads_env = std::getenv("MERCURY_ORT_THREADS")) {
		const int parsed = std::atoi(threads_env);
		if (parsed > 0) {
			threads = parsed;
		}
	}
	ORT_SAFE(*this, SetIntraOpNumThreads(opts, threads));
	ORT_SAFE(*this, SetInterOpNumThreads(opts, 1));

	if (use_xnnpack) {
		OrtStatus *st = this->api->AddSessionConfigEntry(opts, "session.intra_op.allow_spinning", "0");
		if (st != nullptr) {
			ONNX_WARN(this, "XNNPACK: allow_spinning config failed: %s", this->api->GetErrorMessage(st));
			this->api->ReleaseStatus(st);
		}
		const std::string thread_str = std::to_string(threads);
		const char *keys[] = {"intra_op_num_threads"};
		const char *values[] = {thread_str.c_str()};
		st = this->api->SessionOptionsAppendExecutionProvider(opts, "XNNPACK", keys, values, 1);
		if (st != nullptr) {
			ONNX_WARN(this, "XNNPACK unavailable, falling back to CPU EP: %s", this->api->GetErrorMessage(st));
			this->api->ReleaseStatus(st);
		}
	}

	ORT_SAFE(*this, CreateEnv(ORT_LOGGING_LEVEL_FATAL, env_name.c_str(), &this->env));
	ORT_SAFE(*this, DisableTelemetryEvents(this->env));

	ORT_SAFE(*this, CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &this->meminfo));

	ORT_SAFE(*this, CreateSession(this->env, path.c_str(), opts, &this->session));

	if (this->session == nullptr) {
		throw std::runtime_error("Failed to create ONNX Runtime session");
	}

	this->api->ReleaseSessionOptions(opts);
}

OnnxWrapper::~OnnxWrapper()
{
	this->api->ReleaseMemoryInfo(this->meminfo);
	this->meminfo = nullptr;

	this->api->ReleaseSession(this->session);
	this->session = nullptr;

	this->api->ReleaseEnv(this->env);
	this->env = nullptr;

	this->api = nullptr;
}

}; // namespace xrt::auxiliary::onnx
