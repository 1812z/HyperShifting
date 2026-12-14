package dev.island.iosanim.anim;

import dev.island.iosanim.anim.IslandMetaballMath.PillRect;

/**
 * Single-island appear choreography anchored to the early punch-hole dot emergence (t = 0, ~50 ms
 * after swipe release) through impact swell, directional recoil, soft-to-sharp reveal, and micro
 * settle in unscaled milliseconds matching normal-speed reference clips.
 */
public final class IslandSingleAppearMotion {

    public static final int DURATION_MS = 760;
    public static final float DEFAULT_OVERLAP_MS = 240f;

    private static final float SEED_BLEND_MS = 95f;
    private static final float CENTER_BLEND_MS = 140f;
    private static final float REVEAL_START_MS = 420f;
    private static final float REVEAL_ALPHA_END_MS = 580f;
    private static final float REVEAL_BLUR_SPAN_MS = 200f;
    private static final float CONTENT_SCALE_MIN = 0.90f;
    private static final float AREA_FOLLOW = 0.35f;

    // Sampled every 40 ms across [0, 760] ms from normal-speed C2/C3/C10 measurements.
    private static final Curve WIDTH_SCALE = Curve.of(
            0.150f, 0.255f, 0.360f, 0.460f, 0.555f,
            0.640f, 0.715f, 0.790f, 0.865f, 0.905f,
            0.928f, 0.952f, 0.978f, 1.000f, 1.018f,
            1.028f, 1.032f, 1.022f, 1.010f, 1.000f);

    private static final Curve HEIGHT_SCALE = Curve.of(
            0.650f, 0.720f, 0.795f, 0.875f, 0.955f,
            1.030f, 1.095f, 1.150f, 1.192f, 1.200f,
            1.148f, 1.085f, 1.032f, 1.006f, 1.000f,
            1.000f, 1.000f, 1.000f, 1.000f, 1.000f);

    // Card entering from the right (side = +1) pushes momentum past the hole to the left (< 0).
    private static final Curve OFFSET_X_SCALE = Curve.of(
            0.000f, 0.000f, 0.000f, 0.000f, 0.000f,
            -0.025f, -0.062f, -0.098f, -0.122f, -0.125f,
            -0.105f, -0.072f, -0.036f, -0.010f, 0.006f,
            0.013f, 0.015f, 0.010f, 0.004f, 0.000f);

    public final PillRect rect;
    public final float contentAlpha;
    public final float contentBlur;
    public final float contentScale;
    public final float areaLeftOffset;
    public final float areaRightOffset;

    public IslandSingleAppearMotion(float ms, PillRect big, PillRect hole, float side) {
        this(ms, big, hole, side, DEFAULT_OVERLAP_MS);
    }

    public IslandSingleAppearMotion(float ms, PillRect big, PillRect hole, float side, float overlapMs) {
        this(ms, big, hole, side, overlapMs, 1f);
    }

    /** The desktop's overlap is already in wall-clock milliseconds. Scale only the island tail. */
    public IslandSingleAppearMotion(float ms, PillRect big, PillRect hole, float side, float overlapMs,
            float scale) {
        float t = Math.max(0f, Math.min(DURATION_MS, mapElapsedMs(ms, overlapMs, scale)));
        float u = t / DURATION_MS;
        float bigW = Math.max(1f, big.width());
        float bigH = Math.max(1f, big.height());

        boolean hasHole = hole != null && hole.width() > 0f && hole.height() > 0f;
        float seedW = hasHole ? Math.min(bigW, Math.max(8f, hole.width())) : Math.min(bigW, bigH * 0.65f);
        float seedH = hasHole ? Math.min(bigH, Math.max(8f, hole.height())) : bigH * 0.65f;
        float holeCx = hasHole ? hole.centerX() : big.centerX();
        float holeCy = hasHole ? hole.centerY() : big.centerY();

        float seedBlend = smooth(t, 0f, SEED_BLEND_MS);
        float centerBlend = smooth(t, 0f, CENTER_BLEND_MS);
        float w = bigW * mix(seedW / bigW, WIDTH_SCALE.at(u), seedBlend);
        float h = bigH * mix(seedH / bigH, HEIGHT_SCALE.at(u), seedBlend);

        float clampedSide = Float.isFinite(side) ? Math.max(-1f, Math.min(1f, side)) : 0f;
        float cx = mix(holeCx, big.centerX(), centerBlend) + clampedSide * OFFSET_X_SCALE.at(u) * bigW;
        float cy = mix(holeCy, big.centerY(), centerBlend);
        rect = new PillRect(cx - w * 0.5f, cy - h * 0.5f, cx + w * 0.5f, cy + h * 0.5f,
                Math.min(w, h) * 0.5f, 1f);

        contentAlpha = smooth(t, REVEAL_START_MS, REVEAL_ALPHA_END_MS);
        float blurProgress = Math.max(0f, Math.min(1f, (t - REVEAL_START_MS) / REVEAL_BLUR_SPAN_MS));
        float remaining = 1f - blurProgress;
        contentBlur = remaining * remaining;
        contentScale = CONTENT_SCALE_MIN + (1f - CONTENT_SCALE_MIN) * (1f - contentBlur);

        areaLeftOffset = contentAlpha * (rect.left - big.left) * AREA_FOLLOW;
        areaRightOffset = contentAlpha * (rect.right - big.right) * AREA_FOLLOW;
    }

    public static int durationMsForOverlap(float overlapMs) {
        return durationMsForOverlap(overlapMs, 1f);
    }

    public static int durationMsForOverlap(float overlapMs, float scale) {
        return Math.round(clampOverlap(overlapMs) + (DURATION_MS - DEFAULT_OVERLAP_MS) * scale);
    }

    private static float clampOverlap(float overlapMs) {
        return overlapMs > 0f && Float.isFinite(overlapMs)
                ? Math.max(60f, Math.min(600f, overlapMs)) : DEFAULT_OVERLAP_MS;
    }

    private static float mapElapsedMs(float realMs, float overlapMs, float scale) {
        if (!(realMs > 0f)) return 0f;
        float clampedOverlap = clampOverlap(overlapMs);
        if (realMs <= clampedOverlap) {
            return realMs * (DEFAULT_OVERLAP_MS / clampedOverlap);
        }
        return DEFAULT_OVERLAP_MS + (realMs - clampedOverlap) / scale;
    }

    private static float mix(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float smooth(float time, float start, float end) {
        float p = Math.max(0f, Math.min(1f, (time - start) / (end - start)));
        return p * p * (3f - 2f * p);
    }
}
