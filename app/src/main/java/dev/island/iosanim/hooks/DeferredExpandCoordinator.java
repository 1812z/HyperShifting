package dev.island.iosanim.hooks;

/**
 * Coordinates suppressing SystemUI's premature {@code "close_app_start"} event and triggering
 * HyperOS's native cutout-to-island expansion ({@code "close_app_no_anim"}) when the app card
 * reaches the punch-hole. Kept framework-free so every race/interleaving can be unit tested.
 */
final class DeferredExpandCoordinator {

    static final int MODE_EXPAND_NATIVE = 0;
    static final int MODE_FALLBACK_START = 1;
    static final int MODE_SEED_EMERGE = 2;
    static final long FALLBACK_BASE_MS = 380L;
    private static final long HANDOFF_GRACE_MS = 32L;

    interface Scheduler {
        void post(Runnable action);

        void postDelayed(Runnable action, long delayMs);

        void cancel(Runnable task);
    }

    interface Dispatcher {
        void dispatch(Object controller, String event, Object bundle, ExpandTiming timing);
    }

    record ExpandTiming(float side, int overlapMs, boolean early) {
        ExpandTiming(float side, int overlapMs) {
            this(side, overlapMs, false);
        }
    }

    static final class Entry {
        final String pkg;
        final float durationScale;
        final boolean log;
        final int handoffDelayMs;
        long generation;
        int userId = -1;
        boolean confirmed;
        boolean startCaptured;
        boolean expandRequested;
        boolean seedReceived;
        boolean earlyRequested;
        boolean earlyReady;
        boolean earlyDispatched;
        boolean homeAbsorbed;
        boolean delayedHandoffStarted;
        boolean finished;
        Object pluginController;
        Object startBundle;
        Object delayedCloseEnd;
        ExpandTiming timing;
        Runnable fallbackTask;
        Runnable homeCompletion;
        int fallbackRevision;

        Entry(String pkg, float durationScale, boolean log, Object pluginController, int handoffDelayMs) {
            this.pkg = pkg;
            this.durationScale = durationScale;
            this.log = log;
            this.pluginController = pluginController;
            this.handoffDelayMs = Math.max(0, handoffDelayMs);
        }
    }

    private final Object lock = new Object();
    private final Scheduler scheduler;
    private final Dispatcher dispatcher;
    private Entry current;
    private long generation;
    private String latestPkg;

    DeferredExpandCoordinator(Scheduler scheduler, Dispatcher dispatcher) {
        this.scheduler = scheduler;
        this.dispatcher = dispatcher;
    }

    static long fallbackDelayMs(float durationScale) {
        float clampedScale = Float.isFinite(durationScale) ? Math.max(0.5f, Math.min(2.0f, durationScale)) : 1.0f;
        return Math.max(260L, Math.min(900L, Math.round(FALLBACK_BASE_MS * clampedScale)));
    }

    void onRequestClosePosition(String pkg) {
        Entry displaced = null;
        Runnable cancelTask = null;
        synchronized (lock) {
            generation++;
            latestPkg = null;
            if (current != null && !current.finished) {
                displaced = current;
                displaced.finished = true;
                cancelTask = displaced.fallbackTask;
                current = null;
            }
        }
        if (cancelTask != null) scheduler.cancel(cancelTask);
        if (displaced != null && displaced.confirmed && displaced.startCaptured) {
            dispatch(displaced, "close_app_no_anim");
        }
    }

    Entry arm(String pkg, float durationScale, boolean log, Object pluginController) {
        return arm(pkg, durationScale, log, pluginController, 0);
    }

    Entry arm(String pkg, float durationScale, boolean log, Object pluginController, int handoffDelayMs) {
        if (pkg == null || pkg.isEmpty()) return null;
        Entry entry = new Entry(pkg, durationScale, log, pluginController, handoffDelayMs);
        Entry displaced = null;
        Runnable cancelTask = null;
        synchronized (lock) {
            if (current != null && !current.finished) {
                displaced = current;
                displaced.finished = true;
                cancelTask = displaced.fallbackTask;
            }
            entry.generation = ++generation;
            latestPkg = pkg;
            current = entry;
        }
        if (cancelTask != null) scheduler.cancel(cancelTask);
        if (displaced != null && displaced.confirmed && displaced.startCaptured) {
            final Entry replay = displaced;
            scheduler.post(() -> dispatch(replay, "close_app_no_anim"));
        }
        return entry;
    }

    void onConfigResult(Entry armed, boolean wroteDeferExpand) {
        onConfigResult(armed, wroteDeferExpand, -1);
    }

    void onConfigResult(Entry armed, boolean wroteDeferExpand, int userId) {
        if (armed == null) return;
        Runnable cancelTask = null;
        String replayEvent = null;
        synchronized (lock) {
            if (current != armed || armed.finished) return;
            if (wroteDeferExpand) {
                armed.confirmed = true;
                armed.userId = userId;
                if (armed.startCaptured && armed.expandRequested) {
                    armed.finished = true;
                    current = null;
                    cancelTask = armed.fallbackTask;
                    replayEvent = "close_app_no_anim";
                }
            } else {
                armed.finished = true;
                current = null;
                cancelTask = armed.fallbackTask;
                if (armed.startCaptured) {
                    replayEvent = "close_app_start";
                }
            }
        }
        if (cancelTask != null) scheduler.cancel(cancelTask);
        if (replayEvent != null) {
            final String ev = replayEvent;
            scheduler.post(() -> dispatch(armed, ev));
        }
    }

    boolean captureStart(String pkg, Object controller, Object bundleCopy) {
        if (pkg == null || pkg.isEmpty()) return false;
        Entry entry;
        boolean fireImmediately = false;
        boolean startEarly;
        Runnable cancelTask = null;
        synchronized (lock) {
            if (current == null || current.finished || !pkg.equals(current.pkg)) return false;
            entry = current;
            entry.pluginController = controller != null ? controller : entry.pluginController;
            entry.startBundle = bundleCopy;
            entry.startCaptured = true;
            startEarly = entry.earlyReady;
            if (entry.expandRequested && entry.confirmed) {
                entry.finished = true;
                current = null;
                fireImmediately = true;
                cancelTask = entry.fallbackTask;
            } else if (entry.fallbackTask == null && !entry.expandRequested) {
                scheduleFallbackLocked(entry, fallbackDelayMs(entry.durationScale) + entry.handoffDelayMs);
            }
        }
        if (cancelTask != null) scheduler.cancel(cancelTask);
        if (fireImmediately) {
            dispatch(entry, "close_app_no_anim");
        } else if (startEarly) {
            scheduler.post(() -> dispatchEarly(entry));
        }
        return true;
    }

    boolean isActiveFlight(Entry flight) {
        synchronized (lock) {
            return flight != null && current == flight && !flight.finished && flight.confirmed;
        }
    }

    Entry acceptSeed(String pkg, ExpandTiming timing) {
        return acceptSeed(pkg, timing, false);
    }

    Entry acceptSeed(String pkg, ExpandTiming timing, boolean early) {
        Entry flight;
        synchronized (lock) {
            flight = current;
            if (flight == null || !flight.pkg.equals(pkg) || flight.finished || !flight.confirmed
                    || flight.seedReceived || flight.expandRequested || flight.delayedHandoffStarted
                    || timing == null || timing.overlapMs <= 0) return null;
            flight.seedReceived = true;
            flight.timing = timing;
            flight.earlyRequested = early;
            // Keep the launcher's deadline even if the stock close-start callback arrives later.
            long remainingMs = Math.min(600, timing.overlapMs);
            scheduleFallbackLocked(flight, remainingMs + HANDOFF_GRACE_MS + flight.handoffDelayMs);
        }
        if (early) {
            Runnable activate = () -> activateEarly(flight);
            if (flight.handoffDelayMs == 0) scheduler.post(activate);
            else scheduler.postDelayed(activate, flight.handoffDelayMs);
        }
        return flight;
    }

    private void activateEarly(Entry flight) {
        synchronized (lock) {
            if (current != flight || flight.finished || flight.expandRequested) return;
            flight.earlyReady = true;
        }
        dispatchEarly(flight);
    }

    private void dispatchEarly(Entry flight) {
        boolean absorbed;
        Runnable cancelTask = null;
        ExpandTiming timing;
        synchronized (lock) {
            if (current != flight || flight.finished || !flight.confirmed || !flight.startCaptured
                    || !flight.earlyReady || flight.earlyDispatched || flight.expandRequested) return;
            flight.earlyDispatched = true;
            absorbed = flight.homeAbsorbed;
            timing = new ExpandTiming(flight.timing.side,
                    Math.max(60, flight.timing.overlapMs - flight.handoffDelayMs), true);
            if (absorbed) {
                flight.finished = true;
                current = null;
                cancelTask = flight.fallbackTask;
            }
        }
        if (cancelTask != null) scheduler.cancel(cancelTask);
        dispatcher.dispatch(flight.pluginController, "close_app_no_anim", flight.startBundle, timing);
        if (absorbed) dispatchCloseEnd(flight);
    }

    boolean deferHomeCompletion(String pkg, int userId, Runnable completion) {
        synchronized (lock) {
            if (current == null || !current.earlyDispatched || current.homeAbsorbed
                    || !current.pkg.equals(pkg) || (current.userId >= 0 && current.userId != userId)) {
                return false;
            }
            if (current.homeCompletion == null) current.homeCompletion = completion;
            return true;
        }
    }

    boolean onSignal(String pkg, int mode, ExpandTiming timing) {
        if (pkg == null || pkg.isEmpty()) return false;
        Entry done = null;
        Runnable cancelTask = null;
        String event = null;
        synchronized (lock) {
            if (current == null || current.finished || !pkg.equals(current.pkg)) return false;
            if (mode == MODE_EXPAND_NATIVE) {
                if (current.earlyRequested) {
                    current.homeAbsorbed = true;
                    if (!current.earlyDispatched) return true;
                } else {
                    current.timing = timing;
                    if (current.handoffDelayMs > 0 && !current.expandRequested) {
                        startDelayedHandoffLocked(current);
                        return true;
                    }
                    if (!current.confirmed || !current.startCaptured) {
                        current.expandRequested = true;
                        return true;
                    }
                }
                done = current;
                done.finished = true;
                current = null;
                cancelTask = done.fallbackTask;
                event = "close_app_no_anim";
            } else if (mode == MODE_FALLBACK_START) {
                done = current;
                done.finished = true;
                current = null;
                cancelTask = done.fallbackTask;
                if (done.startCaptured) event = "close_app_start";
            } else {
                return false;
            }
        }
        if (cancelTask != null) scheduler.cancel(cancelTask);
        if (event != null) {
            final Entry entry = done;
            final String ev = event;
            if (entry.earlyDispatched) releaseHomeCompletion(entry);
            else scheduler.post(() -> dispatch(entry, ev));
        }
        return true;
    }

    boolean onCloseEnd(String pkg, Object bundle) {
        if (pkg == null || pkg.isEmpty()) return false;
        Entry done = null;
        Runnable cancelTask = null;
        synchronized (lock) {
            if (current == null || current.finished || !pkg.equals(current.pkg)) return false;
            if (current.earlyRequested && !current.earlyDispatched) {
                current.homeAbsorbed = true;
                current.delayedCloseEnd = bundle;
                return true;
            }
            if (!current.earlyRequested && current.handoffDelayMs > 0
                    && current.confirmed && current.startCaptured && bundle != null) {
                current.delayedCloseEnd = bundle;
                startDelayedHandoffLocked(current);
                return true;
            }
            done = current;
            done.finished = true;
            current = null;
            cancelTask = done.fallbackTask;
        }
        if (cancelTask != null) scheduler.cancel(cancelTask);
        if (done.earlyDispatched) {
            releaseHomeCompletion(done);
        } else if (done.startCaptured) {
            dispatch(done, "close_app_no_anim");
        }
        return false;
    }

    void onInterrupt(String pkg) {
        Runnable cancelTask = null;
        synchronized (lock) {
            if (latestPkg != null && (pkg == null || pkg.isEmpty() || pkg.equals(latestPkg))) {
                generation++;
                latestPkg = null;
            }
            if (current == null || current.finished) return;
            if (pkg != null && !pkg.isEmpty() && !pkg.equals(current.pkg)) return;
            current.finished = true;
            cancelTask = current.fallbackTask;
            current = null;
        }
        if (cancelTask != null) scheduler.cancel(cancelTask);
    }

    private void startDelayedHandoffLocked(Entry entry) {
        if (entry.delayedHandoffStarted) return;
        entry.delayedHandoffStarted = true;
        scheduleFallbackLocked(entry, entry.handoffDelayMs);
    }

    private void scheduleFallbackLocked(Entry entry, long delayMs) {
        if (entry.fallbackTask != null) scheduler.cancel(entry.fallbackTask);
        int revision = ++entry.fallbackRevision;
        Runnable task = () -> onFallbackTimeout(entry, revision);
        entry.fallbackTask = task;
        scheduler.postDelayed(task, delayMs);
    }

    private void onFallbackTimeout(Entry token, int revision) {
        synchronized (lock) {
            if (current != token || token.finished || revision != token.fallbackRevision) return;
            token.fallbackTask = null;
            if (!token.confirmed || !token.startCaptured) {
                token.expandRequested = true;
                return;
            }
            token.finished = true;
            current = null;
        }
        if (token.earlyDispatched) releaseHomeCompletion(token);
        else dispatch(token, "close_app_no_anim");
    }

    private void dispatch(Entry entry, String event) {
        if (entry.earlyDispatched) return;
        dispatcher.dispatch(entry.pluginController, event, entry.startBundle, entry.timing);
        dispatchCloseEnd(entry);
    }

    private void dispatchCloseEnd(Entry entry) {
        if (entry.delayedCloseEnd != null) {
            dispatcher.dispatch(entry.pluginController, "close_app_end", entry.delayedCloseEnd, null);
        }
    }

    private void releaseHomeCompletion(Entry entry) {
        Runnable completion = entry.homeCompletion;
        if (completion == null) return;
        scheduler.post(() -> {
            synchronized (lock) {
                if (generation != entry.generation) return;
            }
            completion.run();
        });
    }
}
