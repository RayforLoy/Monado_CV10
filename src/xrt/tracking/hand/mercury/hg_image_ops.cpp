#include "hg_image_ops.hpp"

#include <memory>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <vector>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define MERBENCH_HAVE_NEON 1
#else
#define MERBENCH_HAVE_NEON 0
#endif

namespace xrt::tracking::hand::mercury::imgops {

namespace {

using Clock = std::chrono::steady_clock;

inline void
cs8(std::uint8_t &a, std::uint8_t &b)
{
	const std::uint8_t lo = a < b ? a : b;
	const std::uint8_t hi = a < b ? b : a;
	a = lo;
	b = hi;
}

// 21-comparator median-of-9 network (verified against sorted()[4] on host:
// exhaustive 3^9 + 200k random 256-valued vectors). Branchless min/max,
// lane-wise SIMD-friendly.
inline std::uint8_t
median9_network(std::uint8_t v[9])
{
	cs8(v[1], v[2]);
	cs8(v[4], v[5]);
	cs8(v[7], v[8]);
	cs8(v[0], v[1]);
	cs8(v[3], v[4]);
	cs8(v[6], v[7]);
	cs8(v[1], v[2]);
	cs8(v[4], v[5]);
	cs8(v[7], v[8]);
	cs8(v[0], v[3]);
	cs8(v[5], v[8]);
	cs8(v[4], v[7]);
	cs8(v[3], v[6]);
	cs8(v[1], v[4]);
	cs8(v[2], v[5]);
	cs8(v[4], v[7]);
	cs8(v[4], v[2]);
	cs8(v[6], v[4]);
	cs8(v[4], v[2]);
	return v[4];
}

// Build a (w+2)x(h+2) BORDER_REPLICATE padded copy into `pad`.
void
pad_replicate(const std::uint8_t *src, int w, int h, std::vector<std::uint8_t> &pad)
{
	const int pw = w + 2;
	pad.resize(static_cast<std::size_t>(pw) * (h + 2));
	for (int y = 0; y < h; ++y) {
		std::uint8_t *row = pad.data() + static_cast<std::size_t>(y + 1) * pw;
		const std::uint8_t *s = src + static_cast<std::size_t>(y) * w;
		row[0] = s[0];
		std::memcpy(row + 1, s, static_cast<std::size_t>(w));
		row[w + 1] = s[w - 1];
	}
	// Top and bottom rows replicate the first/last source row.
	std::memcpy(pad.data(), pad.data() + pw, static_cast<std::size_t>(pw));
	std::memcpy(pad.data() + static_cast<std::size_t>(h + 1) * pw,
	            pad.data() + static_cast<std::size_t>(h) * pw, static_cast<std::size_t>(pw));
}

void
median_blur_3_scalar_padded(const std::uint8_t *src, std::uint8_t *dst, int w, int h)
{
	thread_local std::vector<std::uint8_t> pad;
	pad_replicate(src, w, h, pad);
	const int pw = w + 2;
	for (int y = 0; y < h; ++y) {
		const std::uint8_t *r0 = pad.data() + static_cast<std::size_t>(y) * pw;
		const std::uint8_t *r1 = r0 + pw;
		const std::uint8_t *r2 = r1 + pw;
		std::uint8_t *out = dst + static_cast<std::size_t>(y) * w;
		for (int x = 0; x < w; ++x) {
			std::uint8_t v[9] = {r0[x],     r0[x + 1], r0[x + 2], r1[x],     r1[x + 1],
			                     r1[x + 2], r2[x],     r2[x + 1], r2[x + 2]};
			out[x] = median9_network(v);
		}
	}
}

#if MERBENCH_HAVE_NEON
inline void
csq8(uint8x16_t &a, uint8x16_t &b)
{
	const uint8x16_t lo = vminq_u8(a, b);
	const uint8x16_t hi = vmaxq_u8(a, b);
	a = lo;
	b = hi;
}

void
median_blur_3_neon(const std::uint8_t *src, std::uint8_t *dst, int w, int h)
{
	thread_local std::vector<std::uint8_t> pad;
	pad_replicate(src, w, h, pad);
	const int pw = w + 2;
	for (int y = 0; y < h; ++y) {
		const std::uint8_t *r0 = pad.data() + static_cast<std::size_t>(y) * pw;
		const std::uint8_t *r1 = r0 + pw;
		const std::uint8_t *r2 = r1 + pw;
		std::uint8_t *out = dst + static_cast<std::size_t>(y) * w;
		int x = 0;
		for (; x + 16 <= w; x += 16) {
			uint8x16_t p0 = vld1q_u8(r0 + x);
			uint8x16_t p1 = vld1q_u8(r0 + x + 1);
			uint8x16_t p2 = vld1q_u8(r0 + x + 2);
			uint8x16_t p3 = vld1q_u8(r1 + x);
			uint8x16_t p4 = vld1q_u8(r1 + x + 1);
			uint8x16_t p5 = vld1q_u8(r1 + x + 2);
			uint8x16_t p6 = vld1q_u8(r2 + x);
			uint8x16_t p7 = vld1q_u8(r2 + x + 1);
			uint8x16_t p8 = vld1q_u8(r2 + x + 2);
			// Same 21-comparator network, 16 pixels at a time.
			csq8(p1, p2);
			csq8(p4, p5);
			csq8(p7, p8);
			csq8(p0, p1);
			csq8(p3, p4);
			csq8(p6, p7);
			csq8(p1, p2);
			csq8(p4, p5);
			csq8(p7, p8);
			csq8(p0, p3);
			csq8(p5, p8);
			csq8(p4, p7);
			csq8(p3, p6);
			csq8(p1, p4);
			csq8(p2, p5);
			csq8(p4, p7);
			csq8(p4, p2);
			csq8(p6, p4);
			csq8(p4, p2);
			vst1q_u8(out + x, p4);
		}
		for (; x < w; ++x) {
			std::uint8_t v[9] = {r0[x],     r0[x + 1], r0[x + 2], r1[x],     r1[x + 1],
			                     r1[x + 2], r2[x],     r2[x + 1], r2[x + 2]};
			out[x] = median9_network(v);
		}
	}
}
#endif

// ---- CLAHE helpers ---------------------------------------------------------

constexpr int kGreyLevels = 256;

// 4-bank histogram per tile (breaks store-forwarding dependency chain) +
// clip/redistribute + 256-entry LUT. luts layout: [(ty * tiles_x + tx) * 256].
void
build_clahe_luts(const std::uint8_t *src, int w, int h, int tiles_x, int tiles_y, int clip,
                 std::uint8_t *luts)
{
	const int tile_w = w / tiles_x;
	const int tile_h = h / tiles_y;
	const int tile_area = tile_w * tile_h;
	for (int ty = 0; ty < tiles_y; ++ty) {
		for (int tx = 0; tx < tiles_x; ++tx) {
			int h0[kGreyLevels] = {};
			int h1[kGreyLevels] = {};
			int h2[kGreyLevels] = {};
			int h3[kGreyLevels] = {};
			const std::uint8_t *base =
			    src + static_cast<std::size_t>(ty * tile_h) * w + tx * tile_w;
			for (int y = 0; y < tile_h; ++y) {
				const std::uint8_t *row = base + static_cast<std::size_t>(y) * w;
				int x = 0;
				for (; x + 4 <= tile_w; x += 4) {
					++h0[row[x]];
					++h1[row[x + 1]];
					++h2[row[x + 2]];
					++h3[row[x + 3]];
				}
				for (; x < tile_w; ++x) {
					++h0[row[x]];
				}
			}
			for (int i = 0; i < kGreyLevels; ++i) {
				h0[i] += h1[i] + h2[i] + h3[i];
			}

			int excess = 0;
			for (int i = 0; i < kGreyLevels; ++i) {
				if (h0[i] > clip) {
					excess += h0[i] - clip;
					h0[i] = clip;
				}
			}
			const int batch = excess / kGreyLevels;
			const int residual = excess % kGreyLevels;
			for (int i = 0; i < kGreyLevels; ++i) {
				h0[i] += batch + (i < residual ? 1 : 0);
			}
			int sum = 0;
			std::uint8_t *lut = &luts[(static_cast<std::size_t>(ty) * tiles_x + tx) * kGreyLevels];
			for (int i = 0; i < kGreyLevels; ++i) {
				sum += h0[i];
				const int val = static_cast<int>(std::lround(sum * 255.0 / tile_area));
				lut[i] = static_cast<std::uint8_t>(std::clamp(val, 0, 255));
			}
		}
	}
}

struct ClaheWeights {
	std::vector<std::uint8_t> x0;
	std::vector<std::uint8_t> x1;
	std::vector<std::uint16_t> wxq; // 0..256 fixed point
};

void
build_clahe_weights(int w, int tiles_x, int tile_w, ClaheWeights &wt)
{
	wt.x0.resize(static_cast<std::size_t>(w));
	wt.x1.resize(static_cast<std::size_t>(w));
	wt.wxq.resize(static_cast<std::size_t>(w));
	for (int x = 0; x < w; ++x) {
		float fx = (static_cast<float>(x) + 0.5f) / static_cast<float>(tile_w) - 0.5f;
		fx = std::clamp(fx, 0.0f, static_cast<float>(tiles_x - 1));
		const int a = static_cast<int>(fx);
		const int b = std::min(a + 1, tiles_x - 1);
		const float f = fx - a;
		wt.x0[x] = static_cast<std::uint8_t>(a);
		wt.x1[x] = static_cast<std::uint8_t>(b);
		wt.wxq[x] = static_cast<std::uint16_t>(std::lround(f * 256.0f));
	}
}

inline void
compute_row_coords(int y, int tile_h, int tiles_y, int &y0, int &y1, std::uint16_t &wyq)
{
	float fy = (static_cast<float>(y) + 0.5f) / static_cast<float>(tile_h) - 0.5f;
	fy = std::clamp(fy, 0.0f, static_cast<float>(tiles_y - 1));
	y0 = static_cast<int>(fy);
	y1 = std::min(y0 + 1, tiles_y - 1);
	wyq = static_cast<std::uint16_t>(std::lround((fy - y0) * 256.0f));
}

// rowlut[tx][v] = vertical blend of tile LUT rows y0/y1 for this output row.
void
build_row_luts_scalar(const std::uint8_t *luts, int tiles_x, int y0, int y1, int wyq,
                      std::uint8_t *rowlut)
{
	const int inv = 256 - wyq;
	const std::uint8_t *A = luts + static_cast<std::size_t>(y0) * tiles_x * kGreyLevels;
	const std::uint8_t *B = luts + static_cast<std::size_t>(y1) * tiles_x * kGreyLevels;
	const int total = tiles_x * kGreyLevels;
	for (int i = 0; i < total; ++i) {
		rowlut[i] = static_cast<std::uint8_t>((A[i] * inv + B[i] * wyq + 128) >> 8);
	}
}

void
clahe_interp_scalar(const std::uint8_t *src, std::uint8_t *dst, int w, int h, int tiles_x, int tiles_y,
                    int tile_w, int tile_h, const std::uint8_t *luts, const ClaheWeights &wt)
{
	(void) tile_w;
	thread_local std::vector<std::uint8_t> rowlut;
	rowlut.resize(static_cast<std::size_t>(tiles_x) * kGreyLevels);
	for (int y = 0; y < h; ++y) {
		int y0, y1;
		std::uint16_t wyq;
		compute_row_coords(y, tile_h, tiles_y, y0, y1, wyq);
		build_row_luts_scalar(luts, tiles_x, y0, y1, wyq, rowlut.data());

		const std::uint8_t *srow = src + static_cast<std::size_t>(y) * w;
		std::uint8_t *drow = dst + static_cast<std::size_t>(y) * w;
		for (int x = 0; x < w; ++x) {
			const int v = srow[x];
			const int wx = wt.wxq[x];
			const int a = rowlut[wt.x0[x] * kGreyLevels + v];
			const int b = rowlut[wt.x1[x] * kGreyLevels + v];
			drow[x] = static_cast<std::uint8_t>((a * (256 - wx) + b * wx + 128) >> 8);
		}
	}
}

#if MERBENCH_HAVE_NEON
// 256-entry byte LUT gather (16 lanes) using four 64-byte TBL4 chunks.
inline uint8x16_t
gather256(const std::uint8_t *lut, uint8x16_t idx)
{
	const uint8x16x4_t t0 = vld1q_u8_x4(lut);
	const uint8x16x4_t t1 = vld1q_u8_x4(lut + 64);
	const uint8x16x4_t t2 = vld1q_u8_x4(lut + 128);
	const uint8x16x4_t t3 = vld1q_u8_x4(lut + 192);
	// AArch64 TBL returns 0 for indices >= 64, so rebase each chunk's index.
	const uint8x16_t r0 = vqtbl4q_u8(t0, idx);
	const uint8x16_t r1 = vqtbl4q_u8(t1, vsubq_u8(idx, vdupq_n_u8(64)));
	const uint8x16_t r2 = vqtbl4q_u8(t2, vsubq_u8(idx, vdupq_n_u8(128)));
	const uint8x16_t r3 = vqtbl4q_u8(t3, vsubq_u8(idx, vdupq_n_u8(192)));
	const uint8x16_t c = vshrq_n_u8(idx, 6);
	const uint8x16_t b0 = vceqq_u8(vandq_u8(c, vdupq_n_u8(1)), vdupq_n_u8(0));
	const uint8x16_t b1 = vceqq_u8(vandq_u8(c, vdupq_n_u8(2)), vdupq_n_u8(0));
	return vbslq_u8(b1, vbslq_u8(b0, r0, r1), vbslq_u8(b0, r2, r3));
}

uint8x16_t
row_lut_blend_neon(const std::uint8_t *A, const std::uint8_t *B, uint16x8_t inv, uint16x8_t wy,
                   int byte_off)
{
	const uint8x16_t av = vld1q_u8(A + byte_off);
	const uint8x16_t bv = vld1q_u8(B + byte_off);
	const uint16x8_t alo = vmovl_u8(vget_low_u8(av));
	const uint16x8_t ahi = vmovl_high_u8(av);
	const uint16x8_t blo = vmovl_u8(vget_low_u8(bv));
	const uint16x8_t bhi = vmovl_high_u8(bv);
	const uint16x8_t rnd = vdupq_n_u16(128);
	uint16x8_t lo = vshrq_n_u16(
	    vaddq_u16(vaddq_u16(vmulq_u16(alo, inv), vmulq_u16(blo, wy)), rnd), 8);
	uint16x8_t hi = vshrq_n_u16(
	    vaddq_u16(vaddq_u16(vmulq_u16(ahi, inv), vmulq_u16(bhi, wy)), rnd), 8);
	return vcombine_u8(vmovn_u16(lo), vmovn_u16(hi));
}

void
build_row_luts_neon(const std::uint8_t *luts, int tiles_x, int y0, int y1, int wyq,
                    std::uint8_t *rowlut)
{
	const uint16x8_t inv = vdupq_n_u16(static_cast<std::uint16_t>(256 - wyq));
	const uint16x8_t wy = vdupq_n_u16(static_cast<std::uint16_t>(wyq));
	const std::uint8_t *A = luts + static_cast<std::size_t>(y0) * tiles_x * kGreyLevels;
	const std::uint8_t *B = luts + static_cast<std::size_t>(y1) * tiles_x * kGreyLevels;
	const int total = tiles_x * kGreyLevels;
	for (int i = 0; i < total; i += 16) {
		vst1q_u8(rowlut + i, row_lut_blend_neon(A, B, inv, wy, i));
	}
}

void
clahe_interp_neon(const std::uint8_t *src, std::uint8_t *dst, int w, int h, int tiles_x, int tiles_y,
                  int tile_w, int tile_h, const std::uint8_t *luts, const ClaheWeights &wt)
{
	thread_local std::vector<std::uint8_t> rowlut;
	rowlut.resize(static_cast<std::size_t>(tiles_x) * kGreyLevels);
	const int tiles_x_eff = tiles_x;
	// With 8 tiles on 640 px: tile_w=80, transitions at 40+80k; starting vector
	// blocks at off=8 aligns every transition to a 16-px block boundary, so
	// x0/x1 are constant within each block (wx still varies per lane).
	const int off = (tile_w % 16 == 0 && w % 16 == 0) ? ((tile_w / 2) % 16) : -1;
	const bool can_vec = off >= 0;

	for (int y = 0; y < h; ++y) {
		int y0, y1;
		std::uint16_t wyq;
		compute_row_coords(y, tile_h, tiles_y, y0, y1, wyq);
		build_row_luts_neon(luts, tiles_x, y0, y1, wyq, rowlut.data());

		const std::uint8_t *srow = src + static_cast<std::size_t>(y) * w;
		std::uint8_t *drow = dst + static_cast<std::size_t>(y) * w;
		int x = 0;
		if (can_vec) {
			for (; x < off; ++x) {
				const int v = srow[x];
				const int wx = wt.wxq[x];
				const int a = rowlut[wt.x0[x] * kGreyLevels + v];
				const int b = rowlut[wt.x1[x] * kGreyLevels + v];
				drow[x] = static_cast<std::uint8_t>((a * (256 - wx) + b * wx + 128) >> 8);
			}
			for (; x + 16 <= w - off; x += 16) {
				const uint8x16_t idx = vld1q_u8(srow + x);
				const uint8_t *R0 = rowlut.data() + wt.x0[x] * kGreyLevels;
				const uint8_t *R1 = rowlut.data() + wt.x1[x] * kGreyLevels;
				const uint8x16_t g0 = gather256(R0, idx);
				const uint8x16_t g1 = gather256(R1, idx);
				const uint16x8_t wxlo = vld1q_u16(&wt.wxq[x]);
				const uint16x8_t wxhi = vld1q_u16(&wt.wxq[x + 8]);
				const uint16x8_t iwxlo = vsubq_u16(vdupq_n_u16(256), wxlo);
				const uint16x8_t iwxhi = vsubq_u16(vdupq_n_u16(256), wxhi);
				const uint16x8_t rnd = vdupq_n_u16(128);
				const uint16x8_t g0lo = vmovl_u8(vget_low_u8(g0));
				const uint16x8_t g0hi = vmovl_high_u8(g0);
				const uint16x8_t g1lo = vmovl_u8(vget_low_u8(g1));
				const uint16x8_t g1hi = vmovl_high_u8(g1);
				const uint16x8_t olo = vshrq_n_u16(
				    vaddq_u16(vaddq_u16(vmulq_u16(g0lo, iwxlo), vmulq_u16(g1lo, wxlo)), rnd), 8);
				const uint16x8_t ohi = vshrq_n_u16(
				    vaddq_u16(vaddq_u16(vmulq_u16(g0hi, iwxhi), vmulq_u16(g1hi, wxhi)), rnd), 8);
				vst1q_u8(drow + x, vcombine_u8(vmovn_u16(olo), vmovn_u16(ohi)));
			}
		}
		for (; x < w; ++x) {
			const int v = srow[x];
			const int wx = wt.wxq[x];
			const int a = rowlut[wt.x0[x] * kGreyLevels + v];
			const int b = rowlut[wt.x1[x] * kGreyLevels + v];
			drow[x] = static_cast<std::uint8_t>((a * (256 - wx) + b * wx + 128) >> 8);
		}
		(void) tiles_x_eff;
	}
}
#endif

} // namespace

bool
neon_available()
{
#if MERBENCH_HAVE_NEON
	return true;
#else
	return false;
#endif
}

void
median_blur_3(const std::uint8_t *src, std::uint8_t *dst, int w, int h, Variant v)
{
#if MERBENCH_HAVE_NEON
	if (v == Variant::Auto || v == Variant::Neon) {
		median_blur_3_neon(src, dst, w, h);
		return;
	}
#endif
	(void) v;
	median_blur_3_scalar_padded(src, dst, w, h);
}

void
median_blur_3_reference(const std::uint8_t *src, std::uint8_t *dst, int w, int h)
{
	auto at = [w, h, src](int x, int y) {
		x = x < 0 ? 0 : (x >= w ? w - 1 : x);
		y = y < 0 ? 0 : (y >= h ? h - 1 : y);
		return src[static_cast<std::size_t>(y) * w + x];
	};
	for (int y = 0; y < h; ++y) {
		for (int x = 0; x < w; ++x) {
			std::uint8_t p[9];
			for (int dy = -1; dy <= 1; ++dy) {
				for (int dx = -1; dx <= 1; ++dx) {
					p[(dy + 1) * 3 + (dx + 1)] = at(x + dx, y + dy);
				}
			}
			std::uint8_t a[9] = {p[0], p[1], p[2], p[3], p[4], p[5], p[6], p[7], p[8]};
			for (int i = 1; i < 9; ++i) {
				std::uint8_t val = a[i];
				int j = i - 1;
				while (j >= 0 && a[j] > val) {
					a[j + 1] = a[j];
					--j;
				}
				a[j + 1] = val;
			}
			dst[static_cast<std::size_t>(y) * w + x] = a[4];
		}
	}
}

void
clahe_reference(const std::uint8_t *src, std::uint8_t *dst, int w, int h, int tiles_x, int tiles_y,
                float clip_limit)
{
	const int tile_w = w / tiles_x;
	const int tile_h = h / tiles_y;
	const int tile_area = tile_w * tile_h;
	const int clip = std::max(1, static_cast<int>(std::lround(clip_limit * tile_area / 256.0f)));

	std::vector<std::uint8_t> luts(static_cast<std::size_t>(tiles_x) * tiles_y * 256);
	for (int ty = 0; ty < tiles_y; ++ty) {
		for (int tx = 0; tx < tiles_x; ++tx) {
			int hist[256] = {};
			for (int y = 0; y < tile_h; ++y) {
				const std::uint8_t *row =
				    src + static_cast<std::size_t>(ty * tile_h + y) * w + tx * tile_w;
				for (int x = 0; x < tile_w; ++x) {
					++hist[row[x]];
				}
			}
			int excess = 0;
			for (int i = 0; i < 256; ++i) {
				if (hist[i] > clip) {
					excess += hist[i] - clip;
					hist[i] = clip;
				}
			}
			const int batch = excess / 256;
			const int residual = excess % 256;
			for (int i = 0; i < 256; ++i) {
				hist[i] += batch + (i < residual ? 1 : 0);
			}
			int sum = 0;
			std::uint8_t *lut = &luts[(static_cast<std::size_t>(ty) * tiles_x + tx) * 256];
			for (int i = 0; i < 256; ++i) {
				sum += hist[i];
				const int val = static_cast<int>(std::lround(sum * 255.0 / tile_area));
				lut[i] = static_cast<std::uint8_t>(std::clamp(val, 0, 255));
			}
		}
	}

	auto lut_at = [&](int tx, int ty, std::uint8_t val) {
		return luts[(static_cast<std::size_t>(ty) * tiles_x + tx) * 256 + val];
	};

	for (int y = 0; y < h; ++y) {
		float fy = (static_cast<float>(y) + 0.5f) / static_cast<float>(tile_h) - 0.5f;
		fy = std::clamp(fy, 0.0f, static_cast<float>(tiles_y - 1));
		const int y0 = static_cast<int>(fy);
		const int y1 = std::min(y0 + 1, tiles_y - 1);
		const float wy = fy - y0;
		for (int x = 0; x < w; ++x) {
			float fx = (static_cast<float>(x) + 0.5f) / static_cast<float>(tile_w) - 0.5f;
			fx = std::clamp(fx, 0.0f, static_cast<float>(tiles_x - 1));
			const int x0 = static_cast<int>(fx);
			const int x1 = std::min(x0 + 1, tiles_x - 1);
			const float wx = fx - x0;
			const std::uint8_t val = src[static_cast<std::size_t>(y) * w + x];
			const float top = lut_at(x0, y0, val) * (1.0f - wx) + lut_at(x1, y0, val) * wx;
			const float bot = lut_at(x0, y1, val) * (1.0f - wx) + lut_at(x1, y1, val) * wx;
			const float out = top * (1.0f - wy) + bot * wy;
			dst[static_cast<std::size_t>(y) * w + x] =
			    static_cast<std::uint8_t>(std::clamp(static_cast<int>(std::lround(out)), 0, 255));
		}
	}
}

void
clahe(const std::uint8_t *src, std::uint8_t *dst, int w, int h, int tiles_x, int tiles_y, float clip_limit,
      Variant v, ClaheBreakdown *breakdown)
{
	const int tile_w = w / tiles_x;
	const int tile_h = h / tiles_y;
	const int tile_area = tile_w * tile_h;
	const int clip = std::max(1, static_cast<int>(std::lround(clip_limit * tile_area / 256.0f)));

	const auto t0 = Clock::now();
	thread_local std::vector<std::uint8_t> luts;
	luts.resize(static_cast<std::size_t>(tiles_x) * tiles_y * kGreyLevels);
	build_clahe_luts(src, w, h, tiles_x, tiles_y, clip, luts.data());
	ClaheWeights wt;
	build_clahe_weights(w, tiles_x, tile_w, wt);
	const auto t1 = Clock::now();

	bool use_neon = false;
#if MERBENCH_HAVE_NEON
	use_neon = (v == Variant::Auto || v == Variant::Neon);
#endif
	(void) v;
	if (use_neon) {
#if MERBENCH_HAVE_NEON
		clahe_interp_neon(src, dst, w, h, tiles_x, tiles_y, tile_w, tile_h, luts.data(), wt);
#endif
	} else {
		clahe_interp_scalar(src, dst, w, h, tiles_x, tiles_y, tile_w, tile_h, luts.data(), wt);
	}
	const auto t2 = Clock::now();
	if (breakdown != nullptr) {
		breakdown->hist_ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
		breakdown->interp_ms = std::chrono::duration<double, std::milli>(t2 - t1).count();
	}
}

void
blackbar_reference(const std::uint8_t *src, int sw, int sh, std::uint8_t *dst, int dw, int dh)
{
	const float scale = std::min(static_cast<float>(dw) / sw, static_cast<float>(dh) / sh);
	const float inside_w = sw * scale;
	const float inside_h = sh * scale;
	const float tx = (dw - inside_w) * 0.5f;
	const float ty = (dh - inside_h) * 0.5f;
	std::memset(dst, 0, static_cast<std::size_t>(dw) * dh);
	for (int oy = 0; oy < dh; ++oy) {
		const float sy = (oy + 0.5f - ty) / scale - 0.5f;
		if (sy < 0.0f || sy > sh - 1.0f) {
			continue;
		}
		const int y0 = static_cast<int>(sy);
		const int y1 = std::min(y0 + 1, sh - 1);
		const float wy = sy - y0;
		for (int ox = 0; ox < dw; ++ox) {
			const float sx = (ox + 0.5f - tx) / scale - 0.5f;
			if (sx < 0.0f || sx > sw - 1.0f) {
				continue;
			}
			const int x0 = static_cast<int>(sx);
			const int x1 = std::min(x0 + 1, sw - 1);
			const float wx = sx - x0;
			const float top =
			    src[static_cast<std::size_t>(y0) * sw + x0] * (1.0f - wx) +
			    src[static_cast<std::size_t>(y0) * sw + x1] * wx;
			const float bot =
			    src[static_cast<std::size_t>(y1) * sw + x0] * (1.0f - wx) +
			    src[static_cast<std::size_t>(y1) * sw + x1] * wx;
			const float v = top * (1.0f - wy) + bot * wy;
			dst[static_cast<std::size_t>(oy) * dw + ox] =
			    static_cast<std::uint8_t>(std::clamp(static_cast<int>(std::lround(v)), 0, 255));
		}
	}
}

// Exact 4:1 box-average ("scale == 0.25"): bilinear weights are all 0.5 and
// sampling points are x0 = 4*ox+1, y0 = 4*oy+1 (relative to the image top),
// so out = (a+b+c+d+2) >> 2. Bit-exact with blackbar_reference on this layout.
static void
blackbar_quarter_scalar(const std::uint8_t *src, int sw, std::uint8_t *dst, int dw, int ty, int rows)
{
	for (int oy = 0; oy < rows; ++oy) {
		const std::uint8_t *r0 = src + static_cast<std::size_t>(4 * oy + 1) * sw;
		const std::uint8_t *r1 = r0 + sw;
		std::uint8_t *d = dst + static_cast<std::size_t>(ty + oy) * dw;
		for (int ox = 0; ox < dw; ++ox) {
			const int x = 4 * ox + 1;
			d[ox] = static_cast<std::uint8_t>((r0[x] + r0[x + 1] + r1[x] + r1[x + 1] + 2) >> 2);
		}
	}
}

#if MERBENCH_HAVE_NEON
static inline uint8x8_t
quarter_avg8(uint8x8_t a, uint8x8_t b, uint8x8_t c, uint8x8_t d)
{
	uint16x8_t s = vaddq_u16(vaddl_u8(a, b), vaddl_u8(c, d));
	s = vshrq_n_u16(vaddq_u16(s, vdupq_n_u16(2)), 2);
	return vmovn_u16(s);
}

static void
blackbar_quarter_neon(const std::uint8_t *src, int sw, std::uint8_t *dst, int dw, int ty, int rows)
{
	for (int oy = 0; oy < rows; ++oy) {
		const std::uint8_t *r0 = src + static_cast<std::size_t>(4 * oy + 1) * sw;
		const std::uint8_t *r1 = r0 + sw;
		std::uint8_t *d = dst + static_cast<std::size_t>(ty + oy) * dw;
		int ox = 0;
		for (; ox + 16 <= dw; ox += 16) {
			const uint8x16x4_t a0 = vld4q_u8(r0 + 4 * ox);
			const uint8x16x4_t a1 = vld4q_u8(r1 + 4 * ox);
			const uint8x8_t lo = quarter_avg8(vget_low_u8(a0.val[1]), vget_low_u8(a0.val[2]),
			                                 vget_low_u8(a1.val[1]), vget_low_u8(a1.val[2]));
			const uint8x8_t hi = quarter_avg8(vget_high_u8(a0.val[1]), vget_high_u8(a0.val[2]),
			                                  vget_high_u8(a1.val[1]), vget_high_u8(a1.val[2]));
			vst1q_u8(d + ox, vcombine_u8(lo, hi));
		}
		for (; ox < dw; ++ox) {
			const int x = 4 * ox + 1;
			d[ox] = static_cast<std::uint8_t>((r0[x] + r0[x + 1] + r1[x] + r1[x + 1] + 2) >> 2);
		}
	}
}

static void
normalize_stats_neon(const std::uint8_t *src, int n, std::uint64_t &sum, std::uint64_t &sumsq)
{
	sum = 0;
	sumsq = 0;
	int base = 0;
	while (base < n) {
		const int end = std::min(n, base + 8192);
		uint32x4_t s0 = vdupq_n_u32(0), s1 = vdupq_n_u32(0);
		uint32x4_t q0 = vdupq_n_u32(0), q1 = vdupq_n_u32(0);
		int i = base;
		for (; i + 8 <= end; i += 8) {
			const uint16x8_t w = vmovl_u8(vld1_u8(src + i));
			const uint16x4_t wl = vget_low_u16(w);
			const uint16x4_t wh = vget_high_u16(w);
			s0 = vaddw_u16(s0, wl);
			s1 = vaddw_u16(s1, wh);
			q0 = vaddq_u32(q0, vmull_u16(wl, wl));
			q1 = vaddq_u32(q1, vmull_u16(wh, wh));
		}
		sum += static_cast<std::uint64_t>(vaddvq_u32(vaddq_u32(s0, s1)));
		sumsq += static_cast<std::uint64_t>(vaddvq_u32(vaddq_u32(q0, q1)));
		for (; i < end; ++i) {
			const unsigned v = src[i];
			sum += v;
			sumsq += v * v;
		}
		base = end;
	}
}

static void
normalize_apply_neon(const std::uint8_t *src, float *dst, int n, float scale, float shift)
{
	const float32x4_t vs = vdupq_n_f32(scale);
	const float32x4_t vo = vdupq_n_f32(shift);
	int i = 0;
	for (; i + 16 <= n; i += 16) {
		const uint8x16_t v = vld1q_u8(src + i);
		const uint16x8_t lo = vmovl_u8(vget_low_u8(v));
		const uint16x8_t hi = vmovl_high_u8(v);
		const uint32x4_t l0 = vmovl_u16(vget_low_u16(lo));
		const uint32x4_t l1 = vmovl_high_u16(lo);
		const uint32x4_t h0 = vmovl_u16(vget_low_u16(hi));
		const uint32x4_t h1 = vmovl_high_u16(hi);
		vst1q_f32(dst + i, vfmaq_f32(vo, vcvtq_f32_u32(l0), vs));
		vst1q_f32(dst + i + 4, vfmaq_f32(vo, vcvtq_f32_u32(l1), vs));
		vst1q_f32(dst + i + 8, vfmaq_f32(vo, vcvtq_f32_u32(h0), vs));
		vst1q_f32(dst + i + 12, vfmaq_f32(vo, vcvtq_f32_u32(h1), vs));
	}
	for (; i < n; ++i) {
		dst[i] = static_cast<float>(src[i]) * scale + shift;
	}
}
#endif

void
blackbar(const std::uint8_t *src, int sw, int sh, std::uint8_t *dst, int dw, int dh, Variant v)
{
	// Fast integer 4:1 box-average path: scale exactly 0.25, no left offset,
	// even top bar (CV10 640x480 -> 160x160: ty=20, rows=120).
	if (sw == 4 * dw && sh % 4 == 0 && sh / 4 <= dh) {
		const int rows = sh / 4;
		const int bar = dh - rows;
		if (bar % 2 == 0) {
			const int ty = bar / 2;
			std::memset(dst, 0, static_cast<std::size_t>(dw) * dh);
			bool use_neon = false;
#if MERBENCH_HAVE_NEON
			use_neon = (v == Variant::Auto || v == Variant::Neon);
#endif
			(void) v;
			if (use_neon) {
#if MERBENCH_HAVE_NEON
				blackbar_quarter_neon(src, sw, dst, dw, ty, rows);
#endif
			} else {
				blackbar_quarter_scalar(src, sw, dst, dw, ty, rows);
			}
			return;
		}
	}
	blackbar_reference(src, sw, sh, dst, dw, dh);
}

bool
normalize_grayscale_reference(const std::uint8_t *src, float *dst, int n)
{
	double sum = 0.0;
	double sum_sq = 0.0;
	for (int i = 0; i < n; ++i) {
		const double v = src[i] / 255.0;
		sum += v;
		sum_sq += v * v;
	}
	const double mean = sum / n;
	double var = sum_sq / n - mean * mean;
	if (var <= 0.0) {
		return false;
	}
	const double stddev = std::sqrt(var);
	const float gain = static_cast<float>(0.25 / stddev);
	const float shift = static_cast<float>(0.5 - (mean * 0.25 / stddev));
	for (int i = 0; i < n; ++i) {
		dst[i] = static_cast<float>(src[i] / 255.0) * gain + shift;
	}
	return true;
}

bool
normalize_grayscale(const std::uint8_t *src, float *dst, int n, Variant v)
{
	if (n <= 0) {
		return false;
	}
	std::uint64_t sum = 0;
	std::uint64_t sumsq = 0;
	bool use_neon = false;
#if MERBENCH_HAVE_NEON
	use_neon = (v == Variant::Auto || v == Variant::Neon);
#endif
	(void) v;
	if (use_neon) {
#if MERBENCH_HAVE_NEON
		normalize_stats_neon(src, n, sum, sumsq);
#endif
	} else {
		for (int i = 0; i < n; ++i) {
			const unsigned x = src[i];
			sum += x;
			sumsq += x * x;
		}
	}
	const double mean = static_cast<double>(sum) / 255.0 / n;
	const double var = static_cast<double>(sumsq) / (255.0 * 255.0) / n - mean * mean;
	if (var <= 0.0) {
		return false;
	}
	const double stddev = std::sqrt(var);
	const float gain = static_cast<float>(0.25 / stddev);
	const float shift = static_cast<float>(0.5 - mean * 0.25 / stddev);
	const float scale = gain * static_cast<float>(1.0 / 255.0);
	if (use_neon) {
#if MERBENCH_HAVE_NEON
		normalize_apply_neon(src, dst, n, scale, shift);
#endif
	} else {
		for (int i = 0; i < n; ++i) {
			dst[i] = static_cast<float>(src[i]) * scale + shift;
		}
	}
	return true;
}

bool
normalize_grayscale_2d(const std::uint8_t *src, int w, int h, std::size_t stride, float *dst)
{
	if (src == nullptr || dst == nullptr || w <= 0 || h <= 0) {
		return false;
	}
	double sum = 0.0;
	double sum_sq = 0.0;
	for (int y = 0; y < h; y++) {
		const std::uint8_t *row = src + static_cast<std::size_t>(y) * stride;
		for (int x = 0; x < w; x++) {
			const double v = row[x] / 255.0;
			sum += v;
			sum_sq += v * v;
		}
	}
	const double n = static_cast<double>(w) * h;
	const double mean = sum / n;
	const double var = sum_sq / n - mean * mean;
	if (var <= 0.0) {
		return false;
	}
	const double stddev = std::sqrt(var);
	const float gain = static_cast<float>(0.25 / stddev);
	const float shift = static_cast<float>(0.5 - mean * 0.25 / stddev);
	for (int y = 0; y < h; y++) {
		const std::uint8_t *row = src + static_cast<std::size_t>(y) * stride;
		float *drow = dst + static_cast<std::size_t>(y) * w;
		for (int x = 0; x < w; x++) {
			drow[x] = static_cast<float>(row[x] / 255.0) * gain + shift;
		}
	}
	return true;
}

Affine2x3
affine_inverse(const Affine2x3 &a)
{
	const float det = a.m00 * a.m11 - a.m01 * a.m10;
	Affine2x3 inv;
	const float idet = std::fabs(det) > 1e-12f ? 1.0f / det : 0.0f;
	inv.m00 = a.m11 * idet;
	inv.m01 = -a.m01 * idet;
	inv.m02 = -(inv.m00 * a.m02 + inv.m01 * a.m12);
	inv.m10 = -a.m10 * idet;
	inv.m11 = a.m00 * idet;
	inv.m12 = -(inv.m10 * a.m02 + inv.m11 * a.m12);
	return inv;
}

static Affine2x3
blackbar_go(int sw, int sh, int orientation_deg, int dw, int dh)
{
	// Same forward affine as the legacy OpenCV blackbar() in hg_model.cpp.
	const bool swapped = orientation_deg == 90 || orientation_deg == 270;
	const float in_w = static_cast<float>(swapped ? sh : sw);
	const float in_h = static_cast<float>(swapped ? sw : sh);
	const float scale = std::min(static_cast<float>(dw) / in_w, static_cast<float>(dh) / in_h);
	const float width_inside = (swapped ? static_cast<float>(sh) : static_cast<float>(sw)) * scale;
	const float height_inside = (swapped ? static_cast<float>(sw) : static_cast<float>(sh)) * scale;
	const float tx = (static_cast<float>(dw) - width_inside) * 0.5f;
	const float ty = (static_cast<float>(dh) - height_inside) * 0.5f;

	Affine2x3 go;
	switch (orientation_deg) {
	case 90:
		go.m00 = 0.0f;
		go.m01 = scale;
		go.m02 = tx;
		go.m10 = -scale;
		go.m11 = 0.0f;
		go.m12 = ty + static_cast<float>(dh) - 1.0f;
		break;
	case 180:
		go.m00 = -scale;
		go.m01 = 0.0f;
		go.m02 = tx + static_cast<float>(dw) - 1.0f;
		go.m10 = 0.0f;
		go.m11 = -scale;
		go.m12 = -ty + static_cast<float>(dh) - 1.0f;
		break;
	case 270:
		go.m00 = 0.0f;
		go.m01 = -scale;
		go.m02 = -tx + static_cast<float>(dw) - 1.0f;
		go.m10 = scale;
		go.m11 = 0.0f;
		go.m12 = ty;
		break;
	default:
		go.m00 = scale;
		go.m01 = 0.0f;
		go.m02 = tx;
		go.m10 = 0.0f;
		go.m11 = scale;
		go.m12 = ty;
		break;
	}
	return go;
}

Affine2x3
blackbar_forward_affine(int sw, int sh, int orientation_deg, int dw, int dh)
{
	return blackbar_go(sw, sh, orientation_deg, dw, dh);
}

void
warp_affine(const std::uint8_t *src,
            int sw,
            int sh,
            std::size_t src_stride,
            const Affine2x3 &inv,
            std::uint8_t *dst,
            int dw,
            int dh)
{
	std::memset(dst, 0, static_cast<std::size_t>(dw) * dh);
	for (int y = 0; y < dh; y++) {
		for (int x = 0; x < dw; x++) {
			const float sx = inv.m00 * static_cast<float>(x) + inv.m01 * static_cast<float>(y) + inv.m02;
			const float sy = inv.m10 * static_cast<float>(x) + inv.m11 * static_cast<float>(y) + inv.m12;
			if (sx < -1.0f || sx > static_cast<float>(sw) || sy < -1.0f || sy > static_cast<float>(sh)) {
				continue;
			}
			const int x0 = static_cast<int>(std::floor(sx));
			const int y0 = static_cast<int>(std::floor(sy));
			const float fx = sx - static_cast<float>(x0);
			const float fy = sy - static_cast<float>(y0);
			auto sample = [&](int ix, int iy) -> float {
				if (ix < 0 || ix >= sw || iy < 0 || iy >= sh) {
					return 0.0f;
				}
				return static_cast<float>(src[static_cast<std::size_t>(iy) * src_stride + ix]);
			};
			const float top = sample(x0, y0) * (1.0f - fx) + sample(x0 + 1, y0) * fx;
			const float bot = sample(x0, y0 + 1) * (1.0f - fx) + sample(x0 + 1, y0 + 1) * fx;
			const float v = top * (1.0f - fy) + bot * fy;
			dst[static_cast<std::size_t>(y) * dw + x] =
			    static_cast<std::uint8_t>(std::clamp(static_cast<int>(std::lround(v)), 0, 255));
		}
	}
}

bool
prepare_detector_input(const std::uint8_t *src,
                       int sw,
                       int sh,
                       std::size_t src_stride,
                       int orientation_deg,
                       bool enhance,
                       std::uint8_t *binned_u8,
                       float *dst_f32,
                       int dw,
                       int dh,
                       Affine2x3 *out_go_back)
{
	if (src == nullptr || binned_u8 == nullptr || dst_f32 == nullptr || sw <= 0 || sh <= 0) {
		return false;
	}
	thread_local std::vector<std::uint8_t> contig;
	thread_local std::vector<std::uint8_t> blur;
	thread_local std::vector<std::uint8_t> enh;

	const std::size_t pixels = static_cast<std::size_t>(sw) * sh;
	const std::uint8_t *work = src;
	if (src_stride != static_cast<std::size_t>(sw)) {
		contig.resize(pixels);
		for (int y = 0; y < sh; y++) {
			std::memcpy(contig.data() + static_cast<std::size_t>(y) * sw,
			            src + static_cast<std::size_t>(y) * src_stride, static_cast<std::size_t>(sw));
		}
		work = contig.data();
	}
	if (enhance) {
		blur.resize(pixels);
		enh.resize(pixels);
		median_blur_3(work, blur.data(), sw, sh);
		clahe(blur.data(), enh.data(), sw, sh, 8, 8, 3.0f);
		work = enh.data();
	}

	if (orientation_deg == 0) {
		// Validated bench path: exact 4:1 box average (or bilinear fallback).
		blackbar(work, sw, sh, binned_u8, dw, dh);
		// go_back matching blackbar's half-pixel mapping: sx = x/scale + (0.5-tx)/scale - 0.5.
		const float scale = std::min(static_cast<float>(dw) / sw, static_cast<float>(dh) / sh);
		const float width_inside = static_cast<float>(sw) * scale;
		const float height_inside = static_cast<float>(sh) * scale;
		const float tx = (static_cast<float>(dw) - width_inside) * 0.5f;
		const float ty = (static_cast<float>(dh) - height_inside) * 0.5f;
		Affine2x3 gb;
		gb.m00 = 1.0f / scale;
		gb.m01 = 0.0f;
		gb.m02 = (0.5f - tx) / scale - 0.5f;
		gb.m10 = 0.0f;
		gb.m11 = 1.0f / scale;
		gb.m12 = (0.5f - ty) / scale - 0.5f;
		if (out_go_back != nullptr) {
			*out_go_back = gb;
		}
	} else {
		const Affine2x3 go = blackbar_go(sw, sh, orientation_deg, dw, dh);
		const Affine2x3 inv = affine_inverse(go);
		warp_affine(work, sw, sh, static_cast<std::size_t>(sw), inv, binned_u8, dw, dh);
		if (out_go_back != nullptr) {
			*out_go_back = inv;
		}
	}
	return normalize_grayscale(binned_u8, dst_f32, dw * dh);
}

} // namespace xrt::tracking::hand::mercury::imgops
