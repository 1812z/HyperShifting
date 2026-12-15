package dev.island.iosanim.anim;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import dev.island.iosanim.anim.IslandMetaballMath.PillRect;
import org.junit.Test;

public class IslandSingleAppearMotionTest {

    private static final PillRect BIG = new PillRect(366f, 27f, 854f, 137f, 55f, 1f);
    private static final PillRect HOLE = new PillRect(573f, 45f, 647f, 119f, 37f, 1f);

    @Test
    public void startsAtPunchHoleSeedWithHiddenContent() {
        IslandSingleAppearMotion start = new IslandSingleAppearMotion(0f, BIG, HOLE, 1f);
        assertEquals(HOLE.width(), start.rect.width(), 0.05f);
        assertEquals(HOLE.height(), start.rect.height(), 0.05f);
        assertEquals(HOLE.centerX(), start.rect.centerX(), 0.05f);
        assertEquals(HOLE.centerY(), start.rect.centerY(), 0.05f);
        assertEquals(1f, start.rect.alpha, 1e-4f);
        assertEquals(0f, start.contentAlpha, 1e-4f);
        assertEquals(1f, start.contentBlur, 1e-4f);
        assertEquals(0f, start.areaLeftOffset, 1e-4f);
        assertEquals(0f, start.areaRightOffset, 1e-4f);
    }

    @Test
    public void growsMidFlightAndPeaksVerticalSwellBeforeReveal() {
        IslandSingleAppearMotion midFlight = new IslandSingleAppearMotion(160f, BIG, HOLE, 1f);
        assertEquals(0.555f * BIG.width(), midFlight.rect.width(), 1f);
        assertEquals(0f, midFlight.contentAlpha, 1e-4f);

        IslandSingleAppearMotion peak = new IslandSingleAppearMotion(360f, BIG, HOLE, 0f);
        assertEquals(1.20f * BIG.height(), peak.rect.height(), 0.5f);
        assertEquals(0f, peak.contentAlpha, 1e-4f);
        assertEquals(BIG.centerX(), peak.rect.centerX(), 0.05f);
    }

    @Test
    public void shortFlightOverlapScalesSeedGrowthSoCapsuleLeadsCardEntry() {
        float shortOverlapMs = 150f;
        int totalMs = IslandSingleAppearMotion.durationMsForOverlap(shortOverlapMs);
        assertEquals(670, totalMs);

        IslandSingleAppearMotion atEntry = new IslandSingleAppearMotion(
                100f, BIG, HOLE, 1f, shortOverlapMs);
        assertTrue(atEntry.rect.width() > 0.50f * BIG.width());
        assertEquals(0f, atEntry.contentAlpha, 1e-4f);

        IslandSingleAppearMotion settled = new IslandSingleAppearMotion(
                totalMs, BIG, HOLE, 1f, shortOverlapMs);
        assertEquals(BIG.left, settled.rect.left, 0.05f);
        assertEquals(BIG.right, settled.rect.right, 0.05f);
        assertEquals(1f, settled.contentAlpha, 1e-4f);
        assertEquals(0f, settled.contentBlur, 1e-4f);
    }

    @Test
    public void desktopOverlapStaysInWallTimeAtEveryIslandRate() {
        float overlap = 297f;
        var atHandoff = new IslandSingleAppearMotion(overlap, BIG, HOLE, .8f, overlap);
        for (float scale : new float[]{.5f, 1f, 2f}) {
            var frame = new IslandSingleAppearMotion(overlap, BIG, HOLE, .8f, overlap, scale);
            assertEquals(atHandoff.rect.width(), frame.rect.width(), .001f);
            assertEquals(atHandoff.rect.centerX(), frame.rect.centerX(), .001f);

            var showing = new IslandSingleAppearMotion(overlap + 250 * scale, BIG, HOLE,
                    .8f, overlap, scale);
            assertTrue(showing.contentAlpha > 0f);
            int end = IslandSingleAppearMotion.durationMsForOverlap(overlap, scale);
            assertEquals(Math.round(overlap + 520 * scale), end);
            var settled = new IslandSingleAppearMotion(end, BIG, HOLE, .8f, overlap, scale);
            assertEquals(0f, settled.contentBlur, .001f);
            assertEquals(BIG.width(), settled.rect.width(), .001f);
        }
    }

    @Test
    public void directionalMomentumSlingsOppositeToEntrySideAndOvershootsSubtly() {
        IslandSingleAppearMotion fromRight = new IslandSingleAppearMotion(360f, BIG, HOLE, 1f);
        IslandSingleAppearMotion fromLeft = new IslandSingleAppearMotion(360f, BIG, HOLE, -1f);
        assertTrue(fromRight.rect.centerX() < BIG.centerX() - 50f);
        assertTrue(fromLeft.rect.centerX() > BIG.centerX() + 50f);
        assertEquals(BIG.centerX() - fromRight.rect.centerX(),
                fromLeft.rect.centerX() - BIG.centerX(), 0.1f);

        IslandSingleAppearMotion overshoot = new IslandSingleAppearMotion(640f, BIG, HOLE, 1f);
        assertEquals(BIG.height(), overshoot.rect.height(), 0.1f);
        assertEquals(1.032f * BIG.width(), overshoot.rect.width(), 0.5f);
        assertTrue(overshoot.rect.centerX() > BIG.centerX());
    }

    @Test
    public void blurClearsCleanlyWellBeforeRestingHandoff() {
        float prevAlpha = 0f;
        float prevBlur = 1f;
        for (int ms = 420; ms <= IslandSingleAppearMotion.DURATION_MS; ms += 20) {
            IslandSingleAppearMotion sample = new IslandSingleAppearMotion(ms, BIG, HOLE, 1f);
            assertTrue(sample.contentAlpha >= prevAlpha);
            assertTrue(sample.contentBlur <= prevBlur);
            prevAlpha = sample.contentAlpha;
            prevBlur = sample.contentBlur;
        }
        IslandSingleAppearMotion clear = new IslandSingleAppearMotion(620f, BIG, HOLE, 1f);
        assertEquals(1f, clear.contentAlpha, 1e-4f);
        assertEquals(0f, clear.contentBlur, 1e-4f);
        assertEquals(1f, clear.contentScale, 1e-4f);

        IslandSingleAppearMotion settled = new IslandSingleAppearMotion(
                IslandSingleAppearMotion.DURATION_MS, BIG, HOLE, 1f);
        assertEquals(BIG.left, settled.rect.left, 0.05f);
        assertEquals(BIG.top, settled.rect.top, 0.05f);
        assertEquals(BIG.right, settled.rect.right, 0.05f);
        assertEquals(BIG.bottom, settled.rect.bottom, 0.05f);
        assertEquals(1f, settled.contentAlpha, 1e-4f);
        assertEquals(0f, settled.contentBlur, 1e-4f);
        assertEquals(1f, settled.contentScale, 1e-4f);
        assertEquals(0f, settled.areaLeftOffset, 1e-4f);
        assertEquals(0f, settled.areaRightOffset, 1e-4f);
    }

    @Test
    public void fallsBackSafelyWhenCutoutUnavailable() {
        IslandSingleAppearMotion noHole = new IslandSingleAppearMotion(0f, BIG, null, 0f);
        assertEquals(BIG.centerX(), noHole.rect.centerX(), 0.05f);
        assertEquals(BIG.centerY(), noHole.rect.centerY(), 0.05f);
        assertTrue(noHole.rect.width() > 0f && noHole.rect.height() > 0f);

        IslandSingleAppearMotion end = new IslandSingleAppearMotion(
                IslandSingleAppearMotion.DURATION_MS, BIG, null, 0f);
        assertEquals(BIG.left, end.rect.left, 0.05f);
        assertEquals(BIG.right, end.rect.right, 0.05f);
    }
}
