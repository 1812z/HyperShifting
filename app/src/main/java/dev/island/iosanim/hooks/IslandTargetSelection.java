package dev.island.iosanim.hooks;

/** Detects a launcher target that resolves to the active compact island beside the main one. */
final class IslandTargetSelection {
    private static final float RECT_TOLERANCE_PX = 2f;

    private IslandTargetSelection() {}

    static boolean isSmallIslandTarget(float targetLeft, float targetTop, float targetRight,
            float targetBottom, float expectedLeft, float expectedTop, float expectedRight,
            float expectedBottom, float mainLeft, float mainTop, float mainRight, float mainBottom) {
        float targetWidth = targetRight - targetLeft;
        float targetHeight = targetBottom - targetTop;
        float mainWidth = mainRight - mainLeft;
        float mainHeight = mainBottom - mainTop;
        return close(targetLeft, expectedLeft) && close(targetTop, expectedTop)
                && close(targetRight, expectedRight) && close(targetBottom, expectedBottom)
                && targetWidth > 0 && targetHeight > 0 && mainWidth > mainHeight * 1.5f
                && targetWidth < mainWidth * .65f && targetHeight < mainHeight * 1.35f
                && targetLeft >= mainRight && targetLeft - mainRight < mainHeight * .5f
                && Math.abs((targetTop + targetBottom - mainTop - mainBottom) * .5f)
                        < mainHeight * .25f;
    }

    private static boolean close(float actual, float expected) {
        return Math.abs(actual - expected) <= RECT_TOLERANCE_PX;
    }
}
