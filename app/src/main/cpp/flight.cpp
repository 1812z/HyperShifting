#include "flight.h"

#include <algorithm>
#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <android/log.h>
#include <atomic>
#include <cmath>
#include <cstring>
#include <ctime>
#include <mutex>

#include "app_blur.h"
#include "frame_hook.h"
#include "launcher_gate.h"
#include "motion.h"

namespace island {
namespace {

// IslandFlightBridge appends twelve int32 words after writeNoException().
// The NDK unmarshals a copy and Home still reads its own original status.
struct Reply {
    int32_t magic, version, flags, screenWidth, screenHeight;
    int32_t left, top, right, bottom, timeScale, pillWidth, pillHeight;
};
static_assert(sizeof(Reply) == 48);
struct Cutout {
    int32_t magic, cx, cy, width, height;
};
static_assert(sizeof(Cutout) == 20);
constexpr int32_t kSpring = 1, kNativeAlpha = 2, kLog = 4, kDeferExpand = 8;
constexpr transaction_code_t kExpandTrigger = 0x00495345;
constexpr int32_t kExpandMagic = 0x49534c45;
constexpr int32_t kModeExpandNative = 0;
constexpr int32_t kModeSeedEmerge = 2;
constexpr int64_t kBindLimit = 220'000'000;
constexpr int64_t kTimeout = 1'500'000'000;

struct Flight {
    FlightGate gate;
    MotionConfig config;
    Motion motion;
    AIBinder* proxy{};
    char packageName[256]{};
    uint32_t packageLen{};
    int64_t requested{}, started{};
    float minWidth{}, lastAlpha{}, seedOverlapMs{};
    unsigned frames{};
    bool log{}, reversing{}, seedSent{}, expandSent{};
};

struct DeferredRelease {
    AIBinder* proxy{};
    AIBinder* seedProxy{};
    char pkg[256]{};
    uint32_t len{};
    int32_t mode{};
    int32_t sideMilli{};
    int32_t overlapMs{};
    bool send{};
    bool sendSeed{};

    ~DeferredRelease() {
        if (sendSeed && seedProxy && len > 0) {
            sendIslandExpandSignal(seedProxy, pkg, len, kModeSeedEmerge, sideMilli, overlapMs);
        }
        if (send && proxy && len > 0) {
            sendIslandExpandSignal(proxy, pkg, len, mode, sideMilli, overlapMs);
        }
        if (seedProxy) AIBinder_decStrong(seedProxy);
        if (proxy) AIBinder_decStrong(proxy);
    }
};

std::atomic<bool> active{false};
std::mutex stateLock;
Flight flight;
uint64_t sequence{};

bool readConfig(const AParcel* parcel, MotionConfig& config, bool& log) {
    if (!parcel) return false;
    const int32_t size = AParcel_getDataSize(parcel);
    constexpr int32_t length = sizeof(Reply);
    if (size < length + 4 || size % 4 != 0) return false;
    Reply r{};
    if (AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(&r), size - length, length) != STATUS_OK ||
        r.magic != 0x49534c44 || r.version != 1 ||
        (r.flags & ~(kSpring | kNativeAlpha | kLog | kDeferExpand)) ||
        r.screenWidth < 320 || r.screenWidth >= r.screenHeight || r.screenHeight > 16384 ||
        r.left < 0 || r.top < 0 || r.right > r.screenWidth || r.bottom > r.screenHeight / 4 ||
        r.left >= r.right || r.top >= r.bottom || r.right - r.left < r.bottom - r.top ||
        r.right - r.left >= r.screenWidth * .85f || r.timeScale < 500 || r.timeScale > 2000 ||
        r.pillHeight < 8 || r.pillWidth < r.pillHeight || r.pillWidth >= r.screenWidth * .85f) {
        return false;
    }
    config.screenWidth = r.screenWidth;
    config.screenHeight = r.screenHeight;
    config.target.left = r.left;
    config.target.top = r.top;
    config.target.width = r.right - r.left;
    config.target.height = r.bottom - r.top;
    config.pillWidth = r.pillWidth;
    config.pillHeight = r.pillHeight;
    // Older SystemUI bridges only sent the final island bounds.
    config.holeX = config.target.left + config.target.width * .5f;
    config.holeY = config.target.top + config.target.height * .5f;
    config.seedWidth = std::min(config.target.width, config.target.height * 1.68f);
    config.seedHeight = config.target.height * .61f;
    Cutout hole{};
    constexpr int32_t extended = length + sizeof(Cutout);
    if (size >= extended + 4 &&
        AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(&hole), size - extended, sizeof(hole)) == STATUS_OK &&
        hole.magic == 0x484f4c45 && hole.cx >= r.left && hole.cx < r.right &&
        hole.cy >= r.top && hole.cy < r.bottom && hole.width <= r.right - r.left &&
        hole.height >= 8 && hole.height <= r.bottom - r.top && hole.width >= hole.height) {
        config.holeX = hole.cx;
        config.holeY = hole.cy;
        config.seedWidth = hole.width;
        config.seedHeight = hole.height;
    }
    // Optional prefix keeps both the v1 reply and the cutout suffix readable by older launchers.
    int32_t blur[2]{};
    constexpr int32_t withBlur = extended + sizeof(blur);
    if (size >= withBlur + 4 && hole.magic == 0x484f4c45 &&
        AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(blur), size - withBlur, sizeof(blur)) == STATUS_OK &&
        blur[0] == 0x424c5552 && blur[1] >= 0 && blur[1] <= 200) {
        config.initialBlur = blur[1] / 100.f;
    }
    int32_t position[2]{};
    constexpr int32_t withPosition = withBlur + sizeof(position);
    if (size >= withPosition + 4 &&
        AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(position),
                        size - withPosition, sizeof(position)) == STATUS_OK &&
        position[0] == 0x504f534e && position[1] >= 10 && position[1] <= 90) {
        config.seedPosition = position[1] / 100.f;
    }
    config.timeScale = r.timeScale / 1000.f;
    config.spring = r.flags & kSpring;
    config.nativeAlpha = r.flags & kNativeAlpha;
    config.deferExpand = (r.flags & kDeferExpand) && !config.nativeAlpha;
    log = r.flags & kLog;
    return true;
}

void queueSeedRelease(DeferredRelease& release, float side, float overlapMs) {
    if (!flight.proxy || !flight.config.deferExpand || flight.seedSent || flight.packageLen == 0) {
        return;
    }
    flight.seedSent = true;
    flight.seedOverlapMs = overlapMs;
    AIBinder_incStrong(flight.proxy);
    release.seedProxy = flight.proxy;
    release.sendSeed = true;
    release.sideMilli = std::clamp(static_cast<int32_t>(std::lround(side * 1000.f)), -1000, 1000);
    release.overlapMs = std::clamp(static_cast<int32_t>(std::lround(overlapMs)), 60, 600);
    release.len = flight.packageLen;
    std::memcpy(release.pkg, flight.packageName, flight.packageLen + 1);
}

void queueExpandRelease(DeferredRelease& release, float side = 0.f, float overlapMs = 0.f) {
    if (!flight.proxy) return;
    release.proxy = flight.proxy;
    flight.proxy = nullptr;
    if (flight.config.deferExpand && !flight.expandSent && flight.packageLen > 0) {
        flight.expandSent = true;
        release.send = true;
        release.mode = kModeExpandNative;
        if (!release.sendSeed) {
            release.sideMilli =
                    std::clamp(static_cast<int32_t>(std::lround(side * 1000.f)), -1000, 1000);
            const float seedOverlap = flight.seedSent ? flight.seedOverlapMs : overlapMs;
            release.overlapMs = std::clamp(static_cast<int32_t>(std::lround(seedOverlap)), 60, 600);
        }
        release.len = flight.packageLen;
        std::memcpy(release.pkg, flight.packageName, flight.packageLen + 1);
    }
}

void finish(const char* reason, DeferredRelease& release) {
    if (!active.exchange(false, std::memory_order_release)) {
        if (flight.proxy) {
            release.proxy = flight.proxy;
            flight.proxy = nullptr;
        }
        return;
    }
    if (flight.proxy) {
        const bool shouldNotify = std::strcmp(reason, "expired") == 0 ||
                                  std::strcmp(reason, "app removed") == 0;
        if (shouldNotify) {
            queueExpandRelease(release);
        } else {
            release.proxy = flight.proxy;
            flight.proxy = nullptr;
        }
    }
    clearAppBlur(flight.gate.generation);
    clearFlightElementSurface(flight.gate.generation);
    if (flight.log) {
        __android_log_print(ANDROID_LOG_INFO, "IslandAnim", "Home close %s frames=%u", reason,
                            flight.frames);
    }
}

bool live(int64_t now, DeferredRelease& release) {
    if (!active.load(std::memory_order_relaxed)) return false;
    if (now - flight.requested > (flight.started ? kTimeout : kBindLimit)) {
        finish("expired", release);
        return false;
    }
    return true;
}

bool isClosingWindow(const WindowFrame& frame, float w, float h) {
    if (frame.width <= flight.config.seedWidth || frame.width > w * 1.05f ||
        frame.height <= flight.config.seedHeight || frame.height > h * 1.05f ||
        std::abs(frame.left + frame.width * .5f - w * .5f) >= w * .45f) return false;
    // During a reversed open the verified app may still be cropped to the
    // expanded island and partly transparent. Reuse that exact first frame.
    if (flight.reversing) return frame.alpha > 0.f && frame.top < h * .5f && frame.top >= -.1f * h;
    return frame.alpha >= .5f && std::abs(frame.height / h - frame.width / w) < .12f &&
           std::abs(frame.top + frame.height * .5f - h * .5f) < h * .45f;
}

}  // namespace

int64_t monotonicNanos() {
    timespec now{};
    clock_gettime(CLOCK_MONOTONIC, &now);
    return now.tv_sec * 1'000'000'000LL + now.tv_nsec;
}

void sendIslandExpandSignal(AIBinder* proxy, const char* packageName, uint32_t packageLen,
                            int32_t mode, int32_t sideMilli, int32_t overlapMs) {
    if (!proxy || !packageName || !packageLen || packageLen > 255) return;
    AParcel* in = nullptr;
    if (AIBinder_prepareTransaction(proxy, &in) != STATUS_OK || !in) return;
    if (AParcel_writeInt32(in, kExpandMagic) != STATUS_OK ||
        AParcel_writeInt32(in, mode) != STATUS_OK ||
        AParcel_writeByteArray(in, reinterpret_cast<const int8_t*>(packageName),
                               static_cast<int32_t>(packageLen)) != STATUS_OK ||
        AParcel_writeInt32(in, sideMilli) != STATUS_OK ||
        AParcel_writeInt32(in, overlapMs) != STATUS_OK) {
        AParcel_delete(in);
        return;
    }
    AParcel* out = nullptr;
    AIBinder_transact(proxy, kExpandTrigger, &in, &out, FLAG_ONEWAY);
    if (out) AParcel_delete(out);
}

bool startIslandFlight(const AParcel* reply, const LauncherElement& element,
                       AIBinder* proxy, const char* packageName, uint32_t packageLen) {
    DeferredRelease release;
    {
        std::lock_guard lock(stateLock);
        finish("replaced", release);
        flight = {};
        if (!readConfig(reply, flight.config, flight.log)) return true;
        if (element.appLayerId < 0 || element.appLayerId == element.layerId) {
            if (flight.log) {
                __android_log_print(ANDROID_LOG_WARN, "IslandAnim",
                                    "Home close missing unique app layer");
            }
            return !flight.config.deferExpand;
        }
        flight.gate = {++sequence, element.layerId, element.appLayerId,
                       flight.config.screenWidth, flight.config.screenHeight,
                       flight.config.nativeAlpha};
        flight.requested = monotonicNanos();
        flight.reversing = element.reversing;
        if (flight.config.deferExpand && proxy && packageName && packageLen > 0 &&
            packageLen <= 255) {
            AIBinder_incStrong(proxy);
            flight.proxy = proxy;
            std::memcpy(flight.packageName, packageName, packageLen);
            flight.packageName[packageLen] = '\0';
            flight.packageLen = packageLen;
            flight.seedSent = false;
            flight.expandSent = false;
        }
        active.store(true, std::memory_order_release);
        if (flight.log) {
            __android_log_print(
                    ANDROID_LOG_INFO, "IslandAnim",
                    "Home close app=%d element=%d target=%.0fx%.0f reverse=%d hole=%.0f,%.0f "
                    "seed=%.0fx%.0f defer=%d",
                    element.appLayerId, element.layerId, flight.config.target.width,
                    flight.config.target.height, flight.reversing, flight.config.holeX,
                    flight.config.holeY, flight.config.seedWidth, flight.config.seedHeight,
                    flight.config.deferExpand);
        }
    }
    return true;
}

void endIslandFlight() {
    DeferredRelease release;
    {
        std::lock_guard lock(stateLock);
        finish("ended", release);
    }
}

void onLayerRemoved(uint64_t generation, int32_t layerId) {
    DeferredRelease release;
    {
        std::lock_guard lock(stateLock);
        // A new close may already have reused the same leash while we inspected it.
        if (flight.gate.generation == generation && flight.gate.appLayerId == layerId) {
            finish("app removed", release);
        } else if (flight.gate.generation == generation && flight.gate.elementLayerId == layerId) {
            clearFlightElementSurface(generation);
        }
    }
}

bool activeFlight(FlightGate* gate) {
    if (!active.load(std::memory_order_acquire)) return false;
    DeferredRelease release;
    {
        std::lock_guard lock(stateLock);
        if (!live(monotonicNanos(), release)) return false;
        *gate = flight.gate;
        return true;
    }
}

bool bindElement(uint64_t generation, int32_t id) {
    DeferredRelease release;
    {
        std::lock_guard lock(stateLock);
        auto& gate = flight.gate;
        if (!live(monotonicNanos(), release) || generation != gate.generation || !flight.started ||
            id < 0 || id == gate.appLayerId || (gate.elementLayerId >= 0 && gate.elementLayerId != id)) {
            return false;
        }
        gate.elementLayerId = id;
        return true;
    }
}

bool sampleFlight(uint64_t generation, uintptr_t windowId, float w, float h,
                  const WindowFrame& original, FlightFrame* output) {
    DeferredRelease release;
    {
        std::lock_guard lock(stateLock);
        const int64_t now = monotonicNanos();
        auto& gate = flight.gate;
        if (!live(now, release) || generation != gate.generation || windowId > INT32_MAX ||
            w != gate.screenWidth || h != gate.screenHeight) return false;
        const auto id = static_cast<int32_t>(windowId);
        if (id != gate.appLayerId) return false;
        if (!flight.started) {
            if (!isClosingWindow(original, w, h)) return false;
            flight.motion.begin(flight.config, original);
            flight.minWidth = original.width;
            flight.started = now;
            if (flight.log) {
                __android_log_print(ANDROID_LOG_INFO, "IslandAnim",
                                    "Home motion layer=%d from=%.0fx%.0f duration=%.1fms blur=%.0f%%",
                                    id, original.width, original.height, flight.motion.durationMs(),
                                    flight.config.initialBlur * 100.f);
            }
        } else if (original.width > flight.minWidth + .10f * w) {
            finish("reversed", release);
            return false;
        }
        ++flight.frames;
        flight.minWidth = std::min(flight.minWidth, original.width);
        flight.lastAlpha = original.alpha;
        *output = flight.motion.sample((now - flight.started) / 1e6f, original.alpha);
        if (output->triggerSeed) {
            const bool firingSeed = !flight.seedSent && flight.proxy && flight.packageLen > 0;
            queueSeedRelease(release, output->seedSide, output->seedOverlapMs);
            if (firingSeed && flight.log) {
                __android_log_print(ANDROID_LOG_INFO, "IslandAnim",
                                    "Home seed trigger frames=%u side=%.2f overlap=%.0fms position=%.0f%%",
                                    flight.frames, output->seedSide, output->seedOverlapMs,
                                    flight.config.seedPosition * 100.f);
            }
        }
        if (output->triggerExpand) {
            const bool firing = !flight.expandSent && flight.proxy && flight.packageLen > 0;
            queueExpandRelease(release, output->seedSide, output->seedOverlapMs);
            if (firing && flight.log) {
                __android_log_print(ANDROID_LOG_INFO, "IslandAnim",
                                    "Home expand trigger frames=%u", flight.frames);
            }
        }
    }
    return true;
}

bool previewFlight(uint64_t generation, FlightFrame* output) {
    DeferredRelease release;
    {
        std::lock_guard lock(stateLock);
        const int64_t now = monotonicNanos();
        if (!live(now, release) || flight.gate.generation != generation || !flight.started) {
            return false;
        }
        *output = flight.motion.sample((now - flight.started) / 1e6f, flight.lastAlpha);
        if (output->triggerSeed) {
            const bool firingSeed = !flight.seedSent && flight.proxy && flight.packageLen > 0;
            queueSeedRelease(release, output->seedSide, output->seedOverlapMs);
            if (firingSeed && flight.log) {
                __android_log_print(ANDROID_LOG_INFO, "IslandAnim",
                                    "Home seed trigger frames=%u side=%.2f overlap=%.0fms position=%.0f%%",
                                    flight.frames, output->seedSide, output->seedOverlapMs,
                                    flight.config.seedPosition * 100.f);
            }
        }
        if (output->triggerExpand) {
            const bool firing = !flight.expandSent && flight.proxy && flight.packageLen > 0;
            queueExpandRelease(release, output->seedSide, output->seedOverlapMs);
            if (firing && flight.log) {
                __android_log_print(ANDROID_LOG_INFO, "IslandAnim",
                                    "Home expand trigger frames=%u", flight.frames);
            }
        }
    }
    return true;
}

}  // namespace island
