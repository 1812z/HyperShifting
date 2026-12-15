#include "motion.h"

#include <algorithm>
#include <cmath>

#include "ios_profile.h"

namespace island {
namespace {

constexpr float kSeedTriggerU = .08f;
constexpr float kExpandTriggerU = .88f;
// SystemUI can finish Home's remote transition as soon as it expands the island.
constexpr float kAppAbsorbedU = .96f;
constexpr float kHandoffFraction = .12f;

struct SpringState {
    float x, v;
};

SpringState springStep(float x0, float v0, float xf, float zeta, float response, float dt) {
    if (!(dt > 0.f)) return {x0, v0};
    const float w0 = 6.283185307f / response;
    const float dx = x0 - xf;
    if (zeta < .999f) {
        const float wd = w0 * std::sqrt(1.f - zeta * zeta);
        const float e = std::exp(-zeta * w0 * dt);
        const float c = std::cos(wd * dt);
        const float s = std::sin(wd * dt);
        const float A = dx;
        const float B = (v0 + zeta * w0 * dx) / wd;
        return {
            xf + e * (A * c + B * s),
            e * ((-zeta * w0 * A + wd * B) * c + (-wd * A - zeta * w0 * B) * s),
        };
    }
    const float e = std::exp(-w0 * dt);
    const float A = dx;
    const float B = v0 + w0 * dx;
    return {xf + e * (A + B * dt), e * (B - w0 * (A + B * dt))};
}

float mix(float a, float b, float fraction) {
    return a + (b - a) * fraction;
}

float unit(float value) {
    return std::clamp(value, 0.f, 1.f);
}

float smooth(float start, float end, float value) {
    const float p = unit((value - start) / (end - start));
    return p * p * (3.f - 2.f * p);
}

float springScale(float phase) {
    constexpr float damping = profile::kDampingRatio;
    static_assert(damping > 0 && damping < 1);
    const float omegaT = 6.283185307f * phase * profile::kDurationMs /
                         (1000.f * profile::kResponseSeconds);
    const float damped = std::sqrt(1.f - damping * damping);
    const float remaining = std::exp(-damping * omegaT) * (std::cos(omegaT * damped) +
            damping * std::sin(omegaT * damped) / damped);
    const float end = profile::kSamples[profile::kIntervals].scale;
    return mix(end, 1.f, remaining);
}

}  // namespace

void Motion::begin(const MotionConfig& config, const WindowFrame& start) {
    config_ = config;
    start_ = start;
    // Preserve some travel for an interrupted open that is already very small.
    phase_ = std::min(.75f, profile::phaseForScale(start.width / config.screenWidth));
    const float dx = (start.left + start.width * .5f - config.holeX) / config.screenWidth;
    const float excursion = dx > 0.f ? .125f : .081f;
    side_ = std::copysign(unit((std::abs(dx) - .025f) / (excursion - .025f)), dx);
}

float Motion::durationMs() const {
    return (1.f - phase_) * profile::kDurationMs * config_.timeScale;
}

float Motion::rateAt(float uLinear) const {
    const float x = unit(uLinear);
    if (!config_.customRate) return x;
    constexpr int kIntervals = 40;
    const float pos = x * kIntervals;
    const int idx = std::min(static_cast<int>(pos), kIntervals - 1);
    const float frac = pos - idx;
    return unit(mix(config_.rateSamples[idx], config_.rateSamples[idx + 1], frac));
}

float Motion::rateInverse(float targetU) const {
    const float target = unit(targetU);
    if (!config_.customRate) return target;
    constexpr int kIntervals = 40;
    if (target <= config_.rateSamples[0]) return 0.f;
    for (int i = 1; i <= kIntervals; ++i) {
        const float y1 = config_.rateSamples[i];
        if (y1 >= target) {
            const float y0 = config_.rateSamples[i - 1];
            const float span = y1 - y0;
            const float frac = span <= 1e-6f ? 0.f : (target - y0) / span;
            return (i - 1 + frac) / kIntervals;
        }
    }
    return 1.f;
}

WindowFrame Motion::appAt(float time, GenieWarp* genie) const {
    if (genie) *genie = {};
    const auto& c = config_;
    const float t = unit(time / profile::kDurationMs);
    if (t <= phase_) return start_;

    // Converge inside the physical punch-hole so zero bright fringe spills out.
    const float suctionH = std::clamp(c.seedHeight * .90f, 8.f, c.target.height);
    const float suctionW = std::clamp(c.seedWidth * .90f, suctionH, c.target.width);
    const float holeTop = std::clamp(c.holeY - suctionH * .5f,
                                     c.target.top,
                                     c.target.top + std::max(0.f, c.target.height - suctionH));
    if (t >= 1.f) {
        return {c.holeX - suctionW * .5f, holeTop, suctionW, suctionH,
                suctionH * .5f, 0.f, 0.f, 1.f, 0.f, 1.f};
    }

    const float u = unit((t - phase_) / std::max(1.f - phase_, 1e-4f));
    constexpr float lastVisible = 1.f - 1.f / profile::kIntervals;
    const auto iosSample = profile::sample(std::min(t, lastVisible));
    const float baseScale = c.spring ? springScale(phase_) : profile::sample(phase_).scale;
    const float endScale = c.spring ? springScale(1.f) : profile::sample(lastVisible).scale;
    const float curScale = c.spring ? springScale(t) : iosSample.scale;
    const float iosProg = unit((baseScale - curScale) / std::max(baseScale - endScale, .05f));
    const float squeeze = std::max(iosProg, smooth(0.f, .60f, u));
    // Squeeze horizontal width well inside the emerging capsule before top contact so side-swiped
    // card corners never protrude beyond the capsule or flatten into a 1:1 square.
    const float neckW = std::min(start_.width,
            std::max(suctionW, std::min(c.screenWidth * .100f, c.target.width * .28f)));
    const float midWidth = mix(start_.width, neckW, squeeze);
    const float width = mix(midWidth, suctionW, smooth(.30f, .88f, u));

    // Stretch vertically during ascent & suction, delaying height crop until inside the capsule.
    const float iosStretch = std::clamp(
            std::max(iosSample.stretchY, 1.f + .26f * smooth(.08f, .55f, u)), 1.f, 1.26f);
    const float stretch = std::clamp(
            mix(mix(start_.stretchY, iosStretch, smooth(0.f, .24f, u)), 1.f, smooth(.80f, .98f, u)),
            .5f, 1.35f);

    const float naturalH = width * (start_.height / std::max(start_.width, 1.f)) *
                           (stretch / std::max(start_.stretchY, 1e-3f));
    const float cropP = smooth(.68f, .96f, u);
    const float height = mix(std::max(suctionH, naturalH), suctionH, cropP);
    const float anchor = mix(start_.cropAnchorY, 1.f, smooth(0.f, .30f, u));

    const float startCenter = start_.left + start_.width * .5f;
    const float topCenterX = mix(startCenter, c.holeX, smooth(0.f, .54f, u));

    // Full-screen starts follow the measured miniature detach before entering the punch-hole;
    // top eases cleanly after width narrows so card top stays narrower than the capsule.
    const float detachWeight = unit((start_.width / std::max(c.screenWidth, 1.f) - .75f) / .15f);
    const float detachTop = std::max(start_.top, iosSample.offsetY * c.screenHeight);
    const float baseTop = mix(start_.top, holeTop, smooth(.06f, .65f, u));
    const float top = std::max(baseTop, mix(baseTop, detachTop, detachWeight * (1.f - smooth(.44f, .65f, u))));

    float rotation = start_.rotationDeg * (1.f - smooth(0.f, .40f, u));
    float skewX = 0.f;
    float topDx = height * .5f * std::sin(rotation * 0.01745329252f);
    float topPin = 1.f;
    if (c.cardTilt && side_ != 0.f) {
        const float shapedSide = std::copysign(std::pow(std::abs(side_), .60f), side_);
        const float genieWeight = smooth(.05f, .34f, u) * (1.f - smooth(.58f, .90f, u));
        rotation += -6.0f * shapedSide * genieWeight;
        skewX = .28f * shapedSide * genieWeight;
        const float angle = rotation * 0.01745329252f;
        topDx = (std::sin(angle) - std::cos(angle) * skewX) * height * .5f;
        topPin = smooth(.12f, .45f, u);
    }
    const float centerX = topCenterX - topPin * topDx;

    // Scale the handoff corners with the card. Only round off the last, occluded
    // slice once both axes are close to the cutout, also on a reversed open.
    const float shortSide = std::min(width, height);
    const float initialRatio = start_.radius / std::max(1.f, std::min(start_.width, start_.height));
    const float cardRatio = mix(initialRatio, .17f, smooth(0.f, .58f, u));
    const float remaining = std::max(width / suctionW, height / suctionH);
    const float tucked = (1.f - smooth(1.f, 1.55f, remaining)) * smooth(.78f, .96f, u);
    const float radius = shortSide * mix(std::min(.5f, cardRatio), .5f, tucked);

    // Dissolve inside the 74x74 punch-hole right as the real native island expands on top.
    const float handoffAlpha = mix(start_.alpha, 1.f, smooth(0.f, kHandoffFraction, u));
    const float fadeOut = 1.f - smooth(.74f, kAppAbsorbedU, u);
    const float alpha = handoffAlpha * fadeOut;

    if (genie && c.cardTilt && alpha > 0.f) {
        const float funnel = smooth(.02f, .24f, u) * (1.f - smooth(.74f, .96f, u));
        const float genieTopCX = mix(startCenter, c.holeX, smooth(0.f, .44f, u));
        const float genieBotCX = mix(startCenter, c.holeX, smooth(.18f, .86f, u));
        const float topW = std::clamp(mix(width, std::max(suctionW, width * .58f), funnel),
                                      suctionW, std::min(start_.width, width));
        const float botW = std::clamp(mix(width, std::min(start_.width, width * 1.22f), funnel),
                                      topW, c.screenWidth);
        genie->active = true;
        genie->topY = top;
        genie->botY = top + height;
        genie->topCenterX = genieTopCX;
        genie->topWidth = topW;
        genie->botCenterX = genieBotCX;
        genie->botWidth = botW;
        genie->radius = radius;
        genie->alpha = alpha;
        genie->cropAnchorY = anchor;
        genie->stretchY = stretch;
    }

    return {centerX - width * .5f, top, width, height, radius, alpha, rotation, anchor, 0.f, stretch,
            skewX};
}

WindowFrame Motion::islandAt(float time) const {
    const auto& c = config_;
    if (c.deferExpand) {
        return {c.target.left, c.target.top, c.target.width, c.target.height,
                c.target.height * .5f, 0.f, 0.f, 0.f, c.target.width, 1.f};
    }

    // Fallback path when nativeAlpha or legacy SystemUI disables deferred native expansion:
    // uniform full-width scaling (never center-crop) out of the punch-hole with Q-bounce.
    const float startTimeMs = phase_ * profile::kDurationMs;
    const float flightSpanMs = std::max(profile::kDurationMs - startTimeMs, 1.f);
    const float triggerMs = startTimeMs + kExpandTriggerU * flightSpanMs;
    const float uFlight = unit((time - startTimeMs) / flightSpanMs);
    const float alpha = smooth(.70f, .95f, uFlight);
    const float tau = std::max(0.f, (time - triggerMs) / 1000.f);

    const float startW = std::min(c.target.width, std::max(c.seedWidth, 8.f));
    const float startH = std::min(c.target.height, std::max(c.seedHeight, 8.f));
    const float destW = c.target.width;
    const float destH = c.target.height;
    const float destCX = c.target.left + c.target.width * .5f;
    const float destCY = c.target.top + c.target.height * .5f;

    float pw = startW, ph = startH, px = c.holeX, py = c.holeY;
    if (tau > 0.f) {
        pw = springStep(startW, 0.f, destW, .70f, .50f, tau).x;
        ph = springStep(startH, 0.f, destH, .70f, .50f, tau).x;
        px = springStep(c.holeX, 0.f, destCX, .70f, .50f, tau).x;
        py = springStep(c.holeY, 0.f, destCY, .70f, .50f, tau).x;
        const float settle = smooth(.48f, .56f, tau);
        pw = mix(pw, destW, settle);
        ph = mix(ph, destH, settle);
        px = mix(px, destCX, settle);
        py = mix(py, destCY, settle);
    }
    pw = std::clamp(pw, std::min(startW, destW), c.screenWidth * .92f);
    ph = std::clamp(ph, 8.f, std::min(pw, c.screenHeight * .25f));
    const float top = std::max(0.f, py - ph * .5f);
    return {px - pw * .5f, top, pw, ph, ph * .5f, alpha, 0.f, 0.f, 0.f, 1.f};
}

FlightFrame Motion::sample(float elapsedMs, float originalAlpha) const {
    const auto& c = config_;
    const float duration = durationMs();
    const float clampedElapsed = std::max(0.f, elapsedMs);
    float time = clampedElapsed / c.timeScale + phase_ * profile::kDurationMs;
    if (!c.deferExpand && elapsedMs >= duration) {
        const float startTimeMs = phase_ * profile::kDurationMs;
        const float flightSpanMs = std::max(profile::kDurationMs - startTimeMs, 1.f);
        const float triggerMs = startTimeMs + kExpandTriggerU * flightSpanMs;
        const float tail = std::max(triggerMs + 560.f - profile::kDurationMs, 1.f);
        const float budget = std::min(tail, std::max(1.f, (860.f - duration) / c.timeScale));
        const float elapsed = (elapsedMs - duration) / c.timeScale;
        time = budget >= tail ? profile::kDurationMs + elapsed
                              : profile::kDurationMs + elapsed * (tail / budget);
    }
    const float startTimeMs = phase_ * profile::kDurationMs;
    const float flightSpanMs = std::max(profile::kDurationMs - startTimeMs, 1.f);
    const float uLinear = unit((time - startTimeMs) / flightSpanMs);
    const float uFlight = time <= profile::kDurationMs ? rateAt(uLinear) : 1.f;
    const float appTime = startTimeMs + uFlight * flightSpanMs;
    const float islandTime = time <= profile::kDurationMs ? appTime : time;
    GenieWarp genie{};
    FlightFrame output{appAt(appTime, &genie), islandAt(islandTime), genie};
    output.seedSide = side_;
    const float absorbT = c.customRate ? rateInverse(kAppAbsorbedU) : kAppAbsorbedU;
    const float seedT = c.customRate ? rateInverse(kSeedTriggerU) : kSeedTriggerU;
    bool reachedSeed = uFlight >= kSeedTriggerU;
    float remainingMs = std::max(0.05f, absorbT - seedT) * duration;
    if (c.seedPosition > 0.f) {
        const float startCenterY = start_.top + start_.height * .5f;
        const float centerY = output.app.top + output.app.height * .5f;
        const float travel = startCenterY - c.holeY;
        // A reversal can already be centred on the hole. Use its remaining shrink distance.
        const float position = travel > std::max(8.f, c.seedHeight * .5f)
                ? (startCenterY - centerY) / travel
                : (start_.width - output.app.width) / std::max(1.f, start_.width - c.seedWidth);
        reachedSeed = position >= c.seedPosition;
        remainingMs = absorbT * duration - clampedElapsed;
    }
    output.seedOverlapMs = std::max(60.f, remainingMs);
    output.triggerExpand = c.deferExpand && elapsedMs > 0.f &&
                           (uFlight >= kAppAbsorbedU || elapsedMs >= duration);
    output.triggerSeed = c.deferExpand && elapsedMs > 0.f && (reachedSeed || output.triggerExpand);
    if (elapsedMs <= 0.f) {
        output.app = start_;
        output.genie.active = false;
        output.preserveAppTransform = true;
    }
    const float handoff = kHandoffFraction * profile::kDurationMs * c.timeScale;
    if (c.nativeAlpha) {
        output.app.alpha = unit(originalAlpha);
        output.genie.alpha = output.app.alpha;
        output.element.alpha = 1.f - output.app.alpha;
    } else if (start_.alpha < 1.f && elapsedMs < handoff) {
        // Carry the partially visible element smoothly out of a reversed open.
        const float blend = smooth(0.f, handoff, elapsedMs);
        const auto& app = output.app;
        auto& pill = output.element;
        if (c.deferExpand) {
            pill = app;
            pill.contentWidth = 0.f;
            pill.stretchY = 1.f;
            pill.alpha = (1.f - start_.alpha) * (1.f - blend);
        } else {
            pill.left = mix(app.left, pill.left, blend);
            pill.top = mix(app.top, pill.top, blend);
            pill.width = mix(app.width, pill.width, blend);
            pill.height = mix(app.height, pill.height, blend);
            pill.radius = mix(app.radius, pill.radius, blend);
            pill.rotationDeg = mix(app.rotationDeg, 0.f, blend);
            pill.skewX = mix(app.skewX, 0.f, blend);
            pill.contentWidth = 0.f;
            pill.stretchY = 1.f;
            pill.alpha = std::max(1.f - app.alpha, pill.alpha * blend);
        }
    }
    if (time < profile::kDurationMs && c.initialBlur > 0.f) {
        // Ease continuously from release. Home may stop submitting frames at the
        // expand signal, so the remaining blur must already be negligible there.
        const float focus = 1.f - smooth(0.f, 1.f, uFlight);
        const float radius = 7.5f * c.screenWidth / profile::kReferenceWidth *
                             (1.73205f / .668f) * c.initialBlur * focus;
        output.displayBlurRadius = std::clamp(static_cast<int>(std::round(radius)), 0, 150);
        if (output.app.alpha > 0.f && !output.preserveAppTransform) {
            // The legacy content-only fallback operates in unscaled source pixels.
            const float scale = std::clamp(output.app.width / c.screenWidth, .15f, 1.f);
            output.blurRadius = std::clamp(static_cast<int>(std::round(radius / scale)), 0, 150);
        }
    }
    return output;
}

}  // namespace island
