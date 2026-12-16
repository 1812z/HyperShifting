#pragma once

#include <atomic>

namespace island {

// Single GL writer; SurfaceFlinger can release on any thread.
// A callback with an fd is not itself permission to rewrite the buffer.
class OverlayBufferFence {
public:
    static constexpr int kReady = -1;
    static constexpr int kHeld = -2;
    static constexpr int kRejected = -3;

    template <typename IsSignaled, typename Close>
    bool acquire(IsSignaled signaled, Close close) {
        const int fd = state_.load(std::memory_order_acquire);
        if (fd == kHeld || fd == kRejected || (fd >= 0 && !signaled(fd))) return false;
        state_.store(kHeld, std::memory_order_relaxed);
        if (fd >= 0) close(fd);
        return true;
    }

    void release(int fd = kReady) { state_.store(fd, std::memory_order_release); }

    template <typename Close>
    void dispose(Close close) {
        const int fd = state_.exchange(kRejected, std::memory_order_acq_rel);
        if (fd >= 0) close(fd);
    }

private:
    std::atomic<int> state_{kReady};
};

} // namespace island
