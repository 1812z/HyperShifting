package dev.island.iosanim.hooks;

/** Recognize arrivals without treating card dismissal or screen restoration as an arrival. */
final class IslandSplitTrigger {
    private static final long PAIR_TIMEOUT_MS = 100;

    private IslandSplitTrigger() {}

    static boolean isVisibleAddition(Object added, Object main, Object small) {
        return added != null && (added == main || added == small);
    }

    static boolean isMain(String event) {
        return isBigArrival(event) || "BigIslandChanged".equals(event);
    }

    static boolean isBigArrival(String event) {
        return "AppExpandedToBigIsland".equals(event) || "InitToBigIsland".equals(event)
                || "MiniWindowToBigIsland".equals(event);
    }

    static boolean isMiniWindowReturn(String event) {
        return "MiniWindowToBigIsland".equals(event) || "MiniWindowToSmallIsland".equals(event);
    }

    static boolean matches(String main, String next, long elapsedMs) {
        if (elapsedMs < 0 || elapsedMs > PAIR_TIMEOUT_MS) return false;
        // ExpandedToBigIsland also emits BigIslandToSmallIsland when closing a card.
        // AppExpanded is a different state, used when returning from a full-screen app.
        if ("BigIslandToSmallIsland".equals(next)) {
            return isBigArrival(main);
        }
        return "BigIslandChanged".equals(main) && isDirectArrival(next);
    }

    static boolean isDirectArrival(String event) {
        return "AppExpandedToSmallIsland".equals(event) || "InitToSmallIsland".equals(event)
                || "MiniWindowToSmallIsland".equals(event);
    }

    static boolean keepsSmallPlayback(String event) {
        return "SmallIslandChanged".equals(event) || isDirectArrival(event)
                || "BigIslandToSmallIsland".equals(event);
    }

    static boolean isRetiring(String event) {
        return "SmallIslandToTempHidden".equals(event) || "SmallIslandToHidden".equals(event)
                || "SmallIslandToDeleted".equals(event);
    }

    static boolean keepCandidate(String event, long elapsedMs) {
        return elapsedMs >= 0 && elapsedMs <= PAIR_TIMEOUT_MS
                && (isRetiring(event) || "SmallIslandChanged".equals(event));
    }
}
