#pragma once

#include <stdint.h>

namespace island {

bool installFrameHook(uint8_t* base);
bool isVerifiedOpening9262();
void clearFlightElementSurface(uint64_t generation);

}  // namespace island
