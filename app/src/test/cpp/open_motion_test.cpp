#include "open_motion.h"
#include "layer_transform.h"

#include <cassert>
#include <cmath>
#include <cstdio>

namespace {
using namespace island;

constexpr float kWidth = 1220.f;
constexpr float kHeight = 2656.f;

void checkOpenMotion() {
    OpenMotionConfig config{kWidth, kHeight, 1.f, 1.f, 116.f};
    const OpenAnchor anchor{430.f, kWidth * .5f, 0.f};
    OpenMotion motion;
    motion.begin(config, anchor);
    assert(std::abs(motion.durationMs() - 480.f) < .01f);

    // First frame: compact blurry capsule tucked near the top pill, no horizontal crop.
    const auto first = motion.sample(0.f);
    assert(!first.preserveAppTransform);
    assert(std::abs(first.app.width - .28f * kWidth) < .5f);
    assert(std::abs(first.app.left + first.app.width * .5f - kWidth * .5f) < .5f);
    assert(first.app.top >= 0.f && first.app.top <= kHeight * .045f);
    assert(std::abs(first.app.height - 1.28f * first.app.width) < .5f);
    assert(first.app.contentWidth == 0.f);
    assert(first.app.cropAnchorY == 0.f);
    assert(first.app.alpha >= .80f && first.app.alpha <= 1.f);
    assert(first.displayBlurRadius > 20 && first.blurRadius > 20);
    assert(first.element.alpha == 1.f);

    float previousWidth = first.app.width;
    float peakTop = first.app.top;
    for (int i = 1; i <= 96; ++i) {
        const float ms = i * 5.f;
        const auto sample = motion.sample(ms);
        const auto& app = sample.app;
        assert(app.width >= previousWidth - .01f);
        assert(app.width <= kWidth + .01f);
        assert(std::abs(app.left + app.width * .5f - kWidth * .5f) < 1.f);
        assert(app.top >= 0.f && app.top + app.height <= kHeight + .01f);
        assert(app.contentWidth == 0.f);
        assert(app.radius >= 0.f);
        if (app.top > peakTop) peakTop = app.top;
        if (ms >= 75.f && app.top + app.height < kHeight - 1.f && app.top > 1.f) {
            assert(std::abs(app.height / app.width - kHeight / kWidth) < 1e-2f);
        }
        previousWidth = app.width;
    }
    // Card must detach downward below the island pill (~6-11% screen height) mid-flight.
    assert(peakTop > kHeight * .055f && peakTop < kHeight * .13f);

    // Verify monotonically decreasing velocity approaching 0 at full screen.
    const float vEarly = motion.sample(60.f).app.width - motion.sample(30.f).app.width;
    const float vMid = motion.sample(240.f).app.width - motion.sample(210.f).app.width;
    const float vLate = motion.sample(450.f).app.width - motion.sample(420.f).app.width;
    const float vTail = motion.sample(480.f).app.width - motion.sample(450.f).app.width;
    assert(vEarly > vMid && vMid > vLate && vLate > vTail && vTail < 2.f);

    // Blur clears completely by ~265 ms, element dissolves by ~110 ms.
    const auto mid = motion.sample(110.f);
    assert(mid.element.alpha == 0.f);
    assert(mid.app.alpha == 1.f);
    const auto sharp = motion.sample(265.f);
    assert(sharp.displayBlurRadius == 0 && sharp.blurRadius == 0);

    const auto end = motion.sample(480.f);
    assert(std::abs(end.app.left) < .01f && std::abs(end.app.top) < .01f);
    assert(std::abs(end.app.width - kWidth) < .01f);
    assert(std::abs(end.app.height - kHeight) < .01f);
    assert(std::abs(end.app.radius - 116.f) < .5f && end.app.alpha == 1.f);
    assert(end.displayBlurRadius == 0 && end.blurRadius == 0);
    assert(std::abs(motion.sample(900.f).app.width - kWidth) < .01f);

    const auto atQuarter = motion.sample(120.f).app.width;
    config.timeScale = 2.f;
    motion.begin(config, anchor);
    assert(std::abs(motion.durationMs() - 960.f) < .01f);
    assert(std::abs(motion.sample(240.f).app.width - atQuarter) < .01f);

    std::puts("OpenMotion passed iOS card detach, uniform scale, radius, blur and time-scale checks");
}
void checkFunnel() {
    OpenMotionConfig config{kWidth, kHeight, 1.f, 1.f, 116.f};
    config.cardTilt = true;
    config.holeX = kWidth * .51f;
    config.holeY = 72.f;
    config.holeHeight = 48.f;
    const OpenAnchor anchor{430.f, kWidth * .5f, .02f * kHeight};
    OpenMotion motion;
    for (float scale : {.5f, 1.f, 2.f}) {
        config.timeScale = scale;
        for (bool gather : {true, false}) {
            config.hasGather = gather;
            motion.begin(config, anchor);
            const float lead = config.gatherMs();
            const float duration = motion.durationMs();
            assert(lead == (gather ? 150.f * scale : 0.f));
            const auto seed = motion.sample(lead * .9f);
            assert(seed.app.alpha == 0.f && seed.genie.alpha == 0.f);
            assert(std::abs(seed.genie.topY - 96.f) < .01f);
            assert(std::abs(seed.genie.topCenterX - config.holeX) < .01f);
            assert(std::abs(seed.genie.topWidth - seed.genie.botWidth) < .01f);
            const auto flare = motion.sample(lead + .32f * (duration - lead));
            assert(flare.genie.active && flare.genie.opening && flare.genie.alpha == 1.f);
            assert(flare.genie.topWidth < .7f * flare.genie.botWidth);
            assert(flare.genie.topY > seed.genie.topY && flare.genie.botY > seed.genie.botY);
            assert(flare.genie.blurPx > 0.f && flare.blurRadius > 0);
            auto prev = seed;
            bool crossfade = false;
            for (int i = 1; i <= 1000; ++i) {
                const auto f = motion.sample(lead + (duration - lead) * i / 1000.f);
                const auto& g = f.genie;
                assert(g.topWidth <= g.botWidth + .01f && g.topWidth >= prev.genie.topWidth - .01f);
                assert(g.botWidth >= prev.genie.botWidth - .01f);
                assert(g.botY >= prev.genie.botY - .01f);
                assert(g.blurPx <= prev.genie.blurPx + .01f && g.blurPx >= 0.f);
                assert(f.app.alpha >= prev.app.alpha && f.app.alpha <= 1.f);
                assert(f.app.top >= 0.f && f.app.top + f.app.height <= kHeight + .01f);
                assert(std::abs(f.app.width - g.botWidth) < .01f);
                LayerTransform t{};
                assert(makeLayerTransform(f.app, kWidth, kHeight, t));
                if (g.alpha < f.app.alpha) {
                    assert(f.app.alpha == 1.f && g.blurPx == 0.f);
                    assert(std::abs(g.topWidth - g.botWidth) < .01f);
                    if (g.active && g.alpha > 0.f) crossfade = true;
                }
                prev = f;
            }
            assert(crossfade);
            assert(!prev.genie.active && prev.app.alpha == 1.f && prev.blurRadius == 0);
            assert(std::abs(prev.app.width - kWidth) < .01f);
            assert(std::abs(prev.app.height - kHeight) < .01f);
            assert(std::abs(prev.app.radius - 116.f) < .01f);
        }
    }
    config.initialBlur = 0.f;
    motion.begin(config, anchor);
    assert(motion.sample(200.f).genie.blurPx == 0.f);
    config.hasGather = true;
    config.cardTilt = false;
    motion.begin(config, anchor);
    assert(config.gatherMs() == 0.f && !motion.sample(50.f).genie.active);
    assert(motion.sample(0.f).app.alpha > .8f);
    std::puts("OpenMotion passed gather, funnel, blur, live handoff and fallback checks");
}
}  // namespace

int main() {
    checkOpenMotion();
    checkFunnel();
    return 0;
}