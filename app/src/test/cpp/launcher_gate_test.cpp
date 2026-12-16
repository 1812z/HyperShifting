#include "launcher_selection.h"

#include <cassert>
#include <cstdio>
#include <initializer_list>

namespace {
using island::LauncherElement;
using namespace island::launcher_detail;

constexpr int64_t ms = 1'000'000;
constexpr int32_t kAppTask = 48705, kHomeTask = 48738, kIsland = 13991;
constexpr int32_t kHome = 2;
constexpr IslandRequest clockApp{u"com.android.deskclock", 21};
constexpr IslandRequest musicApp{u"com.example.music", 17};

struct Replay {
    LauncherSelection selection;
    int64_t now = 2'000 * ms;

    void batch(int32_t app, int32_t home, int32_t mode, int32_t task = kAppTask) {
        selection.observe(false, app, task, mode, kStandard, now);
        selection.observe(true, kIsland, -1, mode, 0, now);
        selection.observe(false, home, kHomeTask, 1 - mode, kHome, now);
    }

    LauncherElement send(uint32_t code, const IslandRequest& request = clockApp) {
        LauncherElement result;
        const bool endsFlight = selection.begin(code, request, now, result);
        assert(endsFlight == (code != kOpenEnd && !(code == kFinish && request.finishesOpen)));
        if (code == kOpenStart) selection.opening.confirmed = true;
        return result;
    }

    void open() {
        batch(14157, 14158, kOpening);
        send(kOpenStart);
        now += 496 * ms;
    }
};

void expect(LauncherElement actual, int32_t app = -1, bool reversing = false) {
    assert(actual.appLayerId == app);
    assert(actual.layerId == (app < 0 ? -1 : kIsland));
    assert(actual.reversing == reversing);
}

void replayReversals() {
    // WM app and Home transition leashes, with the observed 69->65 and 65->62 gaps.
    struct Trace { int app, home, launchMs, reverseMs; };
    constexpr Trace traces[] = {{14157, 14158, 54, 496}, {14241, 14242, 51, 861},
                                {14666, 14667, 54, 771}};
    for (const Trace& row : traces) {
        for (bool enumerateLate : {false, true}) {
            for (bool repeatElement : {false, true}) {
                Replay r;
                r.send(kContinueOpen);
                r.now += row.launchMs * ms;
                if (!enumerateLate) r.batch(row.app, row.home, kOpening);
                r.send(kOpenStart);
                if (enumerateLate) r.batch(row.app, row.home, kOpening);
                if (repeatElement) {
                    r.selection.observe(true, kIsland, -1, kOpening, 0, r.now + 180 * ms);
                }
                r.now += row.reverseMs * ms;
                r.selection.observe(false, row.home, kHomeTask, kClosing, kHome, r.now);
                expect(r.send(kCloseStart), row.app, true);
                expect(r.send(kCloseStart));
            }
        }
    }
}

void checkLateEnumeration() {
    for (bool elementFirst : {false, true}) {
        Replay r;
        r.send(kOpenStart);
        r.now += 80 * ms;
        if (elementFirst) r.selection.observe(true, kIsland, -1, kOpening, 0, r.now);
        r.selection.observe(false, 14157, kAppTask, kOpening, kStandard, r.now);
        if (!elementFirst) r.selection.observe(true, kIsland, -1, kOpening, 0, r.now);
        r.now += 180 * ms;
        r.selection.observe(true, kIsland, -1, kOpening, 0, r.now);
        expect(r.send(kCloseStart), 14157, true);
    }

    // Retaining a late pair must not extend its lifetime or revive an ambiguous batch.
    Replay r;
    r.send(kOpenStart);
    r.now += 500 * ms;
    r.batch(14157, 14158, kOpening);
    r.now += 1'501 * ms;
    r.selection.observe(true, kIsland, -1, kOpening, 0, r.now);
    expect(r.send(kCloseStart));
    r.send(kOpenStart);
    r.batch(14157, 14158, kOpening);
    r.selection.observe(true, kIsland + 1, -1, kOpening, 0, r.now);
    r.now += 180 * ms;
    r.selection.observe(true, kIsland, -1, kOpening, 0, r.now);
    expect(r.send(kCloseStart));

    // A new app leash for the same task invalidates the old pair until the
    // new one has its own unambiguous element in the same batch.
    r.open();
    r.selection.observe(false, 14241, kAppTask, kOpening, kStandard, r.now);
    r.now += 180 * ms;
    r.selection.observe(true, kIsland, -1, kOpening, 0, r.now);
    expect(r.send(kCloseStart));
    r.open();
    r.batch(14241, 14242, kOpening);
    r.now += 180 * ms;
    r.selection.observe(true, kIsland, -1, kOpening, 0, r.now);
    expect(r.send(kCloseStart), 14241, true);
}

void checkContinueOpenWitness() {
    constexpr int64_t now = 2000 * ms;
    ContinueOpenWitness continued{clockApp, 100, now};
    // A launch thread can enter OpenStart while original Continue is in Binder.
    assert(continued.matches(100, clockApp, now + 10 * ms));
    assert(!continued.matches(100, musicApp, now + 10 * ms));
    auto otherUser = clockApp;
    otherUser.userId = 21;
    assert(!continued.matches(100, otherUser, now + 10 * ms));
    assert(!continued.matches(101, clockApp, now + 10 * ms));
    assert(!continued.matches(100, clockApp, now - 1));
    assert(!continued.matches(100, clockApp, now + kMaxOpenAgeNs + 1));

    // A failure from an older generation cannot erase the next launch.
    continued = {musicApp, 102, now + 20 * ms};
    continued.failed(100);
    assert(continued.matches(102, musicApp, now + 30 * ms));
    continued.failed(102);
    assert(!continued.matches(102, musicApp, now + 30 * ms));
}

void checkLateOpenLayerClaim() {
    constexpr int64_t delay = 18 * ms;
    for (bool elementFirst : {false, true}) {
        Replay r;
        r.send(kOpenStart);
        const auto began = r.now;
        assert(r.selection.lateOpening.live(r.now));
        expect(r.selection.lateOpening.select(r.now));
        r.now += delay;
        if (elementFirst) r.selection.observe(true, kIsland, -1, kOpening, 0, r.now);
        r.selection.observe(false, 15010, kHomeTask, kOpening, kHome, r.now);
        expect(r.selection.lateOpening.select(r.now));
        r.selection.observe(false, 14157, kAppTask, kOpening, kStandard, r.now);
        if (!elementFirst) r.selection.observe(true, kIsland, -1, kOpening, 0, r.now);
        expect(r.selection.lateOpening.select(r.now), 14157);
        expect(r.selection.lateOpening.select(began + kLateOpenLayerNs), 14157);
        expect(r.selection.lateOpening.select(began + kLateOpenLayerNs + ms));
    }

    for (int conflict = 0; conflict < 4; ++conflict) {
        Replay r;
        r.send(kOpenStart);
        r.now += delay;
        r.batch(14157, 15010, kOpening);
        switch (conflict) {
            case 0: r.selection.observe(false, 14240, kAppTask + 1, kOpening, kStandard, r.now); break;
            case 1: r.selection.observe(false, 14240, kAppTask, kOpening, kStandard, r.now); break;
            case 2: r.selection.observe(true, kIsland + 1, -1, kOpening, 0, r.now); break;
            case 3: r.selection.observe(false, 14157, kAppTask, kClosing, kStandard, r.now); break;
        }
        r.batch(14157, 15010, kOpening);
        assert(r.selection.lateOpening.rejected);
        expect(r.selection.lateOpening.select(r.now));
    }

    for (auto stop : {kOpenEnd, kCloseStart, kAppToRecent, kInterrupt, kContinueOpen}) {
        Replay r;
        r.send(kOpenStart);
        r.now += delay;
        r.batch(14157, 15010, kOpening);
        r.send(stop);
        expect(r.selection.lateOpening.select(r.now));
    }

    Replay r;
    r.batch(14157, 15010, kOpening);
    r.selection.observe(false, 14240, kAppTask, kOpening, kStandard, r.now);
    r.send(kOpenStart);
    r.batch(14310, 15010, kOpening);
    expect(r.selection.lateOpening.select(r.now)); // Never rescue ambiguous previous targets.
    r.send(kOpenStart, {});
    r.batch(14310, 15010, kOpening);
    expect(r.selection.lateOpening.select(r.now)); // No matched package/user.
}

void checkOpeningLifetime() {
    Replay r;
    r.open();
    IslandRequest wrongUser = clockApp;
    wrongUser.userId = 42;
    assert(!r.selection.endsOpening(kOpenEnd, wrongUser));
    assert(!r.selection.endsOpening(kOpenEnd, musicApp));
    assert(!r.selection.endsOpening(kCloseEnd, clockApp));
    assert(!r.selection.endsOpening(kFinish, clockApp));
    IslandRequest done = clockApp;
    done.finishesOpen = true;
    assert(r.selection.endsOpening(kFinish, done));
    assert(r.selection.endsOpening(kOpenEnd, clockApp));
    for (auto code : {kOpenStart, kCloseStart, kInterrupt, kAppToRecent,
                      kInterruptByHome, kContinueOpen}) {
        assert(r.selection.endsOpening(code, musicApp));
    }
    r.send(kOpenEnd, musicApp);
    expect(r.send(kCloseStart), 14157, true);
}

void checkTransitions() {
    Replay r;
    IslandRequest finished = clockApp;
    finished.finishesOpen = true;
    r.open();
    r.send(kOpenEnd);
    r.send(kFinish, finished);
    r.batch(14172, 14330, kClosing);
    expect(r.send(kCloseStart), 14172);
    r.send(kOpenEnd);
    r.send(kFinish, finished);
    r.send(kCloseEnd);
    r.send(kFinish);

    r.open();
    r.batch(14172, 14330, kClosing);
    expect(r.send(kCloseStart), 14172, true);
    for (uint32_t code : {kInterrupt, kCloseEnd, kFinish, kOpenEnd, kAppToRecent,
                          kInterruptByHome, kContinueOpen}) {
        r.open();
        r.send(code);
        expect(r.send(kCloseStart));
    }
    r.open();
    r.send(kFinish, finished);
    expect(r.send(kCloseStart));
    r.open();
    r.selection.opening.confirmed = false;
    expect(r.send(kCloseStart));
}

void rejectStaleOrUnrelatedLayers() {
    Replay r;
    IslandRequest otherUser = clockApp;
    otherUser.userId = 999;
    r.open();
    expect(r.send(kCloseStart, otherUser));
    r.open();
    expect(r.send(kCloseStart, musicApp));
    r.open();
    r.batch(120, 121, kClosing);
    expect(r.send(kCloseStart, musicApp));
    r.open();
    r.batch(120, 121, kClosing, kAppTask + 1);
    expect(r.send(kCloseStart, musicApp), 120);
    for (int mode : {kOpening, kClosing}) {
        r.open();
        r.batch(120, 121, mode, kAppTask + 1);
        expect(r.send(kCloseStart));
    }
    r.batch(120, 121, kClosing);
    r.selection.observe(false, 122, kAppTask + 1, kClosing, kStandard, r.now);
    expect(r.send(kCloseStart));
    r.batch(120, 121, kClosing);
    r.now += 751 * ms;
    expect(r.send(kCloseStart));
    r.batch(120, 121, kClosing);
    for (int i = 0; i < 10; ++i) {
        r.now += 80 * ms;
        r.selection.observe(true, kIsland, -1, kClosing, 0, r.now);
    }
    expect(r.send(kCloseStart));
    r.batch(120, 121, kOpening);
    r.now += 751 * ms;
    r.send(kOpenStart);
    expect(r.send(kCloseStart));
    r.batch(120, 121, kOpening);
    r.now += 500 * ms;
    r.send(kOpenStart);
    r.now += 1'501 * ms;
    expect(r.send(kCloseStart));
    r.send(kOpenStart);
    r.now += 751 * ms;
    r.batch(120, 121, kOpening);
    expect(r.send(kCloseStart));
}
}  // namespace

int main() {
    replayReversals();
    checkLateEnumeration();
    checkContinueOpenWitness();
    checkLateOpenLayerClaim();
    checkOpeningLifetime();
    checkTransitions();
    rejectStaleOrUnrelatedLayers();
    std::puts("Launcher gate passed WM reversals, ordinary close, cancellation, identity and age checks");
}
