#include "open_motion.h"

#include <algorithm>
#include <cmath>

#include "ios_profile.h"

namespace island {
namespace {

constexpr float kOpenDurationMs = 480.f;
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

}  // namespace

void OpenMotion::begin(const OpenMotionConfig& config, const OpenAnchor& anchor) {
    config_ = config;
    anchor_ = anchor;
}

float OpenMotion::durationMs() const {
    return kOpenDurationMs * (config_.timeScale > 0.f ? config_.timeScale : 1.f);
}

FlightFrame OpenMotion::sample(float elapsedMs) const {
    const float screenWidth = config_.screenWidth;
    const float screenHeight = config_.screenHeight;
    const float u = unit(elapsedMs / durationMs());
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
