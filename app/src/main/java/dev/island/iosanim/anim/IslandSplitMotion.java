package dev.island.iosanim.anim;

import dev.island.iosanim.anim.IslandMetaballMath.PillRect;

/** Compact-to-pair motion, in unscaled milliseconds and relative to the native end bounds. */
public final class IslandSplitMotion {
    public static final int DURATION_MS = 560;

    // The right edge settles while the left edge is still drawn in. The bubble reaches
    // full height at separation, then overshoots before the main island does (f204–220).
    private static final Curve LEFT = Curve.of(0, .17f, .54f, .87f, 1, .99f, .87f, .61f,
            .30f, .06f, -.075f, -.10f, -.068f, -.026f, 0, .009f, .006f, .002f, 0);
    private static final Curve HEIGHT = Curve.of(0, .42f, 1, .92f, .60f, .28f, .08f, 0,
            -.10f, -.09f, -.04f, 0, 0);
    private static final Curve TRAVEL = Curve.of(0, .06f, .20f, .40f, .61f, .79f, .92f,
            1.015f, 1.08f, 1.12f, 1.13f, 1.11f, 1.08f, 1.045f, 1.018f, 1.004f, 1, 1);
    private static final Curve SIZE = Curve.of(.46f, .52f, .63f, .72f, .80f, .89f,
            .97f, 1.035f, 1.07f, 1.08f, 1.065f, 1.04f, 1.02f, 1.005f, 1, 1);

    public final PillRect main, small;
    public final float mainReveal, smallReveal, outgoingAlpha;

    public IslandSplitMotion(float ms, PillRect start, PillRect big, PillRect end) {
        float h = big.height();
        float settle = smooth(ms, 0, 148);
        float tuck = Math.min(.90f * h, big.width() * .22f);
        float left = mix(start.left, big.left, settle) + tuck * LEFT.at(ms / 540f);
        float right = mix(start.right, big.right, settle);
        // Avoid double-swelling when SplitPlayback inherits an already-swelled pre-impact pill.
        float extraStartH = Math.max(0f, start.height() - h);
        float swellScale = Math.max(0f, 1f - extraStartH / Math.max(1f, .20f * h));
        float curveH = HEIGHT.at(ms / 360f);
        float height = mix(start.height(), h, settle) + (curveH > 0f ? swellScale : 1f) * .18f * h * curveH;
        float y = mix(start.centerY(), big.centerY(), settle);
        main = new PillRect(left, y - height / 2, right, y + height / 2, height / 2, 1);

        float bud = ms - 68f;
        float travel = TRAVEL.at(bud / 340f);
        float size = SIZE.at(bud / 300f);
        float x = mix(right - .34f * end.width(), end.centerX(), travel);
        float cy = mix(y, end.centerY(), Math.min(1, travel));
        float halfW = end.width() * size / 2;
        float halfH = end.height() * size / 2;
        small = new PillRect(x - halfW, cy - halfH, x + halfW, cy + halfH,
                Math.min(halfW, halfH), bud <= 0 ? 0 : 1);
        outgoingAlpha = 1 - smooth(ms, 0, 68);
        smallReveal = smooth(ms, 118, 301);
        mainReveal = smooth(ms, 224, 475);
    }

    private static float mix(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float smooth(float time, float start, float end) {
        float t = Math.max(0, Math.min(1, (time - start) / (end - start)));
        return t * t * (3 - 2 * t);
    }
}
