#include "open_diagnostics.h"

#ifndef NDEBUG

#include <android/log.h>
#include <atomic>
#include <array>
#include <cerrno>
#include <cstdio>
#include <cstdint>
#include <algorithm>
#include <mutex>
#include <pthread.h>
#include <fcntl.h>
#include <time.h>
#include <unistd.h>

namespace island {
namespace {

constexpr size_t kSize = 80;
constexpr char kTemp[] = "hypershifting-open-native-v1.tmp";
constexpr char kFinal[] = "hypershifting-open-native-v1.log";
constexpr std::array<const char*, 39> kLabels{
    "native_entry", "backend_unsupported", "launcher_image_missing", "launcher_image_rejected",
    "hook_guard_rejected", "hooks_installed", "continue_open", "open_start",
    "reply_rejected", "pending_layer", "layer_claimed", "layer_expired",
    "open_armed", "first_frame", "first_genie", "end_summary",
    "capture_queued", "capture_failed", "capture_texture_ready", "capture_blank",
    "host_unavailable", "genie_live_fallback", "end_timing", "stock_background_held",
    "live_self_blur", "reveal_pose", "near_fullscreen_pose", "timing_plan", "raw_open_masked", "overlap_plan",
    "projection_frames", "projection_worker", "projection_latch", "projection_startup", "projection_pool",
    "native_finish_probe", "native_transition_finish", "native_element_end", "stock_background_clear",
};
static_assert(kLabels.size() == static_cast<size_t>(OpenDiag::StockBackgroundClear) + 1);

struct Event {
    int64_t ns;
    OpenDiag phase;
    int a;
    int b;
};

std::atomic<bool> started{false};
std::atomic<bool> active{false};
std::atomic<int64_t> lastOpenArmedNs{};
std::atomic<int> finishProbeMask{-1};
bool globalLauncher{};
pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
pthread_cond_t changed = PTHREAD_COND_INITIALIZER;
std::array<Event, kSize> ring{};
uint64_t revision{};

struct Cadence {
    uint64_t generation{};
    int fresh{}, held{}, drawn{}, busy{}, uniqueLatches{}, pendingLatches{};
    int64_t lastLatch{}, longestGap{};
    bool ended{};
};
std::mutex cadenceLock;
std::array<Cadence, 8> cadences{};

int64_t stamp() {
    timespec ts{};
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return static_cast<int64_t>(ts.tv_sec) * 1'000'000'000 + ts.tv_nsec;
}

int openCache() {
    const char* dirs[] = {
        globalLauncher ? "/data/user_de/0/com.mi.android.globallauncher/cache" :
                         "/data/user_de/0/com.miui.home/cache",
        globalLauncher ? "/data/user/0/com.mi.android.globallauncher/cache" :
                         "/data/user/0/com.miui.home/cache",
    };
    for (auto dir : dirs) {
        int fd = open(dir, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        if (fd >= 0) return fd;
    }
    return -1;
}

bool writeAll(int fd, const char* data, size_t remaining) {
    while (remaining) {
        ssize_t n = write(fd, data, remaining);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        data += n;
        remaining -= static_cast<size_t>(n);
    }
    return true;
}

void publish(const std::array<Event, kSize>& entries, uint64_t end) {
    const int dir = openCache();
    if (dir < 0) return;
    unlinkat(dir, kTemp, 0);
    const int file = openat(dir, kTemp, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (file >= 0) {
        char data[6400];
        size_t offset = static_cast<size_t>(snprintf(data, sizeof(data),
                            "schema=1 component=home pid=%d finish_probe_mask=%d\n",
                            getpid(), finishProbeMask.load(std::memory_order_relaxed)));
        const uint64_t first = end > kSize ? end - kSize : 0;
        for (uint64_t i = first; i < end; ++i) {
            const auto& e = entries[i % kSize];
            const int n = snprintf(data + offset, sizeof(data) - offset, "%lld %s %d %d\n",
                                   static_cast<long long>(e.ns), kLabels[static_cast<size_t>(e.phase)],
                                   e.a, e.b);
            if (n <= 0 || static_cast<size_t>(n) >= sizeof(data) - offset) break;
            offset += static_cast<size_t>(n);
        }
        const bool written = writeAll(file, data, offset);
        const bool closed = close(file) == 0;
        if (!written || !closed || renameat(dir, kTemp, dir, kFinal) != 0) unlinkat(dir, kTemp, 0);
    }
    close(dir);
}

void* flushThread(void*) {
    uint64_t seen = 0;
    for (;;) {
        pthread_mutex_lock(&lock);
        while (seen == revision) pthread_cond_wait(&changed, &lock);
        pthread_mutex_unlock(&lock);
        // Coalesce a burst without waking or writing on the renderer's thread.
        const timespec interval{0, 45'000'000};
        nanosleep(&interval, nullptr);
        pthread_mutex_lock(&lock);
        const auto snapshot = ring;
        seen = revision;
        pthread_mutex_unlock(&lock);
        publish(snapshot, seen);
    }
}

}  // namespace

void initOpenDiagnostic(bool globalHome) {
    if (started.exchange(true, std::memory_order_relaxed)) return;
    globalLauncher = globalHome;
    pthread_t worker;
    if (pthread_create(&worker, nullptr, flushThread, nullptr) != 0) return;
    pthread_detach(worker);
    active.store(true, std::memory_order_release);
}

void noteNativeOpenTransitionFinish(int kind, int site) {
    const auto armed = lastOpenArmedNs.load(std::memory_order_acquire);
    const auto age = stamp() - armed;
    // OEM completion may arrive just after the element-end Binder had already
    // cleared our flight. Record timing close to the same opening only.
    if (armed && age >= 0 && age <= 1'500'000'000LL) {
        noteOpenDiag(OpenDiag::NativeTransitionFinish, kind * 16 + site,
                     static_cast<int>(age / 1'000'000));
    }
}

bool openDiagnosticEnabled() {
    return active.load(std::memory_order_acquire);
}

void noteOpenDiag(OpenDiag phase, int a, int b) {
    if (!active.load(std::memory_order_acquire)) return;
    if (static_cast<size_t>(phase) >= kLabels.size()) return;
    const auto ns = stamp();
    if (phase == OpenDiag::OpenArmed) lastOpenArmedNs.store(ns, std::memory_order_release);
    if (phase == OpenDiag::NativeFinishProbe) {
        finishProbeMask.store(a | (b << 1), std::memory_order_relaxed);
    }
    pthread_mutex_lock(&lock);
    ring[revision++ % kSize] = {ns, phase, a, b};
    pthread_cond_signal(&changed);
    pthread_mutex_unlock(&lock);
}

void noteOpenCadence(uint64_t generation, OpenFrameStat stat, int64_t latchNs) {
    if (!openDiagnosticEnabled() || !generation) return;
    Cadence output;
    bool finalLatch = false;
    {
        std::lock_guard lock(cadenceLock);
        auto& c = cadences[generation % cadences.size()];
        if (c.generation > generation) return;
        if (c.generation != generation) {
            c = {};
            c.generation = generation;
        }
        switch (stat) {
            case OpenFrameStat::Fresh: ++c.fresh; ++c.pendingLatches; break;
            case OpenFrameStat::Held: ++c.held; break;
            case OpenFrameStat::Drawn: ++c.drawn; break;
            case OpenFrameStat::Busy: ++c.busy; break;
            case OpenFrameStat::Latched:
                if (c.pendingLatches > 0) --c.pendingLatches;
                if (latchNs > c.lastLatch) {
                    if (c.lastLatch > 0) c.longestGap = std::max(c.longestGap, latchNs - c.lastLatch);
                    c.lastLatch = latchNs;
                    ++c.uniqueLatches;
                }
                finalLatch = c.ended && c.pendingLatches == 0;
                if (finalLatch) output = c;
                break;
        }
    }
    if (finalLatch) {
        noteOpenDiag(OpenDiag::ProjectionLatch, output.uniqueLatches,
                     static_cast<int>(output.longestGap / 1000));
    }
}

void noteOpenCadenceEnd(uint64_t generation) {
    Cadence output;
    {
        std::lock_guard lock(cadenceLock);
        auto& c = cadences[generation % cadences.size()];
        if (c.generation != generation) return;
        c.ended = true;
        output = c;
    }
    noteOpenDiag(OpenDiag::ProjectionFrames, output.fresh, output.held);
    noteOpenDiag(OpenDiag::ProjectionWorker, output.drawn, output.busy);
    // Provisional at OEM end; a later callback can add the final tally.
    noteOpenDiag(OpenDiag::ProjectionLatch, output.uniqueLatches,
                 static_cast<int>(output.longestGap / 1000));
}

}  // namespace island

#endif
