#include "launcher_gate.h"

#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <atomic>
#include <cstring>
#include <dlfcn.h>
#include <mutex>

#include "flight.h"
#include "open_diagnostics.h"
#include "open_motion.h"
#include "launcher_selection.h"
#include "lsposed_hook_backend.h"

namespace island {
namespace {
using namespace launcher_detail;

constexpr char kProxy[] = "com.miui.systemui.shared.recents.IMiuiSystemUiProxy";

// Copy the String16 and user id from the tail without advancing Home's parcel.
// Only 64 has a boolean immediately before the string.
IslandRequest readRequest(const AParcel* parcel) {
    IslandRequest request;
    if (!parcel) return request;
    const int32_t size = AParcel_getDataSize(parcel);
    if (size < 16 || size % 4) return request;
    uint32_t words[131];  // boolean, length, up to 255 UTF-16 chars + NUL, user
    const size_t bytes = static_cast<size_t>(size) < sizeof(words) ? size : sizeof(words);
    if (AParcel_marshal(parcel, reinterpret_cast<uint8_t*>(words), size - bytes, bytes) != STATUS_OK) {
        return request;
    }
    const size_t count = bytes / sizeof(uint32_t);
    if (words[count - 1] > INT32_MAX) return request;
    for (size_t i = 0; i + 2 < count; ++i) {
        const uint32_t length = words[i];
        if (!length || length > 255 || (length + 2) / 2 != count - i - 2) continue;
        // A length-like word in the interface header is not a string marker.
        // Reject embedded terminators and non-ASCII package names.
        std::memcpy(request.package, words + i + 1, (length + 1) * sizeof(char16_t));
        if (request.package[length] != 0) continue;
        bool valid = true;
        for (uint32_t j = 0; j < length; ++j) {
            if (request.package[j] == 0 || request.package[j] > 127) {
                valid = false;
                break;
            }
        }
        if (!valid) continue;
        request.length = length;
        request.userId = words[count - 1];
        request.finishesOpen = i > 0 && words[i - 1] == 1;
        break;
    }
    return request;
}

using TargetFlag = bool (*)(const void*);
using IntGetter = int32_t (*)(const void*);
using ObjectGetter = const void* (*)(const void*);

struct Imports {
    decltype(&AIBinder_transact) transact;
    TargetFlag isElement;
    IntGetter mode;
    IntGetter taskId;
    ObjectGetter windowConfiguration;
    IntGetter activityType;
    ObjectGetter leash;
    IntGetter layerId;
};

Imports imports{};
std::atomic<bool> enabled{false};
std::mutex gateLock;
LauncherSelection selection;
uint64_t latestRequest{};
ContinueOpenWitness continueOpen;
uint64_t boundLateRequest{};
struct PendingOpen {
    OpenMotionConfig config;
    uint64_t request{};
    int64_t acceptedNs{};
    bool log{};
};
PendingOpen pendingOpen;
std::atomic<bool> openAwaitingLayer{false};

void clearPendingOpenLocked() {
    pendingOpen = {};
    openAwaitingLayer.store(false, std::memory_order_release);
}

bool observeTarget(const void* target) {
    const bool element = imports.isElement(target);
    if (!enabled.load(std::memory_order_acquire) || !inLauncherProcess()) return element;
    const int32_t mode = imports.mode(target);
    const int32_t task = imports.taskId(target);
    // Both configuration and leash point into the target and are borrowed.
    const void* configuration = element ? nullptr : imports.windowConfiguration(target);
    const int32_t activityType = configuration ? imports.activityType(configuration) : 0;
    const void* surface = imports.leash(target);
    if (!surface) return element;
    const int32_t layer = imports.layerId(surface);
    if (layer >= 0) {
        std::lock_guard<std::mutex> lock(gateLock);
        selection.observe(element, layer, task, mode, activityType, monotonicNanos());
        if (boundLateRequest && boundLateRequest == latestRequest && selection.lateOpening.rejected) {
            boundLateRequest = 0;
            noteOpenDiag(OpenDiag::LayerExpired, 2);
            endIslandOpen("late_layer_ambiguous");
        }
    }
    return element;
}

bool isIslandCall(AIBinder* binder, transaction_code_t code) {
    if (code != kCloseStart && code != kCloseEnd && code != kFinish && code != kInterrupt &&
        code != kOpenStart && code != kOpenEnd && code != kAppToRecent &&
        code != kInterruptByHome && code != kContinueOpen) return false;
    if (!binder || !AIBinder_isRemote(binder) || !inLauncherProcess()) return false;
    const AIBinder_Class* type = AIBinder_getClass(binder);
    return type && std::strcmp(AIBinder_Class_getDescriptor(type), kProxy) == 0;
}

binder_status_t observeTransaction(AIBinder* binder, transaction_code_t code, AParcel** in,
                                    AParcel** out, binder_flags_t flags) {
    if (!enabled.load(std::memory_order_acquire) || !isIslandCall(binder, code)) {
        return imports.transact(binder, code, in, out, flags);
    }

    IslandRequest identity;
    if (code == kCloseStart || code == kContinueOpen || code == kOpenStart ||
        code == kFinish || code == kOpenEnd) {
        identity = readRequest(in ? *in : nullptr);
    }
    LauncherElement element;
    LauncherElement openElement;
    uint64_t request{};
    bool continued = false;
    bool continueIdentityVerified = false;
    {
        std::lock_guard<std::mutex> lock(gateLock);
        const int64_t now = monotonicNanos();
        if (code == kOpenStart) {
            continued = continueOpen.matches(latestRequest, identity, now);
            continueIdentityVerified = continued && continueOpen.identity.matches(identity);
        }
        if (selection.endsOpening(code, identity)) {
            clearPendingOpenLocked();
            boundLateRequest = 0;
            // Also invalidate an in-flight open reply, not a newer closing flight.
            if (selection.opening.started && !selection.opening.confirmed) ++latestRequest;
            endIslandOpen(code == kOpenEnd ? "oem_open_end" :
                          code == kFinish ? "oem_finish" : "superseded");
        }
        if (selection.begin(code, identity, now, element)) {
            request = ++latestRequest;
            clearPendingOpenLocked();
            continueOpen = {};
            if (code == kContinueOpen) {
                continueOpen = {identity, request, now};
                noteOpenDiag(OpenDiag::ContinueOpen, 1, identity.length > 0);
            }
            endIslandFlight();
        }
        if (code == kOpenStart) {
            openElement = selection.opening.ids;
            noteOpenDiag(OpenDiag::OpenStart, continued, openElement.appLayerId >= 0);
        }
    }
    // Do not hold our lock across a synchronous call into SystemUI. An older
    // reply may arrive after an interrupt, an open, or a second close.
    const binder_status_t result = imports.transact(binder, code, in, out, flags);
    if (code == kContinueOpen && result != STATUS_OK) {
        std::lock_guard<std::mutex> lock(gateLock);
        if (request && latestRequest == request) {
            continueOpen.failed(request);
            noteOpenDiag(OpenDiag::ContinueOpen, 0);
        }
    }
    const bool synchronousReply = !(flags & FLAG_ONEWAY) && result == STATUS_OK && out && *out;
    if (code == kOpenStart && !synchronousReply) noteOpenDiag(OpenDiag::ReplyRejected, 1);
    if ((code == kCloseStart || code == kOpenStart) && synchronousReply) {
        char pkg[256]{};
        uint32_t pkgLen = 0;
        if (code == kCloseStart && identity.length > 0 && identity.length <= 255) {
            pkgLen = identity.length;
            for (uint32_t i = 0; i < pkgLen; ++i) {
                pkg[i] = static_cast<char>(identity.package[i]);
            }
            pkg[pkgLen] = '\0';
        }
        bool shouldFallback = false;
        {
            std::lock_guard<std::mutex> lock(gateLock);
            if (latestRequest == request) {
                if (code == kCloseStart) {
                    shouldFallback = !startIslandFlight(*out, element, binder, pkg, pkgLen);
                } else {
                    selection.opening.confirmed = true;
                    OpenMotionConfig config{};
                    bool log = false;
                    if (continued && parseIslandOpen(*out, config, log)) {
                        const int64_t accepted = monotonicNanos();
                        if (openElement.appLayerId >= 0 && !selection.opening.taskChanged &&
                            selection.opening.ids.appLayerId == openElement.appLayerId) {
                            noteOpenDiag(OpenDiag::LayerClaimed, 0);
                            startIslandOpen(config, log, openElement, accepted);
                        } else if (openElement.appLayerId < 0 && continueIdentityVerified &&
                                   selection.opening.request.matches(identity) &&
                                   selection.lateOpening.live(accepted)) {
                            // Copy only parsed motion fields; the reply Parcel remains
                            // owned by Home and can disappear immediately after return.
                            pendingOpen = {config, request, accepted, log};
                            openAwaitingLayer.store(true, std::memory_order_release);
                            noteOpenDiag(OpenDiag::PendingLayer, 1, kLateOpenLayerNs / 1'000'000);
                        } else {
                            noteOpenDiag(OpenDiag::ReplyRejected, 4); // invalid target/request
                        }
                    } else {
                        noteOpenDiag(OpenDiag::ReplyRejected, continued ? 3 : 2);
                    }
                }
            } else if (code == kOpenStart) {
                noteOpenDiag(OpenDiag::ReplyRejected, 5); // superseded while in Binder
            }
        }
        if (shouldFallback && pkgLen > 0) {
            sendIslandExpandSignal(binder, pkg, pkgLen, 1);
        }
    }
    return result;
}

template<typename Function>
bool resolveImport(NativeSymbolResolver* resolver, const char* name, Function& out) {
    void** slot = LookupNativePltSlot(resolver, name);
    if (!slot) return false;
    void* address = __atomic_load_n(slot, __ATOMIC_ACQUIRE);
    Dl_info info{};
    if (!address || !dladdr(address, &info) || info.dli_saddr != address ||
        !info.dli_sname || std::strcmp(info.dli_sname, name) != 0) return false;
    out = reinterpret_cast<Function>(address);
    return true;
}

}  // namespace

void tryBindPendingIslandOpen() {
    if (!openAwaitingLayer.load(std::memory_order_acquire)) return;
    std::lock_guard<std::mutex> lock(gateLock);
    if (!pendingOpen.request) return;
    const int64_t now = monotonicNanos();
    if (pendingOpen.request != latestRequest || !selection.opening.confirmed ||
        !selection.lateOpening.live(now)) {
        noteOpenDiag(OpenDiag::LayerExpired, selection.lateOpening.rejected ? 2 : 1);
        clearPendingOpenLocked();
        return;
    }
    const LauncherElement ids = selection.lateOpening.select(now);
    if (ids.appLayerId < 0) return;
    const PendingOpen accepted = pendingOpen;
    clearPendingOpenLocked();
    if (startIslandOpen(accepted.config, accepted.log, ids, accepted.acceptedNs)) {
        boundLateRequest = accepted.request;
        noteOpenDiag(OpenDiag::LayerClaimed, 1, (now - accepted.acceptedNs) / 1'000'000);
    }
}

bool installLauncherGate(uint8_t* base) {
    if (!base) return false;
    NativeSymbolResolver* resolver = NewNativeSymbolResolver(nullptr, base);
    if (!resolver) return false;
    // Publish the original calls before changing either PLT slot. A launcher
    // thread can enter a replacement before InstallPltHook returns its backup.
    const bool resolved = resolveImport(resolver, "AIBinder_transact", imports.transact) &&
            resolveImport(resolver, "RemoteAnimationTarget_is_element", imports.isElement) &&
            resolveImport(resolver, "RemoteAnimationTarget_mode", imports.mode) &&
            resolveImport(resolver, "RemoteAnimationTarget_task_id", imports.taskId) &&
            resolveImport(resolver, "RemoteAnimationTarget_window_configuration", imports.windowConfiguration) &&
            resolveImport(resolver, "WindowConfiguration_get_activity_type", imports.activityType) &&
            resolveImport(resolver, "RemoteAnimationTarget_leash", imports.leash) &&
            resolveImport(resolver, "SurfaceControl_get_layer_id", imports.layerId);
    FreeNativeSymbolResolver(resolver);
    if (!resolved) return false;

    void* original{};
    if (InstallPltHook(base, "RemoteAnimationTarget_is_element",
                       reinterpret_cast<void*>(observeTarget), &original) != kHookSuccess ||
        original != reinterpret_cast<void*>(imports.isElement)) return false;
    if (InstallPltHook(base, "AIBinder_transact", reinterpret_cast<void*>(observeTransaction),
                       &original) != kHookSuccess ||
        original != reinterpret_cast<void*>(imports.transact)) return false;
    enabled.store(true, std::memory_order_release);
    return true;
}

}  // namespace island
