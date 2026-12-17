#include "flight.h"

#include <algorithm>
#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <android/log.h>
#include <atomic>
#include <cerrno>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <fcntl.h>
#include <mutex>
#include <memory>
#include <sys/stat.h>
#include <unistd.h>

#include "app_blur.h"
#include "genie_renderer.h"
#include "frame_hook.h"
#include "launcher_gate.h"
#include "motion.h"
#include "open_diagnostics.h"
#include "open_motion.h"
#include "opening_render_match.h"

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
constexpr int32_t kRateSampleCount = 41;
constexpr int32_t kRateScale = 100'000;
struct RateSuffix {
    int32_t magic;
    int32_t samples[kRateSampleCount];
};
static_assert(sizeof(RateSuffix) == 168);
constexpr int32_t kSpring = 1, kNativeAlpha = 2, kLog = 4, kDeferExpand = 8, kNoCardTilt = 16;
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
    float minWidth{}, lastAlpha{}, lastSourceW{}, lastSourceH{}, seedOverlapMs{};
    unsigned frames{};
    bool log{}, reversing{}, seedSent{}, expandSent{}, appDetached{};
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

// iOS-style "island -> app" expansion. It is a separate state machine from
// the app->island flight: the launcher's MiuiSystemUiProxy onDynamicOpenAnimStart
// (transaction 65) starts it while the app window is at its island-sized
// start frame, and the same SurfaceParams applier applies it.
struct OpenFlight {
    FlightGate gate;
    OpenMotionConfig config;
    OpenMotion motion;
    std::shared_ptr<AIBinder> tailProxy;
    int64_t requested{};
    int64_t started{};
    int64_t firstSample{}, lastSample{}, maxInterval{};
    float lastNativeWidth{}, lastNativeHeight{}, lastCustomWidth{}, lastCustomHeight{};
    float revealBudgetMs{}, revealDelayMs{};
    int64_t lastProjectionSample{};
    float projectionIntervalMs{8.33f};
    bool holdingReveal{}, revealCommitted{}, stockTimingEligible{};
    bool loggedRevealPose{}, loggedNearFullscreenPose{};
    unsigned frames{}, genieFrames{}, liveFrames{};
    bool log{};
};
std::atomic<bool> openActive{false};
OpenFlight openFlight;
// Compact and expanded routes can have different OEM ownership windows.
OpenLeashEvidence openLeashEvidence[2];

struct OpenReply {
    int32_t magic, version, flags, screenWidth, screenHeight, timeScale;
};
static_assert(sizeof(OpenReply) == 24);
struct OpenReplyV2 {
    int32_t magic, version, flags, screenWidth, screenHeight, timeScale;
    int32_t cornerRadius, holeX, holeY, holeWidth, holeHeight;
};
static_assert(sizeof(OpenReplyV2) == 44);
struct OpenReplyV3 {
    OpenReplyV2 config;
    // Parcel writes the 64-bit time as eight bytes, without extra padding.
    uint32_t startNsLo, startNsHi;
};
static_assert(sizeof(OpenReplyV3) == 52);
struct OpenReplyV4 {
    OpenReplyV3 timing;
    int32_t initialBlur;
};
static_assert(sizeof(OpenReplyV4) == 56);
struct OpenOverlapWire {
    int32_t magic, triggerPercent;
    uint32_t collapseNsLo, collapseNsHi;
};
static_assert(sizeof(OpenOverlapWire) == 16);
constexpr int32_t kOpenMagic = 0x4F50454E;
constexpr int32_t kOpenOverlapMagic = 0x4F56524C;
constexpr int32_t kOpenRateMagic = 0x4F524154;
static_assert(kRateSampleCount == OpeningRate::kIntervals + 1 &&
              kRateScale == OpeningRate::kFixedScale);
constexpr int32_t kOpenFlagLog = 1 << 0;
constexpr int32_t kOpenFlagNoCardTilt = 1 << 1;
constexpr int32_t kOpenFlagHasGather = 1 << 2;

bool readOpenConfig(const AParcel* parcel, OpenMotionConfig& config, bool& log) {
    if (!parcel) return false;
    const int32_t size = AParcel_getDataSize(parcel);
    if (size % 4 != 0) return false;
    for (const int32_t version : {4, 3, 2}) {
        const int32_t len = version == 4 ? sizeof(OpenReplyV4) :
                            version == 3 ? sizeof(OpenReplyV3) : sizeof(OpenReplyV2);
        if (size < len + 4) continue;
        OpenReplyV4 wire{};
        const auto& r = wire.timing.config;
        if (AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(&wire), size - len, len) == STATUS_OK &&
            r.magic == kOpenMagic && r.version == version &&
            !(r.flags & ~(kOpenFlagLog | kOpenFlagNoCardTilt | kOpenFlagHasGather)) &&
            r.screenWidth >= 320 && r.screenWidth < r.screenHeight && r.screenHeight <= 16384 &&
            r.timeScale >= 500 && r.timeScale <= 2000) {
            config.screenWidth = r.screenWidth;
            config.screenHeight = r.screenHeight;
            config.timeScale = r.timeScale / 1000.f;
            config.cardTilt = !(r.flags & kOpenFlagNoCardTilt);
            config.hasGather = (r.flags & kOpenFlagHasGather) != 0;
            if (version == 4) {
                if (wire.initialBlur < 0 || wire.initialBlur > 2000) return false;
                config.initialBlur = wire.initialBlur / 1000.f;
            }
            int32_t optionalTail = 0;
            if (version >= 3 && config.cardTilt && config.hasGather) {
                const uint64_t start = (static_cast<uint64_t>(wire.timing.startNsHi) << 32) |
                                       wire.timing.startNsLo;
                const int64_t now = monotonicNanos();
                if (!start || start > INT64_MAX ||
                    static_cast<int64_t>(start) < now - 1'000'000'000LL ||
                    static_cast<int64_t>(start) > now + 100'000'000LL) return false;
                config.gatherStartNs = static_cast<int64_t>(start);
                OpenOverlapWire overlap{};
                constexpr int32_t extensionSize = sizeof(OpenOverlapWire);
                if (version == 4 && size >= len + extensionSize + 4 &&
                    AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(&overlap),
                                    size - len - extensionSize, extensionSize) == STATUS_OK &&
                    overlap.magic == kOpenOverlapMagic && overlap.triggerPercent >= 10 &&
                    overlap.triggerPercent <= 100) {
                    optionalTail = extensionSize;
                    const uint64_t collapse = (static_cast<uint64_t>(overlap.collapseNsHi) << 32) |
                                              overlap.collapseNsLo;
                    if (collapse <= INT64_MAX && static_cast<int64_t>(collapse) >= now - 750'000'000 &&
                        static_cast<int64_t>(collapse) <= now + 100'000'000) {
                        config.gatherStartNs = static_cast<int64_t>(collapse);
                        config.openTriggerPercent = overlap.triggerPercent;
                    }
                }
            }
            // Prefix OVRL with an optional task ticket. Old launchers simply
            // ignore the extension; no confirmation means Shell stays untouched.
            int32_t ticket[2]{};
            if (config.openTriggerPercent && r.timeScale > 1000 &&
                size >= len + optionalTail + 12 &&
                AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(ticket),
                                size - len - optionalTail - 8, 8) == STATUS_OK &&
                ticket[0] == 0x54414c32 && ticket[1] > 0) {
                optionalTail += 8;
                config.shellTaskId = ticket[1];
            }
            RateSuffix openRate{};
            constexpr int32_t rateSize = sizeof(RateSuffix);
            if (version == 4 && size >= len + optionalTail + rateSize + 4 &&
                AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(&openRate),
                                size - len - optionalTail - rateSize, rateSize) == STATUS_OK &&
                openRate.magic == kOpenRateMagic) {
                config.openingRate.set(openRate.samples);
            }
            if (r.cornerRadius > 0 && r.cornerRadius <= r.screenWidth / 2) {
                config.screenCornerRadius = static_cast<float>(r.cornerRadius);
            }
            if (r.holeX > 0 && r.holeX < r.screenWidth && r.holeY > 0 && r.holeY < r.screenHeight / 4 &&
                r.holeWidth > 0 && r.holeHeight > 0) {
                config.holeX = static_cast<float>(r.holeX);
                config.holeY = static_cast<float>(r.holeY);
                config.holeWidth = static_cast<float>(r.holeWidth);
                config.holeHeight = static_cast<float>(r.holeHeight);
            }
            log = (r.flags & kOpenFlagLog) != 0;
            return true;
        }
    }
    constexpr int32_t length = sizeof(OpenReply);
    if (size < length + 4) return false;
    OpenReply r{};
    if (AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(&r), size - length, length) != STATUS_OK ||
        r.magic != kOpenMagic || r.version != 1 || (r.flags & ~kOpenFlagLog) ||
        r.screenWidth < 320 || r.screenWidth >= r.screenHeight || r.screenHeight > 16384 ||
        r.timeScale < 500 || r.timeScale > 2000) {
        return false;
    }
    config.screenWidth = r.screenWidth;
    config.screenHeight = r.screenHeight;
    config.timeScale = r.timeScale / 1000.f;
    log = (r.flags & kOpenFlagLog) != 0;
    return true;
}

void finishOpenLocked(const char* reason) {
    const uint64_t gen = openFlight.gate.generation;
    openActive.store(false, std::memory_order_release);
    const int64_t end = gen ? monotonicNanos() : 0;
    if (gen && openFlight.stockTimingEligible && !openFlight.config.shellTail) {
        const bool oemEnd = std::strcmp(reason, "oem_open_end") == 0 ||
                            std::strcmp(reason, "oem_finish") == 0;
        const auto& g = openFlight.gate;
        const bool finishedPose = openFlight.lastNativeWidth >= .975f * g.screenWidth &&
                                  openFlight.lastNativeHeight >= .975f * g.screenHeight &&
                                  openFlight.lastCustomWidth >= .995f * g.screenWidth &&
                                  openFlight.lastCustomHeight >= .995f * g.screenHeight;
        openLeashEvidence[openFlight.config.hasGather].record(
                {oemEnd, finishedPose, openFlight.frames,
                 (openFlight.firstSample - openFlight.requested) / 1e6f,
                 (openFlight.lastSample - openFlight.requested) / 1e6f,
                 (end - openFlight.requested) / 1e6f, openFlight.maxInterval / 1e6f}, end);
    }
    if (gen) {
        noteOpenDiag(OpenDiag::EndSummary, openFlight.genieFrames, openFlight.liveFrames);
        noteOpenCadenceEnd(gen);
        if (openDiagnosticEnabled()) {
            noteOpenDiag(OpenDiag::EndTiming, (end - openFlight.requested) / 1'000'000,
                         openFlight.frames);
        }
    }
    if (gen && openFlight.log) {
        const unsigned frames = openFlight.frames;
        const float first = frames ? (openFlight.firstSample - openFlight.requested) / 1e6f : -1.f;
        const float last = frames ? (openFlight.lastSample - openFlight.requested) / 1e6f : -1.f;
        const float avg = frames > 1 ? (last - first) / (frames - 1) : 0.f;
        const float screenW = openFlight.gate.screenWidth;
        __android_log_print(ANDROID_LOG_INFO, "IslandAnim",
                "Home open summary gen=%llu reason=%s scale=%.2f frames=%u first=%.1fms "
                "last=%.1fms end=%.1fms avg_interval=%.1fms max_interval=%.1fms nativeW=%.3f "
                "customW=%.3f gather=%.1fms revealBudget=%.1fms genie=%u live=%u",
                static_cast<unsigned long long>(gen), reason, openFlight.config.scale(),
                frames, first, last, (end - openFlight.requested) / 1e6f, avg,
                openFlight.maxInterval / 1e6f, openFlight.lastNativeWidth / screenW,
                openFlight.lastCustomWidth / screenW, openFlight.config.gatherMs(),
                openFlight.revealBudgetMs, openFlight.genieFrames, openFlight.liveFrames);
    }
    openFlight = {};
    if (gen) {
        clearGenieOverlay(gen);
        clearAppBlur(gen);
        clearFlightElementSurface(gen);
    }
}

void applySampleInts(const int32_t* samples, MotionConfig& config) {
    bool custom = false;
    for (int i = 0; i < kRateSampleCount; ++i) {
        if (samples[i] < 0 || samples[i] > kRateScale) return;
        const float value = samples[i] / static_cast<float>(kRateScale);
        config.rateSamples[i] = value;
        const float linear = i / static_cast<float>(kRateSampleCount - 1);
        if (std::abs(value - linear) > 5e-4f) custom = true;
    }
    config.customRate = custom;
}

bool readHomeRateCache(MotionConfig& config) {
    static char cachePath[256]{};
    static bool pathReady = false;
    static bool pathTried = false;
    if (!pathTried) {
        pathTried = true;
        const int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
        if (fd >= 0) {
            char pkg[128]{};
            const ssize_t n = read(fd, pkg, sizeof(pkg) - 1);
            close(fd);
            if (n > 0 && std::memchr(pkg, '\0', static_cast<size_t>(n))) {
                const uint32_t userId = static_cast<uint32_t>(getuid()) / 100000u;
                const int len = std::snprintf(cachePath, sizeof(cachePath),
                                              "/data/user/%u/%s/cache/.island_rate_curve", userId,
                                              pkg);
                pathReady = len > 0 && len < static_cast<int>(sizeof(cachePath));
            }
        }
    }
    if (!pathReady) return false;

    static struct timespec lastMtime{};
    static off_t lastSize{-1};
    static bool cachedCustom = false;
    static int32_t cachedTimeScaleMilli = 0;
    static float cachedSamples[kRateSampleCount]{};

    struct stat st{};
    if (stat(cachePath, &st) != 0 || st.st_size <= 0 || st.st_size > 2048) return false;
    if (st.st_mtim.tv_sec == lastMtime.tv_sec && st.st_mtim.tv_nsec == lastMtime.tv_nsec &&
        st.st_size == lastSize) {
        config.customRate = cachedCustom;
        if (cachedCustom) {
            std::memcpy(config.rateSamples, cachedSamples, sizeof(cachedSamples));
        }
        if (cachedTimeScaleMilli >= 500 && cachedTimeScaleMilli <= 2000) {
            config.timeScale = cachedTimeScaleMilli / 1000.f;
        }
        return true;
    }

    const int fd = open(cachePath, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    char buf[1024]{};
    ssize_t total = 0;
    while (total < static_cast<ssize_t>(sizeof(buf) - 1)) {
        const ssize_t r = read(fd, buf + total, sizeof(buf) - 1 - static_cast<size_t>(total));
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) break;
        total += r;
    }
    close(fd);
    if (total <= 0) return false;
    buf[total] = '\0';

    constexpr char kHeaderV1[] = "ISLAND_RATE_V1 ";
    constexpr char kHeaderV2[] = "ISLAND_RATE_V2 ";
    constexpr size_t kHeaderV1Len = sizeof(kHeaderV1) - 1;
    constexpr size_t kHeaderV2Len = sizeof(kHeaderV2) - 1;
    bool isV2 = false;
    const char* cursor = nullptr;
    if (std::strncmp(buf, kHeaderV2, kHeaderV2Len) == 0) {
        isV2 = true;
        cursor = buf + kHeaderV2Len;
    } else if (std::strncmp(buf, kHeaderV1, kHeaderV1Len) == 0) {
        cursor = buf + kHeaderV1Len;
    } else {
        return false;
    }

    char* end = nullptr;
    const long customFlag = std::strtol(cursor, &end, 10);
    if (end == cursor || (customFlag != 0 && customFlag != 1)) return false;
    cursor = end;

    int32_t timeScaleMilli = 0;
    if (isV2) {
        const long parsedScale = std::strtol(cursor, &end, 10);
        if (end == cursor || parsedScale < 500 || parsedScale > 2000) return false;
        timeScaleMilli = static_cast<int32_t>(parsedScale);
        cursor = end;
    }

    int32_t parsed[kRateSampleCount]{};
    for (int i = 0; i < kRateSampleCount; ++i) {
        const long val = std::strtol(cursor, &end, 10);
        if (end == cursor || val < 0 || val > kRateScale) return false;
        parsed[i] = static_cast<int32_t>(val);
        cursor = end;
    }
    applySampleInts(parsed, config);
    if (customFlag == 0) config.customRate = false;
    if (isV2) config.timeScale = timeScaleMilli / 1000.f;
    lastMtime = st.st_mtim;
    lastSize = st.st_size;
    cachedCustom = config.customRate;
    cachedTimeScaleMilli = timeScaleMilli;
    std::memcpy(cachedSamples, config.rateSamples, sizeof(cachedSamples));
    return true;
}

bool readConfig(const AParcel* parcel, MotionConfig& config, bool& log) {
    if (!parcel) return false;
    const int32_t size = AParcel_getDataSize(parcel);
    constexpr int32_t length = sizeof(Reply);
    if (size < length + 4 || size % 4 != 0) return false;
    Reply r{};
    if (AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(&r), size - length, length) != STATUS_OK ||
        r.magic != 0x49534c44 || r.version != 1 ||
        (r.flags & ~(kSpring | kNativeAlpha | kLog | kDeferExpand | kNoCardTilt)) ||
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
    bool hasRateInParcel = false;
    if (size >= withBlur + 4 && hole.magic == 0x484f4c45 &&
        AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(blur), size - withBlur, sizeof(blur)) == STATUS_OK &&
        blur[0] == 0x424c5552 && blur[1] >= 0 && blur[1] <= 200) {
        config.initialBlur = blur[1] / 100.f;
        RateSuffix rate{};
        constexpr int32_t withRate = withBlur + sizeof(RateSuffix);
        if (size >= withRate + 4 &&
            AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(&rate), size - withRate,
                            sizeof(RateSuffix)) == STATUS_OK &&
            rate.magic == 0x52415445) {
            applySampleInts(rate.samples, config);
            hasRateInParcel = true;
        }
        int32_t position[2]{};
        const int32_t withPosition =
                (hasRateInParcel ? withRate : withBlur) + static_cast<int32_t>(sizeof(position));
        if (size >= withPosition + 4 &&
            AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(position),
                            size - withPosition, sizeof(position)) == STATUS_OK &&
            position[0] == 0x504f534e && position[1] >= 10 && position[1] <= 90) {
            config.seedPosition = position[1] / 100.f;
        }
    }
    config.timeScale = r.timeScale / 1000.f;
    MotionConfig homeCache{};
    if (readHomeRateCache(homeCache)) {
        if (!hasRateInParcel) {
            config.customRate = homeCache.customRate;
            std::memcpy(config.rateSamples, homeCache.rateSamples, sizeof(homeCache.rateSamples));
        }
        if (homeCache.timeScale >= .5f && homeCache.timeScale <= 2.f) {
            config.timeScale = homeCache.timeScale;
        }
    }
    config.spring = r.flags & kSpring;
    config.nativeAlpha = r.flags & kNativeAlpha;
    config.deferExpand = (r.flags & kDeferExpand) && !config.nativeAlpha;
    config.cardTilt = (r.flags & kNoCardTilt) == 0;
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
    clearGenieOverlay(flight.gate.generation);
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
        finishOpenLocked("close_start");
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
                       flight.config.nativeAlpha, flight.config.cardTilt, flight.log};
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

bool parseIslandOpen(const AParcel* reply, OpenMotionConfig& config, bool& log) {
    return readOpenConfig(reply, config, log);
}

bool startIslandOpen(const OpenMotionConfig& config, bool log, const LauncherElement& element,
                     int64_t acceptedNs, AIBinder* proxy, int32_t taskId) {
    if (element.appLayerId < 0 || element.appLayerId == element.layerId) return false;
    DeferredRelease release;
    {
        std::lock_guard lock(stateLock);
        finish("opening", release);
        finishOpenLocked("new_open");
        openFlight.config = config;
        openFlight.stockTimingEligible = config.cardTilt && isVerifiedOpening9262();
        if (openFlight.stockTimingEligible) {
            if (proxy && config.gatherStartNs > 0 && config.scale() > 1.f && config.hasGather &&
                config.openTriggerPercent > 0 && taskId > 0 && taskId == config.shellTaskId) {
                AIBinder_incStrong(proxy);
                openFlight.tailProxy = std::shared_ptr<AIBinder>(proxy, AIBinder_decStrong);
                openFlight.config.shellTail = true;
            }
            openFlight.config.provenLeashMs =
                    openLeashEvidence[config.hasGather].safeMs(acceptedNs, config.hasGather);
        }
        openFlight.gate = {++sequence, element.layerId, element.appLayerId,
                           config.screenWidth, config.screenHeight, false, config.cardTilt, log};
        openFlight.requested = acceptedNs;
        openFlight.log = log;
        openActive.store(true, std::memory_order_release);
        noteOpenDiag(OpenDiag::OpenArmed, config.cardTilt, config.hasGather);
        if (log) {
            __android_log_print(ANDROID_LOG_INFO, "IslandAnim",
                                "Home open app=%d element=%d screen=%.0fx%.0f scale=%.2f",
                                element.appLayerId, element.layerId, config.screenWidth,
                                config.screenHeight, config.timeScale);
        }
    }
    return true;
}

bool activeIslandOpen(FlightGate* gate) {
    if (!openActive.load(std::memory_order_acquire)) {
        // Target enumeration may follow OpenStart. The frame lookup is the
        // first safe place to claim a complete, unambiguous late batch.
        tryBindPendingIslandOpen();
        if (!openActive.load(std::memory_order_acquire)) return false;
    }
    std::lock_guard lock(stateLock);
    if (!openActive.load(std::memory_order_relaxed)) return false;
    if (monotonicNanos() - openFlight.requested > 2'000'000'000LL) {
        finishOpenLocked("request_watchdog");
        return false;
    }
    *gate = openFlight.gate;
    return true;
}

bool sampleIslandOpen(uint64_t generation, uintptr_t windowId, float sourceWidth,
                      float sourceHeight, const WindowFrame& original, FlightFrame* output) {
    std::lock_guard lock(stateLock);
    if (!openActive.load(std::memory_order_acquire) || generation != openFlight.gate.generation ||
        windowId > INT32_MAX || static_cast<int32_t>(windowId) != openFlight.gate.appLayerId ||
        sourceWidth != openFlight.gate.screenWidth || sourceHeight != openFlight.gate.screenHeight) {
        return false;
    }
    const int64_t now = monotonicNanos();
    if (!openFlight.started) {
        if (!(original.width > 0.f) || !(original.height > 0.f) || original.width > sourceWidth) {
            return false;
        }
        // The launcher starts the app window at the island's bottom edge, so
        // the first native frame tells where the island sits.
        OpenAnchor anchor{};
        anchor.centerX = sourceWidth * .5f;
        const float nativeCenter = original.left + original.width * .5f;
        if (std::abs(nativeCenter - anchor.centerX) < sourceWidth * .1f) anchor.centerX = nativeCenter;
        if (original.top >= sourceHeight * .04f && original.top <= sourceHeight * .30f &&
            original.width < sourceWidth * .97f) {
            anchor.islandBottom = original.top;
        } else {
            anchor.islandBottom = sourceHeight * .162f;
        }
        anchor.islandTop = sourceHeight * .020f;
        openFlight.motion.begin(openFlight.config, anchor);
        openFlight.started = openFlight.motion.startNs(now, openFlight.requested);
        if (openFlight.config.cardTilt) {
            if (openDiagnosticEnabled()) {
                noteOpenDiag(OpenDiag::TimingPlan,
                             static_cast<int>(std::round(openFlight.config.scale() * 1000.f)),
                             static_cast<int>(std::round(openFlight.motion.durationMs())));
                if (openFlight.config.openTriggerPercent > 0) {
                    noteOpenDiag(OpenDiag::OverlapPlan, openFlight.config.openTriggerPercent,
                                 static_cast<int>(std::round(openFlight.config.gatherMs())));
                }
            }
            openFlight.revealBudgetMs =
                    openFlight.motion.revealBudgetMs(openFlight.started, openFlight.requested);
            if (openFlight.revealBudgetMs < 90.f) {
                // The first usable frame was too late to fit a coherent
                // reveal; keep this opening entirely on its live native path.
                finishOpenLocked("late_first_frame");
                return false;
            }
        }
        if (openFlight.log) {
            __android_log_print(ANDROID_LOG_INFO, "IslandAnim",
                                "Home open motion layer=%d native=%.0f,%.0f %.0fx%.0f r=%.0f a=%.2f "
                                "anchor=%.0f,%.0f duration=%.1fms gather=%.1fms revealBudget=%.1fms",
                                static_cast<int32_t>(windowId), original.left, original.top,
                                original.width, original.height, original.radius, original.alpha,
                                anchor.centerX, anchor.islandBottom, openFlight.motion.durationMs(),
                                openFlight.config.gatherMs(), openFlight.revealBudgetMs);
        }
    }
    if (now - openFlight.started > 1'500'000'000LL) {
        finishOpenLocked("sample_watchdog");
        return false;
    }
    if (openFlight.frames++ == 0) {
        noteOpenDiag(OpenDiag::FirstFrame, (now - openFlight.requested) / 1'000'000,
                     static_cast<int>(openFlight.revealBudgetMs));
    }
    const float elapsedMs = (now - openFlight.started) / 1e6f;
    const float lead = openFlight.config.gatherMs();
    float sampleAt = elapsedMs;
    float remainingGather = lead - elapsedMs;
    if (openFlight.config.cardTilt && remainingGather <= 0.f &&
        !openFlight.revealCommitted) {
        const auto prepared = openingGeniePreparation(generation);
        const float limit = openingHoldLimitMs(openFlight.revealBudgetMs,
                                                    openFlight.config.openTriggerPercent > 0,
                                                    openFlight.config.hasGather,
                                                    openFlight.config.openTriggerPercent);
        const float waited = -remainingGather;
        if (prepared == OpeningGeniePreparation::Pending && waited < limit) {
            // Keep the app hidden for a short in-flight capture, not for a
            // known blank frame. Preserve the original fullscreen deadline.
            openFlight.holdingReveal = true;
            sampleAt = lead;
            remainingGather = limit - waited;
        } else {
            if (openFlight.holdingReveal) openFlight.revealDelayMs = std::min(waited, limit);
            if (openFlight.config.shellTail) {
                openFlight.revealBudgetMs = openFlight.motion.revealBudgetMs(
                        openFlight.started, openFlight.requested, openFlight.revealDelayMs);
            }
            openFlight.revealCommitted = true;
        }
    }
    const float sampled = sampleAt - openFlight.revealDelayMs;
    const float budget = openFlight.revealBudgetMs -
            (openFlight.config.shellTail ? 0.f : openFlight.revealDelayMs);
    *output = openFlight.motion.sample(sampled, budget);
    output->openingRevealInMs = remainingGather;
    if (openFlight.config.cardTilt) {
        const float interval = (now - openFlight.lastProjectionSample) / 1e6f;
        if (interval >= 5.f) {
            openFlight.lastProjectionSample = now;
            if (interval <= 25.f) {
                openFlight.projectionIntervalMs =
                        .60f * openFlight.projectionIntervalMs + .40f * interval;
            }
        }
        if (output->app.alpha > 0.f && output->genie.active &&
            output->genie.alpha >= output->app.alpha) {
            const auto next = openFlight.motion.sample(
                    sampled + openingProjectionLeadMs(openFlight.projectionIntervalMs), budget);
            // Never predict across the handoff while the live app is still hidden.
            if (next.genie.active && next.genie.alpha >= next.app.alpha) {
                output->openingNextWarp = next.genie;
            }
        }
    }
    if (openDiagnosticEnabled() && openFlight.config.cardTilt && output->app.alpha > .08f) {
        const auto at = static_cast<int>((now - openFlight.requested) / 1'000'000);
        if (!openFlight.loggedRevealPose) {
            openFlight.loggedRevealPose = true;
            noteOpenDiag(OpenDiag::RevealPose, at,
                         static_cast<int>(budget));
        }
        if (!openFlight.loggedNearFullscreenPose &&
            output->app.width >= .95f * openFlight.gate.screenWidth &&
            output->app.height >= .95f * openFlight.gate.screenHeight) {
            openFlight.loggedNearFullscreenPose = true;
            noteOpenDiag(OpenDiag::NearFullscreenPose, at);
        }
    }
    if (openFlight.log || openFlight.stockTimingEligible) {
        if (openFlight.lastSample) {
            openFlight.maxInterval = std::max(openFlight.maxInterval, now - openFlight.lastSample);
        } else {
            openFlight.firstSample = now;
        }
        openFlight.lastSample = now;
        openFlight.lastNativeWidth = original.width;
        openFlight.lastNativeHeight = original.height;
        openFlight.lastCustomWidth = output->app.width;
        openFlight.lastCustomHeight = output->app.height;
    }
    return true;
}

// Once, on the first sharp live frame. No crossing process boundaries
// under the motion mutex and no retained app surface or activity objects.
void confirmLiveTail(uint64_t generation) {
    std::shared_ptr<AIBinder> proxy;
    int64_t epoch{}, reveal{};
    int32_t layer{}, task{}, windowMs{};
    {
        std::lock_guard lock(stateLock);
        auto& f = openFlight;
        if (!f.tailProxy || generation != f.gate.generation || !f.revealCommitted ||
            f.revealBudgetMs < 540.f) return;
        proxy = std::move(f.tailProxy);
        epoch = f.config.gatherStartNs;
        reveal = f.started + static_cast<int64_t>((f.config.gatherMs() + f.revealDelayMs) * 1e6f);
        layer = f.gate.appLayerId;
        task = f.config.shellTaskId;
        windowMs = static_cast<int32_t>(f.revealBudgetMs);
    }
    AParcel* in = nullptr;
    if (AIBinder_prepareTransaction(proxy.get(), &in) != STATUS_OK || !in) return;
    if (AParcel_writeInt32(in, 0x54414c32) != STATUS_OK ||
        AParcel_writeInt64(in, epoch) != STATUS_OK ||
        AParcel_writeInt64(in, reveal) != STATUS_OK ||
        AParcel_writeInt32(in, task) != STATUS_OK ||
        AParcel_writeInt32(in, layer) != STATUS_OK ||
        AParcel_writeInt32(in, windowMs) != STATUS_OK) {
        AParcel_delete(in);
        return;
    }
    AParcel* out = nullptr;
    AIBinder_transact(proxy.get(), 0x00495354, &in, &out, FLAG_ONEWAY);
    if (out) AParcel_delete(out);
}

bool shouldMaskRawOpeningLayer(uint64_t generation, int32_t layer) {
    std::lock_guard lock(stateLock);
    if (!openActive.load(std::memory_order_relaxed) ||
        openFlight.gate.generation != generation) return false;
    const auto& config = openFlight.config;
    const auto& gate = openFlight.gate;
    const int64_t anchor = openFlight.started ? openFlight.started
            : config.gatherStartNs ? config.gatherStartNs : openFlight.requested;
    return maskRawOpeningLayer(config.cardTilt, config.hasGather, openFlight.revealCommitted,
                               layer, gate.appLayerId, gate.elementLayerId, monotonicNanos(),
                               anchor, config.gatherMs(), openingHoldLimitMs(
                                       openFlight.revealBudgetMs, config.openTriggerPercent > 0,
                                       config.hasGather, config.openTriggerPercent));
}

void noteOpenGenieFrame(uint64_t generation, bool presented) {
    std::lock_guard lock(stateLock);
    if (!openActive.load(std::memory_order_relaxed) ||
        generation != openFlight.gate.generation) return;
    if (presented) {
        if (openFlight.genieFrames++ == 0 && openDiagnosticEnabled()) {
            noteOpenDiag(OpenDiag::FirstGenie, (monotonicNanos() - openFlight.requested) / 1'000'000,
                         openFlight.frames);
        }
    } else {
        ++openFlight.liveFrames;
    }
}

void endIslandOpen(const char* reason) {
    std::lock_guard lock(stateLock);
    if (openActive.load(std::memory_order_acquire)) finishOpenLocked(reason);
}

void onLayerRemoved(uint64_t generation, int32_t layerId) {
    DeferredRelease release;
    bool wakeStandalone = false;
    {
        std::lock_guard lock(stateLock);
        // A new close may already have reused the same leash while we inspected it.
        if (flight.gate.generation == generation && flight.gate.appLayerId == layerId) {
            const int64_t now = monotonicNanos();
            const float elapsedMs = flight.started ? (now - flight.started) / 1e6f : 0.f;
            const bool continueGenie = flight.started && flight.config.cardTilt &&
                                       !flight.reversing && !flight.expandSent &&
                                       elapsedMs < flight.motion.durationMs() &&
                                       hasGenieCaptureReady(generation);
            if (continueGenie) {
                flight.appDetached = true;
                wakeStandalone = true;
                if (flight.log) {
                    __android_log_print(
                            ANDROID_LOG_INFO, "IslandAnim",
                            "Home app detached at %.1f/%.1fms -> standalone Genie",
                            elapsedMs, flight.motion.durationMs());
                }
            } else {
                finish("app removed", release);
            }
        } else if (flight.gate.generation == generation && flight.gate.elementLayerId == layerId) {
            clearFlightElementSurface(generation);
        }
        if (openFlight.gate.generation == generation && openFlight.gate.appLayerId == layerId) {
            finishOpenLocked("leash_removed");
        }
    }
    if (wakeStandalone) {
        triggerGenieStandalone(generation);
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
        if (id != gate.appLayerId || flight.appDetached) return false;
        flight.lastSourceW = w;
        flight.lastSourceH = h;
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

bool stepStandaloneGenie(uint64_t generation, WindowFrame* app, GenieWarp* genie,
                         float* sourceWidth, float* sourceHeight, bool* appDetached) {
    if (!app || !genie || !sourceWidth || !sourceHeight || !appDetached) return false;
    DeferredRelease release;
    {
        std::lock_guard lock(stateLock);
        const int64_t now = monotonicNanos();
        if (!live(now, release) || flight.gate.generation != generation || !flight.started ||
            !flight.config.cardTilt || flight.reversing) {
            return false;
        }
        const float elapsedMs = (now - flight.started) / 1e6f;
        const float duration = flight.motion.durationMs();
        const FlightFrame frame = flight.motion.sample(elapsedMs, 0.f);
        if (frame.triggerSeed) {
            queueSeedRelease(release, frame.seedSide, frame.seedOverlapMs);
        }
        if (frame.triggerExpand) {
            const bool firing = !flight.expandSent && flight.proxy && flight.packageLen > 0;
            queueExpandRelease(release, frame.seedSide, frame.seedOverlapMs);
            if (firing && flight.log) {
                __android_log_print(ANDROID_LOG_INFO, "IslandAnim",
                                    "Home standalone expand trigger elapsed=%.1fms", elapsedMs);
            }
        }
        if (elapsedMs >= duration || !frame.genie.active || frame.genie.alpha <= 0.f) {
            finish("standalone complete", release);
            return false;
        }
        *app = frame.app;
        *genie = frame.genie;
        *sourceWidth = flight.lastSourceW > 1.f ? flight.lastSourceW : flight.config.screenWidth;
        *sourceHeight = flight.lastSourceH > 1.f ? flight.lastSourceH : flight.config.screenHeight;
        *appDetached = flight.appDetached;
        return true;
    }
}

}  // namespace island
