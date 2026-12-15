package dev.island.iosanim.hooks;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class DeferredExpandTest {

    private static final String PKG = "com.android.deskclock";
    private static final DeferredExpandCoordinator.ExpandTiming TIMING =
            new DeferredExpandCoordinator.ExpandTiming(-.8f, 297);

    private static final class Harness implements DeferredExpandCoordinator.Scheduler,
            DeferredExpandCoordinator.Dispatcher {
        record Call(Object controller, String event, Object bundle) {}
        record Delayed(Runnable action, long delayMs, boolean cancelled) {}

        final List<Call> dispatches = new ArrayList<>();
        final List<DeferredExpandCoordinator.ExpandTiming> timings = new ArrayList<>();
        final List<Runnable> posted = new ArrayList<>();
        final List<Delayed> delayed = new ArrayList<>();
        final DeferredExpandCoordinator coordinator = new DeferredExpandCoordinator(this, this);

        @Override
        public void post(Runnable action) {
            posted.add(action);
        }

        @Override
        public void postDelayed(Runnable action, long delayMs) {
            delayed.add(new Delayed(action, delayMs, false));
        }

        @Override
        public void cancel(Runnable task) {
            for (int i = 0; i < delayed.size(); i++) {
                if (delayed.get(i).action == task) {
                    Delayed d = delayed.get(i);
                    delayed.set(i, new Delayed(d.action, d.delayMs, true));
                }
            }
        }

        @Override
        public void dispatch(Object controller, String event, Object bundle,
                DeferredExpandCoordinator.ExpandTiming timing) {
            dispatches.add(new Call(controller, event, bundle));
            timings.add(timing);
        }

        void drainPosted() {
            while (!posted.isEmpty()) {
                posted.remove(0).run();
            }
        }

        void fireDelayed() {
            for (Delayed d : new ArrayList<>(delayed)) {
                if (!d.cancelled) d.action.run();
            }
        }
    }

    @Test
    public void normalOrderTriggersNativeExpandOnceAndCancelsFallback() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object bundle = new Object();

        var entry = h.coordinator.arm(PKG, 1.0f, false, ctrl);
        h.coordinator.onConfigResult(entry, true);
        assertTrue(h.coordinator.captureStart(PKG, ctrl, bundle));
        assertTrue(h.dispatches.isEmpty());
        assertEquals(1, h.delayed.size());
        assertEquals(380L, h.delayed.get(0).delayMs);

        assertTrue(h.coordinator.onSignal(PKG, DeferredExpandCoordinator.MODE_EXPAND_NATIVE, TIMING));
        assertTrue(h.delayed.get(0).cancelled);
        h.drainPosted();
        assertEquals(List.of(new Harness.Call(ctrl, "close_app_no_anim", bundle)), h.dispatches);
        assertEquals(List.of(TIMING), h.timings);

        assertFalse(h.coordinator.onCloseEnd(PKG, new Object()));
        assertEquals(1, h.dispatches.size());
    }

    @Test
    public void fastMainThreadCaptureBeforeConfirmAndAbortReplaysStart() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object bundle = new Object();

        var entry = h.coordinator.arm(PKG, 1.5f, false, ctrl);
        assertTrue(h.coordinator.captureStart(PKG, ctrl, bundle));
        assertEquals(570L, h.delayed.get(0).delayMs);

        h.coordinator.onConfigResult(entry, false);
        assertTrue(h.delayed.get(0).cancelled);
        h.drainPosted();
        assertEquals(List.of(new Harness.Call(ctrl, "close_app_start", bundle)), h.dispatches);
    }

    @Test
    public void homeFallbackSignalReplaysStockCloseAppStart() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object bundle = new Object();

        var entry = h.coordinator.arm(PKG, 1.0f, false, ctrl);
        h.coordinator.onConfigResult(entry, true);
        assertTrue(h.coordinator.captureStart(PKG, ctrl, bundle));
        assertTrue(h.coordinator.onSignal(PKG, DeferredExpandCoordinator.MODE_FALLBACK_START, null));
        h.drainPosted();
        assertEquals(List.of(new Harness.Call(ctrl, "close_app_start", bundle)), h.dispatches);
    }

    @Test
    public void signalArrivingBeforeCaptureFiresImmediatelyOnCapture() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object bundle = new Object();

        var entry = h.coordinator.arm(PKG, 1.0f, false, ctrl);
        h.coordinator.onConfigResult(entry, true);
        assertTrue(h.coordinator.onSignal(PKG, DeferredExpandCoordinator.MODE_EXPAND_NATIVE, TIMING));
        assertTrue(h.dispatches.isEmpty());

        assertTrue(h.coordinator.captureStart(PKG, ctrl, bundle));
        assertEquals(List.of(new Harness.Call(ctrl, "close_app_no_anim", bundle)), h.dispatches);
        assertEquals(List.of(TIMING), h.timings);
    }

    @Test
    public void earlyCloseEndDispatchesExpandAndFallbackFiresAfterTimeout() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object bundle = new Object();

        var entry = h.coordinator.arm(PKG, 1.0f, false, ctrl);
        h.coordinator.onConfigResult(entry, true);
        assertTrue(h.coordinator.captureStart(PKG, ctrl, bundle));
        assertFalse(h.coordinator.onCloseEnd(PKG, new Object()));
        assertTrue(h.delayed.get(0).cancelled);
        assertEquals(List.of(new Harness.Call(ctrl, "close_app_no_anim", bundle)), h.dispatches);

        // Separate flight reaching timeout without signal still fires expand cleanly.
        h.dispatches.clear();
        h.delayed.clear();
        entry = h.coordinator.arm(PKG, 1.0f, false, ctrl);
        h.coordinator.onConfigResult(entry, true);
        assertTrue(h.coordinator.captureStart(PKG, ctrl, bundle));
        h.fireDelayed();
        assertEquals(List.of(new Harness.Call(ctrl, "close_app_no_anim", bundle)), h.dispatches);
    }

    @Test
    public void interruptCancelsPendingDeferredExpandCleanly() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object bundle = new Object();

        var entry = h.coordinator.arm(PKG, 1.0f, false, ctrl);
        h.coordinator.onConfigResult(entry, true);
        assertTrue(h.coordinator.captureStart(PKG, ctrl, bundle));
        h.coordinator.onInterrupt(PKG);
        assertTrue(h.delayed.get(0).cancelled);
        assertFalse(h.coordinator.onSignal(PKG, DeferredExpandCoordinator.MODE_EXPAND_NATIVE, TIMING));
        h.drainPosted();
        h.fireDelayed();
        assertTrue(h.dispatches.isEmpty());
    }

    @Test
    public void seedSignalLeavesDeferredExpandArmedUntilNativeExpand() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object bundle = new Object();

        var entry = h.coordinator.arm(PKG, 1.0f, false, ctrl);
        h.coordinator.onConfigResult(entry, true);
        assertTrue(h.coordinator.captureStart(PKG, ctrl, bundle));
        assertTrue(h.coordinator.isActiveFlight(entry));

        assertSame(entry, h.coordinator.acceptSeed(PKG, TIMING));
        h.drainPosted();
        assertTrue(h.dispatches.isEmpty());
        assertTrue(h.delayed.get(0).cancelled);
        assertFalse(h.delayed.get(1).cancelled);
        assertTrue(h.coordinator.isActiveFlight(entry));

        assertTrue(h.coordinator.onSignal(PKG, DeferredExpandCoordinator.MODE_EXPAND_NATIVE, TIMING));
        h.drainPosted();
        assertTrue(h.delayed.get(1).cancelled);
        h.delayed.get(1).action.run();
        assertFalse(h.coordinator.isActiveFlight(entry));
        assertEquals(List.of(new Harness.Call(ctrl, "close_app_no_anim", bundle)), h.dispatches);
    }

    @Test
    public void missingExpandUsesTheDesktopDeadlineAndDiscardsAnAlreadyQueuedFallback() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object bundle = new Object();
        var entry = h.coordinator.arm(PKG, 2f, false, ctrl);
        h.coordinator.onConfigResult(entry, true);
        assertTrue(h.coordinator.captureStart(PKG, ctrl, bundle));
        assertEquals(760L, h.delayed.get(0).delayMs);

        assertSame(entry, h.coordinator.acceptSeed(PKG, TIMING));
        assertEquals(329L, h.delayed.get(1).delayMs);
        assertTrue(h.delayed.get(0).cancelled);
        h.delayed.get(0).action.run();
        assertTrue(h.dispatches.isEmpty());

        // Duplicate seeds cannot extend the same flight's deadline.
        assertNull(h.coordinator.acceptSeed(PKG, TIMING));
        assertEquals(2, h.delayed.size());
        h.fireDelayed();
        assertFalse(h.coordinator.onSignal(PKG, DeferredExpandCoordinator.MODE_EXPAND_NATIVE, TIMING));
        assertEquals(List.of(new Harness.Call(ctrl, "close_app_no_anim", bundle)), h.dispatches);
        assertEquals(List.of(TIMING), h.timings);
    }

    @Test
    public void earlySeedDeadlineSurvivesLateCaptureAndAnInterruptCancelsIt() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object bundle = new Object();
        var entry = h.coordinator.arm(PKG, 2f, false, ctrl);
        h.coordinator.onConfigResult(entry, true);
        assertSame(entry, h.coordinator.acceptSeed(PKG, TIMING));
        h.fireDelayed();
        assertTrue(h.dispatches.isEmpty());
        assertTrue(h.coordinator.captureStart(PKG, ctrl, bundle));
        assertEquals(List.of(new Harness.Call(ctrl, "close_app_no_anim", bundle)), h.dispatches);

        entry = h.coordinator.arm(PKG, 2f, false, ctrl);
        h.coordinator.onConfigResult(entry, true);
        assertSame(entry, h.coordinator.acceptSeed(PKG, TIMING));
        assertTrue(h.coordinator.captureStart(PKG, ctrl, bundle));
        assertEquals(2, h.delayed.size());
        h.coordinator.onInterrupt(PKG);
        h.delayed.get(1).action.run();
        assertTrue(h.delayed.get(1).cancelled);
        assertEquals(1, h.dispatches.size());
    }

    @Test
    public void positiveOffsetWaitsForHomeThenDelaysTheIslandAndItsCloseEnd() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object start = new Object();
        Object end = new Object();
        var entry = h.coordinator.arm(PKG, 2f, false, ctrl, 300);
        h.coordinator.onConfigResult(entry, true);
        assertTrue(h.coordinator.captureStart(PKG, ctrl, start));
        assertSame(entry, h.coordinator.acceptSeed(PKG, TIMING));
        assertEquals(629L, h.delayed.get(1).delayMs);

        assertTrue(h.coordinator.onSignal(PKG, DeferredExpandCoordinator.MODE_EXPAND_NATIVE, TIMING));
        assertEquals(300L, h.delayed.get(2).delayMs);
        assertTrue(h.coordinator.onCloseEnd(PKG, end));
        h.drainPosted();
        assertTrue(h.dispatches.isEmpty());

        h.fireDelayed();
        assertEquals(List.of(new Harness.Call(ctrl, "close_app_no_anim", start),
                new Harness.Call(ctrl, "close_app_end", end)), h.dispatches);
    }

    @Test
    public void negativePreviewOffsetDoesNotAdvanceTheNativeHandoff() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object start = new Object();
        var entry = h.coordinator.arm(PKG, 2f, false, ctrl, -600);
        h.coordinator.onConfigResult(entry, true);
        assertTrue(h.coordinator.captureStart(PKG, ctrl, start));
        assertSame(entry, h.coordinator.acceptSeed(PKG, TIMING));
        assertEquals(329L, h.delayed.get(1).delayMs);
        assertTrue(h.dispatches.isEmpty());
        assertTrue(h.coordinator.onSignal(PKG, DeferredExpandCoordinator.MODE_EXPAND_NATIVE, TIMING));
        h.drainPosted();
        assertEquals(List.of(new Harness.Call(ctrl, "close_app_no_anim", start)), h.dispatches);
    }

    @Test
    public void aQueuedPreviewCannotAttachToTheNextFlightOfTheSameApp() {
        Harness h = new Harness();
        var first = h.coordinator.arm(PKG, 1f, false, new Object());
        h.coordinator.onConfigResult(first, true);
        assertSame(first, h.coordinator.acceptSeed(PKG, TIMING));
        h.coordinator.onInterrupt(PKG);
        var next = h.coordinator.arm(PKG, 1f, false, new Object());
        h.coordinator.onConfigResult(next, true);
        assertSame(next, h.coordinator.acceptSeed(PKG, TIMING));
        assertFalse(h.coordinator.isActiveFlight(first));
        assertTrue(h.coordinator.isActiveFlight(next));
    }

    @Test
    public void chosenPositionStartsTheRealIslandAndAbsorptionOnlyReleasesHome() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object start = new Object();
        List<String> completions = new ArrayList<>();
        var entry = h.coordinator.arm(PKG, 2f, false, ctrl);
        h.coordinator.onConfigResult(entry, true, 10);
        assertTrue(h.coordinator.captureStart(PKG, ctrl, start));
        assertSame(entry, h.coordinator.acceptSeed(PKG, TIMING, true));
        assertNull(h.coordinator.acceptSeed(PKG, TIMING, true));
        h.drainPosted();

        assertEquals(List.of(new Harness.Call(ctrl, "close_app_no_anim", start)), h.dispatches);
        assertTrue(h.timings.get(0).early());
        assertTrue(h.coordinator.isActiveFlight(entry));
        assertFalse(h.coordinator.deferHomeCompletion(PKG, 0, () -> completions.add("wrong user")));
        assertTrue(h.coordinator.deferHomeCompletion(PKG, 10, () -> completions.add("released")));
        assertTrue(h.coordinator.deferHomeCompletion(PKG, 10, () -> completions.add("duplicate")));
        assertTrue(completions.isEmpty());

        assertTrue(h.coordinator.onSignal(PKG, DeferredExpandCoordinator.MODE_EXPAND_NATIVE, TIMING));
        h.drainPosted();
        h.fireDelayed();
        assertEquals(List.of("released"), completions);
        assertEquals(1, h.dispatches.size());
    }

    @Test
    public void earlyTriggerDelayRunsFromTheChosenPositionEvenIfHomeEndsFirst() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object start = new Object();
        Object end = new Object();
        var entry = h.coordinator.arm(PKG, 2f, false, ctrl, 300);
        h.coordinator.onConfigResult(entry, true);
        assertTrue(h.coordinator.captureStart(PKG, ctrl, start));
        assertSame(entry, h.coordinator.acceptSeed(PKG, TIMING, true));
        assertEquals(300L, h.delayed.get(2).delayMs);
        assertTrue(h.coordinator.onSignal(PKG, DeferredExpandCoordinator.MODE_EXPAND_NATIVE, TIMING));
        assertTrue(h.coordinator.onCloseEnd(PKG, end));
        h.drainPosted();
        assertTrue(h.dispatches.isEmpty());

        h.delayed.get(2).action.run();
        assertEquals(List.of(new Harness.Call(ctrl, "close_app_no_anim", start),
                new Harness.Call(ctrl, "close_app_end", end)), h.dispatches);
        assertTrue(h.timings.get(0).early());
        assertFalse(h.coordinator.isActiveFlight(entry));
    }

    @Test
    public void reopeningCancelsAnEarlyStartAndDropsAQueuedHomeCompletion() {
        Harness h = new Harness();
        Object ctrl = new Object();
        Object start = new Object();
        List<String> completions = new ArrayList<>();
        var entry = h.coordinator.arm(PKG, 2f, false, ctrl);
        h.coordinator.onConfigResult(entry, true);
        assertSame(entry, h.coordinator.acceptSeed(PKG, TIMING, true));
        h.coordinator.onInterrupt(PKG);
        h.drainPosted();
        assertTrue(h.dispatches.isEmpty());

        entry = h.coordinator.arm(PKG, 2f, false, ctrl);
        h.coordinator.onConfigResult(entry, true);
        assertSame(entry, h.coordinator.acceptSeed(PKG, TIMING, true));
        h.drainPosted();
        assertTrue(h.dispatches.isEmpty());
        assertTrue(h.coordinator.captureStart(PKG, ctrl, start));
        h.drainPosted();
        assertTrue(h.coordinator.deferHomeCompletion(PKG, 0, () -> completions.add("stale")));
        assertTrue(h.coordinator.onSignal(PKG, DeferredExpandCoordinator.MODE_EXPAND_NATIVE, TIMING));
        h.coordinator.onRequestClosePosition(PKG);
        h.drainPosted();
        assertEquals(1, h.dispatches.size());
        assertTrue(completions.isEmpty());
    }

    @Test
    public void earlyStartWithoutAbsorbSignalStillReleasesHomeOnce() {
        Harness h = new Harness();
        Object ctrl = new Object();
        List<String> completions = new ArrayList<>();
        var entry = h.coordinator.arm(PKG, 2f, false, ctrl);
        h.coordinator.onConfigResult(entry, true);
        assertTrue(h.coordinator.captureStart(PKG, ctrl, new Object()));
        assertSame(entry, h.coordinator.acceptSeed(PKG, TIMING, true));
        h.drainPosted();
        assertTrue(h.coordinator.deferHomeCompletion(PKG, 0, () -> completions.add("released")));
        h.fireDelayed();
        h.drainPosted();
        assertEquals(List.of("released"), completions);
        assertEquals(1, h.dispatches.size());
        assertFalse(h.coordinator.isActiveFlight(entry));
    }
}
