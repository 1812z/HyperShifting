#pragma once

#include <cstdint>

namespace island {

// Optional HyperOS extension. Both arguments are borrowed for this call only.
bool initAppBlur();
bool hasDisplayBlur();
void setAppBlur(void* transaction, const void* surface, int32_t layerId, int radius,
                uint64_t generation, int displayRadius, int width, int height);
// Only the exact app leash may be blurred. No display/background fallback.
void setOpeningLiveBlur(void* transaction, const void* surface, int32_t layerId,
                        uint64_t generation, float screenRadius, float sourceWidth,
                        float presentedWidth);
void clearAppBlur(uint64_t generation);

}  // namespace island
