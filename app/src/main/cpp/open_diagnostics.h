#pragma once

#include <cstdint>

namespace island {

// Debug-only, fixed labels and numeric counters: no notification, task, or app identity.
enum class OpenDiag : uint8_t {
    NativeEntry,
    BackendUnsupported,
    LauncherImageMissing,
    LauncherImageRejected,
    HookGuardRejected,
    HooksInstalled,
    ContinueOpen,
    OpenStart,
    ReplyRejected,
    PendingLayer,
    LayerClaimed,
    LayerExpired,
    OpenArmed,
    FirstFrame,
    FirstGenie,
    EndSummary,
    CaptureQueued,
    CaptureFailed,
    CaptureTextureReady,
    CaptureBlank,
    HostUnavailable,
    GenieLiveFallback,
    EndTiming,
    StockBackgroundHeld,
    LiveSelfBlur,
    RevealPose,
    NearFullscreenPose,
    TimingPlan,
    RawOpenMasked,
    OverlapPlan,
};

#ifndef NDEBUG
void initOpenDiagnostic(bool globalHome);
bool openDiagnosticEnabled();
void noteOpenDiag(OpenDiag phase, int a = 0, int b = 0);
#else
inline void initOpenDiagnostic(bool) {}
inline bool openDiagnosticEnabled() { return false; }
inline void noteOpenDiag(OpenDiag, int = 0, int = 0) {}
#endif

}  // namespace island
