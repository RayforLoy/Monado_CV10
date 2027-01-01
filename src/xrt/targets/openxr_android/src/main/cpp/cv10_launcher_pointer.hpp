// SPDX-License-Identifier: BSL-1.0
#pragma once

#include <openxr/openxr.h>

#include <cmath>

namespace cv10_launcher {

inline XrVector3f
operator+(XrVector3f a, XrVector3f b)
{
	return {a.x + b.x, a.y + b.y, a.z + b.z};
}

inline XrVector3f
operator-(XrVector3f a, XrVector3f b)
{
	return {a.x - b.x, a.y - b.y, a.z - b.z};
}

inline XrVector3f
operator*(XrVector3f v, float s)
{
	return {v.x * s, v.y * s, v.z * s};
}

inline float
dot(XrVector3f a, XrVector3f b)
{
	return a.x * b.x + a.y * b.y + a.z * b.z;
}

inline XrVector3f
cross(XrVector3f a, XrVector3f b)
{
	return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x};
}

inline XrVector3f
unit(XrVector3f v)
{
	const float length = std::sqrt(dot(v, v));
	return length > 0.00001f ? v * (1.0f / length) : XrVector3f{};
}

inline XrVector3f
rotate(XrQuaternionf q, XrVector3f v)
{
	const XrVector3f axis{q.x, q.y, q.z};
	const XrVector3f t = cross(axis, v) * 2.0f;
	return v + t * q.w + cross(axis, t);
}

inline XrQuaternionf
conjugate(XrQuaternionf q)
{
	return {-q.x, -q.y, -q.z, q.w};
}

inline XrQuaternionf
multiply(XrQuaternionf a, XrQuaternionf b)
{
	const XrVector3f v{a.x, a.y, a.z};
	const XrVector3f w{b.x, b.y, b.z};
	const auto axis = w * a.w + v * b.w + cross(v, w);
	return {axis.x, axis.y, axis.z, a.w * b.w - dot(v, w)};
}

struct Aim
{
	XrVector3f origin;
	XrVector3f forward;
};

struct PanelHit
{
	XrVector3f point{};
	float x = 0;
	float y = 0;
	bool valid = false;
};

inline PanelHit
intersect_panel(const Aim &aim, XrPosef panel, float width, float height)
{
	const auto inverse = conjugate(panel.orientation);
	const auto from = rotate(inverse, aim.origin - panel.position);
	const auto ray = rotate(inverse, aim.forward);
	if (ray.z >= -0.00001f || from.z <= 0.0f) {
		return {};
	}
	const float distance = -from.z / ray.z;
	const auto hit = from + ray * distance;
	const float x = hit.x * 2.0f / width;
	const float y = -hit.y * 2.0f / height;
	return {aim.origin + aim.forward * distance, x, y, std::abs(x) <= 1.0f && std::abs(y) <= 1.0f};
}

struct Pointer
{
	XrVector3f beam_start{};
	XrVector3f beam_end{};
	XrVector3f ring_center{};
	float ring_size = 0;
	bool near_hit = false;
	bool hover = false;
};

inline Pointer
pointer_geometry(const Aim &aim, const PanelHit &hit, bool hover)
{
	const auto start = aim.origin + aim.forward * 0.035f;
	constexpr float far_distance = 7.0f;
	const float distance = dot(hit.point - aim.origin, aim.forward);
	if (hit.valid && distance < far_distance) {
		const auto beam_start = distance > 0.035f ? start : aim.origin;
		// Pull the ring 1 cm toward the viewer so it never z-fights the panel.
		const auto ring_center = hit.point - aim.forward * 0.01f;
		// Hovering an interactive target grows the ring; empty panel space keeps a small ring.
		return {beam_start, hit.point, ring_center, hover ? 0.22f : 0.10f, true, hover};
	}
	const auto far_point = aim.origin + aim.forward * far_distance;
	return {start, far_point, far_point, 0.06f, false, false};
}

} // namespace cv10_launcher
