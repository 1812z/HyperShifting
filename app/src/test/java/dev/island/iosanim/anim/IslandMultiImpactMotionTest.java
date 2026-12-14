package dev.island.iosanim.anim;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import dev.island.iosanim.anim.IslandMetaballMath.PillRect;
import org.junit.Test;

public class IslandMultiImpactMotionTest {

    private static final PillRect RESTING = new PillRect(366f, 27f, 854f, 137f, 55f, 1f);

    @Test
    public void startsAtRestingBoundsWithZeroOffset() {
        IslandMultiImpactMotion start = new IslandMultiImpactMotion(0f, RESTING, 1f, 240f, false);
        assertEquals(RESTING.left, start.rect.left, 0.01f);
        assertEquals(RESTING.right, start.rect.right, 0.01f);
        assertEquals(RESTING.height(), start.rect.height(), 0.01f);
        assertEquals(0f, start.offsetX, 1e-4f);
        assertEquals(0f, start.contentBlur, 1e-4f);
        assertEquals(1f, start.contentScale, 1e-4f);
    }

    @Test
    public void diagonalSwipeKnocksPillOppositeToEntryWithVerticalSwell() {
        IslandMultiImpactMotion fromRight = new IslandMultiImpactMotion(
                160f, RESTING, 1f, 240f, false);
        IslandMultiImpactMotion fromLeft = new IslandMultiImpactMotion(
                160f, RESTING, -1f, 240f, false);

        assertTrue(fromRight.rect.centerX() < RESTING.centerX() - 40f);
        assertTrue(fromRight.offsetX < -30f);
        assertTrue(fromLeft.rect.centerX() > RESTING.centerX() + 40f);
        assertEquals(RESTING.centerX() - fromRight.rect.centerX(),
                fromLeft.rect.centerX() - RESTING.centerX(), 0.1f);
        assertTrue(fromRight.rect.height() >= 1.15f * RESTING.height());
        assertTrue(fromRight.contentScale < 1f && fromRight.contentBlur > 0f);
    }

    @Test
    public void straightSwipePinchesSymmetricallyAndSwells() {
        IslandMultiImpactMotion straight = new IslandMultiImpactMotion(
                160f, RESTING, 0f, 240f, false);
        assertEquals(RESTING.centerX(), straight.rect.centerX(), 0.05f);
        assertEquals(0f, straight.offsetX, 1e-4f);
        assertTrue(straight.rect.width() <= 0.84f * RESTING.width());
        assertTrue(straight.rect.height() >= 1.15f * RESTING.height());
    }

    @Test
    public void activeSmallIslandAllowsLeftBounceButBlocksRightwardCollision() {
        IslandMultiImpactMotion rightSwipeWithSmall = new IslandMultiImpactMotion(
                160f, RESTING, 1f, 240f, true);
        assertTrue(rightSwipeWithSmall.rect.centerX() < RESTING.centerX() - 40f);
        assertTrue(rightSwipeWithSmall.rect.height() >= 1.15f * RESTING.height());

        IslandMultiImpactMotion leftSwipeWithSmall = new IslandMultiImpactMotion(
                160f, RESTING, -1f, 240f, true);
        assertTrue(leftSwipeWithSmall.rect.centerX() <= RESTING.centerX() + 0.05f);
        assertTrue(leftSwipeWithSmall.rect.right <= RESTING.right + 0.05f);
        assertTrue(leftSwipeWithSmall.rect.height() > RESTING.height());
    }

    @Test
    public void overtimeAndReturnSettleSmoothlyBackToResting() {
        IslandMultiImpactMotion peak = new IslandMultiImpactMotion(160f, RESTING, 1f, 240f, false);
        IslandMultiImpactMotion halfReturn = IslandMultiImpactMotion.interpolateToRest(
                IslandMultiImpactMotion.RETURN_MS * 0.5f, peak, RESTING, peak.offsetX, peak.offsetY);
        assertEquals(0.5f * (peak.rect.centerX() + RESTING.centerX()), halfReturn.rect.centerX(), 1f);

        IslandMultiImpactMotion settled = new IslandMultiImpactMotion(
                240f + IslandMultiImpactMotion.RETURN_MS, RESTING, 1f, 240f, false);
        assertEquals(RESTING.left, settled.rect.left, 0.05f);
        assertEquals(RESTING.right, settled.rect.right, 0.05f);
        assertEquals(RESTING.height(), settled.rect.height(), 0.05f);
        assertEquals(0f, settled.offsetX, 1e-4f);
        assertEquals(0f, settled.contentBlur, 1e-4f);
        assertEquals(1f, settled.contentScale, 1e-4f);
    }
}
