#pragma once

#include <algorithm>
#include <array>
#include <cstdint>
#include <cmath>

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

    static float referencePhase(float t) {
        // Width landmarks from the user's 30 fps iOS reference, measured
        // between initial reveal and full-screen handoff, then inverted
        // through the existing opening geometry. Duplicate frames in the
        // clip are not pauses: preserve their time but interpolate the pose.
        constexpr float frames[]{0, 1, 3, 5, 7, 9, 11, 13, 15, 17, 19, 21, 23, 24, 26};
        constexpr float poses[]{0, .025f, .178f, .433f, .566f, .626f, .675f, .735f,
                                .785f, .829f, .870f, .908f, .945f, .960f, 1.f};
        constexpr int n = sizeof(frames) / sizeof(frames[0]);
        const float frame = std::clamp(t, 0.f, 1.f) * frames[n - 1];
        const auto tangent = [&](int j) {
            if (j == 0 || j == n - 1) return 0.f;
            const float dx0 = frames[j] - frames[j - 1], dx1 = frames[j + 1] - frames[j];
            const float dy0 = (poses[j] - poses[j - 1]) / dx0;
            const float dy1 = (poses[j + 1] - poses[j]) / dx1;
            const float w0 = 2.f * dx1 + dx0, w1 = dx1 + 2.f * dx0;
            return (w0 + w1) / (w0 / dy0 + w1 / dy1);
        };
        int i = 0;
        while (i < n - 2 && frame > frames[i + 1]) ++i;
        const float h = frames[i + 1] - frames[i];
        const float x = (frame - frames[i]) / h;
        const float a = poses[i], b = poses[i + 1];
        const float blend = x * x * (3.f - 2.f * x);
        return std::clamp(a + blend * (b - a) + h * x * (1.f - x) *
                          ((1.f - x) * tangent(i) - x * tangent(i + 1)), a, b);
    }

    static float slowWidth(float t, float revealBudgetMs) {
        // Nearly full size with approximately 400ms still to go. A short
        // Home transition must retain at least 36% for initial emergence.
        const float tail = revealBudgetMs > 0.f ? std::min(.64f, 400.f / revealBudgetMs) : .64f;
        const float approach = 1.f - tail;
        constexpr float nearWidth = .83f; // ~86% of the display; retain visible slow travel.
        constexpr float exponent = 2.35f;
        float widthProgress;
        if (t < approach) {
            const float x = t / approach;
            const float ease = x * x * (3.f - 2.f * x);
            // Match width velocity across the two phases, with no speed kink.
            const float velocity = exponent * (1.f - nearWidth) / tail;
            widthProgress = nearWidth * ease - velocity * approach * x * x * (1.f - x);
        } else {
            const float remaining = std::clamp((1.f - t) / tail, 0.f, 1.f);
            widthProgress = 1.f - (1.f - nearWidth) * std::pow(remaining, exponent);
        }
        return widthProgress;
    }

    static float slowOpeningPhase(float t, float revealBudgetMs) {
        const float widthProgress = slowWidth(t, revealBudgetMs);
        // Invert the dominant width projection, reserving the final shape
        // and opacity handoff for less than 0.5% of the visible size change.
        const float rest = std::clamp((widthProgress - .995f) / .005f, 0.f, 1.f);
        return .96f * (1.f - std::pow(std::max(0.f, 1.f - widthProgress), 1.f / 1.65f))
                + .04f * rest * rest * (3.f - 2.f * rest);
    }

    float iosPhase(float t, float durationScale = 1.f, float revealBudgetMs = 0.f) const {
        const float u = std::clamp(t, 0.f, 1.f);
        const float slow = std::clamp(durationScale - 1.f, 0.f, 1.f);
        const float edited = remap(u);
        const float reference = referencePhase(edited);
        if (slow <= 0.f || edited == 0.f || edited == 1.f) return reference;
        return reference + slow * (slowOpeningPhase(edited, revealBudgetMs) - reference);
    }
};

}  // namespace island
