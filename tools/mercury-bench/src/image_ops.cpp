#include "image_ops.hpp"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <vector>

namespace mercury_bench {

static inline std::uint8_t
median9(const std::uint8_t *p)
{
	std::uint8_t a[9] = {p[0], p[1], p[2], p[3], p[4], p[5], p[6], p[7], p[8]};
	// Insertion sort on 9 values, take the middle.
	for (int i = 1; i < 9; ++i) {
		std::uint8_t v = a[i];
		int j = i - 1;
		while (j >= 0 && a[j] > v) {
			a[j + 1] = a[j];
			--j;
		}
		a[j + 1] = v;
	}
	return a[4];
}

void
median_blur_3(const std::uint8_t *src, std::uint8_t *dst, int w, int h)
{
	std::vector<std::uint8_t> tmp(static_cast<std::size_t>(w) * h);
	auto at = [w, h](int x, int y) {
		x = x < 0 ? 0 : (x >= w ? w - 1 : x);
		y = y < 0 ? 0 : (y >= h ? h - 1 : y);
		return static_cast<std::size_t>(y) * w + x;
	};
	for (int y = 0; y < h; ++y) {
		for (int x = 0; x < w; ++x) {
			std::uint8_t p[9];
			for (int dy = -1; dy <= 1; ++dy) {
				for (int dx = -1; dx <= 1; ++dx) {
					p[(dy + 1) * 3 + (dx + 1)] = src[at(x + dx, y + dy)];
				}
			}
			tmp[static_cast<std::size_t>(y) * w + x] = median9(p);
		}
	}
	std::memcpy(dst, tmp.data(), tmp.size());
}

void
clahe(const std::uint8_t *src, std::uint8_t *dst, int w, int h, int tiles_x, int tiles_y, float clip_limit)
{
	const int tile_w = w / tiles_x;
	const int tile_h = h / tiles_y;
	const int tile_area = tile_w * tile_h;
	const int clip = std::max(1, static_cast<int>(std::lround(clip_limit * tile_area / 256.0f)));

	// LUT[tile_y][tile_x][256]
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
				int v = static_cast<int>(std::lround(sum * 255.0 / tile_area));
				lut[i] = static_cast<std::uint8_t>(std::clamp(v, 0, 255));
			}
		}
	}

	auto lut_at = [&](int tx, int ty, std::uint8_t v) {
		return luts[(static_cast<std::size_t>(ty) * tiles_x + tx) * 256 + v];
	};

	for (int y = 0; y < h; ++y) {
		// Pixel-center tile coordinate (tile centers at (tx+0.5)*tile_w).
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
			const std::uint8_t v = src[static_cast<std::size_t>(y) * w + x];
			const float top = lut_at(x0, y0, v) * (1.0f - wx) + lut_at(x1, y0, v) * wx;
			const float bot = lut_at(x0, y1, v) * (1.0f - wx) + lut_at(x1, y1, v) * wx;
			const float val = top * (1.0f - wy) + bot * wy;
			dst[static_cast<std::size_t>(y) * w + x] =
			    static_cast<std::uint8_t>(std::clamp(static_cast<int>(std::lround(val)), 0, 255));
		}
	}
}

void
blackbar(const std::uint8_t *src, int sw, int sh, std::uint8_t *dst, int dw, int dh)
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

bool
normalize_grayscale(const std::uint8_t *src, float *dst, int n)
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

} // namespace mercury_bench
