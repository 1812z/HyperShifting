package dev.island.iosanim.hooks;

/** Recognize arrivals without treating card dismissal or screen restoration as an arrival. */
final class IslandSplitTrigger {
    private static final long PAIR_TIMEOUT_MS = 100;

    private IslandSplitTrigger() {}

    static boolean isAddedActivity(String state, boolean rebuilding) {
        // A lower-priority third entry goes straight to Hidden. The two visible views still split.
        return !rebuilding && ("BigIsland".equals(state) || "SmallIsland".equals(state)
                || "Hidden".equals(state));
    }

    static boolean isMain(String event) {
        return "AppExpandedToBigIsland".equals(event) || "InitToBigIsland".equals(event)
                || "BigIslandChanged".equals(event);
    }

    static boolean matches(String main, String next, long elapsedMs) {
        if (elapsedMs < 0 || elapsedMs > PAIR_TIMEOUT_MS) return false;
        // ExpandedToBigIsland also emits BigIslandToSmallIsland when closing a card.
        // AppExpanded is a different state, used when returning from a full-screen app.
        if ("BigIslandToSmallIsland".equals(next)) {
            return "AppExpandedToBigIsland".equals(main) || "InitToBigIsland".equals(main);
        }
        return "BigIslandChanged".equals(main) && isDirectArrival(next);
    }

    static boolean isDirectArrival(String event) {
        return "AppExpandedToSmallIsland".equals(event) || "InitToSmallIsland".equals(event);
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
