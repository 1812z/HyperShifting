package dev.island.iosanim.anim;

import dev.island.iosanim.anim.IslandMetaballMath.PillRect;

/**
 * Existing-island anticipation pinch, directional knock-off offset, and vertical Q-swell while
 * an incoming app card flies into an active island prior to metaball split.
 */
public final class IslandMultiImpactMotion {

    public static final float DEFAULT_OVERLAP_MS = 240f;
    public static final float RETURN_MS = 180f;
    public static final float OVERTIME_SETTLE_MS = 260f;
    public static final float FOLLOW_DURATION_MS = 420f;

    // Peaks at 1.200x H0 at strike without lingering tall during recoil.
    private static final Curve H_SCALE = Curve.of(
            1.000f, 1.006f, 1.022f, 1.048f, 1.084f, 1.124f,
            1.158f, 1.182f, 1.196f, 1.200f, 1.196f, 1.190f, 1.184f);

    // Strictly monotonic strike knock-off so neither edge reverses/twitches before split.
    private static final Curve DX_SCALE = Curve.of(
            0.000f, -0.004f, -0.014f, -0.034f, -0.066f, -0.106f,
            -0.148f, -0.184f, -0.205f, -0.213f, -0.215f, -0.215f, -0.215f);

    private static final Curve DY_SCALE = Curve.of(
            0.000f, 0.004f, 0.010f, 0.018f, 0.028f, 0.038f,
            0.044f, 0.044f, 0.040f, 0.034f, 0.028f, 0.022f, 0.016f);

    // Straight center swipe pinches tightly then snaps open with +4.5% Q-overshoot.
    private static final Curve W_STRAIGHT = Curve.of(
            1.000f, 0.985f, 0.955f, 0.910f, 0.865f, 0.840f,
            0.855f, 0.900f, 0.960f, 1.015f, 1.045f, 1.040f, 1.020f);

    // Subtle volume breathing so both pill edges glide cleanly in the knock direction without twitching.
    private static final Curve W_DIAGONAL = Curve.of(
            1.000f, 0.996f, 0.990f, 0.985f, 0.985f, 0.990f,
            0.998f, 1.005f, 1.008f, 1.008f, 1.006f, 1.003f, 1.000f);

    // Smooth single-spring rebound from peak knock into -16.5% opposite Q-bounce overshoot.
    private static final Curve RECOIL_FOLLOW = Curve.of(
            1.000f, 0.920f, 0.700f, 0.380f, 0.050f, -0.130f,
            -0.165f, -0.115f, -0.050f, -0.015f, 0.000f);

    // Damped Q-rebound when no split follows (e.g., 3rd app hits Hidden or interrupted close).
    private static final Curve OVERTIME_REBOUND = Curve.of(
            1.000f, 1.050f, 0.800f, 0.360f, -0.060f, -0.200f,
            -0.140f, -0.055f, -0.012f, 0.000f);

    public final PillRect rect;
    public final float dx;
    public final float dy;
    public final float offsetX;
    public final float offsetY;
    public final float contentScale;
    public final float contentBlur;
    public final float areaOffset;
    private final float wRatio;
    private final float hRatio;
    private final float impulse;

    public IslandMultiImpactMotion(float ms, PillRect resting, float side, float overlapMs,
            boolean blockRightCollision) {
        float activeOverlap = clampOverlap(overlapMs);
        float p = Math.max(0f, Math.min(1f, ms / activeOverlap));

        float w0 = Math.max(1f, resting.width());
        float h0 = Math.max(1f, resting.height());
        float clampedSide = Float.isFinite(side) ? Math.max(-1f, Math.min(1f, side)) : 0f;
        float shapedSide = clampedSide == 0f ? 0f
                : Math.copySign((float) Math.pow(Math.abs(clampedSide), 0.65f), clampedSide);
        float mag = Math.min(1f, Math.abs(shapedSide));
        float wFactor = mix(W_STRAIGHT.at(p), W_DIAGONAL.at(p), mag);
        float hFactor = H_SCALE.at(p);

        float strikeDx = shapedSide * DX_SCALE.at(p) * w0;
        float strikeDy = h0 * DY_SCALE.at(p);

        float w = w0 * wFactor;
        float h = h0 * hFactor;
        float rebound = 1f;
        if (ms > activeOverlap) {
            float ot = Math.max(0f, Math.min(1f, (ms - activeOverlap) / OVERTIME_SETTLE_MS));
            rebound = OVERTIME_REBOUND.at(ot);
            w = w0 + (w - w0) * rebound;
            h = h0 + (h - h0) * rebound;
            strikeDx *= rebound;
            strikeDy *= rebound;
        }
        if (blockRightCollision) {
            strikeDx = Math.min(strikeDx, Math.min(0f, (w0 - w) * 0.5f));
        }

        float cx = resting.centerX() + strikeDx;
        float cy = resting.centerY() + strikeDy;
        rect = new PillRect(cx - w * 0.5f, cy - h * 0.5f, cx + w * 0.5f, cy + h * 0.5f,
                Math.min(w, h) * 0.5f, resting.alpha);

        this.dx = strikeDx;
        this.dy = strikeDy;
        this.wRatio = w / w0;
        this.hRatio = h / h0;
        offsetX = strikeDx * 0.85f;
        offsetY = strikeDy;
        areaOffset = strikeDx * 0.28f;

        float strikeImpulse = smooth(p, 0.25f, 0.80f) * Math.max(0f, Math.min(1f, Math.abs(rebound)));
        this.impulse = strikeImpulse;
        contentScale = 1f - 0.08f * strikeImpulse;
        contentBlur = 0.14f * strikeImpulse;
    }

    public static float followThroughFactor(float splitMs) {
        if (!(splitMs > 0f)) return 1f;
        if (splitMs >= FOLLOW_DURATION_MS) return 0f;
        return RECOIL_FOLLOW.at(splitMs / FOLLOW_DURATION_MS);
    }

    public PillRect coupledSmallRect(PillRect smallResting, float minGap) {
        float sw0 = Math.max(1f, smallResting.width());
        float sh0 = Math.max(1f, smallResting.height());
        float smallDx = dx >= 0f ? dx * 1.15f : dx * 0.65f;
        float sw = sw0 * (1f + (wRatio - 1f) * 0.45f);
        float sh = sh0 * (1f + (hRatio - 1f) * 0.85f);
        float minLeft = rect.right + Math.max(0f, minGap);
        float scx = smallResting.centerX() + smallDx;
        if (scx - sw * 0.5f < minLeft) {
            scx = minLeft + sw * 0.5f;
        }
        float scy = smallResting.centerY() + dy;
        return new PillRect(scx - sw * 0.5f, scy - sh * 0.5f,
                scx + sw * 0.5f, scy + sh * 0.5f,
                Math.min(sw, sh) * 0.5f, smallResting.alpha);
    }

    public float smallBlurAmount() {
        return 0.20f * impulse;
    }

    public static IslandMultiImpactMotion interpolateToRest(float returnMs,
            IslandMultiImpactMotion from, PillRect resting, float fromTx, float fromTy) {
        float t = smooth(returnMs, 0f, RETURN_MS);
        float l = mix(from.rect.left, resting.left, t);
        float top = mix(from.rect.top, resting.top, t);
        float r = mix(from.rect.right, resting.right, t);
        float b = mix(from.rect.bottom, resting.bottom, t);
        PillRect rect = new PillRect(l, top, r, b, Math.min(r - l, b - top) * 0.5f, resting.alpha);
        return new IslandMultiImpactMotion(
                rect,
                mix(from.dx, 0f, t),
                mix(from.dy, 0f, t),
                mix(from.offsetX, 0f, t),
                mix(from.offsetY, 0f, t),
                mix(from.contentScale, 1f, t),
                mix(from.contentBlur, 0f, t),
                mix(from.areaOffset, 0f, t),
                mix(from.wRatio, 1f, t),
                mix(from.hRatio, 1f, t),
                mix(from.impulse, 0f, t));
    }

    private IslandMultiImpactMotion(PillRect rect, float dx, float dy, float offsetX, float offsetY,
            float contentScale, float contentBlur, float areaOffset,
            float wRatio, float hRatio, float impulse) {
        this.rect = rect;
        this.dx = dx;
        this.dy = dy;
        this.offsetX = offsetX;
        this.offsetY = offsetY;
        this.contentScale = contentScale;
        this.contentBlur = contentBlur;
        this.areaOffset = areaOffset;
        this.wRatio = wRatio;
        this.hRatio = hRatio;
        this.impulse = impulse;
    }

    public static float clampOverlap(float overlapMs) {
        return overlapMs > 0f && Float.isFinite(overlapMs)
                ? Math.max(60f, Math.min(600f, overlapMs)) : DEFAULT_OVERLAP_MS;
    }

    private static float mix(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float smooth(float value, float start, float end) {
        float p = Math.max(0f, Math.min(1f, (value - start) / (end - start)));
        return p * p * (3f - 2f * p);
    }
}
