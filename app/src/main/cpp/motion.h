#pragma once

#include "flight.h"

namespace island {

struct MotionConfig {
    float screenWidth{}, screenHeight{};
    WindowFrame target{};
    float pillWidth{}, pillHeight{};
    float holeX{}, holeY{}, seedWidth{}, seedHeight{};
    float timeScale{1.f};
    bool spring{}, nativeAlpha{}, deferExpand{};
    float initialBlur{1.f};
    bool cardTilt{true};
    bool customRate{};
    float rateSamples[41]{};
    float seedPosition{};
};

// All lengths are in logical display pixels. No SurfaceControl or Android clock
// is needed to replay the very same transform against the video measurements.
class Motion {
public:
    void begin(const MotionConfig& config, const WindowFrame& start);
    FlightFrame sample(float elapsedMs, float originalAlpha) const;
    float durationMs() const;

private:
    MotionConfig config_{};
    WindowFrame start_{};
    float phase_{}, side_{};

    float rateAt(float uLinear) const;
    float rateInverse(float targetU) const;
    WindowFrame islandAt(float time) const;
    WindowFrame appAt(float time, GenieWarp* genie = nullptr) const;
};

}  // namespace island
