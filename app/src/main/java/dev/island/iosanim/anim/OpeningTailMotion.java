package dev.island.iosanim.anim;

/** Shared with the native Home renderer. */
public final class OpeningTailMotion {
    private OpeningTailMotion() {}

    public static final long LIVE_NS = 420_000_000L;

    public static int windowMs(float oneXMs, int permille) {
        float base = Math.max(90f, Math.min(324f, oneXMs));
        float s = (Math.max(1000, Math.min(2000, permille)) - 1000) * .001f;
        return Math.round(base + (1000f - base) * s);
    }

    public static boolean accepts(long epoch, long sampleStart, long now, int task, int sampleTask,
                                  int leash, int sampleLeash, int windowMs, int permille) {
        return epoch > 0 && sampleStart >= epoch && sampleStart - epoch <= 250_000_000L
                && windowMs >= Math.max(540, windowMs(90f, permille))
                && windowMs <= windowMs(324f, permille)
                && now >= sampleStart + LIVE_NS && now < sampleStart + windowMs * 1_000_000L
                && task > 0 && task == sampleTask && leash >= 0 && sampleLeash >= 0;
    }

    // Match the native curve; the final 400ms (at most 64%) decelerate to rest.
    public static float scale(float t, int windowMs) {
        float p;
        if (t >= 1f) return 1f;
        if (t <= 0f) return .19f;
        float tail = Math.min(.64f, 400f / windowMs), approach = 1f - tail;
        if (t < approach) {
            float x = t / approach;
            p = .83f * x * x * (3f - 2f * x)
                    - (2.35f * (1f - .83f) / tail) * approach * x * x * (1f - x);
        } else {
            p = 1f - (1f - .83f) * (float) Math.pow((1f - t) / tail, 2.35f);
        }
        return .19f + .81f * p;
    }

    public static float topRatio(float sy) {
        float space = 1f - sy;
        return Math.min(.14f, space * (.42f - .30f * space));
    }

    /** Match native wire quantization and monotone cubic rather than reevaluating editor nodes. */
    public static float remap(float t, int[] points) {
        if (t <= 0f || t >= 1f || points == null) return Math.max(0f, Math.min(1f, t));
        float x = t * RateCurve.INTERVALS;
        int i = Math.min((int) x, RateCurve.INTERVALS - 1);
        float s = x - i;
        float a = points[i] / (float) RateCurve.FIXED_SCALE;
        float b = points[i + 1] / (float) RateCurve.FIXED_SCALE;
        float d = b - a;
        float m0 = i == 0 ? d : harmonic(d, a - points[i - 1] / (float) RateCurve.FIXED_SCALE);
        float m1 = i == RateCurve.INTERVALS - 1 ? d
                : harmonic(d, points[i + 2] / (float) RateCurve.FIXED_SCALE - b);
        float blend = s * s * (3f - 2f * s);
        return Math.max(a, Math.min(b, a + blend * d + s * (1f - s) * ((1f - s) * m0 - s * m1)));
    }

    private static float harmonic(float p, float q) {
        return p > 0f && q > 0f ? 2f * p * q / (p + q) : 0f;
    }
}
