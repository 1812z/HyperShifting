#include "layer_transform.h"

#include <cassert>
#include <cstdio>
#include <limits>

namespace {
using namespace island;

void checkCenter(const WindowFrame& frame, const LayerTransform& transform) {
    const auto& crop = transform.crop;
    const float cx = (crop.left + crop.right) * .5f;
    const float cy = (crop.top + crop.bottom) * .5f;
    const float screenX = transform.m00 * cx + transform.m01 * cy + transform.tx;
    const float screenY = transform.m10 * cx + transform.m11 * cy + transform.ty;
    assert(std::abs(screenX - frame.left - frame.width * .5f) < .001f);
    assert(std::abs(screenY - frame.top - frame.height * .5f) < .001f);
}
}  // namespace

int main() {
    LayerTransform transform;
    WindowFrame app{253, 19, 305, 156, 57, 1, -8.2f, 1};
    app.stretchY = 1.2f;
    assert(makeLayerTransform(app, 1220, 2656, transform));
    assert(transform.crop.top == 2136 && transform.crop.bottom == 2656);
    assert(transform.crop.left == 0 && transform.crop.right == 1220);
    assert(std::abs(transform.scaleY - .3f) < .0001f);
    assert(transform.radiusX == 228 && std::abs(transform.radiusY - 190) < .001f);
    checkCenter(app, transform);

    // During opening, the artwork retains its scale while progressively revealed.
    WindowFrame islandFrame{500, 32, 168, 88, 44, .8f, 0, 0, 440};
    for (int width = 168; width <= 440; ++width) {
        islandFrame.width = static_cast<float>(width);
        islandFrame.left = 584.f - islandFrame.width * .5f;
        assert(makeLayerTransform(islandFrame, 1220, 2656, transform));
        assert(transform.crop.top == 0 && transform.crop.bottom == 244);
        assert(std::abs(transform.crop.left + transform.crop.right - 1220) <= 1);
        assert(std::abs(transform.scaleX * 1220 - 440) < .001f);
        assert(std::abs((transform.crop.right - transform.crop.left) * transform.scaleX - width) < .2f);
        checkCenter(islandFrame, transform);
    }

    app.cropAnchorY = .5f;
    app.rotationDeg = 12;
    assert(makeLayerTransform(app, 1220, 2656, transform));
    assert(transform.crop.top == 1068 && transform.crop.bottom == 1588);
    checkCenter(app, transform);

    app.rotationDeg = -6.f;
    app.skewX = .28f;
    assert(makeLayerTransform(app, 1220, 2656, transform));
    checkCenter(app, transform);
    // Positive skewX with negative rotation tilts the card's top left while keeping rows flatter.
    assert(transform.m01 > 0.f && transform.m10 < 0.f);
    const float topOffset = transform.m01 * -(transform.crop.bottom - transform.crop.top) * .5f;
    assert(topOffset < 0.f);

    app.skewX = 1.5f;
    assert(!makeLayerTransform(app, 1220, 2656, transform));
    app.skewX = 0.f;
    app.stretchY = std::numeric_limits<float>::quiet_NaN();
    assert(!makeLayerTransform(app, 1220, 2656, transform));
    assert(!makeLayerTransform(islandFrame, 0, 2656, transform));
    std::puts("Layer transform passed bottom cropping, rotation, shear, island reveal and invalid input");
}
