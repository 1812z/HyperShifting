#include "opening_render_match.h"

#include <cassert>
#include <cstdio>

int main() {
    using namespace island;
    const float peak = 24.f;
    const float desired = 8.f;
    assert(openingProjectionBlur(desired, peak, false, 350.f) == peak); // late first capture
    assert(openingProjectionBlur(desired, peak, true, 0.f) == peak);
    assert(openingProjectionBlur(desired, peak, true, 15.f) >
           openingProjectionBlur(desired, peak, true, 32.5f));
    assert(openingProjectionBlur(desired, peak, true, 32.5f) == (peak + desired) * .5f);
    assert(openingProjectionBlur(desired, peak, true, 65.f) == desired);
    assert(openingProjectionBlur(0.f, peak, true, 100.f) == 0.f);
    assert(openingProjectionBlur(.01f, peak, true, 5.f) < .02f); // converges on short tail
    assert(openingProjectionBlur(0.f, 0.f, false, 350.f) == 0.f);
    const GenieWarp current{true, 10.f, 2000.f, 600.f, 810.f, 600.f, 940.f, 80.f, .8f,
                            0.f, 1.f, true, 0.f};
    auto previous = current;
    assert(matchesOpeningPose(previous, current, 1200.f, 2600.f, 17.f, false));
    assert(!matchesOpeningPose(previous, current, 1200.f, 2600.f, 35.f, false));
    previous.botWidth -= 40.f;
    assert(matchesOpeningPose(previous, current, 1200.f, 2600.f, 17.f, false));
    assert(!matchesOpeningPose(previous, current, 1200.f, 2600.f, 17.f, true));
    previous = current;
    previous.blurPx = 2.f;
    assert(!matchesOpeningPose(previous, current, 1200.f, 2600.f, 8.f, true));
    previous = current;
    previous.opening = false;
    assert(!matchesOpeningPose(previous, current, 1200.f, 2600.f, 8.f, false));
    std::puts("Opening projection respects initial blur even on late first display and fades smoothly; stale/blurred handoffs rejected");
}
