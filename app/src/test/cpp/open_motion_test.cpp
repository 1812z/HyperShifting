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
            assert(lead == (gather ? (scale == .5f ? 75.f : scale == 1.f ? 130.f : 150.f) : 0.f));
            const auto seed = motion.sample(lead * .9f);
            assert(seed.app.alpha == 0.f && seed.genie.alpha == 0.f);
            assert(seed.genie.blurPx == 0.f && seed.blurRadius == 0 && seed.displayBlurRadius == 0);
            assert(std::abs(seed.genie.topY - 96.f) < .01f);
            assert(std::abs(seed.genie.topCenterX - config.holeX) < .01f);
            assert(seed.genie.topWidth < seed.genie.botWidth);
            assert(seed.app.height >= 1.18f * seed.app.width &&
                   seed.app.height <= 1.28f * seed.app.width);
            const auto firstVisible = motion.sample(lead + .05f * (duration - lead));
            assert(firstVisible.app.alpha > 0.f);
            assert(firstVisible.app.height > firstVisible.app.width);
            assert(firstVisible.genie.topWidth < firstVisible.genie.botWidth);
            // Geometry tests compare physical phase independently of the clock.
            const auto atPhase = [&](float target) {
                float lo = 0.f, hi = 1.f;
                for (int i = 0; i < 24; ++i) {
                    const float mid = .5f * (lo + hi);
                    if (config.openingRate.iosPhase(mid, scale, duration - lead) < target) lo = mid;
                    else hi = mid;
                }
                return motion.sample(lead + .5f * (lo + hi) * (duration - lead));
            };
            const auto flare = atPhase(.32f);
            assert(flare.genie.active && flare.genie.opening && flare.genie.alpha > 0.f);
            assert(flare.genie.topWidth < .82f * flare.genie.botWidth);
            assert(flare.genie.topY > seed.genie.topY && flare.genie.botY > seed.genie.botY);
            assert(flare.genie.blurPx > 0.f && flare.blurRadius == 0 && flare.displayBlurRadius == 0);
            const auto middle = atPhase(.54f);
            const auto late = atPhase(.82f);
            const auto settle = atPhase(.98f);
            const auto drop = atPhase(.15f);
            const auto stretch = atPhase(.34f);
            assert(drop.app.top > .13f * kHeight && drop.app.top < .16f * kHeight);
            assert(stretch.genie.botY > .74f * kHeight && stretch.genie.botY < .91f * kHeight);
            assert(middle.app.top < stretch.app.top && stretch.app.top < drop.app.top);
            assert(middle.app.width > .73f * kWidth && middle.app.width < .82f * kWidth);
            assert(late.app.width > .84f * kWidth && late.app.width < .98f * kWidth);
            assert(settle.app.width >= kWidth - .01f && settle.app.height >= kHeight - .01f);
            auto prev = seed;
            bool crossfade = false;
            for (int i = 1; i <= 1000; ++i) {
                const auto f = motion.sample(lead + (duration - lead) * i / 1000.f);
                const auto& g = f.genie;
                assert(g.topWidth <= g.botWidth + .01f && g.topWidth >= prev.genie.topWidth - .01f);
                assert(g.botWidth >= prev.genie.botWidth - .01f);
                assert(g.botY >= prev.genie.botY - .01f && f.app.height > 0.f);
                assert(g.blurPx >= 0.f && f.blurRadius == 0 && f.displayBlurRadius == 0);
                if (i == 1) assert(g.blurPx == g.initialBlurPx);
                else assert(g.blurPx <= prev.genie.blurPx + .01f);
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
            const auto deepTilt = atPhase(.89f);
            assert(deepTilt.genie.active && deepTilt.genie.topWidth < deepTilt.genie.botWidth);
            assert(deepTilt.genie.alpha == 1.f);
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
void checkSharedGatherDeadline() {
    const OpenAnchor anchor{430.f, kWidth * .5f, .02f * kHeight};
    OpenMotionConfig config{kWidth, kHeight, 1.f, 1.f, 116.f};
    config.cardTilt = true;
    config.hasGather = true;
    constexpr int64_t ms = 1'000'000;
    constexpr int64_t requested = 30'000 * ms;
    config.gatherStartNs = requested + 24 * ms;
    OpenMotion motion;
    for (const float scale : {.5f, 1.f, 2.f}) {
        config.timeScale = scale;
        motion.begin(config, anchor);
        const auto lead = static_cast<int64_t>((scale == .5f ? 75.f : scale == 1.f ? 130.f : 150.f) + 16.f) * ms;
        const int64_t reveal = config.gatherStartNs + lead;
        for (const int64_t firstFrame : {requested, config.gatherStartNs + 12 * ms, reveal}) {
            const auto start = motion.startNs(firstFrame, requested);
            assert(start == config.gatherStartNs);
            for (int64_t t = firstFrame; t <= reveal; t += ms) {
                const auto f = motion.sample(float(t - start) / float(ms));
                assert(f.app.alpha == 0.f && f.genie.alpha == 0.f && f.genie.blurPx == 0.f);
                assert(f.blurRadius == 0 && f.displayBlurRadius == 0);
            }
            const auto rising = motion.sample(float(reveal + 3 * ms - start) / float(ms));
            const auto later = motion.sample(float(reveal + 6 * ms - start) / float(ms));
            assert(rising.app.alpha > 0.f && later.app.alpha > rising.app.alpha);
            assert(rising.genie.blurPx == rising.genie.initialBlurPx &&
                   later.genie.blurPx == rising.genie.blurPx);
        }
        const int64_t coldFirstFrame = reveal + 120 * ms;
        auto start = motion.startNs(coldFirstFrame, requested);
        assert(start == coldFirstFrame - lead);
        assert(motion.sample(float(coldFirstFrame - start) / float(ms)).app.alpha == 0.f);
        assert(motion.sample(float(coldFirstFrame + 3 * ms - start) / float(ms)).app.alpha > 0.f);

        // Simulate Home's fixed lifetime with 60Hz sampling, even at 2x.
        // Fullscreen and overlay-free before its end callback, without a
        // large width/height change on the last frame before handoff.
        start = motion.startNs(requested + 5 * ms, requested);
        const float budget = motion.revealBudgetMs(start, requested);
        const auto end = requested + 420 * ms;
        assert(budget >= 90.f);
        const auto lastFrame = motion.sample(float(end - start) / float(ms), budget);
        const auto prevFrame = motion.sample(float(end - 17 * ms - start) / float(ms), budget);
        assert(lastFrame.app.width >= kWidth - .01f && lastFrame.app.height >= kHeight - .01f);
        assert(lastFrame.app.alpha == 1.f && !lastFrame.genie.active);
        assert(prevFrame.genie.blurPx == 0.f &&
               lastFrame.app.width - prevFrame.app.width < .005f * kWidth);
        for (int i = 1; i < 4; ++i) {
            const auto tail = motion.sample(float(end + i * 17 * ms - start) / float(ms), budget);
            assert(tail.app.width == lastFrame.app.width && !tail.genie.active);
        }
        const float delay = std::clamp(budget - 112.f, 0.f, 36.f);
        const auto afterHold = motion.sample(float(end - start) / float(ms) - delay, budget - delay);
        assert(afterHold.app.width == lastFrame.app.width && !afterHold.genie.active);
        assert(motion.revealBudgetMs(motion.startNs(requested + 415 * ms, requested), requested) < 90.f);
    }
    std::puts("OpenMotion passed synchronized clear gather, configured texture-only blur and cold starts");
}
void checkOpeningTempoRange() {
    const OpenAnchor anchor{430.f, kWidth * .5f, .02f * kHeight};
    OpenMotionConfig config{kWidth, kHeight, 1.f, 1.f, 116.f};
    config.cardTilt = true;
    config.hasGather = true;
    constexpr int64_t ms = 1'000'000;
    constexpr int64_t requested = 30'000 * ms;
    OpenMotion motion;
    for (const int64_t leadMs : {-10LL, 0LL, 12LL, 24LL, 40LL}) {
        config.gatherStartNs = requested + leadMs * ms;
        for (bool gather : {true, false}) {
            config.hasGather = gather;
            float prevTotal = 0.f;
            float prevReveal = 0.f;
            float prevGather = 0.f;
            for (int tick = 10; tick <= 40; ++tick) {
                config.timeScale = tick * .05f;
                motion.begin(config, anchor);
                // Compact runs begin at their first frame; v3 gather runs
                // can begin slightly before or after native request parsing.
                const auto start = gather ? motion.startNs(requested + 2 * ms, requested)
                                          : requested + 2 * ms;
                const float lead = config.gatherMs();
                const float reveal = motion.revealBudgetMs(start, requested);
                const float wallMs = (start - requested) / float(ms) + lead + reveal;
                assert(reveal > prevReveal && wallMs > prevTotal && wallMs <= 420.01f);
                assert(!gather || lead > prevGather);
                const auto end = motion.sample(lead + reveal, reveal);
                assert(!end.genie.active && end.app.alpha == 1.f);
                assert(std::abs(end.app.width - kWidth) < .01f);
                assert(std::abs(end.app.height - kHeight) < .01f);
                if (gather && leadMs == 24 && (tick == 10 || tick == 20 || tick == 40)) {
                    const auto expected = tick == 10 ? 125.f : tick == 20 ? 154.f : 230.f;
                    assert(std::abs(reveal - expected) < .01f);
                }
                prevTotal = wallMs;
                prevReveal = reveal;
                prevGather = lead;
            }
        }
    }
    std::puts("OpenMotion passed monotonic slider tempo, phase budgets and terminal live handoff");
}
void checkOpeningReferenceRate() {
    OpeningRate rate;
    assert(rate.iosPhase(0.f) == 0.f && rate.iosPhase(1.f) == 1.f);
    assert(rate.iosPhase(0.f, 2.f) == 0.f && rate.iosPhase(1.f, 2.f) == 1.f);
    assert(rate.iosPhase(.34f, 2.f, 600.f) < rate.iosPhase(.5f));
    assert(rate.iosPhase(.75f) > .87f);
    assert(rate.iosPhase(.15f, 2.f, 600.f) < rate.iosPhase(.15f));
    assert(std::abs(rate.iosPhase(3.f / 26.f) - .178f) < .001f);
    assert(std::abs(rate.iosPhase(5.f / 26.f) - .433f) < .001f);
    assert(std::abs(rate.iosPhase(.5f) - .735f) < .001f);
    const float early = rate.iosPhase(1.f / 26.f);
    const float middle = rate.iosPhase(5.f / 26.f) - rate.iosPhase(4.f / 26.f);
    const float late = rate.iosPhase(23.f / 26.f) - rate.iosPhase(22.f / 26.f);
    const float stop = 1.f - rate.iosPhase(25.f / 26.f);
    assert(early < middle && middle > late && late > stop);
    assert(1.f - rate.iosPhase(.999f) < .0001f);
    int32_t samples[OpeningRate::kIntervals + 1]{};
    for (int i = 0; i <= OpeningRate::kIntervals; ++i) {
        samples[i] = i * i * OpeningRate::kFixedScale /
                     (OpeningRate::kIntervals * OpeningRate::kIntervals);
    }
    assert(rate.set(samples) && rate.adjusted);
    assert(std::abs(rate.remap(.50f) - .25f) < .001f);
    float previous = 0.f;
    for (int i = 1; i <= 1000; ++i) {
        const float p = rate.iosPhase(i * .001f);
        assert(p >= previous && p <= 1.f);
        previous = p;
    }
    samples[25] = -1;
    assert(!rate.set(samples) && rate.adjusted && rate.remap(.5f) == .25f);
    OpenMotionConfig cfg{kWidth, kHeight, 2.f};
    cfg.cardTilt = true;
    OpenMotion def, adjusted;
    def.begin(cfg, {});
    cfg.openingRate = rate;
    adjusted.begin(cfg, {});
    assert(adjusted.durationMs() == def.durationMs());
    assert(adjusted.sample(.5f * adjusted.durationMs()).app.width <
           def.sample(.5f * def.durationMs()).app.width);
    assert(adjusted.sample(adjusted.durationMs()).app.height == kHeight);
    std::puts("Opening uses the reference pace by default and applies optional custom curves");
}

void checkOpenOverlapTrigger() {
    constexpr int64_t ms = 1'000'000;
    constexpr int64_t request = 10'000 * ms;
    OpenMotionConfig config{kWidth, kHeight, 2.f};
    config.cardTilt = config.hasGather = true;
    config.provenLeashMs = 615.f;
    config.gatherStartNs = request - 70 * ms;
    OpenMotion motion;
    int64_t previous = 0;
    for (int percent : {10, 50, 100}) {
        config.openTriggerPercent = percent;
        motion.begin(config, {});
        assert(std::abs(config.gatherMs() - 150.f * percent / 100.f) < .01f);
        const auto started = motion.startNs(request + 2 * ms, request);
        const float reveal = config.gatherMs();
        const float budget = motion.revealBudgetMs(started, request);
        const auto beginsAt = started + static_cast<int64_t>(std::round(reveal * ms));
        assert(beginsAt >= request + 2 * ms - 1000 && beginsAt >= previous - 1000);
        previous = beginsAt;
        assert(motion.sample(reveal, budget).app.alpha == 0.f);
        assert(motion.sample(reveal + 8.f, budget).app.alpha > 0.f);
        const auto end = motion.sample(reveal + budget + .01f, budget);
        assert(end.app.width == kWidth && !end.genie.active);
    }
    config.openTriggerPercent = 0;
    assert(config.gatherMs() == 166.f);
    config.hasGather = false;
    config.openTriggerPercent = 50;
    assert(config.gatherMs() == 0.f);
    std::puts("Opening partial overlap honors the earlier collapse clock and preserves terminal pose");
}

void checkVerifiedLeaseBudget() {
    constexpr int64_t second = 1'000'000'000;
    OpenLeashEvidence evidence;
    const OpenLeashSample first{true, true, 80, 2.f, 657.f, 663.f, 12.f};
    const OpenLeashSample secondOpen{true, true, 81, 3.f, 669.f, 674.f, 17.f};
    const OpenLeashSample shortest{true, true, 79, 4.f, 651.f, 660.f, 18.f};
    assert(evidence.safeMs(1 * second) == 0.f);
    assert(evidence.safeMs(1 * second, true) == 615.f);
    evidence.record(first, 1 * second);
    evidence.record(secondOpen, 2 * second);
    assert(evidence.safeMs(2 * second) == 0.f);
    assert(evidence.safeMs(2 * second, true) == 615.f);
    auto interrupted = shortest;
    interrupted.oemEnd = false;
    evidence.record(interrupted, 3 * second);
    assert(evidence.safeMs(3 * second) == 0.f);
    auto earlyLast = shortest;
    earlyLast.endMs += 60.f;
    evidence.record(earlyLast, 4 * second);
    assert(evidence.safeMs(4 * second) == 0.f);
    assert(evidence.safeMs(4 * second, true) == 615.f);
    evidence.record(shortest, 5 * second);
    assert(evidence.safeMs(5 * second) == 611.f); // 651ms last frame minus 40ms.
    assert(evidence.safeMs(5 * second) + 40.f <= shortest.endMs);
    assert(evidence.safeMs(610 * second) == 0.f);

    OpenMotionConfig config{kWidth, kHeight, 1.f, 1.f, 116.f};
    config.cardTilt = true;
    config.hasGather = true;
    config.gatherStartNs = 24'000'000;
    config.provenLeashMs = evidence.safeMs(5 * second);
    const OpenAnchor anchor{430.f, kWidth * .5f, .02f * kHeight};
    OpenMotion motion;
    motion.begin(config, anchor);
    assert(motion.durationMs() == 324.f);
    config.timeScale = 2.f;
    motion.begin(config, anchor);
    assert(motion.durationMs() == 611.f);
    const auto end = motion.sample(611.f);
    assert(end.app.width == kWidth && end.app.height == kHeight && !end.genie.active);
    config.cardTilt = false;
    motion.begin(config, anchor);
    assert(motion.durationMs() == 960.f);  // unchanged rectangular path
    config.cardTilt = true;
    OpenLeashEvidence cold;
    config.provenLeashMs = cold.safeMs(1 * second, true);
    constexpr int64_t requested = 1'000'000'000;
    config.gatherStartNs = requested + 24'000'000;
    motion.begin(config, anchor);
    const auto startNs = motion.startNs(requested + 5'000'000, requested);
    const auto budget = motion.revealBudgetMs(startNs, requested);
    assert(motion.durationMs() == 615.f && budget == 425.f);
    const auto stillMoving = motion.sample(300.f, budget);
    assert(stillMoving.app.width < .94f * kWidth && stillMoving.genie.active);
    assert(stillMoving.genie.botY > .30f * kHeight);
    assert(motion.sample(166.f + .75f * budget, budget).app.width < .995f * kWidth);
    const auto handoff = motion.sample(591.f, budget);
    assert(handoff.app.width == kWidth && !handoff.genie.active);
    config.provenLeashMs = 0.f;
    motion.begin(config, anchor);
    assert(motion.durationMs() == 420.f);

    auto shortLease = shortest;
    shortLease.lastMs = 470.f;
    shortLease.endMs = 477.f;
    evidence.record(shortLease, 6 * second);
    assert(evidence.safeMs(6 * second) == 0.f);  // Revoke, don't train on it.
    assert(evidence.safeMs(6 * second, true) == 446.f);
    evidence.record(first, 7 * second);
    assert(evidence.safeMs(7 * second) == 0.f);
    evidence.record(secondOpen, 8 * second);
    evidence.record(shortest, 9 * second);
    assert(evidence.safeMs(9 * second) == 611.f);
    auto interruptedPose = first;
    interruptedPose.oemEnd = false;
    interruptedPose.terminalPose = false;
    evidence.record(interruptedPose, 10 * second);
    assert(evidence.safeMs(10 * second) == 611.f);
    OpenLeashEvidence variable;
    auto recording = shortest;
    recording.lastMs = 573.f;
    recording.endMs = 580.f;
    recording.frames = 70;
    variable.record(recording, 1 * second);
    assert(variable.safeMs(1 * second, true) == 549.f);
    variable.record(first, 2 * second);
    variable.record(secondOpen, 3 * second);
    assert(variable.safeMs(3 * second, true) == 549.f);
    variable.record(shortest, 4 * second);
    assert(variable.safeMs(4 * second, true) == 627.f);  // 651 ms real callbacks minus margin.
    OpenLeashEvidence longLease;
    auto longOpen = shortest;
    longOpen.lastMs = 1265.f;
    longOpen.endMs = 1286.f;
    for (int i = 1; i <= 3; ++i) longLease.record(longOpen, i * second);
    config.provenLeashMs = longLease.safeMs(3 * second, true);
    motion.begin(config, anchor);
    assert(motion.durationMs() == 1240.f);
    for (int trigger : {10, 50, 100}) {
        config.openTriggerPercent = trigger;
        motion.begin(config, anchor);
        const int64_t now = 10'000'000'000LL;
        assert(motion.revealBudgetMs(now + 24'000'000LL, now) == 1000.f);
        assert(motion.sample(config.gatherMs() + 999.f, 1000.f).app.width <= kWidth);
        assert(motion.sample(config.gatherMs() + 1000.f, 1000.f).app.width == kWidth);
    }
    config.openTriggerPercent = 0;
    motion.begin(config, anchor);
    const float lead = config.gatherMs();
    const float reveal = motion.revealBudgetMs(10'024'000'000LL, 10'000'000'000LL);
    assert(reveal == 1000.f);
    const auto widthAt = [&](float t) { return motion.sample(lead + t * reveal, reveal).app.width; };
    const float tailStart = 1.f - 400.f / reveal;
    assert(widthAt(.05f) - widthAt(0.f) < widthAt(.15f) - widthAt(.10f));
    const float close = widthAt(tailStart);
    assert(close > .83f * kWidth && close < .89f * kWidth);
    const float p100 = widthAt(tailStart + 100.f / reveal);
    const float p200 = widthAt(tailStart + 200.f / reveal);
    const float p300 = widthAt(tailStart + 300.f / reveal);
    const float endWidth = widthAt(1.f);
    assert(p100 - close > p200 - p100 && p200 - p100 > p300 - p200 &&
           p300 - p200 > endWidth - p300);
    assert(endWidth == kWidth && endWidth - p300 > .002f * kWidth);
    assert(endWidth - p300 < .01f * kWidth);
    float previousWidth = 0.f;
    bool reachedLiveTail = false;
    for (int i = 0; i <= 1000; ++i) {
        const auto current = motion.sample(lead + i, reveal);
        assert(current.app.width + .02f >= previousWidth);
        previousWidth = current.app.width;
        if (!current.genie.active && current.app.width < kWidth - .1f) {
            // A sharp, rectangular pose is handed onto a visible live app;
            // completion can still keep changing actual app bounds.
            assert(current.app.alpha == 1.f && current.genie.blurPx == 0.f);
            assert(current.genie.topWidth == current.genie.botWidth);
            reachedLiveTail = true;
        }
    }
    assert(reachedLiveTail);
    assert(variable.safeMs(4 * second, false) == 611.f);
    std::puts("OpenMotion passed graded leash limits, expiry, recovery and visible 2x motion");
}
}  // namespace

static void checkShellContinuation() {
    OpenMotionConfig cfg{1440.f, 3200.f};
    cfg.timeScale = 2.f;
    cfg.cardTilt = cfg.hasGather = true;
    cfg.gatherStartNs = 1000000000LL;
    cfg.shellTaskId = 22;
    cfg.provenLeashMs = 615.f;
    OpenMotion m;
    for (int trigger : {10, 50, 100}) {
        cfg.openTriggerPercent = trigger;
        cfg.shellTail = false;
        m.begin(cfg, {});
        assert(m.durationMs() == 615.f); // a ticket alone cannot extend Home time
        cfg.shellTail = true;
        m.begin(cfg, {});
        float lead = cfg.gatherMs();
        assert(std::abs(m.durationMs() - lead - 1000.f) < .01f);
        assert(m.revealBudgetMs(1024000000LL, 1000000000LL) == 1000.f);
        const auto early = m.sample(lead + 260, 1000);
        assert(early.genie.active && early.genie.topWidth < early.genie.botWidth);
        assert(early.genie.blurPx > 0);
        float lastWidth = 0;
        int moving = 0;
        for (int frame = 0; frame <= 120; ++frame) {
            float ms = frame * (1000.f / 120);
            const auto pose = m.sample(lead + ms, 1000);
            assert(pose.app.width >= lastWidth - .01f);
            if (ms >= 420) {
                assert(!pose.genie.active && pose.genie.alpha == 0.f && pose.genie.blurPx == 0.f);
                assert(pose.app.alpha == 1.f && pose.genie.topWidth == pose.genie.botWidth);
                const float sx = pose.app.width / cfg.screenWidth;
                const float sy = sx;
                assert(std::abs(pose.app.height / cfg.screenHeight - sy) < .00001f);
                assert(std::abs(pose.app.stretchY * sx - sy) < .00001f);
                if (pose.app.width > lastWidth) ++moving;
            }
            lastWidth = pose.app.width;
        }
        assert(moving >= 68);
        assert(std::abs(m.sample(lead + 600, 1000).app.width / cfg.screenWidth - .8623f) < .00001f);
        assert(m.sample(lead + 900, 1000).app.width < cfg.screenWidth - 5.f);
        assert(lastWidth == cfg.screenWidth);
    }
    cfg.openTriggerPercent = 50;
    cfg.shellTail = true;
    float last = 0.f;
    for (int n = 1000; n <= 2000; n += 50) {
        cfg.timeScale = n / 1000.f;
        m.begin(cfg, {});
        const float ms = m.revealBudgetMs(1024000000LL, 1000000000LL, 12.f);
        assert(ms > last && (n == 1000 || ms - last < 45.f));
        last = ms;
        if (n == 1900) {
            assert(ms >= 920.f && ms <= 934.f);
            const float lead = cfg.gatherMs();
            assert(m.sample(lead + 400, ms).openingBackdropFraction > .5f);
            assert(m.sample(lead + 460, ms).openingBackdropFraction < .1f);
            const auto handoff = m.sample(lead + 534, ms);
            assert(handoff.openingBackdropFraction == 0.f && handoff.openingBackdropTail);
            assert(std::abs(handoff.app.width / cfg.screenWidth -
                            handoff.app.height / cfg.screenHeight) < .00001f);
            assert(handoff.app.stretchY == 1.f);
            assert(std::abs(handoff.app.width / cfg.screenWidth - .19f -
                            .81f * OpeningRate::slowWidth(534.f / ms, ms)) < .00001f);
        }
    }
    assert(last == 1000.f);
    cfg.shellTail = false;
    cfg.timeScale = 1.f;
    m.begin(cfg, {});
    assert(m.durationMs() == 324.f);
    std::puts("Shell continuation: continuous 1x-2x, uniform live window, clear backdrop before handoff");
}

int main() {
    checkShellContinuation();
    OpenMotionConfig config{1080.f, 2400.f};
    config.cardTilt = config.hasGather = true;
    config.openTriggerPercent = 50;
    OpenMotion motion;
    motion.begin(config, {});
    const float gather = config.gatherMs();
    constexpr float reveal = 240.f;
    assert(motion.sample(gather, reveal).openingBackdropFraction == 0.f);
    const auto emerging = motion.sample(gather + .15f * reveal, reveal);
    assert(emerging.genie.blurPx > 0.f && emerging.openingBackdropFraction == 0.f);
    const float rising = motion.sample(gather + .40f * reveal, reveal).openingBackdropFraction;
    assert(rising > 0.f && rising < 1.f);
    assert(motion.sample(gather + .60f * reveal, reveal).openingBackdropFraction == 1.f);
    checkOpenMotion();
    checkFunnel();
    checkSharedGatherDeadline();
    checkOpeningTempoRange();
    checkOpeningReferenceRate();
    checkOpenOverlapTrigger();
    checkVerifiedLeaseBudget();
    return 0;
}