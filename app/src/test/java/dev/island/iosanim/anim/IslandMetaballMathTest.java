package dev.island.iosanim.anim;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class IslandMetaballMathTest {

    private static final float DENSITY = 3.25f;

    @Test
    public void overlappingPillsActivateWithMaxBlendRadius() {
        float h = 38f * DENSITY;
        IslandMetaballMath.PillRect main = new IslandMetaballMath.PillRect(
                440f, 30f, 700f, 30f + h, h * 0.5f, 1.0f);
        IslandMetaballMath.PillRect sub = new IslandMetaballMath.PillRect(
                670f, 30f, 790f, 30f + h, h * 0.5f, 1.0f);

        IslandMetaballMath.FusionState state = IslandMetaballMath.compute(main, sub, DENSITY, 0L);

        assertTrue(state.active);
        float expectedK = Math.min(IslandMetaballMath.MAX_K_DP * DENSITY, h * 0.72f);
        assertEquals(expectedK, state.k, 0.01f);
        float pad = (float) Math.ceil(expectedK * 0.5f + 4f);
        assertEquals(440f - pad, state.drawLeft, 0.01f);
        assertEquals(30f - pad, state.drawTop, 0.01f);
        assertEquals(790f + pad, state.drawRight, 0.01f);
        assertEquals(30f + h + pad, state.drawBottom, 0.01f);
    }

    @Test
    public void splitGrowsFromInsideAndOnlyDetachesOnceBeforeMainReveal() {
        var main = new IslandMetaballMath.PillRect(363, 29, 804, 135, 53, 1);
        var small = new IslandMetaballMath.PillRect(816, 29, 922, 135, 53, 1);
        var splitBridge = new IslandMetaballMath.SplitBridge();
        boolean fused = false;
        int detached = 0;
        for (int ms = 0; ms <= IslandSplitMotion.DURATION_MS; ms++) {
            var frame = new IslandSplitMotion(ms, main, main, small);
            var bridge = splitBridge.sample(frame.main, frame.small, DENSITY);
            if (ms <= 68) {
                assertEquals(0f, frame.small.alpha, 0f);
                assertTrue(frame.small.right < frame.main.right);
            } else if (ms <= 150) {
                assertTrue(frame.small.height() < main.height());
                assertTrue(bridge.active);
                assertTrue(bridge.k <= 10f * DENSITY);
            }
            if (bridge.active) assertEquals(0, detached);
            if (fused && !bridge.active) detached = ms;
            if (detached == 0) assertEquals(0, frame.mainReveal, 0f);
            fused = bridge.active;
        }
        assertTrue(detached >= 180 && detached <= 220);
    }

    @Test
    public void strongRecoilDoesNotReconnectAfterPinchOff() {
        // Compact bounds from a HyperOS 4 device with a wide main island.
        var main = new IslandMetaballMath.PillRect(339, 31, 1040, 156, 62.5f, 1);
        var small = new IslandMetaballMath.PillRect(1055, 31, 1180, 156, 62.5f, 1);
        float density = 3.6625f;
        var attached = new IslandSplitMotion(150, main, main, small, 1f);
        var pinched = new IslandSplitMotion(188, main, main, small, 1f);
        var rebound = new IslandSplitMotion(385, main, main, small, 1f);

        // The raw shader still accepts both frames. Only the rebound can form a neck.
        assertTrue(IslandMetaballMath.compute(pinched.main, pinched.small, density, 0).active);
        assertTrue(new IslandMetaballMath.SplitBridge().sample(rebound.main, rebound.small, density).active);

        var bridge = new IslandMetaballMath.SplitBridge();
        assertTrue(bridge.sample(attached.main, attached.small, density).active);
        assertFalse(bridge.sample(pinched.main, pinched.small, density).active);
        assertFalse(bridge.sample(rebound.main, rebound.small, density).active);

        var lateBridge = new IslandMetaballMath.SplitBridge();
        assertFalse(lateBridge.sample(pinched.main, pinched.small, density).active);
        assertFalse(lateBridge.sample(rebound.main, rebound.small, density).active);
    }

    @Test
    public void slowPlaybackBudsWithinTheDesktopHandoffAndKeepsTheReboundRate() {
        var main = new IslandMetaballMath.PillRect(258, 23, 776, 117, 47, 1);
        var small = new IslandMetaballMath.PillRect(787, 23, 881, 117, 47, 1);
        float slow = 2f;
        assertEquals(0f, IslandSplitMotion.timeAtDesktopHandoff(0f, slow), .001f);
        var bud = new IslandSplitMotion(IslandSplitMotion.timeAtDesktopHandoff(50f, slow),
                main, main, small, 0f);
        assertTrue(bud.small.alpha > 0f);
        assertTrue(bud.small.right > bud.main.right);
        assertEquals(118f, IslandSplitMotion.timeAtDesktopHandoff(72f, slow), .001f);
        assertEquals(268f, IslandSplitMotion.timeAtDesktopHandoff(372f, slow), .001f);
        assertEquals(100f, IslandSplitMotion.timeAtDesktopHandoff(50f, .5f), .001f);
    }

    @Test
    public void desktopPreviewStaysOnTheMainRimAndLeavesTheOccupiedPillClear() {
        var main = new IslandMetaballMath.PillRect(258, 23, 776, 117, 47, 1);
        var small = new IslandMetaballMath.PillRect(787, 23, 881, 117, 47, 1);
        var timeline = new IslandSplitMotion.DesktopTimeline(1000, 430);
        float limit = small.left - 4f;
        float extension = limit - main.right;
        assertEquals(main.right, IslandSplitMotion.desktopBud(timeline.phaseAt(1000), main, small, extension).right, 0f);
        var early = IslandSplitMotion.desktopBud(timeline.phaseAt(1070), main, small, extension);
        assertTrue(early.right > main.right);
        assertTrue(IslandMetaballMath.compute(main, early, DENSITY, 0).active);
        var last = IslandSplitMotion.desktopBud(timeline.phaseAt(1430), main, small, extension);
        assertTrue(last.right < limit);
        assertEquals(main.centerY(), last.centerY(), .001f);
        var late = IslandSplitMotion.desktopBud(timeline.phaseAt(1490), main, small, extension);
        assertTrue(late.right > last.right);
        assertTrue(late.right < limit);
        assertTrue(late.height() > last.height());
    }

    @Test
    public void desktopTimelineKeepsPhaseAndVelocityAcrossDelayedHandoff() {
        for (int leadMs : new int[]{60, 177, 430, 730}) {
            var timeline = new IslandSplitMotion.DesktopTimeline(1000, leadMs);
            for (int lateMs : new int[]{0, 30, 120}) {
                long handoffAt = 1000L + leadMs + lateMs;
                for (float scale : new float[]{.5f, 1f, 2f}) {
                    var real = timeline.handoff(handoffAt, scale);
                    assertEquals(timeline.phaseAt(handoffAt), real.phaseAt(handoffAt), .001f);
                    float before = timeline.phaseAt(handoffAt) - timeline.phaseAt(handoffAt - 1);
                    float after = real.phaseAt(handoffAt + 1) - real.phaseAt(handoffAt);
                    assertTrue(before > 0f);
                    assertEquals(before, after, .009f);
                    assertEquals(10f / scale, real.phaseAt(handoffAt + 210) - real.phaseAt(handoffAt + 200), .001f);
                }
            }
        }
    }

    @Test
    public void desktopPreviewHandsOffWithoutRetractingOrPinchingTwice() {
        var main = new IslandMetaballMath.PillRect(258, 23, 776, 117, 47, 1);
        var small = new IslandMetaballMath.PillRect(787, 23, 881, 117, 47, 1);
        var timeline = new IslandSplitMotion.DesktopTimeline(0, 430);
        var real = timeline.handoff(458, 2f);
        for (float extension : new float[]{7f, 26f}) {
            var preview = IslandSplitMotion.desktopBud(timeline.phaseAt(458), main, small, extension);
            for (float side : new float[]{-1f, 0f, 1f}) {
                var bridge = new IslandMetaballMath.SplitBridge();
                int detachments = 0;
                boolean attached = true;
                for (int now = 458; now < 1500; now++) {
                    float phase = real.phaseAt(now);
                    if (phase > IslandSplitMotion.DURATION_MS) break;
                    var frame = new IslandSplitMotion(phase, main, main, small, side);
                    float release = real.release(phase);
                    var body = IslandSplitMotion.desktopMain(main, frame.main, release);
                    var bubble = IslandSplitMotion.desktopSmall(phase, body, small, extension, frame, release);
                    if (now == 458) {
                        assertEquals(preview.right, bubble.right, .001f);
                        assertEquals(preview.height(), bubble.height(), .001f);
                        assertEquals(main.height(), body.height(), .001f);
                    }
                    boolean active = bridge.sample(body, bubble, DENSITY).active;
                    if (now == 458) assertTrue(active);
                    if (active) assertEquals(0, detachments);
                    if (attached && !active) detachments++;
                    attached = active;
                }
                assertEquals(1, detachments);
            }
        }
    }

    @Test
    public void bubbleOvershootsFirstAndBothReturnToNativeBounds() {
        var main = new IslandMetaballMath.PillRect(363, 29, 804, 135, 53, 1);
        var small = new IslandMetaballMath.PillRect(816, 29, 922, 135, 53, 1);
        var peak = new IslandSplitMotion(268, main, main, small);
        var rebound = new IslandSplitMotion(330, main, main, small);
        assertTrue(peak.small.centerX() > rebound.small.centerX());
        assertTrue(peak.small.height() > small.height());
        assertTrue(rebound.main.left < main.left);
        assertTrue(peak.smallReveal > peak.mainReveal);
        var end = new IslandSplitMotion(IslandSplitMotion.DURATION_MS, main, main, small);
        assertEquals(main.left, end.main.left, .01f);
        assertEquals(main.right, end.main.right, .01f);
        assertEquals(small.left, end.small.left, .01f);
        assertEquals(small.right, end.small.right, .01f);
        assertEquals(1, end.mainReveal, 0f);
        assertEquals(1, end.smallReveal, 0f);
    }

    @Test
    public void smallPositiveGapDecaysMonotonicallyToPinchOff() {
        float h = 106f;
        IslandMetaballMath.PillRect main = new IslandMetaballMath.PillRect(
                420f, 30f, 680f, 30f + h, h * 0.5f, 1.0f);
        IslandMetaballMath.PillRect subNear = new IslandMetaballMath.PillRect(
                680f + 1.0f * DENSITY, 30f, 800f, 30f + h, h * 0.5f, 1.0f);
        IslandMetaballMath.PillRect subMid = new IslandMetaballMath.PillRect(
                680f + 2.5f * DENSITY, 30f, 800f, 30f + h, h * 0.5f, 1.0f);
        IslandMetaballMath.PillRect sub8Px = new IslandMetaballMath.PillRect(
                680f + 8.0f, 30f, 800f, 30f + h, h * 0.5f, 1.0f);

        IslandMetaballMath.FusionState nearState = IslandMetaballMath.compute(
                main, subNear, DENSITY, 0L);
        IslandMetaballMath.FusionState midState = IslandMetaballMath.compute(
                main, subMid, DENSITY, 0L);
        IslandMetaballMath.FusionState gap8State = IslandMetaballMath.compute(
                main, sub8Px, DENSITY, 0L);

        float kMax = Math.min(IslandMetaballMath.MAX_K_DP * DENSITY, h * 0.72f);
        assertTrue(nearState.active);
        assertTrue(midState.active);
        assertTrue(gap8State.active);
        assertTrue(nearState.k > 0f && nearState.k < kMax);
        assertTrue(midState.k > 0f && midState.k < nearState.k);
        assertTrue(gap8State.k > 16.0f);
    }

    @Test
    public void restingGapDisablesFusion() {
        float h = 106f;
        IslandMetaballMath.PillRect main = new IslandMetaballMath.PillRect(
                420f, 30f, 804f, 30f + h, h * 0.5f, 1.0f);
        IslandMetaballMath.PillRect sub = new IslandMetaballMath.PillRect(
                816f, 30f, 922f, 30f + h, h * 0.5f, 1.0f);

        IslandMetaballMath.FusionState state = IslandMetaballMath.compute(main, sub, DENSITY, 0L);
        assertFalse(state.active);
        assertEquals(0f, state.k, 0.001f);
    }

    @Test
    public void idleTimeoutDisablesModerateGapWhileOverlapRemainsActive() {
        float h = 38f * DENSITY;
        IslandMetaballMath.PillRect main = new IslandMetaballMath.PillRect(
                420f, 30f, 680f, 30f + h, h * 0.5f, 1.0f);
        IslandMetaballMath.PillRect moderateGapSub = new IslandMetaballMath.PillRect(
                680f + 2.0f * DENSITY, 30f, 800f, 30f + h, h * 0.5f, 1.0f);
        IslandMetaballMath.PillRect overlappingSub = new IslandMetaballMath.PillRect(
                680f - 4.0f * DENSITY, 30f, 800f, 30f + h, h * 0.5f, 1.0f);

        assertFalse(IslandMetaballMath.compute(main, moderateGapSub, DENSITY, 300L).active);
        assertTrue(IslandMetaballMath.compute(main, overlappingSub, DENSITY, 500L).active);
    }

    @Test
    public void expandedCardHeightDisablesFusion() {
        float compactH = 38f * DENSITY;
        float expandedH = 90f * DENSITY;
        IslandMetaballMath.PillRect main = new IslandMetaballMath.PillRect(
                420f, 30f, 680f, 30f + compactH, compactH * 0.5f, 1.0f);
        IslandMetaballMath.PillRect expanded = new IslandMetaballMath.PillRect(
                670f, 30f, 900f, 30f + expandedH, 40f, 1.0f);

        assertFalse(IslandMetaballMath.compute(main, expanded, DENSITY, 0L).active);
    }

    @Test
    public void verticalMisalignmentDisablesFusion() {
        float h = 38f * DENSITY;
        IslandMetaballMath.PillRect main = new IslandMetaballMath.PillRect(
                420f, 30f, 680f, 30f + h, h * 0.5f, 1.0f);
        IslandMetaballMath.PillRect lower = new IslandMetaballMath.PillRect(
                670f, 30f + h * 0.9f, 800f, 30f + h * 1.9f, h * 0.5f, 1.0f);

        assertFalse(IslandMetaballMath.compute(main, lower, DENSITY, 0L).active);
    }

    @Test
    public void invisibleEmptyOrNanRectsDisableFusion() {
        float h = 38f * DENSITY;
        IslandMetaballMath.PillRect valid = new IslandMetaballMath.PillRect(
                420f, 30f, 680f, 30f + h, h * 0.5f, 1.0f);
        IslandMetaballMath.PillRect invisible = new IslandMetaballMath.PillRect(
                670f, 30f, 790f, 30f + h, h * 0.5f, 0.01f);
        IslandMetaballMath.PillRect empty = new IslandMetaballMath.PillRect(
                670f, 30f, 672f, 30f + h, 1f, 1.0f);
        IslandMetaballMath.PillRect nanRect = new IslandMetaballMath.PillRect(
                Float.NaN, 30f, 790f, 30f + h, h * 0.5f, 1.0f);

        assertFalse(IslandMetaballMath.compute(valid, invisible, DENSITY, 0L).active);
        assertFalse(IslandMetaballMath.compute(valid, empty, DENSITY, 0L).active);
        assertFalse(IslandMetaballMath.compute(valid, nanRect, DENSITY, 0L).active);
    }

    @Test
    public void inputOrderIsSymmetric() {
        float h = 38f * DENSITY;
        IslandMetaballMath.PillRect left = new IslandMetaballMath.PillRect(
                420f, 30f, 680f, 30f + h, h * 0.5f, 0.9f);
        IslandMetaballMath.PillRect right = new IslandMetaballMath.PillRect(
                680f + 2.0f * DENSITY, 30f, 800f, 30f + h, h * 0.5f, 0.8f);

        IslandMetaballMath.FusionState forward = IslandMetaballMath.compute(
                left, right, DENSITY, 50L);
        IslandMetaballMath.FusionState swapped = IslandMetaballMath.compute(
                right, left, DENSITY, 50L);

        assertTrue(forward.active && swapped.active);
        assertEquals(forward.k, swapped.k, 0.001f);
        assertEquals(forward.drawLeft, swapped.drawLeft, 0.001f);
        assertEquals(forward.drawTop, swapped.drawTop, 0.001f);
        assertEquals(forward.drawRight, swapped.drawRight, 0.001f);
        assertEquals(forward.drawBottom, swapped.drawBottom, 0.001f);
        assertEquals(forward.cx1, swapped.cx1, 0.001f);
        assertEquals(forward.cx2, swapped.cx2, 0.001f);
    }

    @Test
    public void directionalSideAppliesElasticRecoilAndOvershootWithoutCollision() {
        var main = new IslandMetaballMath.PillRect(363, 29, 804, 135, 53, 1);
        var small = new IslandMetaballMath.PillRect(816, 29, 922, 135, 53, 1);

        var startRight = new IslandSplitMotion(0, main, main, small, 1f);
        assertEquals(0f, startRight.impactDx, 1e-4f);
        assertEquals(0f, startRight.impactDy, 1e-4f);
        assertEquals(main.left, startRight.main.left, 0.01f);

        var strikeRight = new IslandSplitMotion(120, main, main, small, 1f);
        var strikeLeft = new IslandSplitMotion(120, main, main, small, -1f);
        assertTrue(strikeRight.impactDx < -45f);
        assertTrue(strikeRight.impactDy > 0f);
        assertEquals(-strikeRight.impactDx, strikeLeft.impactDx, 0.05f);
        assertTrue(strikeRight.main.right < main.right - 45f);
        assertTrue(strikeLeft.main.right > main.right + 45f);
        for (int ms = 210; ms <= IslandSplitMotion.DURATION_MS; ms += 10) {
            var rFrame = new IslandSplitMotion(ms, main, main, small, 1f);
            var lFrame = new IslandSplitMotion(ms, main, main, small, -1f);
            assertTrue(rFrame.small.left >= rFrame.main.right);
            assertTrue(lFrame.small.left >= lFrame.main.right);
        }

        var overshootRight = new IslandSplitMotion(360, main, main, small, 1f);
        var overshootLeft = new IslandSplitMotion(360, main, main, small, -1f);
        assertTrue(overshootRight.impactDx > 8f);
        assertTrue(overshootLeft.impactDx < -8f);

        var end = new IslandSplitMotion(IslandSplitMotion.DURATION_MS, main, main, small, 1f);
        assertEquals(main.left, end.main.left, 0.01f);
        assertEquals(main.right, end.main.right, 0.01f);
        assertEquals(small.left, end.small.left, 0.01f);
        assertEquals(small.right, end.small.right, 0.01f);
        assertEquals(0f, end.impactDx, 1e-4f);
    }

    @Test
    public void disablingHorizontalFollowPreservesVerticalImpactAndBubbleTravel() {
        var main = new IslandMetaballMath.PillRect(363, 29, 804, 135, 53, 1);
        var small = new IslandMetaballMath.PillRect(816, 29, 922, 135, 53, 1);
        var impact = new IslandSplitMotion(120, main, main, small, 1f);
        var fixedSide = new IslandSplitMotion(120, main, main, small, 1f, false);
        assertEquals(0f, fixedSide.impactDx, .001f);
        assertEquals(impact.impactDy, fixedSide.impactDy, .001f);
        assertEquals(impact.main.width(), fixedSide.main.width(), .001f);
        assertEquals(impact.main.height(), fixedSide.main.height(), .001f);

        var peak = new IslandSplitMotion(268, main, main, small, 1f, false);
        var settled = new IslandSplitMotion(IslandSplitMotion.DURATION_MS, main, main, small, 1f, false);
        assertTrue(peak.small.centerX() > settled.small.centerX());
        assertTrue(peak.small.height() > settled.small.height());
    }
}
