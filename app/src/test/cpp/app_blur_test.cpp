// Standalone host test. Include the implementation to substitute the OS ABI
// without exporting a test interface from the LSPosed module.
#include "app_blur.cpp"

#include <cassert>
#include <cstdio>
#include <string_view>

#ifndef NDEBUG
void island::noteOpenDiag(island::OpenDiag, int, int) {}
#endif
NativeSymbolResolver* NewNativeSymbolResolver(const char*, void*) { return nullptr; }
void FreeNativeSymbolResolver(NativeSymbolResolver*) {}
void* LookupNativeSymbol(NativeSymbolResolver*, const char*, bool, size_t*) { return nullptr; }
void** LookupNativePltSlot(NativeSymbolResolver*, const char*) { return nullptr; }
uint8_t* LookupUniqueRustFunction(NativeSymbolResolver*, const char*, size_t) { return nullptr; }

namespace {
using namespace island;
using namespace std::chrono_literals;

struct Surface {
    int id;
};

struct Transaction {
    int radius{-1};
    int inherited{-1};
    bool hidden{};
};

constexpr Surface app{71}, other{72};
std::atomic<int> clones{}, drops{}, resets{}, inheritanceChanges{};
std::atomic<bool> valid{true};

void installFakeApi() {
    api.cloneSurface = [](const void* surface) -> void* {
        ++clones;
        return new Surface(*static_cast<const Surface*>(surface));
    };
    api.dropSurface = [](void* owned) {
        assert(owned != &app);
        ++drops;
        delete static_cast<Surface*>(owned);
    };
    api.valid = [](const void*) { return valid.load(); };
    api.layerId = [](const void* surface) { return static_cast<const Surface*>(surface)->id; };
    api.makeStrings = [](const TextSlice* begin, const TextSlice* end) {
        assert(end - begin == 5);
        assert(std::string_view(begin[0].data, begin[0].length) == "Miui Bottom Caption of Task");
        assert(std::string_view(begin[4].data, begin[4].length) == "InputMethod");
        return OwnedStrings{{0, 0, 5}};
    };
    api.setInheritance = [](void* tx, const void* surface, bool enabled, OwnedStrings* names) {
        assert(api.layerId(surface) == app.id && names->opaque[2] == 5);
        ++inheritanceChanges;
        static_cast<Transaction*>(tx)->inherited = enabled;
    };
    api.setRadius = [](void* tx, const void* surface, int radius) {
        assert(api.layerId(surface) == app.id);
        static_cast<Transaction*>(tx)->radius = radius;
    };
    api.newTransaction = []() -> void* { return new Transaction; };
    api.apply = [](void* tx, bool synchronous, bool oneWay) {
        auto* reset = static_cast<Transaction*>(tx);
        assert(!synchronous && !oneWay && (reset->hidden || reset->inherited == 0) && reset->radius == 0);
        ++resets;
    };
    api.dropTransaction = [](void* tx) { delete static_cast<Transaction*>(tx); };
}

void installDisplayApi() {
    display.newBuilder = []() -> void* { return new int; };
    display.dropBuilder = [](void* builder) { delete static_cast<int*>(builder); };
    display.setFlags = [](void*, uint32_t flags) { assert(flags == 0x24004); };
    display.makeName = [](const char*, size_t) { return OwnedString{}; };
    display.setName = [](void*, OwnedString*) {};
    display.build = [](void*) { return BuildResult{0, {new Surface{81}}}; };
    display.setRelativeLayer = [](void*, const void* effect, const void* appLayer, int z) {
        assert(api.layerId(effect) == 81 && appLayer == &app && z == 2);
    };
    display.crop = [](void*, const void*, int x, int y, int w, int h) {
        assert(x == 0 && y == 0 && w == 1220 && h == 2656);
    };
    display.show = [](void* tx, const void*) { static_cast<Transaction*>(tx)->hidden = false; };
    display.hide = [](void* tx, const void*) { static_cast<Transaction*>(tx)->hidden = true; };
    display.setRadius = [](void* tx, const void* effect, int radius) {
        assert(api.layerId(effect) == 81);
        static_cast<Transaction*>(tx)->radius = radius;
    };
}

void setAppBlur(Transaction* tx, const Surface* surface, int id, int radius, uint64_t generation) {
    island::setAppBlur(tx, surface, id, radius, generation, 0, 1220, 2656);
}

void awaitRelease() {
    const auto timeout = Clock::now() + 2s;
    while (Clock::now() < timeout) {
        {
            std::lock_guard lock(blurLock);
            if (!layer.surface) return;
        }
        std::this_thread::sleep_for(2ms);
    }
    assert(false && "blur cleanup did not release the application leash");
}
}  // namespace

int main() {
    Transaction tx;
    assert(!initAppBlur());
    setAppBlur(&tx, &app, app.id, 5, 1);
    assert(tx.radius == -1);
    installFakeApi();
    setAppBlur(&tx, &app, app.id, 0, 1);
    assert(clones == 0);
    setAppBlur(&tx, &app, app.id, 999, 1);
    assert(tx.radius == 150 && tx.inherited == 1);
    setAppBlur(&tx, &other, other.id, 24, 1);
    setAppBlur(&tx, &app, app.id, 42, 1);
    assert(tx.radius == 42 && inheritanceChanges == 1);
    setAppBlur(&tx, &app, app.id, 0, 1);
    clearAppBlur(1);
    awaitRelease();
    assert(tx.radius == 0 && tx.inherited == 0 && resets == 0 && drops == 1);
    setAppBlur(&tx, &app, app.id, 10, 1);
    assert(tx.radius == 0);

    setAppBlur(&tx, &app, app.id, 20, 2);
    clearAppBlur(1);
    clearAppBlur(2);
    awaitRelease();
    assert(resets == 2 && drops == 2);

    setAppBlur(&tx, &app, app.id, 18, 3);
    awaitRelease();
    assert(resets == 3 && drops == 3);

    setAppBlur(&tx, &app, app.id, 25, 4);
    valid = false;
    clearAppBlur(4);
    awaitRelease();
    assert(resets == 3 && drops == 4 && clones == drops);
    valid = true;
    installDisplayApi();
    tx = {};
    island::setAppBlur(&tx, &app, app.id, 150, 5, 40, 1220, 2656);
    assert(tx.radius == 40 && tx.inherited == -1 && !tx.hidden);
    island::setAppBlur(&tx, &app, app.id, 0, 5, 30, 1220, 2656);
    assert(tx.radius == 30 && !tx.hidden);
    island::setAppBlur(&tx, &app, app.id, 150, 5, 0, 1220, 2656);
    awaitRelease();
    assert(tx.hidden && tx.radius == 0 && drops == 5 && resets == 3);
    island::setAppBlur(&tx, &app, app.id, 150, 6, 40, 1220, 2656);
    clearAppBlur(6);
    awaitRelease();
    assert(drops == 6 && resets == 5);
    island::setAppBlur(&tx, &app, app.id, 100, 7, 10, 1220, 2656);
    awaitRelease();
    assert(drops == 7 && resets == 6);
    tx = {};
    setOpeningLiveBlur(&tx, &app, app.id, 8, 18.f, 1220.f, 610.f);
    assert(tx.radius == 36 && tx.inherited == 1 && !tx.hidden);
    setOpeningLiveBlur(&tx, &app, app.id, 8, 0.f, 1220.f, 1220.f);
    awaitRelease();
    assert(tx.radius == 0 && tx.inherited == 0 && !tx.hidden);
    tx = {};
    const auto selfRadius = api.setRadius;
    api.setRadius = nullptr;
    setOpeningLiveBlur(&tx, &app, app.id, 9, 30.f, 1220.f, 610.f);
    assert(tx.radius == -1 && tx.inherited == -1 && !tx.hidden);
    api.setRadius = selfRadius;
    std::puts("Display, app, and opening self-only blur passed isolation, completion and timeout");
}
