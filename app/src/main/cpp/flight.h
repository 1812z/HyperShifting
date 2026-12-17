#pragma once

#include <cstdint>

struct AIBinder;
struct AParcel;

namespace island {

struct LauncherElement;
struct OpenMotionConfig;

struct FlightGate {
    uint64_t generation{};
    int32_t elementLayerId{-1};
    int32_t appLayerId{-1};
    float screenWidth{}, screenHeight{};
    bool nativeAlpha{};
    bool cardTilt{true};
    bool log{};
};

// Curved macOS-Genie funnel state in logical screen pixels for GPU rendering.
struct GenieWarp {
    bool active{};
    float topY{}, botY{};
    float topCenterX{}, topWidth{};
    float botCenterX{}, botWidth{};
    float radius{}, alpha{};
    float cropAnchorY{}, stretchY{1.f};
    // Only the reverse flight is driven exclusively by the launcher's frames.
    bool opening{};
    float blurPx{};
    float initialBlurPx{};
};

// Screen pixels before rotation about the center. cropAnchorY is the fraction
// of the hidden source height cropped away at the top of the buffer.
struct WindowFrame {
    float left{}, top{}, width{}, height{}, radius{}, alpha{}, rotationDeg{};
    float cropAnchorY{};
    // The island opens by exposing a centered slice of a wider content layer.
    float contentWidth{};
    // Ratio of the vertical and horizontal matrix scales, before cropping.
    float stretchY{1.f};
    // Horizontal shear tangent (dx / dy) producing macOS-genie-like suction slant.
    float skewX{0.f};
};

struct FlightFrame {
    WindowFrame app, element;
    GenieWarp genie{};
    int blurRadius{};
    int displayBlurRadius{};
    float seedSide{};
    float seedOverlapMs{};
    // Positive only while opening waits for the old notification to gather.
    float openingRevealInMs{};
    // Multiplier for the verified stock opening backdrop, separate from window blur.
    float openingBackdropFraction{1.f};
    bool openingBackdropTail{};
    // Optional next compositor pose; current app bounds and handoff stay authoritative.
    GenieWarp openingNextWarp{};
    // The initial app sample marks the handoff transaction for both surfaces.
    bool preserveAppTransform{};
    // Signals SystemUI to emerge the punch-hole capsule while the app card is still flying.
    bool triggerSeed{};
    // Signals SystemUI to run its native cutout-to-island expansion animation.
    bool triggerExpand{};
};

bool inLauncherProcess();
int64_t monotonicNanos();
bool startIslandFlight(const AParcel* reply, const LauncherElement& element,
                       AIBinder* proxy = nullptr, const char* packageName = nullptr,
                       uint32_t packageLen = 0);
void sendIslandExpandSignal(AIBinder* proxy, const char* packageName, uint32_t packageLen,
                            int32_t mode, int32_t sideMilli = 0, int32_t overlapMs = 0);
void endIslandFlight();
void onLayerRemoved(uint64_t generation, int32_t layerId);
bool activeFlight(FlightGate* gate);
bool bindElement(uint64_t generation, int32_t id);
bool sampleFlight(uint64_t generation, uintptr_t windowId, float sourceWidth, float sourceHeight,
                  const WindowFrame& original, FlightFrame* output);
bool previewFlight(uint64_t generation, FlightFrame* output);
bool stepStandaloneGenie(uint64_t generation, WindowFrame* app, GenieWarp* genie,
                         float* sourceWidth, float* sourceHeight, bool* appDetached);

// The reverse (island -> app) flight: started from the launcher's
// MiuiSystemUiProxy onDynamicOpenAnimStart reply, before the app window
// starts growing out of the island.
bool parseIslandOpen(const AParcel* reply, OpenMotionConfig& config, bool& log);
bool startIslandOpen(const OpenMotionConfig& config, bool log, const LauncherElement& element,
                     int64_t acceptedNs, AIBinder* proxy, int32_t taskId);
void confirmLiveTail(uint64_t generation);
bool activeIslandOpen(FlightGate* gate);
bool sampleIslandOpen(uint64_t generation, uintptr_t windowId, float sourceWidth,
                      float sourceHeight, const WindowFrame& original, FlightFrame* output);
bool shouldMaskRawOpeningLayer(uint64_t generation, int32_t layer);
void noteOpenGenieFrame(uint64_t generation, bool presented);
void endIslandOpen(const char* reason);

}  // namespace island
