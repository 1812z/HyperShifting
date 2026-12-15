#include "layer_transform.h"
#include "motion.h"

#include <cassert>
#include <cmath>
#include <cstdio>

namespace {
using namespace island;

float center(const WindowFrame& frame) {
    return frame.left + frame.width * .5f;
}

void checkReference() {
    // Punch-hole scaled from Xiaomi 17 Pro (74x74 on 1220x2656 -> 36x36 on 590x1280).
    MotionConfig config{590, 1280, {156, 13, 225, 50}, 225, 50, 295, 38, 36, 36, 1.f, false, false, true};
    Motion motion;
    const WindowFrame start{0, 0, 590, 1280, 45, 1};
    motion.begin(config, start);
    assert(motion.durationMs() == 333.f);

    float prevWidth = start.width;
    float maxStretch = 1.f;
    float maxAnchor = 0.f;
    int maxBlur = 0;
    int midBlur = 0;
    float firstSeedMs = -1.f;
    float firstTriggerMs = -1.f;
    for (int i = 0; i <= 20; ++i) {
        const float ms = 333.f * i / 20.f;
        const auto frame = motion.sample(ms, 1);
        LayerTransform tx;
        assert(makeLayerTransform(frame.app, 590, 1280, tx));
        if (i == 0) {
            assert(frame.preserveAppTransform && frame.app.width == start.width);
            assert(frame.blurRadius == 0 && !frame.triggerSeed && !frame.triggerExpand);
        } else if (i < 20) {
            assert(frame.app.width <= prevWidth + 0.5f);
            assert(frame.blurRadius >= 0 && frame.blurRadius <= 150);
            if (frame.app.height > 1.8f * frame.app.width) {
                assert(frame.app.radius < .45f * frame.app.width);
            }
            if (i == 10) midBlur = frame.blurRadius;
            maxBlur = std::max(maxBlur, frame.blurRadius);
            maxStretch = std::max(maxStretch, frame.app.stretchY);
            maxAnchor = std::max(maxAnchor, frame.app.cropAnchorY);
        }
        if (frame.triggerSeed && firstSeedMs < 0.f) firstSeedMs = ms;
        if (frame.triggerExpand && firstTriggerMs < 0.f) firstTriggerMs = ms;
        if (ms < 16.f) assert(!frame.triggerSeed);
        if (ms < 319.f) assert(!frame.triggerExpand);
        if (frame.triggerExpand) assert(frame.app.alpha == 0.f);
        if (ms >= 220.f && ms < 333.f) {
            assert(frame.app.top >= config.target.top);
        }
        // In deferExpand mode, Home keeps the flat element surface hidden on normal closes.
        assert(frame.element.alpha == 0.f);
        prevWidth = frame.app.width;
    }
    assert(midBlur > 0 && maxBlur >= midBlur);
    assert(maxStretch > 1.15f && maxAnchor > 0.99f);
    assert(firstSeedMs >= 20.f && firstSeedMs <= 45.f);
    assert(firstTriggerMs >= 319.f && firstTriggerMs <= 333.f);

    const auto absorbed = motion.sample(333, 1);
    assert(absorbed.app.alpha == 0 && absorbed.blurRadius == 0 &&
           absorbed.triggerSeed && absorbed.triggerExpand);
    assert(absorbed.element.alpha == 0.f);
    assert(std::abs(center(absorbed.app) - config.holeX) < .5f);
    assert(absorbed.app.width <= config.seedWidth);
    assert(absorbed.app.height <= config.seedHeight);

    // Fallback path (deferExpand=false): native-like APPEAR_EASE uniform expansion without slicing.
    config.deferExpand = false;
    motion.begin(config, start);
    float maxBounceW = 0.f;
    for (int ms = 400; ms <= 860; ms += 10) {
        const auto frame = motion.sample(static_cast<float>(ms), 0);
        assert(!frame.triggerExpand);
        assert(frame.element.contentWidth == 0.f);
        maxBounceW = std::max(maxBounceW, frame.element.width);
    }
    assert(maxBounceW > config.target.width * 1.03f);

    const auto settled = motion.sample(860, 0);
    assert(std::abs(settled.element.left - config.target.left) < .01f &&
           std::abs(settled.element.top - config.target.top) < .01f &&
           std::abs(settled.element.width - config.target.width) < .01f &&
           std::abs(settled.element.height - config.target.height) < .01f);
}

void checkDisplayBlurAndCorners() {
    MotionConfig config{1220, 2656, {363, 29, 441, 106}, 441, 106, 610, 82, 74, 74, 1.f, false, false, true};
    const WindowFrame start{207, 260, 807, 1741, 102, 1};
    for (bool spring : {false, true}) {
        config.spring = spring;
        for (float scale : {.5f, 1.f, 1.5f, 2.f}) {
            config.timeScale = scale;
            Motion motion;
            motion.begin(config, start);
            const float duration = motion.durationMs();
            assert(motion.sample(0, 1).displayBlurRadius == 40);
            assert(motion.sample(duration, 0).displayBlurRadius == 0);
            const auto mid = motion.sample(.5f * duration, 1);
            assert(mid.displayBlurRadius == 20 && mid.app.radius < start.radius);
            assert(motion.sample(.88f * duration, 0).displayBlurRadius <= 2);
            int previous = 40;
            for (int i = 1; i < 100; ++i) {
                const auto sample = motion.sample(.01f * i * duration, 1);
                assert(sample.displayBlurRadius <= previous && previous - sample.displayBlurRadius <= 1);
                previous = sample.displayBlurRadius;
                const auto frame = sample.app;
                if (std::max(frame.width, frame.height) > 106) {
                    assert(frame.radius <= .18f * std::min(frame.width, frame.height));
                }
            }
            for (float strength : {0.f, .5f, 1.f, 2.f}) {
                MotionConfig custom = config;
                custom.initialBlur = strength;
                motion.begin(custom, start);
                assert(std::abs(motion.sample(0, 1).displayBlurRadius - 40.f * strength) <= 1.f);
                assert(motion.sample(duration, 0).displayBlurRadius == 0);
                if (!strength) assert(motion.sample(duration * .3f, 1).blurRadius == 0);
            }
        }
    }
}

void checkHandoff() {
    // Xiaomi 17 Pro 1220x2656 with 74x74 punch-hole centered at (610, 82).
    MotionConfig config{1220, 2656, {363, 29, 441, 106}, 441, 106, 610, 82, 74, 74, 1.f, false, false, true};
    constexpr WindowFrame starts[] = {
        {558, 343, 674.75f, 1469, 80, 1}, {435, 368, 636, 1385, 80, 1},
        {-45.1f, 306, 733.1f, 1596, 80, 1}, {0, 0, 1220, 2656, 90, 1},
        {296, 158, 560, 895, 52, .42f, 1.5f, .15f, 0, 1.1f},
        {415, 29, 390, 106, 53, .1f},
    };
    for (bool defer : {true, false}) {
        config.deferExpand = defer;
        for (const auto& start : starts) {
            for (float scale : {.5f, 1.f, 1.5f, 2.f}) {
                config.timeScale = scale;
                Motion motion;
                motion.begin(config, start);
                const auto first = motion.sample(0, start.alpha);
                assert(first.preserveAppTransform && first.app.alpha == start.alpha);
                assert(first.app.left == start.left && first.app.stretchY == start.stretchY);
                assert(first.blurRadius == 0 && !first.triggerSeed && !first.triggerExpand);

                float prevCenterX = center(start);
                float prevTop = start.top;
                float maxBounceW = 0.f;
                int maxBlur1220 = 0;
                bool sawSeed = false;
                bool sawTrigger = false;
                for (int i = 1; i <= 108; ++i) {
                    const float ms = i * 1000.f / 120;
                    const auto frame = motion.sample(ms, 1);
                    LayerTransform app, element;
                    assert(makeLayerTransform(frame.app, 1220, 2656, app));
                    assert(makeLayerTransform(frame.element, 1220, 2656, element));
                    assert(frame.blurRadius >= 0 && frame.blurRadius <= 150);
                    maxBounceW = std::max(maxBounceW, frame.element.width);
                    maxBlur1220 = std::max(maxBlur1220, frame.blurRadius);
                    if (frame.triggerSeed) sawSeed = true;
                    if (frame.triggerExpand) {
                        assert(frame.app.alpha <= .001f);
                        sawTrigger = true;
                    }
                    if (!defer) assert(!frame.triggerSeed && !frame.triggerExpand);
                    if (defer && start.alpha == 1.f) assert(frame.element.alpha == 0.f);
                    if (i == 1 && frame.app.alpha > 0.f) {
                        assert(std::abs(center(frame.app) - prevCenterX) < .15f * 1220.f);
                        assert(std::abs(frame.app.top - prevTop) < .15f * 2656.f);
                    }
                    if (frame.app.alpha > 0.f && ms >= motion.durationMs() * .95f) {
                        assert(frame.app.top >= config.target.top);
                        assert(frame.app.width <= config.seedWidth + 2.f);
                    }
                    if (!defer && frame.app.alpha == 0) {
                        assert(frame.blurRadius == 0 && frame.element.top >= 0);
                        assert(element.crop.top == 0 && element.crop.left == 0 && element.crop.right == 1220);
                    }
                    prevCenterX = center(frame.app);
                    prevTop = frame.app.top;
                }
                assert(sawSeed == defer);
                assert(sawTrigger == defer);
                if (!defer) assert(maxBounceW > config.target.width * 1.03f);
                assert(maxBlur1220 > 0 || start.alpha < 1.f);
                const auto last = motion.sample(motion.durationMs() - 1, 1);
                assert(std::abs(center(last.app) - config.holeX) < 1.5f);
                assert(last.app.width <= config.seedWidth);
                const auto settled = motion.sample(880, 0);
                assert(settled.app.alpha == 0 && settled.blurRadius == 0);
                assert(settled.triggerExpand == defer);
                if (!defer) {
                    assert(settled.element.alpha == 1);
                    assert(std::abs(settled.element.width - 441.f) < .01f &&
                           std::abs(settled.element.height - 106.f) < .01f);
                    assert(std::abs(settled.element.left - 363.f) < .01f &&
                           std::abs(settled.element.top - 29.f) < .01f);
                } else {
                    assert(settled.element.alpha == 0.f);
                }
            }
        }
    }
}

void checkCardTiltToggle() {
    MotionConfig onConfig{1220, 2656, {363, 29, 441, 106}, 441, 106, 610, 82, 74, 74,
                          1.f, false, false, true, 1.f, true};
    const WindowFrame rightStart{800, 1100, 360, 780, 70, 1};
    const WindowFrame leftStart{60, 1100, 360, 780, 70, 1};

    Motion rightTilt, leftTilt, disabledTilt;
    rightTilt.begin(onConfig, rightStart);
    leftTilt.begin(onConfig, leftStart);

    float maxRightSkew = 0.f, minRightRot = 0.f;
    float minLeftSkew = 0.f, maxLeftRot = 0.f;
    float maxRightTaper = 0.f, maxRightSweep = 0.f, maxLeftSweep = 0.f;
    const float dur = rightTilt.durationMs();
    for (int i = 1; i < 40; ++i) {
        const float ms = dur * i / 40.f;
        const auto rf = rightTilt.sample(ms, 1);
        const auto lf = leftTilt.sample(ms, 1);
        LayerTransform rt, lt;
        assert(makeLayerTransform(rf.app, 1220, 2656, rt));
        assert(makeLayerTransform(lf.app, 1220, 2656, lt));
        maxRightSkew = std::max(maxRightSkew, rf.app.skewX);
        minRightRot = std::min(minRightRot, rf.app.rotationDeg);
        minLeftSkew = std::min(minLeftSkew, lf.app.skewX);
        maxLeftRot = std::max(maxLeftRot, lf.app.rotationDeg);
        if (i >= 6 && i <= 26) {
            assert(rf.genie.active && lf.genie.active);
            assert(rf.genie.topWidth < rf.genie.botWidth);
            assert(lf.genie.topWidth < lf.genie.botWidth);
            assert(rf.genie.topCenterX < rf.genie.botCenterX);
            assert(lf.genie.topCenterX > lf.genie.botCenterX);
            maxRightTaper = std::max(maxRightTaper, rf.genie.botWidth / rf.genie.topWidth);
            maxRightSweep = std::max(maxRightSweep, rf.genie.botCenterX - rf.genie.topCenterX);
            maxLeftSweep = std::max(maxLeftSweep, lf.genie.topCenterX - lf.genie.botCenterX);
        }
        if (i >= 24 && rf.genie.active) {
            assert(rf.genie.topWidth <= onConfig.seedWidth + .5f);
        }
    }
    assert(maxRightSkew > .20f && minRightRot < -4.f);
    assert(minLeftSkew < -.20f && maxLeftRot > 4.f);
    assert(maxRightTaper > 1.35f && maxRightSweep > 120.f && maxLeftSweep > 120.f);
    const auto settledRight = rightTilt.sample(dur - 1.f, 1);
    assert(std::abs(settledRight.app.skewX) < .01f &&
           std::abs(settledRight.app.rotationDeg) < .1f &&
           std::abs(center(settledRight.app) - onConfig.holeX) < 1.5f);

    MotionConfig offConfig = onConfig;
    offConfig.cardTilt = false;
    disabledTilt.begin(offConfig, rightStart);
    for (int i = 0; i <= 40; ++i) {
        const auto frame = disabledTilt.sample(dur * i / 40.f, 1);
        assert(frame.app.skewX == 0.f && frame.app.rotationDeg == 0.f && !frame.genie.active);
    }
}

void checkCustomRateCurve() {
    MotionConfig baselineCfg{1220, 2656, {363, 29, 441, 106}, 441, 106, 610, 82, 74, 74,
                             1.f, false, false, true, 1.f, true};
    MotionConfig customCfg = baselineCfg;
    customCfg.customRate = true;
    // Map normalized linear time t=0.50 to progress=0.25 (slower first half, faster finish).
    for (int i = 0; i <= 40; ++i) {
        const float t = i / 40.f;
        customCfg.rateSamples[i] = t <= .5f ? t * .5f : .25f + (t - .5f) * 1.5f;
    }

    const WindowFrame full{0, 0, 1220, 2656, 108, 1};
    Motion baseMotion, customMotion;
    baseMotion.begin(baselineCfg, full);
    customMotion.begin(customCfg, full);

    const float dur = customMotion.durationMs();
    assert(std::abs(dur - baseMotion.durationMs()) < 1e-3f);
    // At t=0.50*dur, customMotion matches baseline at t=0.25*dur.
    const auto baseAtQuarter = baseMotion.sample(dur * .25f, 1);
    const auto customAtHalf = customMotion.sample(dur * .50f, 1);
    assert(std::abs(customAtHalf.app.left - baseAtQuarter.app.left) < 1e-2f);
    assert(std::abs(customAtHalf.app.top - baseAtQuarter.app.top) < 1e-2f);
    assert(std::abs(customAtHalf.app.width - baseAtQuarter.app.width) < 1e-2f);
    assert(std::abs(customAtHalf.app.height - baseAtQuarter.app.height) < 1e-2f);
    assert(customAtHalf.seedOverlapMs < baseAtQuarter.seedOverlapMs);
    // At end, custom curve completes at target exactly like baseline.
    const auto customEnd = customMotion.sample(dur, 1);
    assert(customEnd.triggerExpand);
    assert(customEnd.app.alpha == 0.f);
}

void checkPositionBasedPreview() {
    MotionConfig config{1080, 2400, {253, 23, 528, 94}, 528, 94, 540, 70, 61, 61,
                        1.f, false, false, true};
    const WindowFrame start{105, 260, 800, 1778, 70, 1};
    const float startY = start.top + start.height * .5f;
    float previousAtOne = 0.f;
    for (float position : {.25f, .65f, .85f}) {
        config.seedPosition = position;
        float atOne = 0.f;
        for (float scale : {1.f, 2.f}) {
            config.timeScale = scale;
            Motion motion;
            motion.begin(config, start);
            const float duration = motion.durationMs();
            float firstSeed = -1.f;
            for (int i = 0; i <= 1000; ++i) {
                const float ms = duration * i / 1000.f;
                const auto frame = motion.sample(ms, 1.f);
                const float y = frame.app.top + frame.app.height * .5f;
                const float travelled = (startY - y) / (startY - config.holeY);
                if (frame.triggerSeed && firstSeed < 0.f) {
                    assert(travelled >= position && travelled - position < .015f);
                    assert(std::abs(frame.seedOverlapMs - std::max(60.f, .96f * duration - ms)) < .01f);
                    firstSeed = ms;
                }
                if (frame.triggerExpand) assert(frame.app.alpha <= .001f);
            }
            assert(firstSeed > 0.f);
            if (scale == 1.f) {
                atOne = firstSeed;
                assert(atOne > previousAtOne);
            } else {
                assert(std::abs(firstSeed - atOne * 2.f) < .1f);
            }
        }
        previousAtOne = atOne;
    }

    // During a reversal the start centre can already coincide with the cutout.
    config.seedPosition = .5f;
    Motion reversed;
    const WindowFrame alreadyAtHole{405, 23, 270, 94, 47, .6f};
    reversed.begin(config, alreadyAtHole);
    bool sawSeed = false;
    for (int ms = 1; ms <= reversed.durationMs(); ++ms) {
        const auto frame = reversed.sample(static_cast<float>(ms), 1.f);
        if (!frame.triggerSeed) continue;
        assert(frame.app.width <= (alreadyAtHole.width + config.seedWidth) * .5f);
        sawSeed = true;
        break;
    }
    assert(sawSeed);
}
}  // namespace

int main() {
    checkReference();
    checkDisplayBlurAndCorners();
    checkHandoff();
    checkCardTiltToggle();
    checkCustomRateCurve();
    checkPositionBasedPreview();
    std::puts("Motion passed reference landmarks, position preview, tilt toggle, custom rate curve, handoff geometry and reversal");
}
