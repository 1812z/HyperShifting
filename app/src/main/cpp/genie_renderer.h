#pragma once

#include <cstdint>

#include "flight.h"

namespace island {

bool initGenieRenderer();
bool hasGenieRenderer();
bool hasGenieCaptureReady(uint64_t generation);
void triggerGenieStandalone(uint64_t generation);
void startGenieCapture(uint64_t generation, const void* appSurface, float sourceWidth,
                       float sourceHeight, float screenWidth, float screenHeight,
                       bool opening = false);
enum class OpeningGeniePreparation { Unavailable, Pending, Ready };
OpeningGeniePreparation openingGeniePreparation(uint64_t generation);
void prepareOpeningGenie(uint64_t generation, const void* appSurface,
                         const WindowFrame& appFrame, const GenieWarp& genie,
                         float sourceWidth, float sourceHeight, float screenWidth,
                         float screenHeight, float revealInMs);
void chooseLiveOpeningGenie(void* transaction, uint64_t generation);
bool renderGenieOverlay(void* transaction, uint64_t generation, const void* appSurface,
                        const WindowFrame& appFrame, const GenieWarp& genie,
                        float sourceWidth, float sourceHeight, float screenWidth,
                        float screenHeight, const GenieWarp* openingNext = nullptr);
void clearGenieOverlay(void* transaction, uint64_t generation);
void clearGenieOverlay(uint64_t generation);

}  // namespace island
