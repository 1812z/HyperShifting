#pragma once

#include <cstring>

#include "launcher_gate.h"

namespace island::launcher_detail {

constexpr uint32_t kInterrupt = 61;
constexpr uint32_t kCloseStart = 62;
constexpr uint32_t kCloseEnd = 63;
constexpr uint32_t kFinish = 64;
constexpr uint32_t kOpenStart = 65;
constexpr uint32_t kOpenEnd = 66;
constexpr uint32_t kAppToRecent = 67;
constexpr uint32_t kInterruptByHome = 68;
constexpr uint32_t kContinueOpen = 69;
constexpr int32_t kStandard = 1;
constexpr int32_t kOpening = 0;
constexpr int32_t kClosing = 1;

// A target must be fresh when first associated with an IPC. Only a confirmed
// open may retain it longer for a reversal (up to 861 ms in the WM traces).
constexpr int64_t kBatchGapNs = 100'000'000;
constexpr int64_t kMaxTargetAgeNs = 750'000'000;
constexpr int64_t kMaxOpenAgeNs = 2'000'000'000;
constexpr int64_t kLateOpenLayerNs = 140'000'000;

struct IslandRequest {
    char16_t package[256]{};
    uint32_t length{};
    uint32_t userId{};
    bool finishesOpen{};

    bool matches(const IslandRequest& other) const {
        return length && length == other.length && userId == other.userId &&
               std::memcmp(package, other.package, length * sizeof(char16_t)) == 0;
    }
};

// Record at ContinueOpen entry: its OEM implementation may start another
// thread's synchronous OpenStart before this transaction returns.
struct ContinueOpenWitness {
    IslandRequest identity;
    uint64_t request{};
    int64_t beganNs{};

    bool matches(uint64_t latest, const IslandRequest& opening, int64_t now) const {
        if (!request || request != latest || beganNs <= 0 || now < beganNs ||
            now - beganNs > kMaxOpenAgeNs) return false;
        return !identity.length || !opening.length || identity.matches(opening);
    }

    void failed(uint64_t rejected) {
        if (request == rejected) *this = {};
    }
};

struct TargetBatch {
    LauncherElement ids;
    int64_t firstSeenNs{};
    int32_t taskId{-1};
    int32_t mode{-1};
    bool ambiguousApp{};
    bool ambiguousElement{};

    void observe(bool element, int32_t layer, int32_t task, int32_t targetMode, int64_t now) {
        // Repeated element callbacks must not keep a stale app layer alive.
        if (now - firstSeenNs > kBatchGapNs) *this = {};
        if (ids.layerId < 0 && ids.appLayerId < 0) firstSeenNs = now;
        if (!element) {
            if (taskId >= 0 && taskId != task) ambiguousApp = true;
            taskId = task;
            mode = targetMode;
        }
        int32_t& id = element ? ids.layerId : ids.appLayerId;
        bool& ambiguous = element ? ambiguousElement : ambiguousApp;
        if (id >= 0 && id != layer) ambiguous = true;
        id = layer;
    }

    LauncherElement select(int64_t now, int32_t expectedMode, int64_t maxAge = kMaxTargetAgeNs) const {
        if (now - firstSeenNs > maxAge || mode != expectedMode || ambiguousApp ||
            ids.appLayerId < 0 || ids.appLayerId == ids.layerId) return {};
        return {ambiguousElement ? -1 : ids.layerId, ids.appLayerId};
    }
};

struct Opening {
    IslandRequest request;
    LauncherElement ids;
    int32_t taskId{-1};
    int64_t started{};
    bool confirmed{};
    bool taskChanged{};

    LauncherElement close(const TargetBatch& batch, const IslandRequest& closing, int64_t now) const {
        const bool live = confirmed && request.length && now - started <= kMaxOpenAgeNs;
        const bool matches = live && request.matches(closing);
        if (matches && taskChanged) return {};
        if (batch.mode == kClosing) {
            // A fresh close is independent unless it refers to the unfinished open.
            const bool sameTask = live && taskId >= 0 && taskId == batch.taskId;
            if (sameTask && !matches) return {};
            LauncherElement result = batch.select(now, kClosing);
            result.reversing = sameTask && result.appLayerId >= 0;
            return result;
        }
        // A merged transition can leave the app OPENING and Home CLOSING.
        if (!matches || batch.ambiguousApp || batch.ambiguousElement) return {};
        if (batch.mode == kOpening) {
            LauncherElement fresh = batch.select(now, kOpening, kMaxOpenAgeNs);
            if (fresh.layerId >= 0) {
                fresh.reversing = true;
                return fresh;
            }
            if (batch.ids.appLayerId != ids.appLayerId) return {};
        }
        if (ids.layerId < 0 || (batch.ids.layerId >= 0 && batch.ids.layerId != ids.layerId)) return {};
        return {ids.layerId, ids.appLayerId, true};
    }
};

// Separate from the reversal cache: late binding may only use a fresh,
// unique standard opening layer observed after this specific request.
struct LateOpenLayer {
    LauncherElement ids;
    int64_t started{};
    int32_t task{-1};
    bool rejected{};

    bool live(int64_t now) const {
        return started > 0 && now >= started && now - started <= kLateOpenLayerNs && !rejected;
    }

    void observe(bool element, int32_t layer, int32_t taskId, int32_t mode, int64_t now) {
        if (!live(now)) return;
        if (!element && (mode != kOpening || (task >= 0 && task != taskId))) {
            rejected = true;
            return;
        }
        if (!element) task = taskId;
        int32_t& slot = element ? ids.layerId : ids.appLayerId;
        if (slot >= 0 && slot != layer) {
            rejected = true;
            return;
        }
        slot = layer;
        if (ids.layerId == ids.appLayerId) rejected = true;
    }

    LauncherElement select(int64_t now) const {
        return live(now) && task > 0 && ids.appLayerId >= 0 ? ids : LauncherElement{};
    }
};

struct LauncherSelection {
    TargetBatch targets;
    Opening opening;
    LateOpenLayer lateOpening;

    void observe(bool element, int32_t layer, int32_t task, int32_t mode, int32_t activityType,
                 int64_t now) {
        if (!element && (activityType != kStandard || task <= 0 ||
                         (mode != kClosing && mode != kOpening))) return;
        lateOpening.observe(element, layer, task, mode, now);
        targets.observe(element, layer, task, mode, now);
        if (!opening.request.length || targets.taskId < 0) return;
        if (opening.taskId >= 0 && opening.taskId != targets.taskId) {
            opening.taskChanged = true;
            return;
        }
        if (targets.mode != kOpening) return;
        if (opening.taskId < 0) {
            // Some launcher versions enumerate the targets only after the IPC.
            if (now - opening.started > kMaxTargetAgeNs) {
                opening = {};
                return;
            }
            opening.taskId = targets.taskId;
        }
        // A later element-only batch can replace targets before the reversal.
        // Retain the pair in either enumeration order, without renewing its age.
        if (targets.ambiguousApp || targets.ambiguousElement) {
            opening.ids = {};
        } else if (targets.ids.layerId >= 0 || targets.ids.appLayerId != opening.ids.appLayerId) {
            opening.ids = targets.select(now, kOpening);
        }
    }

    // Decide against the current request *before* the synchronous Binder call.
    // Its reply can arrive after a different app has already started opening.
    bool endsOpening(uint32_t code, const IslandRequest& identity) const {
        if (code == kOpenEnd || (code == kFinish && identity.finishesOpen)) {
            return !identity.length || opening.request.matches(identity);
        }
        return code == kOpenStart || code == kCloseStart || code == kInterrupt ||
               code == kAppToRecent || code == kInterruptByHome || code == kContinueOpen;
    }

    // Returns whether the previous flight and its pending Binder reply must end.
    bool begin(uint32_t code, const IslandRequest& identity, int64_t now, LauncherElement& element) {
        if (code == kOpenEnd || (code == kFinish && identity.finishesOpen)) {
            // A delayed open completion must not interrupt a newer close.
            if (endsOpening(code, identity)) {
                opening = {};
                lateOpening = {};
                if (targets.mode == kOpening) targets = {};
            }
            return false;
        }
        if (code == kCloseStart) element = opening.close(targets, identity, now);
        opening = {};
        lateOpening = {};
        if (code == kOpenStart) {
            const LauncherElement ids = targets.select(now, kOpening);
            const bool observed = ids.appLayerId >= 0;
            opening = {identity, ids, observed ? targets.taskId : -1, observed ? targets.firstSeenNs : now};
            if (identity.length && !observed && targets.ids.appLayerId < 0 &&
                !targets.ambiguousApp && !targets.ambiguousElement) lateOpening.started = now;
        }
        targets = {};
        return true;
    }
};

}  // namespace island::launcher_detail
