package dev.island.iosanim.anim;

import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import dev.island.iosanim.config.IslandPrefs;

/**
 * Custom time-remapping rate curve {@code p = f(t)} mapping normalized elapsed time {@code t in [0, 1]}
 * to normalized flight progress {@code p in [0, 1]} using Fritsch-Carlson monotone piecewise cubic
 * Hermite interpolation (PCHIP) so every dragged control point is matched cleanly without overshoot.
 */
public final class RateCurve {

    public static final int INTERVALS = 40;
    public static final int SAMPLE_COUNT = INTERVALS + 1;
    public static final int FIXED_SCALE = 100_000;
    public static final int MAX_POINTS = 12;
    public static final float MIN_GAP = 0.02f;

    public static final int PRESET_DEFAULT = 0;
    public static final int PRESET_EASE_OUT = 1;
    public static final int PRESET_EXPO_OUT = 2;
    public static final int PRESET_EASE_IN = 3;
    public static final int PRESET_SMOOTH_S = 4;
    public static final int PRESET_STEP_PAUSE = 5;
    public static final int PRESET_FAST_SNAP = 6;
    public static final int PRESET_CUSTOM = 7;

    public static final String[] PRESET_NAMES = {
            "默认原速（线性跟随 iOS）",
            "顺滑快吸（Ease Out）",
            "爆发急入（Expo Out）",
            "蓄力后发（Ease In）",
            "先慢中快尾缓（S 曲线）",
            "阶梯悬停再吸（两段式）",
            "干脆快收（Fast Snap）",
            "自定义（手动调节）"
    };

    private static final RateCurve[] PRESETS = {
            of(0f, 0f, 1f, 1f),
            of(0f, 0f, 0.25f, 0.56f, 0.60f, 0.88f, 1f, 1f),
            of(0f, 0f, 0.15f, 0.52f, 0.38f, 0.84f, 0.70f, 0.96f, 1f, 1f),
            of(0f, 0f, 0.30f, 0.12f, 0.65f, 0.48f, 1f, 1f),
            of(0f, 0f, 0.25f, 0.14f, 0.50f, 0.52f, 0.75f, 0.88f, 1f, 1f),
            of(0f, 0f, 0.20f, 0.42f, 0.50f, 0.52f, 0.78f, 0.88f, 1f, 1f),
            of(0f, 0f, 0.35f, 0.72f, 0.70f, 0.94f, 1f, 1f)
    };

    private final float[] xs;
    private final float[] ys;
    private final float[] tangents;

    public RateCurve(float[] pointXs, float[] pointYs) {
        if (pointXs == null || pointYs == null || pointXs.length != pointYs.length || pointXs.length < 2) {
            throw new IllegalArgumentException("RateCurve requires at least two points");
        }
        List<float[]> cleaned = sanitizePoints(pointXs, pointYs);
        int n = cleaned.size();
        xs = new float[n];
        ys = new float[n];
        for (int i = 0; i < n; i++) {
            xs[i] = cleaned.get(i)[0];
            ys[i] = cleaned.get(i)[1];
        }
        tangents = computePchipTangents(xs, ys);
    }

    public static RateCurve of(float... xyPairs) {
        if (xyPairs == null || xyPairs.length < 4 || (xyPairs.length & 1) != 0) {
            throw new IllegalArgumentException("Expected even xy pairs");
        }
        int n = xyPairs.length / 2;
        float[] px = new float[n];
        float[] py = new float[n];
        for (int i = 0; i < n; i++) {
            px[i] = xyPairs[i * 2];
            py[i] = xyPairs[i * 2 + 1];
        }
        return new RateCurve(px, py);
    }

    public static RateCurve linear() {
        return PRESETS[PRESET_DEFAULT];
    }

    public static RateCurve preset(int index) {
        if (index >= 0 && index < PRESETS.length) {
            return PRESETS[index];
        }
        return PRESETS[PRESET_DEFAULT];
    }

    public int pointCount() {
        return xs.length;
    }

    public float pointX(int index) {
        return xs[index];
    }

    public float pointY(int index) {
        return ys[index];
    }

    public float at(float t) {
        if (!(t > 0f)) return 0f;
        if (t >= 1f) return 1f;
        int n = xs.length;
        int k = 0;
        for (int i = 0; i < n - 1; i++) {
            if (t <= xs[i + 1]) {
                k = i;
                break;
            }
        }
        float h = Math.max(1e-5f, xs[k + 1] - xs[k]);
        float s = (t - xs[k]) / h;
        float s2 = s * s;
        float oneMinusS = 1f - s;
        float oneMinusS2 = oneMinusS * oneMinusS;
        float h00 = (1f + 2f * s) * oneMinusS2;
        float h10 = s * oneMinusS2;
        float h01 = s2 * (3f - 2f * s);
        float h11 = s2 * (s - 1f);
        float v = h00 * ys[k] + h10 * h * tangents[k] + h01 * ys[k + 1] + h11 * h * tangents[k + 1];
        return clamp01(v);
    }

    public boolean isLinear() {
        if (xs.length == 2 && Math.abs(ys[0]) < 1e-4f && Math.abs(ys[1] - 1f) < 1e-4f) {
            return true;
        }
        for (int i = 0; i <= INTERVALS; i++) {
            float t = i / (float) INTERVALS;
            if (Math.abs(at(t) - t) > 5e-4f) return false;
        }
        return true;
    }

    public int[] toFixedPointSamples() {
        int[] samples = new int[SAMPLE_COUNT];
        samples[0] = 0;
        samples[INTERVALS] = FIXED_SCALE;
        for (int i = 1; i < INTERVALS; i++) {
            float v = clamp01(at(i / (float) INTERVALS));
            samples[i] = Math.max(0, Math.min(FIXED_SCALE, Math.round(v * FIXED_SCALE)));
        }
        return samples;
    }

    public RateCurve withPointMoved(int index, float newX, float newY) {
        if (index <= 0 || index >= xs.length - 1) return this;
        float minX = Math.max(MIN_GAP, xs[index - 1] + MIN_GAP);
        float maxX = Math.min(1f - MIN_GAP, xs[index + 1] - MIN_GAP);
        if (minX > maxX) return this;
        float[] nx = Arrays.copyOf(xs, xs.length);
        float[] ny = Arrays.copyOf(ys, ys.length);
        nx[index] = Math.max(minX, Math.min(maxX, newX));
        ny[index] = clamp01(newY);
        return new RateCurve(nx, ny);
    }

    public RateCurve withPointAdded(float newX, float newY) {
        if (xs.length >= MAX_POINTS) return this;
        float clampedX = Math.max(MIN_GAP, Math.min(1f - MIN_GAP, newX));
        float clampedY = clamp01(newY);
        int insertAt = 1;
        while (insertAt < xs.length && xs[insertAt] < clampedX) {
            insertAt++;
        }
        float leftLimit = xs[insertAt - 1] + MIN_GAP;
        float rightLimit = xs[insertAt] - MIN_GAP;
        if (leftLimit > rightLimit) return this;
        clampedX = Math.max(leftLimit, Math.min(rightLimit, clampedX));

        float[] nx = new float[xs.length + 1];
        float[] ny = new float[ys.length + 1];
        System.arraycopy(xs, 0, nx, 0, insertAt);
        System.arraycopy(ys, 0, ny, 0, insertAt);
        nx[insertAt] = clampedX;
        ny[insertAt] = clampedY;
        System.arraycopy(xs, insertAt, nx, insertAt + 1, xs.length - insertAt);
        System.arraycopy(ys, insertAt, ny, insertAt + 1, ys.length - insertAt);
        return new RateCurve(nx, ny);
    }

    public RateCurve withPointRemoved(int index) {
        if (index <= 0 || index >= xs.length - 1 || xs.length <= 2) return this;
        float[] nx = new float[xs.length - 1];
        float[] ny = new float[ys.length - 1];
        System.arraycopy(xs, 0, nx, 0, index);
        System.arraycopy(ys, 0, ny, 0, index);
        System.arraycopy(xs, index + 1, nx, index, xs.length - index - 1);
        System.arraycopy(ys, index + 1, ny, index, ys.length - index - 1);
        return new RateCurve(nx, ny);
    }

    public int findWidestSegmentIndex() {
        int best = 0;
        float bestSpan = -1f;
        for (int i = 0; i < xs.length - 1; i++) {
            float span = xs[i + 1] - xs[i];
            if (span > bestSpan) {
                bestSpan = span;
                best = i;
            }
        }
        return best;
    }

    public String serialize() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < xs.length; i++) {
            if (i > 0) sb.append(';');
            sb.append(String.format(Locale.US, "%.4f,%.4f", xs[i], ys[i]));
        }
        return sb.toString();
    }

    public static RateCurve parse(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String[] entries = raw.trim().split(";");
        if (entries.length < 2 || entries.length > MAX_POINTS + 4) return null;
        float[] px = new float[entries.length];
        float[] py = new float[entries.length];
        for (int i = 0; i < entries.length; i++) {
            String[] pair = entries[i].trim().split(",");
            if (pair.length != 2) return null;
            try {
                float x = Float.parseFloat(pair[0].trim());
                float y = Float.parseFloat(pair[1].trim());
                if (!Float.isFinite(x) || !Float.isFinite(y)) return null;
                px[i] = x;
                py[i] = y;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return new RateCurve(px, py);
    }

    public static RateCurve fromPreferences(SharedPreferences prefs) {
        if (prefs == null) return linear();
        RateCurve saved = parse(prefs.getString(IslandPrefs.KEY_RATE_CURVE, null));
        if (saved != null) return saved;
        int presetIdx = prefs.getInt(IslandPrefs.KEY_RATE_PRESET, IslandPrefs.DEFAULT_RATE_PRESET);
        return preset(presetIdx);
    }

    public static String formatSampleTable(int[] samples) {
        if (samples == null || samples.length != SAMPLE_COUNT) return "";
        StringBuilder sb = new StringBuilder(SAMPLE_COUNT * 7);
        for (int i = 0; i < samples.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(samples[i]);
        }
        return sb.toString();
    }

    private static List<float[]> sanitizePoints(float[] rawX, float[] rawY) {
        int n = rawX.length;
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Float.compare(rawX[a], rawX[b]));

        List<float[]> points = new ArrayList<>(Math.min(MAX_POINTS, n));
        points.add(new float[]{0f, 0f});
        float lastX = 0f;
        for (int idx : order) {
            float x = Float.isFinite(rawX[idx]) ? Math.max(0f, Math.min(1f, rawX[idx])) : 0f;
            float y = Float.isFinite(rawY[idx]) ? clamp01(rawY[idx]) : 0f;
            if (x < lastX + MIN_GAP || x > 1f - MIN_GAP) continue;
            if (points.size() >= MAX_POINTS - 1) break;
            points.add(new float[]{x, y});
            lastX = x;
        }
        points.add(new float[]{1f, 1f});
        return points;
    }

    private static float[] computePchipTangents(float[] xs, float[] ys) {
        int n = xs.length;
        float[] d = new float[n];
        if (n == 2) {
            float slope = (ys[1] - ys[0]) / Math.max(1e-5f, xs[1] - xs[0]);
            d[0] = slope;
            d[1] = slope;
            return d;
        }
        int segs = n - 1;
        float[] h = new float[segs];
        float[] delta = new float[segs];
        for (int k = 0; k < segs; k++) {
            h[k] = Math.max(1e-5f, xs[k + 1] - xs[k]);
            delta[k] = (ys[k + 1] - ys[k]) / h[k];
        }
        for (int k = 1; k < segs; k++) {
            if (delta[k - 1] * delta[k] <= 0f) {
                d[k] = 0f;
            } else {
                float w1 = 2f * h[k] + h[k - 1];
                float w2 = h[k] + 2f * h[k - 1];
                d[k] = (w1 + w2) / (w1 / delta[k - 1] + w2 / delta[k]);
            }
        }
        d[0] = edgeTangent(h[0], h[1], delta[0], delta[1]);
        d[n - 1] = edgeTangent(h[segs - 1], h[segs - 2], delta[segs - 1], delta[segs - 2]);
        return d;
    }

    private static float edgeTangent(float h0, float h1, float d0, float d1) {
        float slope = ((2f * h0 + h1) * d0 - h0 * d1) / Math.max(1e-5f, h0 + h1);
        if (slope * d0 <= 0f) return 0f;
        if (d0 * d1 <= 0f && Math.abs(slope) > 3f * Math.abs(d0)) return 3f * d0;
        if (Math.abs(slope) > 3.5f * Math.abs(d0)) return Math.copySign(3.5f * Math.abs(d0), d0);
        return slope;
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }
}
