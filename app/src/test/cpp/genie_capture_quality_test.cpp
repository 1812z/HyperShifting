#include "genie_capture_quality.h"

#include <cassert>
#include <cstdio>

int main() {
    using namespace island;
    CaptureProbe pixels{};
    assert(!measureCaptureQuality(pixels).usable());

    pixels.fill({224, 224, 224, 255});  // Cold white launch background.
    auto quality = measureCaptureQuality(pixels);
    assert(quality.coveredPercent == 100 && quality.spread == 0 && !quality.usable());
    for (int x = 0; x < kCaptureProbeSize; ++x) {
        pixels[x] = {0, 0, 0, 255};  // Outer window/letterbox border.
    }
    pixels[7 * kCaptureProbeSize + 7] = {0, 0, 0, 255};  // Single noisy pixel.
    assert(!measureCaptureQuality(pixels).usable());

    // The old seed crop only saw the flat header. The full-source probe sees
    // real content near the bottom and remains valid if the UVs are flipped.
    for (int y = 39; y < 52; ++y) {
        for (int x = 11; x < 41; ++x) pixels[y * kCaptureProbeSize + x] = {31, 78, 113, 255};
    }
    quality = measureCaptureQuality(pixels);
    assert(quality.usable() && quality.spread == 193);
    for (int y = 0; y < kCaptureProbeSize / 2; ++y) {
        for (int x = 0; x < kCaptureProbeSize; ++x) {
            std::swap(pixels[y * kCaptureProbeSize + x],
                      pixels[(kCaptureProbeSize - y - 1) * kCaptureProbeSize + x]);
        }
    }
    assert(measureCaptureQuality(pixels).usable());

    pixels.fill({48, 48, 48, 128});  // Uniform color with varied coverage.
    for (int p = 0; p < kCaptureProbeSize * 20; ++p) pixels[p] = {96, 96, 96, 255};
    assert(!measureCaptureQuality(pixels).usable());

    pixels.fill({0, 0, 0, 0});
    for (int x = 0; x < kCaptureProbeSize; ++x) {
        for (int y = 0; y < 25; ++y) pixels[y * kCaptureProbeSize + x] = {31, 31, 31, 255};
    }
    assert(!measureCaptureQuality(pixels).usable());
    std::puts("Full-source probe sees content below flat header and rejects blank, noise or opacity-only differences");
}
