// Copyright 2026, Collabora, Ltd.
// SPDX-License-Identifier: BSL-1.0
/*!
 * @file
 * @brief Minimal OpenCV compatibility layer for the Mercury hand tracker.
 *
 * When XRT_HAVE_OPENCV is defined (desktop builds) this simply includes OpenCV.
 * On Android (no OpenCV headers) it provides the tiny cv:: subset Mercury uses
 * for debug drawing and raw image views. The actual image pre-processing
 * (median3 + CLAHE + blackbar + normalize) lives in hg_image_ops and needs no
 * OpenCV; drawing helpers are no-ops in the compatibility build.
 *
 * @ingroup tracking
 */
#pragma once

#include "xrt/xrt_config_have.h"

#ifdef XRT_HAVE_OPENCV
#include <opencv2/opencv.hpp>
#else
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <initializer_list>
#include <memory>
#include <string>
#include <vector>

static constexpr int CV_8U = 0;
static constexpr int CV_8UC1 = 0;
static constexpr int CV_8UC3 = 16;
static constexpr int CV_32F = 5;
static constexpr int CV_32FC1 = 5;
static constexpr int CV_64F = 6;
static constexpr int FILLED = -1;
static constexpr int COLOR_GRAY2BGR = 8;
static constexpr int FONT_HERSHEY_SIMPLEX = 0;

namespace cv {

static constexpr int FILLED = ::FILLED;
static constexpr int COLOR_GRAY2BGR = ::COLOR_GRAY2BGR;
static constexpr int FONT_HERSHEY_SIMPLEX = ::FONT_HERSHEY_SIMPLEX;

inline int
compat_elem_size(int type)
{
	switch (type & 0xff) {
	case CV_8UC1: return 1;
	case CV_8UC3: return 3;
	case CV_32FC1: return 4;
	default: return 1;
	}
}

inline int
compat_channels(int type)
{
	return (type >> 3) + 1;
}

struct Size
{
	int width = 0;
	int height = 0;
	Size() = default;
	Size(int w, int h) : width(w), height(h) {}
};

struct Point
{
	int x = 0;
	int y = 0;
	Point() = default;
	Point(int x_, int y_) : x(x_), y(y_) {}
	Point operator+(const Point &o) const { return Point(x + o.x, y + o.y); }
	Point operator-(const Point &o) const { return Point(x - o.x, y - o.y); }
	Point &operator+=(const Point &o)
	{
		x += o.x;
		y += o.y;
		return *this;
	}
	Point &operator-=(const Point &o)
	{
		x -= o.x;
		y -= o.y;
		return *this;
	}
};
using Point2i = Point;

struct Point2f
{
	float x = 0;
	float y = 0;
	Point2f() = default;
	Point2f(float x_, float y_) : x(x_), y(y_) {}
};

struct Rect
{
	int x = 0;
	int y = 0;
	int width = 0;
	int height = 0;
	Rect() = default;
	Rect(int x_, int y_, int w_, int h_) : x(x_), y(y_), width(w_), height(h_) {}
	Rect(Point p, Size s) : x(p.x), y(p.y), width(s.width), height(s.height) {}
};

struct Scalar
{
	double v[4] = {0, 0, 0, 0};
	Scalar() = default;
	Scalar(double a, double b = 0, double c = 0, double d = 0)
	{
		v[0] = a;
		v[1] = b;
		v[2] = c;
		v[3] = d;
	}
	Scalar(std::initializer_list<double> il)
	{
		int i = 0;
		for (double x : il) {
			if (i < 4) {
				v[i] = x;
			}
			i++;
		}
	}
	double &operator[](int i) { return v[i]; }
	const double &operator[](int i) const { return v[i]; }
};

struct Matx23f
{
	float m[2][3] = {{0, 0, 0}, {0, 0, 0}};
	float &operator()(int r, int c) { return m[r][c]; }
	float operator()(int r, int c) const { return m[r][c]; }
};

class Mat
{
public:
	int rows = 0;
	int cols = 0;
	int typ = CV_8UC1;
	std::size_t step = 0;
	std::uint8_t *data = nullptr;
	std::shared_ptr<std::vector<std::uint8_t>> owner;

	Mat() = default;

	Mat(Size s, int type) : rows(s.height), cols(s.width), typ(type) { alloc(); }
	Mat(int r, int c, int type) : rows(r), cols(c), typ(type) { alloc(); }

	Mat(Size s, int type, void *ptr, std::size_t stride)
	    : rows(s.height), cols(s.width), typ(type), step(stride ? stride : 0), data(static_cast<std::uint8_t *>(ptr))
	{
		if (step == 0) {
			step = static_cast<std::size_t>(cols) * compat_elem_size(typ);
		}
	}

	Mat(Size s, int type, const void *ptr, std::size_t stride)
	    : Mat(s, type, const_cast<void *>(ptr), stride)
	{}

	bool empty() const { return data == nullptr || rows <= 0 || cols <= 0; }

	Mat operator()(const Rect &r) const
	{
		Mat out;
		out.rows = r.height;
		out.cols = r.width;
		out.typ = typ;
		out.step = step;
		out.owner = owner;
		out.data = data + static_cast<std::size_t>(r.y) * step + static_cast<std::size_t>(r.x) * compat_elem_size(typ);
		return out;
	}

	template <typename T>
	T &
	at(int r, int c)
	{
		return *reinterpret_cast<T *>(data + static_cast<std::size_t>(r) * step +
		                              static_cast<std::size_t>(c) * compat_elem_size(typ));
	}

	template <typename T>
	const T &
	at(int r, int c) const
	{
		return *reinterpret_cast<const T *>(data + static_cast<std::size_t>(r) * step +
		                                    static_cast<std::size_t>(c) * compat_elem_size(typ));
	}

	Mat &operator=(int value)
	{
		if (empty()) {
			return *this;
		}
		for (int y = 0; y < rows; y++) {
			std::uint8_t *row = data + static_cast<std::size_t>(y) * step;
			if (typ == CV_32FC1) {
				float *p = reinterpret_cast<float *>(row);
				for (int x = 0; x < cols; x++) {
					p[x] = static_cast<float>(value);
				}
			} else {
				std::memset(row, value & 0xff, static_cast<std::size_t>(cols) * compat_elem_size(typ));
			}
		}
		return *this;
	}

	Mat &operator*=(double s)
	{
		if (empty() || typ != CV_32FC1) {
			return *this;
		}
		for (int y = 0; y < rows; y++) {
			float *p = reinterpret_cast<float *>(data + static_cast<std::size_t>(y) * step);
			for (int x = 0; x < cols; x++) {
				p[x] = static_cast<float>(p[x] * s);
			}
		}
		return *this;
	}

	void copyTo(Mat dst) const
	{
		if (empty() || dst.empty()) {
			return;
		}
		const int nrows = std::min(rows, dst.rows);
		const int ncols = std::min(cols, dst.cols);
		if (typ == dst.typ) {
			const std::size_t row_bytes = static_cast<std::size_t>(ncols) * compat_elem_size(typ);
			for (int y = 0; y < nrows; y++) {
				std::memcpy(dst.data + static_cast<std::size_t>(y) * dst.step,
				            data + static_cast<std::size_t>(y) * step, row_bytes);
			}
			return;
		}
		if (typ == CV_32FC1 && dst.typ == CV_8UC1) {
			for (int y = 0; y < nrows; y++) {
				const float *src = reinterpret_cast<const float *>(data + static_cast<std::size_t>(y) * step);
				std::uint8_t *drow = dst.data + static_cast<std::size_t>(y) * dst.step;
				for (int x = 0; x < ncols; x++) {
					const double v = std::clamp<double>(src[x] * 255.0, 0.0, 255.0);
					drow[x] = static_cast<std::uint8_t>(v + 0.5);
				}
			}
		}
	}

private:
	void alloc()
	{
		owner = std::make_shared<std::vector<std::uint8_t>>();
		step = static_cast<std::size_t>(cols) * compat_elem_size(typ);
		owner->assign(static_cast<std::size_t>(std::max(rows, 0)) * step, 0);
		data = owner->data();
	}
};

inline void
circle(Mat &, Point, int, const Scalar &, int = 1, int = 0)
{}

inline void
line(Mat &, Point, Point, const Scalar &, int = 1, int = 0)
{}

inline void
rectangle(Mat &, Rect, const Scalar &, int = 1, int = 0)
{}

inline void
polylines(Mat &, const std::vector<Point> &, bool, const Scalar &, int = 1, int = 0)
{}

inline void
putText(Mat &, const std::string &, Point, int, double, const Scalar &, int = 1, int = 0)
{}

inline void
cvtColor(const Mat &src, Mat dst, int code)
{
	if (code != COLOR_GRAY2BGR || src.empty() || dst.empty() || dst.typ != CV_8UC3) {
		return;
	}
	const int nrows = std::min(src.rows, dst.rows);
	const int ncols = std::min(src.cols, dst.cols);
	for (int y = 0; y < nrows; y++) {
		const std::uint8_t *srow = src.data + static_cast<std::size_t>(y) * src.step;
		std::uint8_t *drow = dst.data + static_cast<std::size_t>(y) * dst.step;
		for (int x = 0; x < ncols; x++) {
			drow[x * 3 + 0] = srow[x];
			drow[x * 3 + 1] = srow[x];
			drow[x * 3 + 2] = srow[x];
		}
	}
}

} // namespace cv
#endif

namespace xrt::tracking::hand::mercury::cvcompat {

inline std::size_t
mat_stride(const cv::Mat &m)
{
#ifdef XRT_HAVE_OPENCV
	return m.step[0];
#else
	return m.step;
#endif
}

} // namespace xrt::tracking::hand::mercury::cvcompat
