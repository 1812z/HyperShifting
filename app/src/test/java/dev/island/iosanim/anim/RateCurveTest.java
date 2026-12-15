package dev.island.iosanim.anim;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class RateCurveTest {

    @Test
    public void linearPresetIsExactIdentity() {
        RateCurve linear = RateCurve.linear();
        assertTrue(linear.isLinear());
        for (int i = 0; i <= 20; i++) {
            float t = i / 20f;
            assertEquals(t, linear.at(t), 1e-4f);
        }
    }

    @Test
    public void passesExactlyThroughControlPointsWithoutOvershoot() {
        // Matches example: 0.1s / 0.333s (~0.30) -> 0.20 progress.
        RateCurve curve = RateCurve.of(0f, 0f, 0.30f, 0.20f, 0.70f, 0.85f, 1f, 1f);
        assertFalse(curve.isLinear());
        assertEquals(0f, curve.at(0f), 1e-4f);
        assertEquals(0.20f, curve.at(0.30f), 1e-4f);
        assertEquals(0.85f, curve.at(0.70f), 1e-4f);
        assertEquals(1f, curve.at(1f), 1e-4f);

        float prev = 0f;
        for (int i = 1; i <= 100; i++) {
            float val = curve.at(i / 100f);
            assertTrue(val >= prev - 1e-5f);
            assertTrue(val >= 0f && val <= 1f);
            prev = val;
        }
    }

    @Test
    public void editSerializeAndParseRoundtrip() {
        RateCurve base = RateCurve.preset(RateCurve.PRESET_EASE_OUT);
        RateCurve added = base.withPointAdded(0.42f, 0.75f);
        assertEquals(base.pointCount() + 1, added.pointCount());

        RateCurve moved = added.withPointMoved(2, 0.45f, 0.78f);
        assertEquals(0.78f, moved.at(0.45f), 1e-4f);

        String encoded = moved.serialize();
        RateCurve decoded = RateCurve.parse(encoded);
        assertNotNull(decoded);
        assertEquals(moved.pointCount(), decoded.pointCount());
        assertEquals(0.78f, decoded.at(0.45f), 1e-3f);

        RateCurve removed = decoded.withPointRemoved(2);
        assertEquals(base.pointCount(), removed.pointCount());
        assertNull(RateCurve.parse("invalid"));
    }

    @Test
    public void allPresetsAreValidAndBounded() {
        for (int p = 0; p < RateCurve.PRESET_CUSTOM; p++) {
            RateCurve preset = RateCurve.preset(p);
            int[] samples = preset.toFixedPointSamples();
            assertEquals(RateCurve.SAMPLE_COUNT, samples.length);
            assertEquals(0, samples[0]);
            assertEquals(RateCurve.FIXED_SCALE, samples[samples.length - 1]);
            for (int v : samples) {
                assertTrue(v >= 0 && v <= RateCurve.FIXED_SCALE);
            }
        }
    }
}
