#pragma once

#include <algorithm>
#include <cmath>

#include "flight.h"

namespace island {

inline constexpr float kRadians = 0.01745329252f;

struct Crop {
    int32_t left, top, right, bottom;
};

struct LayerTransform {
    Crop crop;
    float scaleX, scaleY, m00, m01, m10, m11, tx, ty, radiusX, radiusY;
};

// SurfaceControl crops in source pixels, then applies scale, horizontal shear, rotation and translation.
// Recompute the pivot from the integer crop so a narrow slice stays on the target center.
inline bool makeLayerTransform(const WindowFrame& frame, float sourceWidth, float sourceHeight,
                               LayerTransform& out) {
    if (!(sourceWidth >= 1 && sourceWidth <= 16384 && sourceHeight >= 1 && sourceHeight <= 16384 &&
          frame.width > 0 && frame.height > 0 && frame.height <= 2 * sourceHeight &&
          frame.contentWidth >= 0 && frame.radius >= 0 && std::isfinite(frame.radius) &&
          std::isfinite(frame.left) && std::isfinite(frame.top) &&
          std::isfinite(frame.rotationDeg) && std::isfinite(frame.skewX) &&
          std::abs(frame.skewX) <= 1.f && frame.cropAnchorY >= 0 && frame.cropAnchorY <= 1)) return false;

    const float sx = std::max(frame.width, frame.contentWidth) / sourceWidth;
    const float sy = sx * frame.stretchY;
    if (!(sx > 0 && sx <= 2 && sy > 0 && sy <= 2)) return false;
    const int32_t width = static_cast<int32_t>(std::round(std::clamp(frame.width / sx, 1.f, sourceWidth)));
    const int32_t height = static_cast<int32_t>(std::round(std::clamp(frame.height / sy, 1.f, sourceHeight)));
    const int32_t left = (static_cast<int32_t>(sourceWidth) - width) / 2;
    const int32_t top = static_cast<int32_t>(std::round((sourceHeight - height) * frame.cropAnchorY));
    const float cx = left + width * .5f;
    const float cy = top + height * .5f;
    const float angle = frame.rotationDeg * kRadians;
    const float cosine = std::cos(angle), sine = std::sin(angle);
    const float k = frame.skewX;
    out.crop = {left, top, left + width, top + height};
    out.scaleX = sx;
    out.scaleY = sy;
    out.m00 = cosine * sx;
    out.m01 = (cosine * k - sine) * sy;
    out.m10 = sine * sx;
    out.m11 = (sine * k + cosine) * sy;
    out.tx = frame.left + frame.width * .5f - (out.m00 * cx + out.m01 * cy);
    out.ty = frame.top + frame.height * .5f - (out.m10 * cx + out.m11 * cy);
    out.radiusX = std::min(frame.radius / sx, width * .5f);
    out.radiusY = std::min(frame.radius / sy, height * .5f);
    return std::isfinite(out.tx) && std::isfinite(out.ty);
}

}  // namespace island
