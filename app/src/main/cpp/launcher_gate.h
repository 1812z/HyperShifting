#pragma once

#include <stdint.h>

namespace island {

// Ids are copied while the launcher owns the target. The SurfaceControl and
// RemoteAnimationTarget must never be retained past the getter call.
struct LauncherElement {
    int32_t layerId{-1};
    int32_t appLayerId{-1};
    bool reversing{};
};

bool installLauncherGate(uint8_t* base);
void tryBindPendingIslandOpen();

}  // namespace island
