#include "open_motion.h"

#include <algorithm>
#include <cmath>

#include "ios_profile.h"

namespace island {
namespace {

constexpr float kOpenDurationMs = 480.f;
// Home owns the opening WM leash and its frame cadence. Our tree doesn't
// expose a verified duration setter, so do not promise the nominal duration
// of the returning path. Target fullscreen before Home can take over.
constexpr float kOpeningBaseMaxMs = 420.f;
// The request is for visible window motion only. The absolute Home budget
// additionally covers gather and bounded capture readiness, when observed.
constexpr float kOpeningRequestedWindowMs = 1000.f;
constexpr float kOpeningProvenTransitionMaxMs = 1240.f;
constexpr float kOpeningOneXMs = 324.f;
// Expanded 9262 openings on the verified frame path retained callbacks
// for 643–701 ms on-device. Leave a margin instead of waiting for training
// on every launcher restart. Compact and unverified routes are not seeded.
constexpr float kOpeningVerifiedExpandedMs = 615.f;
constexpr int64_t kLeaseEvidenceAgeNs = 10LL * 60 * 1'000'000'000;

float openingTargetMs(float scale, float provenLeashMs) {
    const float s = std::clamp(scale, .5f, 2.f);
    const float max = std::clamp(provenLeashMs, kOpeningBaseMaxMs, kOpeningProvenTransitionMaxMs);
    return s <= 1.f ? 240.f + (s - .5f) * (kOpeningOneXMs - 240.f) * 2.f
                    : kOpeningOneXMs + (s - 1.f) * (max - kOpeningOneXMs);
}
constexpr float kOpenDecayK = 0.6f;

constexpr float kStartWidth = 0.28f;
constexpr float kStartAspect = 1.28f;
constexpr float kAspectEndU = 0.16f;
constexpr float kDefaultStartTopRatio = 0.020f;
constexpr float kMaxStartTopRatio = 0.045f;
constexpr float kDetachPeakTopRatio = 0.082f;
constexpr float kDetachPeakNorm = 0.416f;
constexpr float kCardRadiusRatio = 0.092f;
constexpr float kBlurStartU = 0.03f;
constexpr float kBlurEndU = 0.54f;
constexpr float kBlurStrengthPx = 11.5f;
constexpr float kElementFadeStartMs = 45.f;
constexpr float kElementFadeEndMs = 105.f;

float mix(float a, float b, float fraction) {
    return a + (b - a) * fraction;
}

float unit(float value) {
    return std::clamp(value, 0.f, 1.f);
}

float smooth(float edge0, float edge1, float x) {
    const float t = unit((x - edge0) / (edge1 - edge0));
    return t * t * (3.f - 2.f * t);
}

// Smooth iOS-style asymptotic ease-out over 480 ms (aligned to 27297645483-1-192.mp4
// f390-f405): fast initial launch, strictly monotonically decreasing velocity,
// with both velocity and acceleration reaching 0 at u=1.
float progress(float t) {
    const float u = unit(t);
    const float rem = 1.f - u;
    return 1.f - rem * rem * rem * std::exp(-kOpenDecayK * u);
}

// The lower edge leads, then the neck catches up before the snapshot gives
// way to the live surface. The live card always tracks the same bounding box
// so a renderer/capture failure cannot leave a hole in the transition.
FlightFrame sampleOpeningFunnel(const OpenMotionConfig& c, const OpenAnchor& anchor, float u,
                               float revealMs, float revealDurationMs) {
    const float w = c.screenWidth;
    const float h = c.screenHeight;
    const float holeBottom = c.holeY + c.holeHeight * .5f;
    const float start = holeBottom > 0.f ? std::clamp(holeBottom, .02f * h, .055f * h)
                                         : std::clamp(anchor.islandTop, .02f * h, .045f * h);
    const float fromX = c.holeX > 0.f ? c.holeX : (anchor.centerX > 0.f ? anchor.centerX : w * .5f);
    // Reference clip at 30 fps: the upper edge moves down to about .14H
    // first, while the lower edge rapidly pulls the picture down. Width and
    // the upper edge then continue moving after the lower edge nearly settles.
    const float geometry = unit(u / .96f);
    const float expansion = 1.f - std::pow(1.f - geometry, 1.65f);
    const float relax = smooth(.04f, .31f, u) * (1.f - smooth(.59f, .96f, u));
    // The Shell continuation has no capture or screenshots. Finish the neck,
    // projection and self-blur while Home still owns the incoming task.
    const float tailStyle = c.shellTail ? smooth(430.f, 540.f, revealDurationMs) : 0.f;
    const float live = tailStyle * smooth(225.f, 390.f, revealMs);
    const float sx = c.shellTail ? .19f + .81f * OpeningRate::slowWidth(
            c.openingRate.remap(revealMs / revealDurationMs), revealDurationMs) : 1.f;
    // The live foreground should never be stretched vertically. Keep the
    // initial projection shape; converge to a uniformly scaled app below.
    const float sy = sx;
    const float space = 1.f - sy;
    const float liveTop = std::min(.14f, space * (.42f - .30f * space)) * h;
    const float width = w * mix(mix(.19f, 1.f, expansion) - .024f * relax, sx, live);
    const float inset = .028f * h * relax;
    const float headDrop = smooth(0.f, .15f, u) * (1.f - smooth(.16f, .91f, u));
    const float top = mix(start * (1.f - smooth(.22f, .96f, u)) + .100f * h * headDrop
                          + .35f * inset, liveTop, live);
    // Smooth the initial derivative to give the asynchronous projection
    // a usable first pose, then let the bottom move ahead of the width.
    const float fall = unit(1.065f * geometry * geometry / (geometry + .065f));
    // Emerge as a short vertical strip, not a horizontal card. Let the
    // lower edge lead without changing the reference clock or final pose.
    const float seedHeight = .19f * w * 1.23f;
    const float bottom = h - (h - start - seedHeight) * std::pow(1.f - fall, 4.5f) - 1.65f * inset;
    const float height = mix(bottom - top, sy * h, live);
    const float cx = mix(std::clamp(fromX, .4f * w, .6f * w), w * .5f, mix(expansion, 1.f, live));
    const float screenCorner = c.screenCornerRadius > 0.f ? c.screenCornerRadius : .095f * w;
    const float radius = std::min({width * .5f, height * .5f, mix(.085f * w, screenCorner, mix(expansion, 1.f, live))});
    const float alpha = smooth(0.f, std::min(35.f * c.scale(), .19f * revealDurationMs), revealMs);
    // The incoming window starts already out of focus at the exact setting.
    // Clear it well before the overlay blends into the sharp live app.
    const float peak = std::clamp(c.initialBlur * w * .020f, 0.f, 150.f);
    const float blur = alpha > 0.f ? peak * (1.f - smooth(.10f, .78f, u)) * (1.f - live) : 0.f;

    FlightFrame out{};
    // Count from the actual reveal, not the click or the outgoing card.
    const float stockBackdrop = smooth(.20f, .58f, revealMs / revealDurationMs);
    // Blur belongs to Home's wrapper. Ease to clear before Shell owns the task.
    const float handoffBackdrop = smooth(.20f * revealDurationMs, .33f * revealDurationMs, revealMs)
            * (1.f - smooth(360.f, 480.f, revealMs));
    out.openingBackdropFraction = mix(stockBackdrop, handoffBackdrop, tailStyle);
    out.openingBackdropTail = tailStyle == 1.f;
    out.app = {cx - .5f * width, top, width, height, radius, alpha, 0.f, 0.f, 0.f, 1.f, 0.f};
    // Close the top/bottom width difference before blending into the live app.
    const float taper = mix(.055f, .24f, smooth(0.f, .24f, u)) * (1.f - smooth(.38f, .91f, u));
    const float neck = width * (1.f - taper * (1.f - live));
    // During deliberately slowed openings the final geometry is already
    // rectangular and sharp. Blend onto the live app sooner, in the same
    // transaction, rather than redraw captured pixels through the slow tail.
    // The live surface still samples the full opening curve to its deadline.
    const float slow = unit(c.scale() - 1.f);
    const float overlayEnd = mix(.985f, .955f, slow);
    const float fade = mix(1.f - smooth(.91f, overlayEnd, u),
                           1.f - smooth(390.f, 420.f, revealMs), tailStyle);
    // Do not request the display blur layer in this mode. It would blur
    // everything behind the app, including the outgoing notification.
    out.genie = {fade > 0.f, top, top + height, cx, neck, cx, width, radius, alpha * fade,
                 0.f, 1.f, true, blur, peak};
    return out;
}

}  // namespace

void OpenLeashEvidence::record(const OpenLeashSample& s, int64_t now) {
    if (!s.oemEnd || now <= 0) return; // No timeout, cancellation, or app switch evidence.
    if (!(s.frames >= 24 && s.firstMs >= 0.f && s.firstMs <= 80.f &&
          s.lastMs >= s.firstMs && s.lastMs <= s.endMs && s.endMs - s.lastMs <= 50.f &&
          s.endMs <= 1420.f && s.longestGapMs <= 55.f)) return;
    // A real early OEM end is a ceiling, not proof that every follow-up
    // needs the generic 420 ms schedule. Keep a bounded measured fallback.
    constexpr float verifiedSafetyMs = 24.f;
    if (s.lastMs < kOpeningVerifiedExpandedMs + verifiedSafetyMs) {
        shortBudgetMs_ = std::clamp(s.lastMs - verifiedSafetyMs,
                                    kOpeningBaseMaxMs, kOpeningVerifiedExpandedMs);
        shortLeaseAt_ = now;
    }
    if (s.lastMs < 520.f || !s.terminalPose) {
        if (shortLeaseAt_ == now) samples_ = next_ = 0;
        return;
    }
    if (!lastRecorded_ || now < lastRecorded_ || now - lastRecorded_ > kLeaseEvidenceAgeNs) {
        samples_ = next_ = 0;
    }
    recentSpans_[next_] = s.lastMs;
    next_ = (next_ + 1u) % recentSpans_.size();
    samples_ = std::min(samples_ + 1u, 3u);
    lastRecorded_ = now;
}

float OpenLeashEvidence::safeMs(int64_t now, bool verifiedExpanded) const {
    if (now <= 0) return 0.f;
    if (samples_ < 3 || now < lastRecorded_ || now - lastRecorded_ > kLeaseEvidenceAgeNs) {
        const bool recentShort = shortLeaseAt_ && now >= shortLeaseAt_ &&
                                 now - shortLeaseAt_ <= kLeaseEvidenceAgeNs;
        if (!verifiedExpanded) return 0.f;
        if (recentShort) return shortBudgetMs_;
        // Do not penalize the first or second ordinary sample during warm-up.
        // An old sample from another session is not proof of a longer lease.
        if (lastRecorded_ && (now < lastRecorded_ || now - lastRecorded_ > kLeaseEvidenceAgeNs)) {
            return 0.f;
        }
        return kOpeningVerifiedExpandedMs;
    }
    // Use the shortest of the last three qualified callback spans, with
    // a margin of roughly three 120 Hz frames on the verified route.
    const float shortest = *std::min_element(recentSpans_.begin(), recentSpans_.end());
    const float margin = verifiedExpanded ? 24.f : 40.f;
    return std::clamp(shortest - margin, kOpeningBaseMaxMs, kOpeningProvenTransitionMaxMs);
}

void OpenMotion::begin(const OpenMotionConfig& config, const OpenAnchor& anchor) {
    config_ = config;
    anchor_ = anchor;
}

float OpenMotion::durationMs() const {
    if (config_.shellTail) return config_.gatherMs() + revealBudgetMs(0, 0);
    return config_.cardTilt ? openingTargetMs(config_.scale(), config_.provenLeashMs)
                            : kOpenDurationMs * config_.scale();
}

int64_t OpenMotion::startNs(int64_t firstFrameNs, int64_t requestedNs) const {
    // A late cold app buffer cannot replay the gather. It may still render a
    // complete reveal, without ever opening before the absolute deadline.
    const auto leadNs = static_cast<int64_t>(config_.gatherMs() * 1e6f + .5f);
    const auto anchor = config_.gatherStartNs ? config_.gatherStartNs : requestedNs;
    return std::max(anchor, firstFrameNs - leadNs);
}

float OpenMotion::revealBudgetMs(int64_t startedNs, int64_t requestedNs,
                                 float captureWaitMs) const {
    if (config_.shellTail) {
        const float commonLead = (config_.gatherMs() + captureWaitMs +
                std::max(0.f, (startedNs - requestedNs) / 1e6f));
        const float base = std::clamp(kOpeningOneXMs - commonLead, 90.f, kOpeningOneXMs);
        return std::round(mix(base, kOpeningRequestedWindowMs, unit(config_.scale() - 1.f)));
    }
    const float sinceRequest = (startedNs - requestedNs) / 1e6f;
    const float lead = config_.gatherMs();
    const float desired = durationMs() - lead;
    const float hardLimit = std::min(desired, kOpeningRequestedWindowMs);
    return std::clamp(desired - sinceRequest, 0.f, hardLimit);
}

FlightFrame OpenMotion::sample(float elapsedMs, float revealBudgetMs) const {
    if (config_.cardTilt) {
        const float lead = config_.gatherMs();
        const float revealMs = std::max(0.f, elapsedMs - lead);
        const float duration = revealBudgetMs > 0.f ? revealBudgetMs : durationMs() - lead;
        return sampleOpeningFunnel(config_, anchor_,
                                   config_.openingRate.iosPhase(unit(revealMs / duration),
                                                                 config_.scale(), duration),
                                   revealMs, duration);
    }
    const float screenWidth = config_.screenWidth;
    const float screenHeight = config_.screenHeight;
    const float u = config_.openingRate.remap(unit(elapsedMs / durationMs()));
    const float pW = progress(u);

    const float widthFraction = mix(kStartWidth, 1.f, pW);
    const float width = widthFraction * screenWidth;
    const float screenAspect = screenHeight / screenWidth;
    const float aspectBlend = smooth(0.f, kAspectEndU, u);
    const float cardAspect = mix(kStartAspect, screenAspect, aspectBlend);
    const float height = std::min(screenHeight, width * cardAspect);

    // Start tucked behind the top island pill (~2% top), detach smoothly down
    // below the pill (~9% peak around ~100 ms), then glide asymptotically to y=0
    // on the same (1 - pW) tail so vertical motion reaches zero velocity with width.
    const float startTop = anchor_.islandTop > 0.f
            ? std::min(anchor_.islandTop, screenHeight * kMaxStartTopRatio)
            : screenHeight * kDefaultStartTopRatio;
    const float tail = 1.f - pW;
    const float baseTop = startTop * tail;
    const float detachBell = smooth(0.f, 0.22f, u) * tail / kDetachPeakNorm;
    const float desiredTop = baseTop + kDetachPeakTopRatio * screenHeight * detachBell;
    const float top = std::clamp(desiredTop, 0.f, std::max(0.f, screenHeight - height));

    const float startCenterX = anchor_.centerX > 0.f ? anchor_.centerX : screenWidth * .5f;
    const float centerX = mix(startCenterX, screenWidth * .5f, pW);
    const float left = std::clamp(centerX - width * .5f, 0.f, std::max(0.f, screenWidth - width));

    // Plump iOS card corners while floating, converging asymptotically to the
    // display's physical corner radius (never squaring off to 0).
    const float screenCorner = config_.screenCornerRadius > 0.f
            ? config_.screenCornerRadius
            : screenWidth * 0.095f;
    const float startRadius = std::min(width, height) * .38f;
    const float floatingRadius = std::max(screenCorner, kCardRadiusRatio * screenWidth);
    const float cardRadius = mix(startRadius, floatingRadius, smooth(0.f, .16f, u));
    const float radius = std::min(
            mix(cardRadius, screenCorner, smooth(0.15f, 1.f, pW)),
            std::min(width, height) * .5f);

    // Brief soft blend-in on the first ~35 ms while emerging from behind the pill.
    const float alpha = mix(0.82f, 1.f, smooth(0.f, 0.08f, u));

    FlightFrame output{};
    output.app = {
            left,
            top,
            width,
            height,
            radius,
            alpha,
            0.f,
            0.f,   // cropAnchorY: top-aligned while aspect settles
            0.f,   // contentWidth: 0 => uniform full-width scale, no horizontal crop
            1.f,
            0.f,
    };

    // Keep element Z-order active only during the fast ~105 ms island collapse.
    output.element.alpha = 1.f - smooth(kElementFadeStartMs, kElementFadeEndMs, elapsedMs);

    // Iconic iOS out-of-focus emergence: heavy blur at t=0, sharpening cleanly
    // to 0 by ~260 ms.
    if (u < kBlurEndU && config_.initialBlur > 0.f) {
        const float blurFactor = std::pow(1.f - smooth(kBlurStartU, kBlurEndU, u), 1.35f);
        const float blurPx = kBlurStrengthPx * (screenWidth / profile::kReferenceWidth) *
                             (1.73205f / .668f) * config_.initialBlur * blurFactor;
        output.displayBlurRadius = std::clamp(static_cast<int>(std::round(blurPx)), 0, 150);
        const float scale = std::clamp(widthFraction, .25f, 1.f);
        output.blurRadius = std::clamp(static_cast<int>(std::round(blurPx / scale)), 0, 150);
    }
    return output;
}

}  // namespace island
