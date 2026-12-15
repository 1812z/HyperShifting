package dev.island.iosanim.anim;

/** Pure-Java smooth-min metaball geometry solver for two compact island pills. */
public final class IslandMetaballMath {

    public static final float MAX_COMPACT_HEIGHT_DP = 58.0f;
    public static final float ALWAYS_FUSE_GAP_DP = 1.2f;
    public static final float PINCH_GAP_DP = 3.55f;
    public static final float MAX_K_DP = 10.0f;
    public static final long IDLE_FADE_START_MS = 160L;
    public static final long IDLE_FADE_END_MS = 250L;

    public static final class PillRect {
        public final float left;
        public final float top;
        public final float right;
        public final float bottom;
        public final float cornerRadius;
        public final float alpha;

        public PillRect(float left, float top, float right, float bottom,
                float cornerRadius, float alpha) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.cornerRadius = cornerRadius;
            this.alpha = alpha;
        }

        public float width() {
            return right - left;
        }

        public float height() {
            return bottom - top;
        }

        public float centerX() {
            return (left + right) * 0.5f;
        }

        public float centerY() {
            return (top + bottom) * 0.5f;
        }
    }

    public static final class FusionState {
        public static final FusionState INACTIVE = new FusionState(
                false, 0f, 0f, 0f, 0f, 0f, 0f,
                0f, 0f, 0f, 0f, 0f, 0f,
                0f, 0f, 0f, 0f, 0f);

        public final boolean active;
        public final float cx1, cy1, halfW1, halfH1, r1, alpha1;
        public final float cx2, cy2, halfW2, halfH2, r2, alpha2;
        public final float k;
        public final float drawLeft, drawTop, drawRight, drawBottom;

        private FusionState(boolean active,
                float cx1, float cy1, float halfW1, float halfH1, float r1, float alpha1,
                float cx2, float cy2, float halfW2, float halfH2, float r2, float alpha2,
                float k, float drawLeft, float drawTop, float drawRight, float drawBottom) {
            this.active = active;
            this.cx1 = cx1;
            this.cy1 = cy1;
            this.halfW1 = halfW1;
            this.halfH1 = halfH1;
            this.r1 = r1;
            this.alpha1 = alpha1;
            this.cx2 = cx2;
            this.cy2 = cy2;
            this.halfW2 = halfW2;
            this.halfH2 = halfH2;
            this.r2 = r2;
            this.alpha2 = alpha2;
            this.k = k;
            this.drawLeft = drawLeft;
            this.drawTop = drawTop;
            this.drawRight = drawRight;
            this.drawBottom = drawBottom;
        }
    }

    /** A split can form a neck once. Recoil may bring the pills close again after it pinches off. */
    public static final class SplitBridge {
        private boolean joined;
        private boolean detached;

        public FusionState sample(PillRect main, PillRect small, float density) {
            if (detached) return FusionState.INACTIVE;

            FusionState state = compute(main, small, density, 0);
            if (state.active && hasNeck(state)) {
                joined = true;
                return state;
            }
            // A late first frame can already show the detached bubble.
            detached = joined || state.active
                    || (small.alpha >= 0.02f && small.left >= main.right);
            return FusionState.INACTIVE;
        }

        private static boolean hasNeck(FusionState state) {
            // Each rounded pill is an inset rectangle expanded by its corner radius.
            float radii = state.r1 + state.r2;
            float dx = Math.max(0, Math.abs(state.cx1 - state.cx2) - state.halfW1 - state.halfW2 + radii);
            float dy = Math.max(0, Math.abs(state.cy1 - state.cy2) - state.halfH1 - state.halfH2 + radii);
            // At the closest midpoint the shader subtracts k/4 from half the outline gap.
            return Math.hypot(dx, dy) - radii < state.k * 0.5f;
        }
    }

    private IslandMetaballMath() {
    }

    public static FusionState compute(PillRect a, PillRect b, float density, long idleMs) {
        if (!isValidCompact(a, density) || !isValidCompact(b, density)) {
            return FusionState.INACTIVE;
        }
        float maxH = Math.max(a.height(), b.height());
        if (Math.abs(a.centerY() - b.centerY()) > maxH * 0.75f) {
            return FusionState.INACTIVE;
        }
        PillRect leftPill = a.centerX() <= b.centerX() ? a : b;
        PillRect rightPill = a.centerX() <= b.centerX() ? b : a;

        float gap = rightPill.left - leftPill.right;
        float pinchGapPx = PINCH_GAP_DP * density;
        float alwaysGapPx = ALWAYS_FUSE_GAP_DP * density;
        if (gap >= pinchGapPx) {
            return FusionState.INACTIVE;
        }

        float idleWeight;
        if (gap <= alwaysGapPx) {
            idleWeight = 1.0f;
        } else if (idleMs >= IDLE_FADE_END_MS) {
            return FusionState.INACTIVE;
        } else if (idleMs <= IDLE_FADE_START_MS) {
            idleWeight = 1.0f;
        } else {
            idleWeight = 1.0f - (float) (idleMs - IDLE_FADE_START_MS)
                    / (float) (IDLE_FADE_END_MS - IDLE_FADE_START_MS);
        }

        float kMax = Math.min(MAX_K_DP * density, Math.min(a.height(), b.height()) * 0.72f);
        float gapWeight;
        if (gap <= 0f) {
            gapWeight = 1.0f;
        } else {
            float t = clamp(1.0f - (gap / pinchGapPx), 0.0f, 1.0f);
            gapWeight = t * (2.0f - t);
        }
        float k = kMax * gapWeight * idleWeight;
        if (k < 0.5f && gap > 0f) {
            return FusionState.INACTIVE;
        }

        float halfW1 = leftPill.width() * 0.5f;
        float halfH1 = leftPill.height() * 0.5f;
        float halfW2 = rightPill.width() * 0.5f;
        float halfH2 = rightPill.height() * 0.5f;
        float r1 = clamp(leftPill.cornerRadius, 0f, Math.min(halfW1, halfH1));
        float r2 = clamp(rightPill.cornerRadius, 0f, Math.min(halfW2, halfH2));
        float alpha1 = clamp(leftPill.alpha, 0f, 1f);
        float alpha2 = clamp(rightPill.alpha, 0f, 1f);

        float pad = (float) Math.ceil(k * 0.5f + 4.0f);
        float drawLeft = Math.min(leftPill.left, rightPill.left) - pad;
        float drawTop = Math.min(leftPill.top, rightPill.top) - pad;
        float drawRight = Math.max(leftPill.right, rightPill.right) + pad;
        float drawBottom = Math.max(leftPill.bottom, rightPill.bottom) + pad;

        return new FusionState(
                true,
                leftPill.centerX(), leftPill.centerY(), halfW1, halfH1, r1, alpha1,
                rightPill.centerX(), rightPill.centerY(), halfW2, halfH2, r2, alpha2,
                k, drawLeft, drawTop, drawRight, drawBottom);
    }

    private static boolean isValidCompact(PillRect rect, float density) {
        if (rect == null || !(density > 0f) || !Float.isFinite(density)) {
            return false;
        }
        if (!Float.isFinite(rect.left) || !Float.isFinite(rect.top)
                || !Float.isFinite(rect.right) || !Float.isFinite(rect.bottom)
                || !Float.isFinite(rect.cornerRadius) || !Float.isFinite(rect.alpha)) {
            return false;
        }
        float w = rect.width();
        float h = rect.height();
        return w >= 4f && h >= 4f && h <= MAX_COMPACT_HEIGHT_DP * density && rect.alpha >= 0.02f;
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
