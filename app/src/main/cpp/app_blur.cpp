#include "app_blur.h"
#include "open_diagnostics.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstring>
#include <iterator>
#include <mutex>
#include <pthread.h>
#include <thread>

#include "lsposed_hook_backend.h"

namespace island {
namespace {

// SurfaceControlTransaction_set_use_parent_self_blur_exc takes an owning
// abi_stable::RVec<RString>. Use the OS's own &[&str] -> Vec<String> builder
// and matching transaction method so Rust allocates and drops every string.
struct TextSlice {
    const char* data;
    size_t length;

    template <size_t N>
    constexpr TextSlice(const char (&value)[N]) : data(value), length(N - 1) {}
};

struct OwnedStrings {
    uintptr_t opaque[3];
};
static_assert(sizeof(TextSlice) == 16 && sizeof(OwnedStrings) == 24);

// Public HYOS returns RResult<Unique<SurfaceControl>, RString> indirectly on arm64.
struct OwnedString {
    uintptr_t opaque[4];
};
struct BuildResult {
    uint8_t tag;
    union {
        void* surface;
        OwnedString error;
    };
};
static_assert(sizeof(BuildResult) == 40);

struct MainSurfaceResult {
    int32_t tag, error;
    void* surface;
};

struct DisplayApi {
    void* (*newBuilder)();
    void (*dropBuilder)(void*);
    OwnedString (*makeName)(const char*, size_t);
    void (*setName)(void*, OwnedString*);
    void (*setFlags)(void*, uint32_t);
    MainSurfaceResult (*mainSurface)();
    void (*setParent)(void*, const void*);
    BuildResult (*build)(void*);
    void (*setRelativeLayer)(void*, const void*, const void*, int32_t);
    void (*crop)(void*, const void*, int32_t, int32_t, int32_t, int32_t);
    void (*show)(void*, const void*);
    void (*hide)(void*, const void*);
    void (*setRadius)(void*, const void*, int32_t);
};

struct BlurApi {
    void (*setRadius)(void*, const void*, int32_t);
    OwnedStrings (*makeStrings)(const TextSlice*, const TextSlice*);
    void (*setInheritance)(void*, const void*, bool, OwnedStrings*);
    void* (*cloneSurface)(const void*);
    void (*dropSurface)(void*);
    bool (*valid)(const void*);
    int32_t (*layerId)(const void*);
    void* (*newTransaction)();
    void (*apply)(void*, bool, bool);
    void (*dropTransaction)(void*);
};

using Clock = std::chrono::steady_clock;
constexpr auto kIdleTimeout = std::chrono::milliseconds(120);
constexpr auto kQueueDrain = std::chrono::milliseconds(34);

enum class Phase { Drawing, Restored, Interrupted, Releasing };

struct BlurredLayer {
    void* surface{};  // Owned effect layer or a clone of Home's application leash.
    int32_t id{-1};
    uint64_t generation{};
    Clock::time_point deadline{};
    Phase phase{};
    bool display{};
};

std::mutex blurLock;
std::condition_variable wakeCleanup;
std::atomic<bool> drawing{false};
BlurApi api{};
DisplayApi display{};
BlurredLayer layer;
uint64_t closedThrough{};

void setInheritance(void* transaction, const void* surface, bool enabled) {
    // Home excludes the task caption, status bar and dim layer. WM Shell also
    // excludes the IME and its snapshot when animating an application leash.
    static constexpr TextSlice exclusions[] = {
        "Miui Bottom Caption of Task", "StatusBar1", "Dim Layer for - Task",
        "IME-snapshot", "InputMethod"
    };
    auto names = api.makeStrings(std::begin(exclusions), std::end(exclusions));
    api.setInheritance(transaction, surface, enabled, &names);
}

void clearRadius(void* transaction, const BlurredLayer& owned) {
    if (owned.display) {
        display.setRadius(transaction, owned.surface, 0);
        display.hide(transaction, owned.surface);
    } else {
        setInheritance(transaction, owned.surface, false);
        api.setRadius(transaction, owned.surface, 0);
    }
}

void resetSurface(const BlurredLayer& owned) {
    if (!api.valid(owned.surface) || (!owned.display && api.layerId(owned.surface) != owned.id)) return;
    void* transaction = api.newTransaction();
    if (!transaction) return;
    clearRadius(transaction, owned);
    api.apply(transaction, false, false);
    api.dropTransaction(transaction);
}

// The normal last frame already carries zero. Only an interruption or missing
// frames need a separate transaction. Home can merge a frame into a later
// transaction, so after cancellation reassert zero once the queue has drained.
void* watchBlur(void*) {
    pthread_detach(pthread_self());
    std::unique_lock lock(blurLock);
    while (layer.phase == Phase::Drawing && Clock::now() < layer.deadline) {
        const auto deadline = layer.deadline;
        wakeCleanup.wait_until(lock, deadline);
    }
    const BlurredLayer owned = layer;
    // Reserve this layer until after the reset. An overlapping flight may reuse
    // the same leash. It can start blurring on its next frame after release.
    layer.phase = Phase::Releasing;
    drawing.store(false, std::memory_order_release);
    lock.unlock();
    if (owned.phase != Phase::Restored) {
        resetSurface(owned);
        if (owned.phase == Phase::Interrupted) {
            std::this_thread::sleep_for(kQueueDrain);
            resetSurface(owned);
        }
    }
    api.dropSurface(owned.surface);
    lock.lock();
    layer = {};
    return nullptr;
}

void* createEffect() {
    void* builder = display.newBuilder();
    if (!builder) return nullptr;
    constexpr char name[] = "IslandFlightBlur";
    auto label = display.makeName(name, sizeof(name) - 1);
    display.setName(builder, &label);
    // The recorder mirrors the display subtree. Parent to Home so the mirror
    // includes the effect, while relative Z places it above the flying app.
    if (display.mainSurface && display.setParent) {
        auto parent = display.mainSurface();
        if (parent.tag == 0 && parent.surface) {
            if (api.valid(parent.surface)) display.setParent(builder, parent.surface);
            api.dropSurface(parent.surface);
        }
    }
    // FX_SURFACE_EFFECT | NO_COLOR_FILL | HIDDEN
    display.setFlags(builder, 0x20000u | 0x4000u | 0x4u);
    auto result = display.build(builder);
    // setName consumes the owned RString, including the error string on failure.
    if (result.tag & 1u) display.setName(builder, &result.error);
    display.dropBuilder(builder);
    if (result.tag & 1u) return nullptr;
    if (result.surface && !api.valid(result.surface)) {
        api.dropSurface(result.surface);
        return nullptr;
    }
    return result.surface;
}

bool retainSurface(void* transaction, const void* surface, int32_t id, uint64_t generation,
                   int radius, int width, int height) {
    void* owned = display.build && width > 0 && height > 0 ? createEffect() : nullptr;
    const bool effect = owned != nullptr;
    if (!effect) {
        if (!api.setRadius || !radius) return false;
        owned = api.cloneSurface(surface);
        if (!owned) return false;
        if (!api.valid(owned) || api.layerId(owned) != id) {
            api.dropSurface(owned);
            return false;
        }
    }
    pthread_t thread;
    if (pthread_create(&thread, nullptr, watchBlur, nullptr) != 0) {
        api.dropSurface(owned);
        return false;
    }
    layer = {owned, id, generation, Clock::now() + kIdleTimeout, Phase::Drawing, effect};
    if (effect) {
        display.setRelativeLayer(transaction, owned, surface, 2);
        display.crop(transaction, owned, 0, 0, width, height);
        display.show(transaction, owned);
    } else {
        setInheritance(transaction, surface, true);
    }
    drawing.store(true, std::memory_order_release);
    return true;
}

template <typename Function>
bool resolve(NativeSymbolResolver* resolver, const char* symbol, Function& function) {
    function = reinterpret_cast<Function>(LookupNativeSymbol(resolver, symbol, false, nullptr));
    return function != nullptr;
}

uint32_t instruction(const uint8_t* code, size_t offset) {
    uint32_t word;
    std::memcpy(&word, code + offset, sizeof(word));
    return word;
}

bool resolveDisplay(NativeSymbolResolver* resolver, DisplayApi& candidate) {
    size_t size{};
    auto* build = static_cast<uint8_t*>(LookupNativeSymbol(resolver, "SurfaceControlBuilder_build",
                                                            false, &size));
    // Verify the indirect return register, success tag and payload offset before
    // using this version of the public Rust result layout.
    if (!build || size != 0x108 || instruction(build, 0x14) != 0xaa0803f3u ||
        instruction(build, 0xc0) != 0x2a1f03e8u || instruction(build, 0xc4) != 0x52800109u ||
        instruction(build, 0xc8) != 0xf8296a60u || instruction(build, 0xcc) != 0x39000268u) return false;
    void** from = LookupNativePltSlot(resolver,
            "_RNvXs1_NtNtCs9Neji4M1weT_10abi_stable9std_types6stringNtB5_7RStringINtNt"
            "CskpDkvhUlXjy_4core7convert4FromReE4from");
    if (!from || !*from) return false;
    candidate.makeName = reinterpret_cast<decltype(candidate.makeName)>(*from);
    candidate.build = reinterpret_cast<decltype(candidate.build)>(build);
    resolve(resolver, "SurfaceControl_get_main_surface_control", candidate.mainSurface);
    resolve(resolver, "SurfaceControlBuilder_set_parent", candidate.setParent);
    return resolve(resolver, "SurfaceControlBuilder_default", candidate.newBuilder) &&
           resolve(resolver, "SurfaceControlBuilder_destruct", candidate.dropBuilder) &&
           resolve(resolver, "SurfaceControlBuilder_set_name", candidate.setName) &&
           resolve(resolver, "SurfaceControlBuilder_set_flags", candidate.setFlags) &&
           resolve(resolver, "SurfaceControlTransaction_set_relative_layer", candidate.setRelativeLayer) &&
           resolve(resolver, "SurfaceControlTransaction_set_window_crop", candidate.crop) &&
           resolve(resolver, "SurfaceControlTransaction_show", candidate.show) &&
           resolve(resolver, "SurfaceControlTransaction_hide", candidate.hide) &&
           resolve(resolver, "SurfaceControlTransaction_set_background_blur_radius", candidate.setRadius);
}

bool resolveInheritance(BlurApi& candidate) {
    auto* resolver = NewNativeSymbolResolver("libhyper_os_ui_private.dylib.so", nullptr);
    if (!resolver) return false;
    auto* build = LookupUniqueRustFunction(resolver,
            "_RNvXs_NtNtCs*_5alloc3vec21spec_from_iter_nestedINtB6_3VecNtNtB8_6string6StringE"
            "INtB4_18SpecFromIterNestedB13_INtNtNtNtCs*_4core4iter8adapters3map3MapINtNtNtB22_"
            "5slice4iter4IterReENvYB38_NtB15_8ToString9to_stringEE9from_iterCs*_19hyper_os_ui_private",
            0x9c);
    auto* inherit = LookupUniqueRustFunction(resolver,
            "_RNvXs4_NtNtCs*_19hyper_os_ui_private7surface15surface_controlNtNtNtNtNtNtCs*_"
            "13hyper_os_aidl3src7android4view14SurfaceControl11Transaction11TransactionNtB5_"
            "28SurfaceControlTransactionExt28set_use_parent_self_blur_exc", 0x154);
    FreeNativeSymbolResolver(resolver);
    // The Rust ABI can change independently of the function names. Verify the
    // AArch64 slice stride, indirect result in x8, x3 ownership and String stride.
    if (!build || !inherit || instruction(build, 0x18) != 0xcb000029u ||  // x1 - x0
        instruction(build, 0x24) != 0xd344fd20u ||  // byte count >> 4
        instruction(build, 0x28) != 0xaa0803f3u ||  // x19 = x8
        instruction(build, 0x38) != 0x52800303u ||  // element size 24
        instruction(build, 0x74) != 0x3d800260u || instruction(build, 0x78) != 0xf9000a68u ||
        instruction(inherit, 0x20) != 0xaa0303f3u || instruction(inherit, 0x24) != 0x2a0203f6u ||
        instruction(inherit, 0x28) != 0xaa0103f4u || instruction(inherit, 0x2c) != 0xaa0003f5u ||
        instruction(inherit, 0x6c) != 0xa9408408u || instruction(inherit, 0x70) != 0x9100601au ||
        instruction(inherit, 0x11c) != 0xaa1303e0u || instruction(inherit, 0x124) != 0xaa1303e0u) {
        return false;
    }
    candidate.makeStrings = reinterpret_cast<decltype(candidate.makeStrings)>(build);
    candidate.setInheritance = reinterpret_cast<decltype(candidate.setInheritance)>(inherit);
    return true;
}

}  // namespace

bool initAppBlur() {
    std::lock_guard lock(blurLock);
    if (api.setRadius || display.build) return true;
    auto* resolver = NewNativeSymbolResolver("libhyper_os_ui_public.so", nullptr);
    if (!resolver) return false;
    BlurApi candidate{};
    DisplayApi screen{};
    const bool ready = resolve(resolver, "SurfaceControl_destruct", candidate.dropSurface) &&
            resolve(resolver, "SurfaceControl_is_valid", candidate.valid) &&
            resolve(resolver, "SurfaceControl_get_layer_id", candidate.layerId) &&
            resolve(resolver, "SurfaceControlTransaction_default", candidate.newTransaction) &&
            resolve(resolver, "SurfaceControlTransaction_apply", candidate.apply) &&
            resolve(resolver, "SurfaceControlTransaction_destruct", candidate.dropTransaction);
    const bool full = ready && resolveDisplay(resolver, screen);
    const bool fallback = ready && resolve(resolver, "SurfaceControl_clone", candidate.cloneSurface) &&
            resolveInheritance(candidate) &&
            resolve(resolver, "SurfaceControlTransaction_set_self_blur_radius", candidate.setRadius);
    FreeNativeSymbolResolver(resolver);
    if (!full && !fallback) return false;
    if (full) display = screen;
    api = candidate;
    return true;
}

bool hasDisplayBlur() {
    std::lock_guard lock(blurLock);
    return display.build != nullptr;
}

namespace {
void applyBlur(void* transaction, const void* surface, int32_t layerId, int radius,
               uint64_t generation, int displayRadius, int width, int height, bool selfOnly) {
    if (!transaction || !surface || layerId < 0) return;
#ifndef NDEBUG
    // Report the first actual hit and first failed attempt once per opening.
    const auto reportSelf = [selfOnly, radius, generation](bool applied) {
        static thread_local uint64_t seenApplied{}, seenFailed{};
        auto& seen = applied ? seenApplied : seenFailed;
        if (selfOnly && radius > 0 && seen != generation) {
            seen = generation;
            noteOpenDiag(OpenDiag::LiveSelfBlur, applied ? 1 : 0, radius);
        }
    };
#else
    const auto reportSelf = [](bool) {};
#endif
    if (radius <= 0 && displayRadius <= 0 && !drawing.load(std::memory_order_acquire)) return;
    std::lock_guard lock(blurLock);
    if (generation <= closedThrough || generation < layer.generation) return;
    if (selfOnly && (!api.setRadius || layer.display)) {
        reportSelf(false);
        return;
    }
    if (layer.surface && (layer.phase != Phase::Drawing || layer.generation != generation ||
                          layer.id != layerId)) return;
    if (!layer.surface) {
        if (display.build && width > 0 && height > 0 && displayRadius <= 0) return;
        if (!retainSurface(transaction, surface, layerId, generation, radius, width, height)) {
            reportSelf(false);
            return;
        }
    }
    const int amount = std::clamp(layer.display ? displayRadius : radius, 0, 150);
    layer.deadline = Clock::now() + kIdleTimeout;
    if (amount) {
        if (layer.display) display.setRadius(transaction, layer.surface, amount);
        else {
            api.setRadius(transaction, surface, amount);
            reportSelf(true);
        }
    } else {
        clearRadius(transaction, layer);
        layer.phase = Phase::Restored;
        drawing.store(false, std::memory_order_release);
        wakeCleanup.notify_one();
    }
}

}  // namespace

void setAppBlur(void* transaction, const void* surface, int32_t layerId, int radius,
                uint64_t generation, int displayRadius, int width, int height) {
    applyBlur(transaction, surface, layerId, radius, generation, displayRadius, width, height, false);
}

void setOpeningLiveBlur(void* transaction, const void* surface, int32_t layerId,
                        uint64_t generation, float screenRadius, float sourceWidth,
                        float presentedWidth) {
    int radius = 0;
    if (screenRadius > 0.f && sourceWidth > 0.f && presentedWidth > 0.f &&
        std::isfinite(screenRadius) && std::isfinite(sourceWidth) && std::isfinite(presentedWidth)) {
        radius = static_cast<int>(std::lround(std::min(150.f, screenRadius * sourceWidth / presentedWidth)));
    }
    // Zero bounds prevent creation of a display effect. The live app gets
    // the already validated self-blur ABI or nothing, never a backdrop layer.
    applyBlur(transaction, surface, layerId, radius, generation, 0, 0, 0, true);
}

void clearAppBlur(uint64_t generation) {
    std::lock_guard lock(blurLock);
    closedThrough = std::max(closedThrough, generation);
    if (!layer.surface || layer.generation > generation || layer.phase != Phase::Drawing) return;
    layer.phase = Phase::Interrupted;
    drawing.store(false, std::memory_order_release);
    wakeCleanup.notify_one();
}

}  // namespace island
