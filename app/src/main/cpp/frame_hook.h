#pragma once

#include <stdint.h>

namespace island {

bool installFrameHook(uint8_t* base);
void clearFlightElementSurface(uint64_t generation);

}  // namespace island
