package dev.island.iosanim.anim;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import dev.island.iosanim.anim.IslandMetaballMath.PillRect;
import org.junit.Test;

public class IslandMultiImpactMotionTest {

    private static final PillRect RESTING = new PillRect(366f, 27f, 854f, 137f, 55f, 1f);
    private static final PillRect SMALL_RESTING = new PillRect(866f, 27f, 976f, 137f, 55f, 1f);

    @Test
    public void startsAtRestingBoundsWithZeroOffset() {
        IslandMultiImpactMotion start = new IslandMultiImpactMotion(0f, RESTING, 1f, 240f, false);
        assertEquals(RESTING.left, start.rect.left, 0.01f);
        assertEquals(RESTING.right, start.rect.right, 0.01f);
        assertEquals(RESTING.height(), start.rect.height(), 0.01f);
        assertEquals(0f, start.dx, 1e-4f);
        assertEquals(0f, start.offsetX, 1e-4f);
        assertEquals(0f, start.contentBlur, 1e-4f);
        assertEquals(1f, start.contentScale, 1e-4f);
    }

    @Test
    public void diagonalSwipeMatchesSingleAppearSwellAndStrongKnockOff() {
        IslandMultiImpactMotion fromRight = new IslandMultiImpactMotion(
                180f, RESTING, 1f, 240f, false);
        IslandMultiImpactMotion fromLeft = new IslandMultiImpactMotion(
                180f, RESTING, -1f, 240f, false);
        IslandMultiImpactMotion partialRight = new IslandMultiImpactMotion(
                180f, RESTING, 0.42f, 240f, false);

        assertTrue(fromRight.rect.centerX() < RESTING.centerX() - 95f);
        assertTrue(fromRight.offsetX < -80f);
        assertTrue(fromLeft.rect.centerX() > RESTING.centerX() + 95f);
        assertEquals(RESTING.centerX() - fromRight.rect.centerX(),
                fromLeft.rect.centerX() - RESTING.centerX(), 0.1f);
        // Sublinear side curve keeps middle-column swipes punchy instead of tiny linear scaled offsets.
        assertTrue(partialRight.rect.centerX() < RESTING.centerX() - 55f);
        assertTrue(fromRight.rect.height() >= 1.19f * RESTING.height());
        assertTrue(fromRight.contentScale < 1f && fromRight.contentBlur > 0f);
    }

    @Test
    public void straightSwipePinchesDeeplyThenSnapsOpenWithSwell() {
        IslandMultiImpactMotion pinch = new IslandMultiImpactMotion(
                100f, RESTING, 0f, 240f, false);
        assertEquals(RESTING.centerX(), pinch.rect.centerX(), 0.05f);
        assertEquals(0f, pinch.offsetX, 1e-4f);
        assertTrue(pinch.rect.width() <= 0.85f * RESTING.width());
        assertTrue(pinch.rect.height() >= 1.11f * RESTING.height());

        IslandMultiImpactMotion snapOpen = new IslandMultiImpactMotion(
                200f, RESTING, 0f, 240f, false);
        assertTrue(snapOpen.rect.width() >= 1.03f * RESTING.width());
        assertTrue(snapOpen.rect.height() >= 1.18f * RESTING.height());
    }

    @Test
    public void coupledSmallIslandMovesWithBothSidesWhileFallbackGuardBlocksRightwardCollision() {
        IslandMultiImpactMotion coupledLeftSwipe = new IslandMultiImpactMotion(
                180f, RESTING, -0.68f, 240f, false);
        PillRect smallRight = coupledLeftSwipe.coupledSmallRect(SMALL_RESTING, 12f);
        assertTrue(coupledLeftSwipe.rect.centerX() > RESTING.centerX() + 75f);
        assertTrue(smallRight.centerX() > SMALL_RESTING.centerX() + 75f);
        assertTrue(smallRight.left >= coupledLeftSwipe.rect.right + 12f - 0.1f);
        assertTrue(smallRight.height() > SMALL_RESTING.height());

        IslandMultiImpactMotion uncoupledFallback = new IslandMultiImpactMotion(
                180f, RESTING, -1f, 240f, true);
        assertTrue(uncoupledFallback.rect.centerX() <= RESTING.centerX() + 0.05f);
        assertTrue(uncoupledFallback.rect.right <= RESTING.right + 0.05f);
    }

    @Test
    public void followThroughAndOvertimeReboundOvershootThenSettleToResting() {
        assertEquals(1f, IslandMultiImpactMotion.followThroughFactor(0f), 1e-4f);
        assertTrue(IslandMultiImpactMotion.followThroughFactor(42f) > 0.85f
                && IslandMultiImpactMotion.followThroughFactor(42f) <= 1f);
        assertTrue(IslandMultiImpactMotion.followThroughFactor(252f) < -0.15f);
        assertEquals(0f, IslandMultiImpactMotion.followThroughFactor(
                IslandMultiImpactMotion.FOLLOW_DURATION_MS), 1e-4f);

        IslandMultiImpactMotion peak = new IslandMultiImpactMotion(180f, RESTING, 1f, 240f, false);
        IslandMultiImpactMotion halfReturn = IslandMultiImpactMotion.interpolateToRest(
                IslandMultiImpactMotion.RETURN_MS * 0.5f, peak, RESTING, peak.offsetX, peak.offsetY);
        assertEquals(0.5f * (peak.rect.centerX() + RESTING.centerX()), halfReturn.rect.centerX(), 1f);

        IslandMultiImpactMotion overtimeOvershoot = new IslandMultiImpactMotion(
                240f + IslandMultiImpactMotion.OVERTIME_SETTLE_MS * 0.55f,
                RESTING, 1f, 240f, false);
        assertTrue(overtimeOvershoot.dx > 0f);

        IslandMultiImpactMotion settled = new IslandMultiImpactMotion(
                240f + IslandMultiImpactMotion.OVERTIME_SETTLE_MS, RESTING, 1f, 240f, false);
        assertEquals(RESTING.left, settled.rect.left, 0.05f);
        assertEquals(RESTING.right, settled.rect.right, 0.05f);
        assertEquals(RESTING.height(), settled.rect.height(), 0.05f);
        assertEquals(0f, settled.offsetX, 1e-4f);
        assertEquals(0f, settled.contentBlur, 1e-4f);
        assertEquals(1f, settled.contentScale, 1e-4f);
    }
}
