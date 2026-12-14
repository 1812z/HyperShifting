package dev.island.iosanim.anim;

/** A curve sampled uniformly over normalized time {@code [0, 1]}, linearly interpolated. */
public final class Curve {

    private final float[] values;

    public Curve(float[] values) {
        if (values == null || values.length < 2) {
            throw new IllegalArgumentException("a curve needs at least two samples");
        }
        this.values = values;
    }

    public static Curve of(float... values) {
        return new Curve(values);
    }

    public int size() {
        return values.length;
    }

    /** Value at normalized time {@code t}; clamped outside {@code [0, 1]}. */
    public float at(float t) {
        if (t <= 0f) {
            return values[0];
        }
        if (t >= 1f) {
            return values[values.length - 1];
        }
        float position = t * (values.length - 1);
        int index = (int) position;
        float fraction = position - index;
        if (index >= values.length - 1) {
            return values[values.length - 1];
        }
        return values[index] + (values[index + 1] - values[index]) * fraction;
    }

    /**
     * First normalized time at which the curve reaches {@code target}. Curves are expected to be
     * non-decreasing; an overshooting curve (the iOS window ends narrower than the island) still
     * resolves to its first crossing.
     */
    public float inverse(float target) {
        int last = values.length - 1;
        if (target <= values[0]) {
            return 0f;
        }
        for (int i = 1; i <= last; i++) {
            if (values[i] >= target) {
                float span = values[i] - values[i - 1];
                float fraction = span <= 0f ? 0f : (target - values[i - 1]) / span;
                return (i - 1 + fraction) / last;
            }
        }
        return 1f;
    }
}
