// Copyright 2026, Collabora, Ltd.
// SPDX-License-Identifier: BSL-1.0
/*!
 * @file
 * @brief No-OpenCV image front-end for the Mercury hand tracker.
 *
 * Ported from tools/mercury-bench (validated on device: ~1 ms for the whole
 * 640x480 front-end, ~20x faster than the legacy OpenCV path). Mirrors the
 * CV10 probe front-end: medianBlur(3) + CLAHE(3.0, 8x8), then Mercury's
 * blackbar scaling and normalizeGrayscaleImage (mean 0.5, std 0.25).
 *
 * @ingroup tracking
 */
#pragma once

#include <cstddef>
#include <cstdint>

namespace xrt::tracking::hand::mercury::imgops {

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
void clahe(const std::uint8_t *src,
           std::uint8_t *dst,
           int w,
           int h,
           int tiles_x = 8,
           int tiles_y = 8,
           float clip_limit = 3.0f,
           Variant v = Variant::Auto,
           ClaheBreakdown *breakdown = nullptr);

// Reference float bilinear CLAHE (pre-optimization implementation) for tests.
void clahe_reference(const std::uint8_t *src,
                     std::uint8_t *dst,
                     int w,
                     int h,
                     int tiles_x = 8,
                     int tiles_y = 8,
                     float clip_limit = 3.0f);

// Fit (sw, sh) into (dw, dh) preserving aspect ratio, center it, fill bars with 0.
// Fast integer path when scale is exactly 0.25 with integer top/left offsets
// (CV10 640x480 -> 160x160: 4:1 box average); otherwise falls back to float bilinear.
void blackbar(const std::uint8_t *src,
              int sw,
              int sh,
              std::uint8_t *dst,
              int dw,
              int dh,
              Variant v = Variant::Auto);
void blackbar_reference(const std::uint8_t *src, int sw, int sh, std::uint8_t *dst, int dw, int dh);

// Convert u8 -> float, standardize to mean 0.5 / std 0.25 (1/255 then rescale).
// Returns false if the input has zero standard deviation (dst untouched).
bool normalize_grayscale(const std::uint8_t *src, float *dst, int n, Variant v = Variant::Auto);
bool normalize_grayscale_reference(const std::uint8_t *src, float *dst, int n);

// 2D variant with row stride (for non-contiguous views), standardizes to mean 0.5 / std 0.25.
bool normalize_grayscale_2d(const std::uint8_t *src, int w, int h, std::size_t stride, float *dst);

/*
 * Camera-orientation aware detector input.
 *
 * Computes the same affine mapping as the old OpenCV blackbar():
 * dst = go * src, with orientation in {0, 90, 180, 270} degrees.
 */
struct Affine2x3 {
	float m00 = 1.0f, m01 = 0.0f, m02 = 0.0f;
	float m10 = 0.0f, m11 = 1.0f, m12 = 0.0f;
};

Affine2x3 blackbar_forward_affine(int sw, int sh, int orientation_deg, int dw, int dh);
Affine2x3 affine_inverse(const Affine2x3 &a);

// Bilinear warp following OpenCV warpAffine's coordinate convention (dst -> src via inv),
// constant 0 border; dst is tightly packed (dw*dh).
void warp_affine(const std::uint8_t *src,
                 int sw,
                 int sh,
                 std::size_t src_stride,
                 const Affine2x3 &inv,
                 std::uint8_t *dst,
                 int dw,
                 int dh);

/*
 * Full detection front-end for one camera view.
 *
 * src may be non-contiguous (src_stride). If enhance is true runs median3 + CLAHE.
 * Writes: binned_u8 (dw*dh), dst_f32 (dw*dh normalized floats) and
 * out_go_back = inverse of the src->binned mapping (maps binned pixel coords back
 * to source pixel coords, matching old Mercury blackbar's return value).
 * For orientation 0 this uses the exact 4:1 box-average path validated in
 * mercury_bench (when sw==4*dw && sh%4==0); other orientations use the affine
 * warp. Returns false if normalization failed (zero variance).
 */
bool prepare_detector_input(const std::uint8_t *src,
                            int sw,
                            int sh,
                            std::size_t src_stride,
                            int orientation_deg,
                            bool enhance,
                            std::uint8_t *binned_u8,
                            float *dst_f32,
                            int dw,
                            int dh,
                            Affine2x3 *out_go_back);

} // namespace xrt::tracking::hand::mercury::imgops
