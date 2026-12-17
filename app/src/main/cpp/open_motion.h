#pragma once

#include <algorithm>
#include <array>

#include "flight.h"
#include "opening_rate.h"

namespace island {

struct OpenMotionConfig {
    float screenWidth{}, screenHeight{};
    float timeScale{1.f};
    float initialBlur{1.f};
    float screenCornerRadius{};
    float holeX{}, holeY{}, holeWidth{}, holeHeight{};
    bool cardTilt{};
    bool hasGather{};
    int64_t gatherStartNs{};  // SystemUI System.nanoTime(), v3 only.
    float provenLeashMs{};   // Native per-process evidence, never read from a Parcel.
    OpeningRate openingRate{};
    int openTriggerPercent{};  // Optional extension; zero keeps the legacy tail timing.

    int shellTaskId{}; // Authenticated v4 extension; never sufficient by itself.
    bool shellTail{}; // Enabled only after Home verifies the exact opening task.

    float scale() const { return timeScale > 0.f ? timeScale : 1.f; }

    // Shared with SystemUI. Compact launches have no expanded notification to fold.
    float gatherMs() const {
        // New clients can overlap the incoming app with the outgoing card.
        // Old replies retain their original wait through the terminal fade.
        if (!cardTilt || !hasGather) return 0.f;
        // Keep this piecewise timing in sync with NotificationOpenGatherMotion.
        // Reserve more time for the actual window reveal as the slider slows.
        const float s = std::clamp(scale(), .5f, 2.f);
        const float gather = s <= 1.f ? 75.f + (s - .5f) * 110.f
                                     : 130.f + (s - 1.f) * 20.f;
        if (openTriggerPercent > 0) return gather * (openTriggerPercent * .01f);
        return gather + (gatherStartNs ? 16.f : 0.f);
    }
};

struct OpenLeashSample {
    bool oemEnd{}, terminalPose{};
    unsigned frames{};
    float firstMs{}, lastMs{}, endMs{}, longestGapMs{};
};

// A longer opening must fit inside real observed Home frame callbacks. Keep
// the shortest qualifying span per route, not the average or best case.
class OpenLeashEvidence {
public:
    void record(const OpenLeashSample& sample, int64_t now);
    float safeMs(int64_t now, bool verifiedExpanded = false) const;

private:
    int64_t lastRecorded_{};
    int64_t shortLeaseAt_{};
    float shortBudgetMs_{};
    std::array<float, 3> recentSpans_{};
    unsigned samples_{}, next_{};
};

// Where the island sits when the app starts to open. The card emerges from
// behind the island near islandTop, launches downward into a floating rounded
// card below the pill, then expands to fill the screen.
struct OpenAnchor {
    float islandBottom{};
    float centerX{};
    float islandTop{};
};

// iOS "island -> app" expansion, matched to 27297645483-1-192.mp4 f390-f402
// (30 fps, 590x1280) and slow-motion f1561-f1578:
//
//   duration ~380 ms (reaches ~98% by 300 ms, settles cleanly before Home ends)
//   width    28% -> 100% of screen width, fast ease-out, no overshoot
//   aspect   1.28x at t=0 (stubby capsule behind pill) -> screen aspect by ~68 ms
//   centerY  launches faster than width (pY = pW^0.44), so the card detaches
//            below the pill (~9% top margin at ~100 ms) before rising to y=0
//   content  full-width uniform scale (no horizontal zoom crop), top-aligned
//   radius   plump iOS corners (~9.2% screen width) tapering smoothly to 0
//   blur     strong Gaussian blur at emergence, sharpening cleanly to 0 by ~250 ms
class OpenMotion {
public:
    void begin(const OpenMotionConfig& config, const OpenAnchor& anchor);
    FlightFrame sample(float elapsedMs, float revealBudgetMs = 0.f) const;
    float durationMs() const;
    int64_t startNs(int64_t firstFrameNs, int64_t requestedNs) const;
    float revealBudgetMs(int64_t startedNs, int64_t requestedNs, float captureWaitMs = 0.f) const;

private:
    OpenMotionConfig config_{};
    OpenAnchor anchor_{};
};

}  // namespace island