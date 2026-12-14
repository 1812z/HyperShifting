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

    interface Scheduler {
        void post(Runnable action);

        Runnable postDelayed(Runnable action, long delayMs);

        void cancel(Runnable task);
    }

    interface Dispatcher {
        void dispatch(Object controller, String event, Object bundle, ExpandTiming timing);
    }

    record ExpandTiming(float side, int overlapMs) {}

    static final class Entry {
        final String pkg;
        final float durationScale;
        final boolean log;
        boolean confirmed;
        boolean startCaptured;
        boolean expandRequested;
        boolean finished;
        Object pluginController;
        Object startBundle;
        ExpandTiming timing;
        Runnable fallbackTask;

        Entry(String pkg, float durationScale, boolean log, Object pluginController) {
            this.pkg = pkg;
            this.durationScale = durationScale;
            this.log = log;
            this.pluginController = pluginController;
        }
    }

    private final Object lock = new Object();
    private final Scheduler scheduler;
    private final Dispatcher dispatcher;
    private Entry current;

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
        if (pkg == null || pkg.isEmpty()) return null;
        Entry entry = new Entry(pkg, durationScale, log, pluginController);
        Entry displaced = null;
        Runnable cancelTask = null;
        synchronized (lock) {
            if (current != null && !current.finished) {
                displaced = current;
                displaced.finished = true;
                cancelTask = displaced.fallbackTask;
            }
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
        if (armed == null) return;
        Runnable cancelTask = null;
        String replayEvent = null;
        synchronized (lock) {
            if (current != armed || armed.finished) return;
            if (wroteDeferExpand) {
                armed.confirmed = true;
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
        long delayMs = 0L;
        synchronized (lock) {
            if (current == null || current.finished || !pkg.equals(current.pkg)) return false;
            entry = current;
            entry.pluginController = controller != null ? controller : entry.pluginController;
            entry.startBundle = bundleCopy;
            entry.startCaptured = true;
            if (entry.expandRequested) {
                entry.finished = true;
                current = null;
                fireImmediately = true;
            } else {
                delayMs = fallbackDelayMs(entry.durationScale);
            }
        }
        if (fireImmediately) {
            dispatch(entry, "close_app_no_anim");
            return true;
        }
        Runnable task = () -> onFallbackTimeout(entry);
        Runnable scheduled = scheduler.postDelayed(task, delayMs);
        boolean cancelNow = false;
        synchronized (lock) {
            if (entry.finished || current != entry) {
                cancelNow = true;
            } else {
                entry.fallbackTask = scheduled;
            }
        }
        if (cancelNow && scheduled != null) scheduler.cancel(scheduled);
        return true;
    }

    boolean isActiveFlight(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        synchronized (lock) {
            return current != null && !current.finished && current.confirmed && pkg.equals(current.pkg);
        }
    }

    boolean onSignal(String pkg, int mode, ExpandTiming timing) {
        if (pkg == null || pkg.isEmpty()) return false;
        Entry done = null;
        Runnable cancelTask = null;
        String event = null;
        synchronized (lock) {
            if (current == null || current.finished || !pkg.equals(current.pkg)) return false;
            if (mode == MODE_SEED_EMERGE) {
                return current.confirmed;
            }
            if (mode == MODE_EXPAND_NATIVE) {
                current.timing = timing;
                if (!current.startCaptured) {
                    current.expandRequested = true;
                    return true;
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
            scheduler.post(() -> dispatch(entry, ev));
        }
        return true;
    }

    void onCloseEnd(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        Entry done = null;
        Runnable cancelTask = null;
        synchronized (lock) {
            if (current == null || current.finished || !pkg.equals(current.pkg)) return;
            done = current;
            done.finished = true;
            current = null;
            cancelTask = done.fallbackTask;
        }
        if (cancelTask != null) scheduler.cancel(cancelTask);
        if (done.startCaptured) {
            dispatch(done, "close_app_no_anim");
        }
    }

    void onInterrupt(String pkg) {
        Runnable cancelTask = null;
        synchronized (lock) {
            if (current == null || current.finished) return;
            if (pkg != null && !pkg.isEmpty() && !pkg.equals(current.pkg)) return;
            current.finished = true;
            cancelTask = current.fallbackTask;
            current = null;
        }
        if (cancelTask != null) scheduler.cancel(cancelTask);
    }

    private void onFallbackTimeout(Entry token) {
        synchronized (lock) {
            if (current != token || token.finished) return;
            token.finished = true;
            current = null;
        }
        if (token.startCaptured) {
            dispatch(token, "close_app_no_anim");
        }
    }

    private void dispatch(Entry entry, String event) {
        dispatcher.dispatch(entry.pluginController, event, entry.startBundle, entry.timing);
    }
}
