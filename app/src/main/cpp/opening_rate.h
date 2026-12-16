#pragma once

#include <algorithm>
#include <array>
#include <cstdint>

namespace island {

// The editor sends monotone time-remapping samples. Use a monotone cubic
// between those samples so the renderer does not kink at 40 hard boundaries.
struct OpeningRate {
    static constexpr int kIntervals = 40;
    static constexpr int kFixedScale = 100000;
    std::array<float, kIntervals + 1> points{};
    bool adjusted{};

    bool set(const int32_t* samples) {
        if (!samples || samples[0] != 0 || samples[kIntervals] != kFixedScale) return false;
        OpeningRate next;
        for (int i = 0; i <= kIntervals; ++i) {
            if (samples[i] < 0 || samples[i] > kFixedScale ||
                (i > 0 && samples[i] < samples[i - 1])) return false;
            next.points[i] = static_cast<float>(samples[i]) / kFixedScale;
            if (samples[i] != i * (kFixedScale / kIntervals)) next.adjusted = true;
        }
        *this = next;
        return true;
    }

    float remap(float t) const {
        const float u = std::clamp(t, 0.f, 1.f);
        if (!adjusted || u == 0.f || u == 1.f) return u;
        const float x = u * kIntervals;
        const int i = std::min(static_cast<int>(x), kIntervals - 1);
        const float s = x - i;
        const float a = points[i], b = points[i + 1], d = b - a;
        const auto harmonic = [](float p, float q) {
            return p > 0.f && q > 0.f ? 2.f * p * q / (p + q) : 0.f;
        };
        const float m0 = i == 0 ? d : harmonic(d, a - points[i - 1]);
        const float m1 = i + 1 == kIntervals ? d : harmonic(d, points[i + 2] - b);
        const float s2 = s * s;
        const float blend = s2 * (3.f - 2.f * s);
        return std::clamp(a + blend * d + s * (1.f - s) * ((1.f - s) * m0 - s * m1), a, b);
    }

    float iosPhase(float t, float durationScale = 1.f) const {
        const float u = remap(t);
        // Native reference pacing: ease into the pull, accelerate through
        // expansion, then decelerate at the screen edges. The editor is a
        // separate remap; the default editor preset leaves this curve intact.
        const float p = u + u * (1.f - u) * (.55f * (2.f * u - 1.f) + .16f);
        // At longer settings, avoid spending the extra time in an almost
        // fullscreen pose. This monotone warp holds motion into the late phase
        // without changing the path, its endpoints or the 1x setting.
        const float slow = std::clamp(durationScale - 1.f, 0.f, 1.f);
        return p - .50f * slow * p * (1.f - p);
    }
};

}  // namespace island
