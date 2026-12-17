package dev.island.iosanim.anim;

import dev.island.iosanim.anim.IslandMetaballMath.PillRect;
import org.junit.Test;
import static org.junit.Assert.*;

public class NotificationOpenGatherMotionTest {
    private static final PillRect EXPANDED = new PillRect(50f, 72f, 950f, 390f, 28f, 1f);
    private static final PillRect COMPACT = new PillRect(315f, 40f, 685f, 140f, 50f, 1f);

    @Test public void gatherShrinksTowardTheActualCompactIsland() {
        PillRect target = NotificationOpenGatherMotion.compactTarget(EXPANDED, COMPACT, 3f);
        assertEquals(COMPACT.width(), target.width(), .001f);
        assertEquals(COMPACT.centerX(), target.centerX(), .001f);
        assertEquals(COMPACT.top, target.top, .001f);
        float duration = NotificationOpenGatherMotion.durationMs(1f);
        PillRect first = NotificationOpenGatherMotion.sample(EXPANDED, target, 0f, duration);
        PillRect middle = NotificationOpenGatherMotion.sample(EXPANDED, target, duration / 2f, duration);
        PillRect last = NotificationOpenGatherMotion.sample(EXPANDED, target, duration, duration);
        assertEquals(EXPANDED.width(), first.width(), .001f);
        assertTrue(middle.width() < first.width() && middle.width() > last.width());
        assertTrue(middle.height() < first.height() && middle.height() > last.height());
        assertEquals(1f, middle.alpha, .001f);
        assertEquals(target.width(), last.width(), .001f);
        assertEquals(1f, last.alpha, .001f);
        PillRect near = NotificationOpenGatherMotion.sample(EXPANDED, target, duration - 8f, duration);
        assertEquals(1f, near.alpha, .001f);
        PillRect handoff = NotificationOpenGatherMotion.sample(EXPANDED, target, duration + 8f, duration);
        assertEquals(target.width(), handoff.width(), .001f);
        assertTrue(handoff.alpha < 1f && handoff.alpha > 0f);
        PillRect gone = NotificationOpenGatherMotion.sample(EXPANDED, target, duration + 16f, duration);
        assertEquals(0f, gone.alpha, .001f);
        assertEquals(75f, NotificationOpenGatherMotion.durationMs(.5f), .001f);
        assertEquals(130f, NotificationOpenGatherMotion.durationMs(1f), .001f);
        assertEquals(150f, NotificationOpenGatherMotion.durationMs(2f), .001f);
    }

    @Test public void shareAnAbsoluteRevealBoundaryWithoutScalingTheOneFrameFade() {
        var timeline = new NotificationOpenGatherMotion.Timeline(1_024_000_000L,
                NotificationOpenGatherMotion.durationMs(1.5f));
        assertEquals(-24f, timeline.elapsedMsAt(1_000_000_000L), .001f);
        assertEquals(1_180_000_000L, timeline.revealNs());
        assertEquals(156f, timeline.totalMs(), .001f);
    }

    @Test public void displayedDurationMatchesTheNativeOpeningSchedule() {
        assertEquals(216, NotificationOpenGatherMotion.nominalExpandedMs(.5f));
        assertEquals(300, NotificationOpenGatherMotion.nominalExpandedMs(1f));
        assertEquals(396, NotificationOpenGatherMotion.nominalExpandedMs(2f));
        assertEquals(348, NotificationOpenGatherMotion.nominalExpandedMs(1.5f));
        assertEquals(300, NotificationOpenGatherMotion.nominalExpandedMs(Float.NaN));
    }

    @Test public void rejectsMissingCardPixelsBeforeReplacingLiveContent() {
        assertFalse(NotificationOpenGatherMotion.hasVisibleCardDetail(new int[91]));
        int[] samples = new int[91];
        java.util.Arrays.fill(samples, 0xff222222);
        assertFalse(NotificationOpenGatherMotion.hasVisibleCardDetail(samples));
        samples[42] = 0xffdddddd;
        assertTrue(NotificationOpenGatherMotion.hasVisibleCardDetail(samples));
    }

    @Test public void rejectsInvalidGeometryAndUsesSmallerCenteredFallback() {
        assertNull(NotificationOpenGatherMotion.compactTarget(null, null, 3f));
        assertNull(NotificationOpenGatherMotion.compactTarget(EXPANDED, null, Float.NaN));
        PillRect target = NotificationOpenGatherMotion.compactTarget(EXPANDED, EXPANDED, 3f);
        assertTrue(target.width() < EXPANDED.width());
        assertTrue(target.height() < EXPANDED.height());
        assertEquals(EXPANDED.centerX(), target.centerX(), .001f);
    }
}
