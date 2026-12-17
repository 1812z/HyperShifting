#include "opening_render_match.h"
#include "open_motion.h"

#include <cassert>
#include <cstdio>

int main() {
    island::GenieWarp feather{};
    feather.opening = true;
    feather.botY = 50.f;
    feather.topWidth = 100.f;
    feather.botWidth = 120.f;
    feather.blurPx = 20.f;
    assert(island::openingEdgeFeatherPx(feather) == 10.f);
    feather.blurPx = 0.f;
    assert(island::openingEdgeFeatherPx(feather) == 0.f);
    feather.opening = false;
    feather.blurPx = 20.f;
    assert(island::openingEdgeFeatherPx(feather) == 0.f);
    assert(island::openingHoldLimitMs(200.f, false, false) == 28.f);
    using namespace island;
    assert(!openingCaptureExhausted(false, true, true, false));  // First blank may retry.
    assert(!openingCaptureExhausted(false, false, true, true));  // Retry queued, old rejection.
    assert(!openingCaptureExhausted(false, false, false, true)); // Worker importing retry.
    assert(!openingCaptureExhausted(false, true, false, true));  // Valid retry.
    assert(openingCaptureExhausted(false, true, true, true));    // Retry also blank.
    assert(openingCaptureExhausted(true, false, false, true));   // Explicit failure.
    OpeningProjectionAdmission a;
    assert(a.allowsWarp(5));
    a.chooseLive(5);  // First visible frame used live fallback.
    a.submitted(5);  // Late screenshot must not replace it.
    assert(!a.allowsWarp(5) && !a.hold(5, true));
    assert(!a.allowsWarp(4));
    a.submitted(6);
    assert(a.allowsWarp(6));
    assert(a.hold(6, true) && a.hold(6, true) && !a.hold(6, true));
    a.submitted(6);  // Fresh frame resets the consecutive-miss budget.
    assert(a.hold(6, true) && !a.hold(6, false));
    a.chooseLive(6);
    a.chooseLive(5);
    assert(!a.allowsWarp(6) && a.allowsWarp(7));
    assert(openingHoldLimitMs(85.f) == 0.f);
    assert(openingHoldLimitMs(125.f) == 13.f);
    assert(openingHoldLimitMs(230.f) == 36.f);
    assert(openingHoldLimitMs(230.f, true) == 52.f);
    assert(openingHoldLimitMs(230.f, true, true, 50) == 52.f);
    assert(openingHoldLimitMs(230.f, true, true, 100) == 16.f);
    assert(openingHoldLimitMs(125.f, true) == 13.f);
    assert(openingHoldLimitMs(85.f, true) == 0.f);
    assert(openingProjectionLeadMs(8.33f) > 12.f);
    assert(openingProjectionLeadMs(16.67f) == 22.f);
    assert(openingProjectionLeadMs(2.f) == 8.f);
    constexpr int64_t ms = 1'000'000;
    const auto mask = [](bool tilt, bool gather, bool revealed, int layer, int64_t time) {
        return maskRawOpeningLayer(tilt, gather, revealed, layer, 4, 5,
                                   time * ms, 126 * ms, 150.f, 32.f);
    };
    assert(mask(true, true, false, 4, 102) && mask(true, true, false, 5, 182));
    assert(!mask(true, true, false, 6, 182) && !mask(true, true, false, -1, 182));
    assert(!mask(true, true, true, 4, 182) && !mask(true, false, false, 4, 182));
    assert(!mask(false, true, false, 4, 182) && !mask(true, true, false, 4, 308));
    const float peak = 24.f;
    const float desired = 8.f;
    assert(openingProjectionBlur(desired, peak, false, 350.f) == peak); // late first capture
    assert(openingProjectionBlur(desired, peak, true, 0.f) == peak);
    assert(openingProjectionBlur(desired, peak, true, 15.f) >
           openingProjectionBlur(desired, peak, true, 32.5f));
    assert(openingProjectionBlur(desired, peak, true, 32.5f) == (peak + desired) * .5f);
    assert(openingProjectionBlur(desired, peak, true, 65.f) == desired);
    assert(openingProjectionBlur(0.f, peak, true, 100.f) == 0.f);
    assert(openingProjectionBlur(.01f, peak, true, 5.f) < .02f); // converges on short tail
    assert(openingProjectionBlur(0.f, 0.f, false, 350.f) == 0.f);
    const GenieWarp current{true, 10.f, 2000.f, 600.f, 810.f, 600.f, 940.f, 80.f, .8f,
                            0.f, 1.f, true, 0.f};
    auto previous = current;
    assert(matchesOpeningPose(previous, current, 1200.f, 2600.f, 17.f, false));
    assert(matchesOpeningPose(previous, current, 1200.f, 2600.f, 32.f, false));
    assert(!matchesOpeningPose(previous, current, 1200.f, 2600.f, 32.f, true));
    assert(!matchesOpeningPose(previous, current, 1200.f, 2600.f, 35.f, false));
    previous.botWidth -= 40.f;
    assert(matchesOpeningPose(previous, current, 1200.f, 2600.f, 17.f, false));
    assert(!matchesOpeningPose(previous, current, 1200.f, 2600.f, 17.f, true));
    previous = current;
    previous.botY -= .17f * 2600.f;
    assert(matchesOpeningPose(previous, current, 1200.f, 2600.f, 17.f, false));
    assert(!matchesOpeningPose(previous, current, 1200.f, 2600.f, 17.f, true));
    previous.botY -= .03f * 2600.f;
    assert(!matchesOpeningPose(previous, current, 1200.f, 2600.f, 17.f, false));
    previous = current;
    previous.blurPx = 2.f;
    assert(!matchesOpeningPose(previous, current, 1200.f, 2600.f, 8.f, true));
    previous = current;
    previous.opening = false;
    assert(!matchesOpeningPose(previous, current, 1200.f, 2600.f, 8.f, false));
    // Replay a frame completed two display ticks after it was queued.
    OpenMotion motion;
    OpenMotionConfig cfg{1200.f, 2600.f};
    cfg.cardTilt = true;
    motion.begin(cfg, {0.f, 600.f, 90.f});
    for (float tick : {8.33f, 16.67f}) {
        for (float budget : {154.f, 424.f}) {
            unsigned accepted = 0, baseline = 0;
            for (float now = 2.f * tick; now < .70f * budget; now += tick) {
                const float enqueued = now - 2.f * tick;
                const auto target = motion.sample(now, budget).genie;
                const auto delayed = motion.sample(enqueued, budget).genie;
                const auto predicted = motion.sample(
                        enqueued + openingProjectionLeadMs(tick), budget).genie;
                baseline += matchesOpeningPose(delayed, target, 1200.f, 2600.f, 2.f * tick, false);
                accepted += matchesOpeningPose(predicted, target, 1200.f, 2600.f, 2.f * tick, false);
                // The same early frames must not pass the stricter handoff admission.
                if (predicted.blurPx > 0.f) {
                    assert(!matchesOpeningPose(predicted, target, 1200.f, 2600.f, 2.f * tick, true));
                }
            }
            assert(accepted >= baseline && accepted >= 2);
            if (budget == 154.f && tick > 16.f) assert(accepted > baseline);
        }
    }
    std::puts("Opening admission sticks to live, bounds holds, and rejects stale/blurred handoffs");
}
