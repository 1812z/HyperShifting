package dev.island.iosanim.anim;

import org.junit.Test;
import static org.junit.Assert.*;

public class OpeningTailMotionTest {
    @Test public void acceptsOnlyFreshTaskHandoffs() {
        long epoch = 1_000_000_000L, reveal = epoch + 150_000_000L, now = reveal + 555_000_000L;
        assertTrue(OpeningTailMotion.accepts(epoch, reveal, now, 7, 7, 21, 22, 930, 1900));
        assertTrue(OpeningTailMotion.accepts(epoch, reveal, now, 7, 7, 21, 21, 930, 1900));
        assertFalse(OpeningTailMotion.accepts(epoch, reveal, now, 7, 9, 21, 22, 930, 1900));
        assertFalse(OpeningTailMotion.accepts(epoch, reveal, now, 7, 7, 21, -1, 930, 1900));
        assertFalse(OpeningTailMotion.accepts(epoch, reveal, now, 7, 7, -1, 22, 930, 1900));
        assertFalse(OpeningTailMotion.accepts(epoch + 200_000_000L, reveal, now, 7, 7, 21, 22, 930, 1900));
        assertFalse(OpeningTailMotion.accepts(epoch, reveal, reveal + 410_000_000L, 7, 7, 21, 22, 930, 1900));
        assertFalse(OpeningTailMotion.accepts(epoch, reveal, reveal + 1_000_000_000L, 7, 7, 21, 22, 930, 1900));
    }

    @Test public void interpolatesAcrossEverySpeedStep() {
        int last = 0;
        for (int speed = 1000; speed <= 2000; speed += 50) {
            int ms = OpeningTailMotion.windowMs(213, speed);
            assertTrue(ms > last && (speed == 1000 || ms - last <= 40));
            last = ms;
        }
        assertEquals(921, OpeningTailMotion.windowMs(213, 1900));
        assertEquals(1000, last);
        assertEquals(.8623f, OpeningTailMotion.scale(1 - 400f / 930, 930), .00001f);
        int[] samples = RateCurve.of(0, 0, .4f, .15f, .8f, .97f, 1, 1).toFixedPointSamples();
        float p = 0f;
        for (int i = 1; i <= 1000; ++i) {
            float n = OpeningTailMotion.remap(i / 1000f, samples);
            assertTrue(n >= p);
            p = n;
        }
        assertEquals(1f, p, 0f);
    }

    @Test public void liveWindowContinuesMovingWithDecliningVelocity() {
        float previous = OpeningTailMotion.scale(.6f, 1000);
        assertEquals(.8623f, previous, .00001f);
        float velocity = 1f;
        for (int frame = 73; frame <= 120; ++frame) {
            float s = OpeningTailMotion.scale(frame / 120f, 1000);
            assertTrue(s > previous && s - previous < velocity);
            velocity = s - previous;
            previous = s;
        }
        assertEquals(1f, previous, 0f);
        assertTrue(velocity < .0001f);
    }
}
