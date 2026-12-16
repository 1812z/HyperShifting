#pragma once

#include <algorithm>
#include <array>
#include <cstdint>

namespace island {

constexpr int kCaptureProbeSize = 64;
using CapturePixel = std::array<uint8_t, 4>;
using CaptureProbe = std::array<CapturePixel, kCaptureProbeSize * kCaptureProbeSize>;
static_assert(sizeof(CaptureProbe) == 4u * kCaptureProbeSize * kCaptureProbeSize);

struct CaptureQuality {
    int coveredPercent{};
    int spread{};
    bool usable() const { return coveredPercent >= 50 && spread >= 20; }
};

// Evaluate the unwarped complete source, not the often uniform top of the
// app visible inside the starting pill. Ignore peripheral black bars and
// isolated noise; retain only anonymous coverage and contrast numbers.
inline CaptureQuality measureCaptureQuality(const CaptureProbe& probe) {
    constexpr int border = 5;
    constexpr int span = kCaptureProbeSize - 2 * border;
    int covered = 0;
    std::array<std::array<unsigned, 256>, 3> histogram{};
    for (int y = border; y < kCaptureProbeSize - border; ++y) {
        for (int x = border; x < kCaptureProbeSize - border; ++x) {
            const auto& p = probe[y * kCaptureProbeSize + x];
            if (p[3] < 128) continue;
            ++covered;
            for (int channel = 0; channel < 3; ++channel) {
                const auto value = std::min(255, (255 * p[channel] + p[3] / 2) / p[3]);
                ++histogram[channel][value];
            }
        }
    }
    CaptureQuality result{100 * covered / (span * span), 0};
    if (covered < (span * span) / 2) return result;
    // At least eight pixels (or .5% of the visible source) must corroborate
    // each end of the measured channel range.
    const auto discard = static_cast<unsigned>(std::max(7, covered / 200 - 1));
    for (const auto& channel : histogram) {
        unsigned count = 0;
        int low = 0;
        for (; low < 255; ++low) {
            count += channel[low];
            if (count > discard) break;
        }
        count = 0;
        int high = 255;
        for (; high > low; --high) {
            count += channel[high];
            if (count > discard) break;
        }
        result.spread = std::max(result.spread, high - low);
    }
    return result;
}

}  // namespace island
