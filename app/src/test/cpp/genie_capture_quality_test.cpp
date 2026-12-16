#include "genie_capture_quality.h"

#include <cassert>
#include <cstdio>

int main() {
    using namespace island;
    CaptureProbe pixels{};
    assert(!hasVisibleCaptureContent(pixels, 1.f));

    pixels.fill({224, 224, 224, 255});  // Cold white launch background.
    assert(!hasVisibleCaptureContent(pixels, 1.f));
    pixels[0] = {230, 229, 224, 255};  // Tiny noise is insufficient.
    assert(!hasVisibleCaptureContent(pixels, 1.f));
    pixels[1] = {99, 115, 153, 255};
    assert(hasVisibleCaptureContent(pixels, 1.f));

    pixels.fill({48, 48, 48, 64});  // A uniform image with different coverage.
    pixels[4] = {96, 96, 96, 128};
    assert(!hasVisibleCaptureContent(pixels, .5f));
    pixels[1] = {8, 12, 12, 64};
    assert(hasVisibleCaptureContent(pixels, .5f));

    pixels.fill({0, 0, 0, 0});
    pixels[2] = {31, 31, 31, 32};
    pixels[3] = {12, 11, 10, 32};
    assert(!hasVisibleCaptureContent(pixels, .12f));
    std::puts("Genie capture probe rejects blank/transparent snapshots and accepts actual contrast");
}
