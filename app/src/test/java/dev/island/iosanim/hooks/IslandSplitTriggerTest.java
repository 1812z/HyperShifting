package dev.island.iosanim.hooks;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class IslandSplitTriggerTest {
    @Test
    public void queuedNotificationDoesNotResplitTheVisiblePair() {
        Object main = new Object();
        Object small = new Object();
        Object added = new Object();
        assertFalse(IslandSplitTrigger.isVisibleAddition(added, main, small));
        assertTrue(IslandSplitTrigger.isVisibleAddition(added, added, small));
        assertTrue(IslandSplitTrigger.isVisibleAddition(added, main, added));
        assertFalse(IslandSplitTrigger.isVisibleAddition(null, main, small));
    }

    @Test
    public void closingCardAlsoDemotesAnIslandButMustStayNative() {
        assertFalse(IslandSplitTrigger.isMain("ExpandedToBigIsland"));
        assertFalse(IslandSplitTrigger.matches("ExpandedToBigIsland", "BigIslandToSmallIsland", 17));
        assertFalse(IslandSplitTrigger.matches("SmallIslandToBigIsland", "HiddenToSmallIsland", 2));
        assertFalse(IslandSplitTrigger.matches("TempHiddenToBigIsland", "TempHiddenToSmallIsland", 1));
        assertFalse(IslandSplitTrigger.matches("BigIslandChanged", "SmallIslandChanged", 1));
    }

    @Test
    public void onlyNewActivityPairsCanSplit() {
        assertTrue(IslandSplitTrigger.matches("AppExpandedToBigIsland", "BigIslandToSmallIsland", 16));
        assertTrue(IslandSplitTrigger.matches("InitToBigIsland", "BigIslandToSmallIsland", 11));
        assertTrue(IslandSplitTrigger.matches("BigIslandChanged", "InitToSmallIsland", 1));
        assertTrue(IslandSplitTrigger.matches("BigIslandChanged", "AppExpandedToSmallIsland", 2));
        assertFalse(IslandSplitTrigger.matches("AppExpandedToBigIsland", "BigIslandToSmallIsland", 200));
        assertFalse(IslandSplitTrigger.matches("BigIslandChanged", "BigIslandToSmallIsland", 0));
    }

    @Test
    public void timerCanStayMainWhileMusicArrivesWithoutAMainTransition() {
        assertTrue(IslandSplitTrigger.isDirectArrival("AppExpandedToSmallIsland"));
        assertTrue(IslandSplitTrigger.isDirectArrival("InitToSmallIsland"));
        assertFalse(IslandSplitTrigger.isDirectArrival("TempHiddenToSmallIsland"));
        assertFalse(IslandSplitTrigger.isDirectArrival("HiddenToSmallIsland"));
        assertFalse(IslandSplitTrigger.isDirectArrival("ExpandedToSmallIsland"));
    }

    @Test
    public void thirdActivityCanDisplaceTheOldBubbleBeforeDemotion() {
        assertTrue(IslandSplitTrigger.keepCandidate("SmallIslandToTempHidden", 4));
        assertTrue(IslandSplitTrigger.keepCandidate("SmallIslandToHidden", 7));
        assertTrue(IslandSplitTrigger.matches("AppExpandedToBigIsland", "BigIslandToSmallIsland", 11));
        assertFalse(IslandSplitTrigger.keepCandidate("SmallIslandToExpanded", 4));
        assertFalse(IslandSplitTrigger.keepCandidate("SmallIslandToHidden", 101));
    }

    @Test
    public void repeatedArrivalsKeepTheRevealButReopeningReleasesIt() {
        assertTrue(IslandSplitTrigger.keepsSmallPlayback("AppExpandedToSmallIsland"));
        assertTrue(IslandSplitTrigger.keepsSmallPlayback("InitToSmallIsland"));
        assertTrue(IslandSplitTrigger.keepsSmallPlayback("BigIslandToSmallIsland"));
        assertTrue(IslandSplitTrigger.keepsSmallPlayback("SmallIslandChanged"));
        assertFalse(IslandSplitTrigger.keepsSmallPlayback("SmallIslandToAppExpanded"));
        assertFalse(IslandSplitTrigger.keepsSmallPlayback("SmallIslandToExpanded"));
        assertFalse(IslandSplitTrigger.keepsSmallPlayback("SmallIslandToHidden"));
    }

    @Test
    public void miniWindowCanArriveDirectlyOrDemoteThePreviousBigIsland() {
        assertTrue(IslandSplitTrigger.isMiniWindowReturn("MiniWindowToBigIsland"));
        assertTrue(IslandSplitTrigger.isMiniWindowReturn("MiniWindowToSmallIsland"));
        assertFalse(IslandSplitTrigger.isMiniWindowReturn("MiniWindowToHidden"));
        assertTrue(IslandSplitTrigger.matches("MiniWindowToBigIsland", "BigIslandToSmallIsland", 16));
        assertTrue(IslandSplitTrigger.matches("BigIslandChanged", "MiniWindowToSmallIsland", 16));
        assertFalse(IslandSplitTrigger.matches("MiniWindowToBigIsland", "BigIslandToSmallIsland", 200));
        assertFalse(IslandSplitTrigger.isDirectArrival("MiniWindowToHidden"));
    }
}
