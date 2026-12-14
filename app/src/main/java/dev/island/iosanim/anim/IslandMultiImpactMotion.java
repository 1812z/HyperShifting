package dev.island.iosanim.anim;

import dev.island.iosanim.anim.IslandMetaballMath.PillRect;

/**
 * Existing-island anticipation pinch, directional knock-off offset, and vertical Q-swell while
 * an incoming app card flies into an active island prior to metaball split.
 */
public final class IslandMultiImpactMotion {

    public static final float DEFAULT_OVERLAP_MS = 240f;
    public static final float RETURN_MS = 180f;

    private static final Curve H_SCALE = Curve.of(
            1.000f, 1.004f, 1.012f, 1.028f, 1.055f, 1.092f,
            1.130f, 1.154f, 1.160f, 1.156f, 1.142f, 1.125f, 1.105f);

    // Card entering from the right (side = +1) knocks the existing pill left (< 0) at impact.
    private static final Curve DX_SCALE = Curve.of(
            0.000f, 0.000f, -0.003f, -0.012f, -0.032f, -0.062f,
            -0.092f, -0.110f, -0.115f, -0.110f, -0.096f, -0.078f, -0.058f);

    private static final Curve DY_SCALE = Curve.of(
            0.000f, 0.000f, 0.004f, 0.010f, 0.018f, 0.026f,
            0.034f, 0.036f, 0.034f, 0.028f, 0.020f, 0.012f, 0.006f);

    private static final Curve W_STRAIGHT = Curve.of(
            1.000f, 0.990f, 0.968f, 0.935f, 0.895f, 0.860f,
            0.835f, 0.822f, 0.820f, 0.828f, 0.838f, 0.848f, 0.858f);

    private static final Curve W_DIAGONAL = Curve.of(
            1.000f, 0.990f, 0.962f, 0.922f, 0.892f, 0.912f,
            0.955f, 0.992f, 1.008f, 1.005f, 0.986f, 0.962f, 0.940f);

    public final PillRect rect;
    public final float offsetX;
    public final float offsetY;
    public final float contentScale;
    public final float contentBlur;
    public final float areaOffset;

    public IslandMultiImpactMotion(float ms, PillRect resting, float side, float overlapMs,
            boolean hasSmall) {
        float activeOverlap = clampOverlap(overlapMs);
        float p = Math.max(0f, Math.min(1f, ms / activeOverlap));

        float w0 = Math.max(1f, resting.width());
        float h0 = Math.max(1f, resting.height());
        float clampedSide = Float.isFinite(side) ? Math.max(-1f, Math.min(1f, side)) : 0f;
        float mag = Math.min(1f, Math.abs(clampedSide));
        float wFactor = mix(W_STRAIGHT.at(p), W_DIAGONAL.at(p), mag);
        float hFactor = H_SCALE.at(p);

        float dx = clampedSide * DX_SCALE.at(p) * w0;
        float dy = h0 * DY_SCALE.at(p);

        // Gently settle back if close_app_no_anim is delayed slightly past overlapMs.
        float overtime = ms > activeOverlap ? smooth(ms, activeOverlap, activeOverlap + RETURN_MS) : 0f;
        float w = w0 * mix(wFactor, 1f, overtime);
        float h = h0 * mix(hFactor, 1f, overtime);
        dx = mix(dx, 0f, overtime);
        if (hasSmall) {
            dx = Math.min(dx, Math.min(0f, (w0 - w) * 0.5f));
        }
        dy = mix(dy, 0f, overtime);

        float cx = resting.centerX() + dx;
        float cy = resting.centerY() + dy;
        rect = new PillRect(cx - w * 0.5f, cy - h * 0.5f, cx + w * 0.5f, cy + h * 0.5f,
                Math.min(w, h) * 0.5f, resting.alpha);

        offsetX = dx * 0.72f;
        offsetY = dy;
        areaOffset = dx * 0.14f;

        float impulse = smooth(p, 0.20f, 0.65f) * (1f - 0.65f * smooth(p, 0.72f, 1.0f));
        float liveImpulse = impulse * (1f - overtime);
        contentScale = 1f - 0.10f * liveImpulse;
        contentBlur = 0.42f * liveImpulse;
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
                mix(from.offsetX, 0f, t),
                mix(from.offsetY, 0f, t),
                mix(from.contentScale, 1f, t),
                mix(from.contentBlur, 0f, t),
                mix(from.areaOffset, 0f, t));
    }

    private IslandMultiImpactMotion(PillRect rect, float offsetX, float offsetY,
            float contentScale, float contentBlur, float areaOffset) {
        this.rect = rect;
        this.offsetX = offsetX;
        this.offsetY = offsetY;
        this.contentScale = contentScale;
        this.contentBlur = contentBlur;
        this.areaOffset = areaOffset;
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
