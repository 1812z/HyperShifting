#pragma once

#include <algorithm>
#include <cmath>
#include "flight.h"

namespace island {

// A delayed capture still reveals at the configured initial strength.
// Approach the shared time envelope gently, without leaving blur in the
// final unwarped handoff.
inline float openingProjectionBlur(float desiredPx, float peakPx, bool hasPresented, float elapsedMs) {
    if (!(desiredPx > 0.f) || !(peakPx > 0.f)) return 0.f;
    if (!hasPresented) return peakPx;
    const float u = std::clamp(elapsedMs / 65.f, 0.f, 1.f);
    const float remaining = std::clamp(desiredPx / (.22f * peakPx), 0.f, 1.f);
    const float carry = (1.f - u * u * (3.f - 2.f * u)) *
                        (remaining * remaining * (3.f - 2.f * remaining));
    return desiredPx + (peakPx - desiredPx) * carry;
}

// Edge coverage follows foreground blur, but never consumes a thin opening
// pose or adds work to the already-sharp animation tail.
inline float openingEdgeFeatherPx(const GenieWarp& warp) {
    if (!warp.opening) return 0.f;
    return std::max(0.f, std::min({.52f * warp.blurPx, 18.f,
                                  .20f * (warp.botY - warp.topY),
                                  .15f * std::min(warp.topWidth, warp.botWidth)}));
}

inline float openingHoldLimitMs(float revealBudgetMs, bool earlyTrigger = false,
                                bool hasGather = true, int triggerPercent = 0) {
    // Avoid compressing a short incoming sequence into a few wide jumps.
    const float gatherCap = earlyTrigger ? (triggerPercent > 70
            ? 52.f - (triggerPercent - 70) * 1.2f : 52.f) : 36.f;
    return std::clamp(revealBudgetMs - 112.f, 0.f, hasGather ? gatherCap : 28.f);
}

inline bool maskRawOpeningLayer(bool cardTilt, bool hasGather, bool revealCommitted,
                                int32_t layer, int32_t app, int32_t hero,
                                int64_t now, int64_t anchor, float gatherMs, float revealHoldMs) {
    if (!cardTilt || !hasGather || revealCommitted || layer < 0 ||
        (layer != app && layer != hero) || anchor <= 0 || gatherMs <= 0.f) return false;
    return now >= anchor - 100'000'000 &&
           now < anchor + static_cast<int64_t>((gatherMs + revealHoldMs) * 1e6f);
}

// A retry clears textureReady before it is queued. Until the new texture
// arrives, a rejection can only describe the *old* texture, not the retry.
inline bool openingCaptureExhausted(bool captureFailed, bool textureReady,
                                    bool rejected, bool retried) {
    return captureFailed || (textureReady && rejected && retried);
}

inline float openingProjectionLeadMs(float frameIntervalMs) {
    return std::clamp(frameIntervalMs * 1.45f, 8.f, 22.f);
}

// A generation can enter Warp once, then leave it for Live. After the live
// app is shown, an arriving capture must never take ownership for that open.
struct OpeningProjectionAdmission {
    uint64_t generation{};
    bool live{};
    unsigned missed{};

    bool allowsWarp(uint64_t gen) const {
        return gen > generation || (gen == generation && !live);
    }

    void submitted(uint64_t gen) {
        if (!allowsWarp(gen)) return;
        generation = gen;
        live = false;
        missed = 0;
    }

    void chooseLive(uint64_t gen) {
        if (gen < generation) return;
        generation = gen;
        live = true;
        missed = 0;
    }

    bool hold(uint64_t gen, bool compatible) {
        return gen == generation && !live && compatible && missed++ < 2;
    }
};

// Allow a nearby preceding projection after a short worker miss. Never use a lagging warped image
// during live handoff, when the real window is visible immediately underneath.
inline bool matchesOpeningPose(const GenieWarp& from, const GenieWarp& to,
                               float screenWidth, float screenHeight, float ageMs,
                               bool handingOff) {
    if (!(from.opening && to.opening && from.active && to.active &&
          ageMs >= 0.f && ageMs <= (handingOff ? 24.f : 34.f))) return false;
    const float tol = handingOff ? .012f : .14f;
    // The bottom stretches much faster than the edges. While only the
    // projection is visible, allow a bounded extra bottom delta for a late frame.
    const float bottomTol = handingOff ? tol : .19f;
    return std::abs(from.topY - to.topY) < tol * screenHeight &&
           std::abs(from.botY - to.botY) < bottomTol * screenHeight &&
           std::abs(from.topWidth - to.topWidth) < tol * screenWidth &&
           std::abs(from.botWidth - to.botWidth) < tol * screenWidth &&
           std::abs(from.topCenterX - to.topCenterX) < tol * screenWidth &&
           std::abs(from.botCenterX - to.botCenterX) < tol * screenWidth &&
           std::abs(from.alpha - to.alpha) <= (handingOff ? .22f : .35f) &&
           (!handingOff || from.blurPx == 0.f);
}

}  // namespace island
