package dev.island.iosanim.hooks;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class IslandTargetSelectionTest {
    @Test
    public void recognizesOnlyTheActiveCompactIslandBesideTheMainIsland() {
        assertTrue(IslandTargetSelection.isSmallIslandTarget(
                816, 29, 922, 135, 816, 29, 922, 135,
                363, 29, 804, 135));
        assertFalse(IslandTargetSelection.isSmallIslandTarget(
                816, 29, 922, 135, 416, 29, 804, 135,
                363, 29, 804, 135));
    }
}
