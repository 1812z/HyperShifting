#include "overlay_buffer_fence.h"
#include "overlay_buffer_pool.h"

#include <cassert>
#include <cstdio>

int main() {
    using island::OverlayBufferFence;
    assert(island::openingOverlaySlotLimit(1080, 2400) == 7);
    assert(island::openingOverlaySlotLimit(1440, 3200) == 4);
    assert(island::openingOverlaySlotLimit(0, 2400) == 4);
    OverlayBufferFence slot;
    bool ready = false;
    int closed = -1;
    const auto signaled = [&](int fd) { assert(fd == 41 || fd == 52); return ready; };
    const auto close = [&](int fd) { assert(closed == -1); closed = fd; };

    assert(slot.acquire(signaled, close));
    assert(!slot.acquire(signaled, close)); // GPU result awaiting publication.
    slot.release(); // Discarded before submission: no SurfaceFlinger reader.
    assert(slot.acquire(signaled, close));
    assert(!slot.acquire(signaled, close)); // Submitted, but no release callback.
    slot.release(41);
    assert(!slot.acquire(signaled, close) && closed == -1); // Callback with unsignaled fence.
    ready = true;
    assert(slot.acquire(signaled, close) && closed == 41);
    assert(!slot.acquire(signaled, close)); // Same fd can never grant a second lease.
    slot.release(52);
    closed = -1;
    slot.dispose(close);
    assert(closed == 52 && !slot.acquire(signaled, close));
    std::puts("Overlay buffer fence passed held, released, signaled and retired cases");
}
