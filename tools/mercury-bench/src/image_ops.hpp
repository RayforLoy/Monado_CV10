// Minimal image front-end for mercury_bench (no OpenCV, Android-friendly).
// Mirrors the CV10 probe front-end: medianBlur(3) + CLAHE(3.0, 8x8),
// then Mercury's blackbar scaling and normalizeGrayscaleImage (mean 0.5, std 0.25).
#pragma once

#include <cstdint>

namespace mercury_bench {

constexpr int kFrameW = 640;
constexpr int kFrameH = 480;
constexpr int kDetSize = 160;
constexpr int kKptSize = 128;

// SIMD selection for A/B measurement. Auto = Neon when available, else Scalar.
enum class Variant { Auto, Scalar, Neon };

bool neon_available();

// 3x3 median with BORDER_REPLICATE (src/dst may alias).
void median_blur_3(const std::uint8_t *src, std::uint8_t *dst, int w, int h, Variant v = Variant::Auto);

// Reference (original insertion-style, at() based) median for tests.
void median_blur_3_reference(const std::uint8_t *src, std::uint8_t *dst, int w, int h);

struct ClaheBreakdown {
	double hist_ms = 0.0;   // tile histograms + clip/redistribute + LUT
	double interp_ms = 0.0; // bilinear tile interpolation to output
};

// Contrast-limited adaptive histogram equalization, uniform grid of
// tiles_x * tiles_y tiles, clipped at clip_limit * tile_area / 256 per bin,
// bilinear interpolation between tile LUTs (src/dst may alias).
// If breakdown != nullptr, per-stage wall times for this call are written.
void clahe(const std::uint8_t *src, std::uint8_t *dst, int w, int h, int tiles_x = 8, int tiles_y = 8,
           float clip_limit = 3.0f, Variant v = Variant::Auto, ClaheBreakdown *breakdown = nullptr);

// Reference float bilinear CLAHE (pre-optimization implementation) for tests.
void clahe_reference(const std::uint8_t *src, std::uint8_t *dst, int w, int h, int tiles_x = 8,
                     int tiles_y = 8, float clip_limit = 3.0f);

// Fit (sw, sh) into (dw, dh) preserving aspect ratio, center it, fill bars with 0.
// Fast integer path when scale is exactly 0.25 with integer top/left offsets
// (CV10 640x480 -> 160x160: 4:1 box average); otherwise falls back to float bilinear.
void blackbar(const std::uint8_t *src, int sw, int sh, std::uint8_t *dst, int dw, int dh,
              Variant v = Variant::Auto);
void blackbar_reference(const std::uint8_t *src, int sw, int sh, std::uint8_t *dst, int dw, int dh);

// Convert u8 -> float, standardize to mean 0.5 / std 0.25 (1/255 then rescale).
// Returns false if the input has zero standard deviation (dst untouched).
bool normalize_grayscale(const std::uint8_t *src, float *dst, int n, Variant v = Variant::Auto);
bool normalize_grayscale_reference(const std::uint8_t *src, float *dst, int n);

} // namespace mercury_bench
