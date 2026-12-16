#pragma once

#include <algorithm>
#include <array>
#include <cstdint>

namespace island {

using CapturePixel = std::array<uint8_t, 4>;
using CaptureProbe = std::array<CapturePixel, 9>;

// A cold app can have a fully opaque background but no meaningful content.
// Only a useful snapshot may cover the live window. Prefer a live fallback
// on ambiguity, including intentionally plain applications.
inline bool hasVisibleCaptureContent(const CaptureProbe& probe, float opacity) {
    const float minAlpha = std::max(1.f, 128.f * opacity);
    int covered = 0;
    CapturePixel lo{255, 255, 255, 255};
    CapturePixel hi{};
    for (const auto& p : probe) {
        if (p[3] < minAlpha) continue;
        ++covered;
        for (int channel = 0; channel < 3; ++channel) {
            // Compare unpremultiplied colors, not just silhouette alpha.
            const auto value = static_cast<uint8_t>(
                    std::min(255, (255 * p[channel] + p[3] / 2) / p[3]));
            lo[channel] = std::min(lo[channel], value);
            hi[channel] = std::max(hi[channel], value);
        }
    }
    return covered >= 5 &&
           std::max({hi[0] - lo[0], hi[1] - lo[1], hi[2] - lo[2]}) >= 20;
}

}  // namespace island
