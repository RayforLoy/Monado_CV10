// SPDX-License-Identifier: GPL-3.0-or-later
// HIAI ModelManager ABI adapter for the Huawei CV10 HandSDK.
#include "hiai_compat/include/HiAiModelManagerService.h"

#include "DlContainer/IDlContainer.hpp"
#include "DlSystem/ITensorFactory.hpp"
#include "DlSystem/RuntimeList.hpp"
#include "DlSystem/StringList.hpp"
#include "DlSystem/TensorMap.hpp"
#include "DlSystem/TensorShape.hpp"
#include "SNPE/SNPE.hpp"
#include "SNPE/SNPEBuilder.hpp"
#include "SNPE/SNPEFactory.hpp"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <fstream>
#include <iterator>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>
#include <android/log.h>

namespace hiai {

class AiTensorLegacy {
public:
	HIAI_DataType type = HIAI_DATATYPE_UINT8;
};

class AiModelMngerClientImpl {
public:
	std::unique_ptr<zdl::DlContainer::IDlContainer> container;
	std::unique_ptr<zdl::SNPE::SNPE> snpe;
	std::mutex mutex;
	uint32_t inference_count = 0;
};

class AiModelBuilderImpl {};

class MembufferUtil {
public:
	static MemBuffer *create(const void *data, uint32_t size)
	{
		if (!data || size == 0) return nullptr;
		auto *buffer = new (std::nothrow) MemBuffer;
		if (!buffer) return nullptr;
		buffer->data_ = new (std::nothrow) uint8_t[size];
		if (!buffer->data_) {
			delete buffer;
			return nullptr;
		}
		std::memcpy(buffer->data_, data, size);
		buffer->SetMemBufferData(buffer->data_);
		buffer->SetMemBufferSize(size);
		buffer->SetAppAllocFlag(true);
		return buffer;
	}

	static void destroy(MemBuffer *buffer)
	{
		if (!buffer) return;
		delete[] static_cast<uint8_t *>(buffer->data_);
		buffer->data_ = nullptr;
		buffer->SetMemBufferData(nullptr);
		buffer->SetMemBufferSize(0);
		delete buffer;
	}
};

static std::mutex model_path_mutex;
static std::string model_path;
static std::string native_library_dir;

static uint16_t
float_to_half(float value)
{
	uint32_t bits;
	std::memcpy(&bits, &value, sizeof(bits));
	const uint32_t sign = (bits >> 16) & 0x8000;
	int32_t exponent = static_cast<int32_t>((bits >> 23) & 0xff) - 127 + 15;
	uint32_t mantissa = bits & 0x7fffff;
	if (exponent <= 0) {
		if (exponent < -10) return static_cast<uint16_t>(sign);
		mantissa = (mantissa | 0x800000) >> (1 - exponent);
		return static_cast<uint16_t>(sign | ((mantissa + 0x1000) >> 13));
	}
	if (exponent >= 31) return static_cast<uint16_t>(sign | 0x7c00 | (mantissa ? 0x0200 : 0));
	return static_cast<uint16_t>(sign | (static_cast<uint32_t>(exponent) << 10) | ((mantissa + 0x1000) >> 13));
}

static void
resize_y8_to_model_input(const uint8_t *source, float *destination, size_t batch)
{
	constexpr int src_w = 640, src_h = 480, dst_w = 480, dst_h = 352;
	for (size_t n = 0; n < batch; ++n) {
		const uint8_t *plane = source + n * src_w * src_h;
		float *out = destination + n * dst_w * dst_h;
		for (int y = 0; y < dst_h; ++y) {
			const float fy = (static_cast<float>(y) + 0.5f) * src_h / dst_h - 0.5f;
			const int y0 = std::clamp(static_cast<int>(std::floor(fy)), 0, src_h - 1);
			const int y1 = std::min(y0 + 1, src_h - 1);
			const float wy = std::clamp(fy - std::floor(fy), 0.0f, 1.0f);
			for (int x = 0; x < dst_w; ++x) {
				const float fx = (static_cast<float>(x) + 0.5f) * src_w / dst_w - 0.5f;
				const int x0 = std::clamp(static_cast<int>(std::floor(fx)), 0, src_w - 1);
				const int x1 = std::min(x0 + 1, src_w - 1);
				const float wx = std::clamp(fx - std::floor(fx), 0.0f, 1.0f);
				const float top = plane[y0 * src_w + x0] * (1.0f - wx) + plane[y0 * src_w + x1] * wx;
				const float bottom = plane[y1 * src_w + x0] * (1.0f - wx) + plane[y1 * src_w + x1] * wx;
				const float luminance = top * (1.0f - wy) + bottom * wy;
				out[y * dst_w + x] = std::max(0.0f, luminance - 16.0f) * (1.0f / 255.0f);
			}
		}
	}
}

static bool
write_head(const zdl::DlSystem::ITensor *source, AiTensor *destination, uint32_t channels, uint32_t height,
           uint32_t width)
{
	if (!source || !destination || !destination->GetBuffer()) return false;
	const size_t elements = static_cast<size_t>(2) * channels * height * width;
	if (source->getSize() != elements) return false;
	const size_t destination_element_size = destination->GetSize() / elements;
	if (destination->GetSize() % elements != 0 || (destination_element_size != 2 && destination_element_size != 4)) return false;
	std::vector<float> values;
	values.reserve(elements);
	auto src = source->begin();
	for (auto end = source->end(); src != end; ++src) values.push_back(*src);
	if (values.size() != elements) return false;
	if (destination_element_size == 4) {
		auto *dst = static_cast<float *>(destination->GetBuffer());
		for (uint32_t n = 0; n < 2; ++n)
			for (uint32_t c = 0; c < channels; ++c)
				for (uint32_t y = 0; y < height; ++y)
					for (uint32_t x = 0; x < width; ++x) {
						const size_t src_index = ((static_cast<size_t>(n) * height + y) * width + x) * channels + c;
						const size_t dst_index = ((static_cast<size_t>(n) * channels + c) * height + y) * width + x;
						dst[dst_index] = values[src_index];
					}
		return true;
	}
	auto *dst = static_cast<uint16_t *>(destination->GetBuffer());
	for (uint32_t n = 0; n < 2; ++n)
		for (uint32_t c = 0; c < channels; ++c)
			for (uint32_t y = 0; y < height; ++y)
				for (uint32_t x = 0; x < width; ++x) {
					const size_t src_index = ((static_cast<size_t>(n) * height + y) * width + x) * channels + c;
					const size_t dst_index = ((static_cast<size_t>(n) * channels + c) * height + y) * width + x;
					dst[dst_index] = float_to_half(values[src_index]);
				}
	return true;
}

static size_t
element_size(HIAI_DataType type)
{
	switch (type) {
	case HIAI_DATATYPE_FLOAT16:
	case HIAI_DATATYPE_INT16: return 2;
	case HIAI_DATATYPE_FLOAT32:
	case HIAI_DATATYPE_INT32:
	case HIAI_DATATYPE_UINT32: return 4;
	case HIAI_DATATYPE_INT64:
	case HIAI_DATATYPE_DOUBLE: return 8;
	default: return 1;
	}
}

std::string
AiContext::GetPara(const std::string &key) const
{
	auto it = paras_.find(key);
	return it == paras_.end() ? std::string{} : it->second;
}

void AiContext::AddPara(const std::string &key, const std::string &value) { paras_[key] = value; }
void AiContext::SetPara(const std::string &key, const std::string &value) { paras_[key] = value; }
void AiContext::DelPara(const std::string &key) { paras_.erase(key); }
void AiContext::ClearPara() { paras_.clear(); }

AIStatus
AiContext::GetAllKeys(std::vector<std::string> &keys)
{
	keys.clear();
	for (const auto &entry : paras_) keys.push_back(entry.first);
	return AI_SUCCESS;
}

TensorDimension::TensorDimension() = default;
TensorDimension::~TensorDimension() = default;
TensorDimension::TensorDimension(uint32_t number, uint32_t channel, uint32_t height, uint32_t width)
    : n(number), c(channel), h(height), w(width)
{}
void TensorDimension::SetNumber(uint32_t value) { n = value; }
uint32_t TensorDimension::GetNumber() const { return n; }
void TensorDimension::SetChannel(uint32_t value) { c = value; }
uint32_t TensorDimension::GetChannel() const { return c; }
void TensorDimension::SetHeight(uint32_t value) { h = value; }
uint32_t TensorDimension::GetHeight() const { return h; }
void TensorDimension::SetWidth(uint32_t value) { w = value; }
uint32_t TensorDimension::GetWidth() const { return w; }
bool TensorDimension::IsEqual(const TensorDimension &other)
{
	return n == other.n && c == other.c && h == other.h && w == other.w;
}

AiTensor::AiTensor() = default;
AiTensor::~AiTensor()
{
	std::free(buffer_);
	buffer_ = nullptr;
	size_ = 0;
}

AIStatus
AiTensor::Init(const TensorDimension *dim)
{
	return Init(dim, HIAI_DATATYPE_UINT8);
}

AIStatus
AiTensor::Init(const TensorDimension *dim, HIAI_DataType type)
{
	if (!dim) return AI_INVALID_PARA;
	const uint64_t count = static_cast<uint64_t>(dim->GetNumber()) * dim->GetChannel() * dim->GetHeight() * dim->GetWidth();
	const uint64_t bytes = count * element_size(type);
	if (bytes == 0 || bytes > UINT32_MAX) return AI_INVALID_PARA;
	void *next = std::calloc(1, static_cast<size_t>(bytes));
	if (!next) return AI_FAILED;
	std::free(buffer_);
	buffer_ = next;
	size_ = static_cast<uint32_t>(bytes);
	tensorDimension_ = *dim;
	tensorLegacy_ = std::make_shared<AiTensorLegacy>();
	static_cast<AiTensorLegacy *>(tensorLegacy_.get())->type = type;
	return AI_SUCCESS;
}

AIStatus
AiTensor::Init(const NativeHandle &, const TensorDimension *dim, HIAI_DataType type)
{
	return Init(dim, type);
}

AIStatus
AiTensor::Init(uint32_t number, uint32_t height, uint32_t width, AiTensorImage_Format format)
{
	uint32_t channels = (format == AiTensorImage_RGB888_U8 || format == AiTensorImage_BGR888_U8) ? 3 : 1;
	TensorDimension dim(number, channels, height, width);
	return Init(&dim, HIAI_DATATYPE_UINT8);
}

AIStatus
AiTensor::InitWithSize(uint32_t n, uint32_t c, uint32_t h, uint32_t w, uint32_t bytes)
{
	if (!bytes) return AI_INVALID_PARA;
	void *next = std::calloc(1, bytes);
	if (!next) return AI_FAILED;
	std::free(buffer_);
	buffer_ = next;
	size_ = bytes;
	tensorDimension_ = TensorDimension(n, c, h, w);
	return AI_SUCCESS;
}

void *AiTensor::GetBuffer() const { return buffer_; }
uint32_t AiTensor::GetSize() const { return size_; }
AIStatus AiTensor::SetTensorDimension(const TensorDimension *dim)
{
	if (!dim) return AI_INVALID_PARA;
	tensorDimension_ = *dim;
	return AI_SUCCESS;
}
TensorDimension AiTensor::GetTensorDimension() const { return tensorDimension_; }
void *AiTensor::GetTensorBuffer() const { return buffer_; }

AiModelDescription::AiModelDescription(const std::string &name, int32_t frequency, int32_t framework,
                                     int32_t modelType, int32_t deviceType)
    : model_name_(name), frequency_(frequency), framework_(framework), modelType_(modelType), deviceType_(deviceType)
{}

AiModelDescription::~AiModelDescription()
{
	std::free(modelNetBuffer_);
	modelNetBuffer_ = nullptr;
	modelNetSize_ = 0;
}

const std::string &AiModelDescription::GetName() const
{
	return model_name_;
}
void *AiModelDescription::GetModelBuffer() const { return modelNetBuffer_; }
int32_t AiModelDescription::GetFrequency() const { return frequency_; }
int32_t AiModelDescription::GetFramework() const { return framework_; }
int32_t AiModelDescription::GetModelType() const { return modelType_; }
int32_t AiModelDescription::GetDeviceType() const { return deviceType_; }
uint32_t AiModelDescription::GetModelNetSize() const { return modelNetSize_; }

AIStatus
AiModelDescription::SetModelBuffer(const void *data, uint32_t size)
{
	if (!data || !size) return AI_INVALID_PARA;
	void *copy = std::malloc(size);
	if (!copy) return AI_FAILED;
	std::memcpy(copy, data, size);
	std::free(modelNetBuffer_);
	modelNetBuffer_ = copy;
	modelNetSize_ = size;
	return AI_SUCCESS;
}

void *MemBuffer::GetMemBufferData() { return data_; }
uint32_t MemBuffer::GetMemBufferSize() { return size_; }
void MemBuffer::SetMemBufferSize(uint32_t size) { size_ = size; }
void MemBuffer::SetMemBufferData(void *data) { data_ = data; }
void MemBuffer::SetServerMem(void *memory) { servermem_ = memory; }
void MemBuffer::SetAppAllocFlag(bool owned) { isAppAlloc_ = owned; }
void *MemBuffer::GetServerMem() { return servermem_; }
bool MemBuffer::GetAppAllocFlag() { return isAppAlloc_; }

AiModelBuilder::AiModelBuilder(std::shared_ptr<AiModelMngerClient>)
    : builderImpl_(std::make_shared<AiModelBuilderImpl>())
{}
AiModelBuilder::~AiModelBuilder() = default;
AIStatus AiModelBuilder::BuildModel(const std::vector<MemBuffer *> &, MemBuffer *, uint32_t &) { return AI_INVALID_API; }
MemBuffer *AiModelBuilder::ReadBinaryProto(const std::string path) { return InputMemBufferCreate(path); }
MemBuffer *AiModelBuilder::ReadBinaryProto(void *data, uint32_t size) { return InputMemBufferCreate(data, size); }
MemBuffer *AiModelBuilder::InputMemBufferCreate(void *data, uint32_t size) { return MembufferUtil::create(data, size); }
MemBuffer *AiModelBuilder::InputMemBufferCreate(const std::string path)
{
	std::ifstream input(path, std::ios::binary);
	if (!input) return nullptr;
	std::vector<uint8_t> bytes((std::istreambuf_iterator<char>(input)), std::istreambuf_iterator<char>());
	return bytes.empty() || bytes.size() > UINT32_MAX ? nullptr : MembufferUtil::create(bytes.data(), static_cast<uint32_t>(bytes.size()));
}
MemBuffer *AiModelBuilder::OutputMemBufferCreate(int32_t, const std::vector<MemBuffer *> &) { return nullptr; }
void AiModelBuilder::MemBufferDestroy(MemBuffer *buffer) { MembufferUtil::destroy(buffer); }
AIStatus AiModelBuilder::MemBufferExportFile(MemBuffer *, uint32_t, const std::string) { return AI_INVALID_API; }

AiModelMngerClient::AiModelMngerClient() : clientImpl_(std::make_shared<AiModelMngerClientImpl>()) {}
AiModelMngerClient::~AiModelMngerClient() { UnLoadModel(); }

AIStatus AiModelMngerClient::Init(std::shared_ptr<AiModelManagerClientListener>) { return AI_SUCCESS; }

AIStatus
AiModelMngerClient::Load(std::vector<std::shared_ptr<AiModelDescription>> &models)
{
	if (!clientImpl_ || models.empty()) return AI_INVALID_PARA;
	std::string path, native_dir;
	{
		std::lock_guard<std::mutex> lock(model_path_mutex);
		path = model_path;
		native_dir = native_library_dir;
	}
	if (path.empty()) return AI_INVALID_PARA;
	// Make the device's V73 HTP skeleton visible to FastRPC before SNPE opens DSP.
	const std::string adsp_path = native_dir + ";/system/app/ArLauncher/lib/arm64;/odm/lib/rfsa/adsp;"
	                              "/vendor/lib/rfsa/adsp;/system/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp";
	setenv("ADSP_LIBRARY_PATH", adsp_path.c_str(), 1);
	if (!zdl::SNPE::SNPEFactory::isRuntimeAvailable(zdl::DlSystem::Runtime_t::DSP_FIXED8_TF)) {
		__android_log_print(ANDROID_LOG_ERROR, "Cv10SnpeHiai", "SNPE DSP/HTP runtime is unavailable");
		return AI_INVALID_API;
	}
	auto container = zdl::DlContainer::IDlContainer::open(path);
	if (!container) return AI_FAILED;
	zdl::DlSystem::StringList outputs;
	outputs.append("hand_head_0");
	outputs.append("hand_head_1");
	zdl::DlSystem::RuntimeList runtimes(zdl::DlSystem::Runtime_t::DSP_FIXED8_TF);
	zdl::SNPE::SNPEBuilder builder(container.get());
	auto snpe = builder.setRuntimeProcessorOrder(runtimes)
	                 .setOutputTensors(outputs)
	                 .setUseUserSuppliedBuffers(0)
	                 .build();
	if (!snpe) {
		__android_log_print(ANDROID_LOG_ERROR, "Cv10SnpeHiai", "SNPE could not build the HTP graph");
		return AI_FAILED;
	}
	__android_log_print(ANDROID_LOG_INFO, "Cv10SnpeHiai", "Loaded DLC on SNPE DSP/HTP: %s", path.c_str());
	std::lock_guard<std::mutex> lock(clientImpl_->mutex);
	clientImpl_->container = std::move(container);
	clientImpl_->snpe = std::move(snpe);
	return AI_SUCCESS;
}

AIStatus
AiModelMngerClient::GetModelIOTensorDim(const std::string &, std::vector<TensorDimension> &inputs,
                                        std::vector<TensorDimension> &outputs)
{
	inputs.clear();
	outputs.clear();
	inputs.emplace_back(2, 1, 480, 640);
	outputs.emplace_back(2, 18, 22, 30);
	outputs.emplace_back(2, 18, 11, 15);
	return AI_SUCCESS;
}

AIStatus
AiModelMngerClient::Process(AiContext &, std::vector<std::shared_ptr<AiTensor>> &inputs,
                            std::vector<std::shared_ptr<AiTensor>> &outputs, uint32_t, int32_t &stamp)
{
	stamp = 0;
	if (!clientImpl_ || inputs.size() != 1 || outputs.size() != 2 || !inputs[0] || !outputs[0] || !outputs[1])
		return AI_INVALID_PARA;
	std::lock_guard<std::mutex> lock(clientImpl_->mutex);
	if (!clientImpl_->snpe) return AI_NOT_INIT;
	constexpr size_t source_pixels = 2u * 640u * 480u;
	if (inputs[0]->GetSize() != source_pixels || !inputs[0]->GetBuffer()) return AI_INVALID_PARA;
	if (clientImpl_->inference_count == 0) {
		__android_log_print(ANDROID_LOG_INFO, "Cv10SnpeHiai", "HTP tensor bytes input=%u output0=%u output1=%u",
		                    inputs[0]->GetSize(), outputs[0]->GetSize(), outputs[1]->GetSize());
	}
	zdl::DlSystem::TensorShape shape({2, 352, 480, 1});
	auto input = zdl::SNPE::SNPEFactory::getTensorFactory().createTensor(shape);
	if (!input || input->getSize() != 2u * 352u * 480u) return AI_FAILED;
	std::vector<float> model_input(2u * 352u * 480u);
	resize_y8_to_model_input(static_cast<const uint8_t *>(inputs[0]->GetBuffer()), model_input.data(), 2);
	auto input_it = input->begin();
	for (float value : model_input) {
		*input_it = value;
		++input_it;
	}
	zdl::DlSystem::TensorMap output_map;
	if (!clientImpl_->snpe->execute(input.get(), output_map)) {
		__android_log_print(ANDROID_LOG_ERROR, "Cv10SnpeHiai", "SNPE HTP inference failed");
		return AI_FAILED;
	}
	if (!write_head(output_map.getTensor("hand_head_0"), outputs[0].get(), 18, 22, 30) ||
	    !write_head(output_map.getTensor("hand_head_1"), outputs[1].get(), 18, 11, 15)) return AI_FAILED;
	if (clientImpl_->inference_count < 3) {
		__android_log_print(ANDROID_LOG_INFO, "Cv10SnpeHiai", "Completed HTP hand inference %u",
		                    clientImpl_->inference_count + 1);
	}
	++clientImpl_->inference_count;
	return AI_SUCCESS;
}

AIStatus
AiModelMngerClient::CheckModelCompatibility(AiModelDescription &, bool &compatible)
{
	compatible = true;
	return AI_SUCCESS;
}

AIStatus
AiModelMngerClient::GetModelAippPara(const std::string &, std::vector<std::shared_ptr<AippPara>> &)
{
	return AI_INVALID_API;
}

AIStatus
AiModelMngerClient::GetModelAippPara(const std::string &, uint32_t, std::vector<std::shared_ptr<AippPara>> &)
{
	return AI_INVALID_API;
}

char *AiModelMngerClient::GetVersion()
{
	static char version[] = "CV10-SNPE-HiAI-compat-0.1";
	return version;
}

AIStatus
AiModelMngerClient::UnLoadModel()
{
	if (!clientImpl_) return AI_SUCCESS;
	std::lock_guard<std::mutex> lock(clientImpl_->mutex);
	clientImpl_->snpe.reset();
	clientImpl_->container.reset();
	return AI_SUCCESS;
}

extern "C" __attribute__((visibility("default"))) void
cv10_hiai_compat_set_dlc_path(const char *path, const char *compat_path);

extern "C" __attribute__((visibility("default"))) void
cv10_hiai_compat_set_dlc_path(const char *path, const char *compat_path)
{
	std::lock_guard<std::mutex> lock(hiai::model_path_mutex);
	hiai::model_path = path ? path : "";
	hiai::native_library_dir = compat_path ? compat_path : "";
	auto slash = hiai::native_library_dir.find_last_of('/');
	if (slash != std::string::npos) hiai::native_library_dir.resize(slash);
}

} // namespace hiai
