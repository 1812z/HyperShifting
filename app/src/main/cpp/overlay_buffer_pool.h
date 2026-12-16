#pragma once

#include <algorithm>
#include <cstdint>

namespace island {

inline constexpr int kFencedOverlaySlots = 4;
inline constexpr int kMaxOpeningOverlaySlots = 7;

inline int openingOverlaySlotLimit(int width, int height) {
    if (width <= 0 || height <= 0 || width > 16384 || height > 16384) return kFencedOverlaySlots;
    // Bound the extra RGBA buffers, with allowance for row/height alignment.
    constexpr int64_t budget = 72LL * 1024 * 1024;
    const int64_t stride = (width + 63) & ~63;
    const int64_t rows = (height + 15) & ~15;
    const int64_t bytes = stride * rows * 4;
    return std::clamp(static_cast<int>(budget / bytes), kFencedOverlaySlots, kMaxOpeningOverlaySlots);
}

}  // namespace island
