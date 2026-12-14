package dev.island.iosanim.hooks;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import dev.island.iosanim.anim.Curve;
import dev.island.iosanim.anim.IosProfile;
import dev.island.iosanim.config.IslandPrefs;

import org.junit.Test;

/**
 * Numerical checks of the geometry model that drives the app→island window transform, run against
 * the measured iOS profile ({@code analysis/video/ios_profile.json}).
 *
 * <p>The fixture is a 1220×2656 screen whose app window lands on a 388×106 island at (416, 29),
 * i.e. the proportions of the reference video (590×1280 → 201×55) scaled to the device.
 */
public class IslandSessionTest {

    private static final float EPS = 0.5f;
    private static final float SRC_W = 1220f, SRC_H = 2656f;
    private static final float ISLAND_W = 388f, ISLAND_H = 106f;
    private static final float ISLAND_CX = 610f, ISLAND_CY = 82f, ISLAND_TOP = 29f;

    private static IslandSession session(int mode, float velocityWidth) {
        return new IslandSession(new Object(), new Object(), IosProfile.load(), mode, 1f, SRC_W,
                SRC_W / 2f, SRC_H / 2f, SRC_W, SRC_H, 90f, 1f,
                ISLAND_CX, ISLAND_CY, ISLAND_W, ISLAND_H, ISLAND_H / 2f,
                0f, 0f, velocityWidth, 0f, 0f, 0f, false);
    }

    private static float at(IslandSession session, int property, float fraction) {
        long start = 1_000L;
        session.value(IslandSession.P_WIDTH, start); // the first frame defines t = 0
        long now = start + (long) Math.ceil(session.clockDurationMs() * fraction);
        return session.value(property, now);
    }

    private static float top(IslandSession session, float fraction) {
        return at(session, IslandSession.P_CENTER_Y, fraction)
                - at(session, IslandSession.P_HEIGHT, fraction) / 2f;
    }

    @Test
    public void measuredProfileMatchesTheVideo() {
        IosProfile profile = IosProfile.load();
        assertEquals(333f, profile.durationMs, 1f);
        assertEquals(1f, profile.width.at(1f), 1e-4f);
        assertEquals(1f, profile.centerY.at(1f), 1e-4f);
        assertEquals(0.489f, profile.spring.dampingRatio(), 0.001f);
        assertEquals(0.560f, profile.spring.responseSeconds(), 0.001f);
        assertEquals(1f, profile.alphaFadeStartProgress, 1e-6f);
        assertEquals(0f, profile.alphaFade.at(0.5f), 1e-6f);
        assertEquals(134f, profile.pillWidthDp, 0.5f);
        assertEquals(36.7f, profile.pillHeightDp, 0.5f);
    }

    @Test
    public void curveInverseFindsTheFirstCrossing() {
        Curve curve = Curve.of(0f, 0.5f, 1f, 1.2f);
        assertEquals(0f, curve.inverse(-1f), 1e-6f);
        assertEquals(0.5f, curve.inverse(0.75f), 1e-4f);
        assertEquals(5f / 6f, curve.inverse(1.1f), 1e-4f);
        assertEquals(1f, curve.inverse(5f), 1e-6f);
    }

    @Test
    public void firstFrameReproducesTheHandOffState() {
        IslandSession session = session(IslandPrefs.PROFILE_TABLE, 0f);
        assertEquals(SRC_W / 2f, session.value(IslandSession.P_CENTER_X, 1_000L), EPS);
        assertEquals(SRC_H / 2f, session.value(IslandSession.P_CENTER_Y, 1_000L), EPS);
        assertEquals(SRC_W, session.value(IslandSession.P_WIDTH, 1_000L), EPS);
        assertEquals(SRC_H, session.value(IslandSession.P_HEIGHT, 1_000L), EPS);
        float expectedRatio = 90f / (float) Math.hypot(SRC_W, SRC_H);
        assertEquals(expectedRatio, session.value(IslandSession.P_RADIUS_RATIO, 1_000L), 1e-4f);
        assertEquals(1f, session.value(IslandSession.P_ALPHA, 1_000L), 1e-4f);
    }

    @Test
    public void lastFrameLandsOnTheIsland() {
        IslandSession session = session(IslandPrefs.PROFILE_TABLE, 0f);
        assertEquals(ISLAND_W, at(session, IslandSession.P_WIDTH, 1f), EPS);
        assertEquals(ISLAND_H, at(session, IslandSession.P_HEIGHT, 1f), EPS);
        assertEquals(ISLAND_CX, at(session, IslandSession.P_CENTER_X, 1f), EPS);
        assertEquals(ISLAND_CY, at(session, IslandSession.P_CENTER_Y, 1f), EPS);
        assertEquals(ISLAND_TOP, top(session, 1f), EPS);
        float ratio = at(session, IslandSession.P_RADIUS_RATIO, 1f);
        assertEquals(ISLAND_H / 2f, ratio * (float) Math.hypot(ISLAND_W, ISLAND_H), EPS);
    }

    @Test
    public void windowStaysAUniformMiniatureUntilTheCropStarts() {
        IslandSession session = session(IslandPrefs.PROFILE_TABLE, 0f);
        IosProfile profile = IosProfile.load();
        float fraction = 0f;
        for (float f = 0f; f <= 1f; f += 0.01f) {
            if (profile.crop.at(f) < 1e-3f) {
                fraction = f;
            }
        }
        float width = at(session, IslandSession.P_WIDTH, fraction);
        float height = at(session, IslandSession.P_HEIGHT, fraction);
        // Before the crop the visible source is the whole app: height / width == 2656 / 1220.
        assertEquals(SRC_H / SRC_W, height / width, 0.01f);
        assertTrue("window must already be shrinking", width < SRC_W && width > ISLAND_W);
    }

    @Test
    public void topEdgeDipsThenReturnsLikeIos() {
        IslandSession session = session(IslandPrefs.PROFILE_TABLE, 0f);
        float maxTop = Float.MIN_VALUE;
        for (float fraction = 0f; fraction <= 1f; fraction += 0.02f) {
            float t = top(session, fraction);
            // The top edge may slip a few pixels above the screen while the window is cropped to
            // the island aspect; on iOS that part is hidden behind the island.
            assertTrue("top left the screen at " + fraction + ": " + t, t >= -SRC_H * 0.005f);
            maxTop = Math.max(maxTop, t);
        }
        // iOS: the top edge first moves down (≈79 px of 1280) and then comes back to the island.
        assertTrue("top edge never dipped: " + maxTop, maxTop >= ISLAND_TOP + 60f);
        assertEquals(ISLAND_TOP, top(session, 1f), EPS);
    }

    @Test
    public void radiusOnScreenConvergesToTheIslandRadius() {
        IslandSession session = session(IslandPrefs.PROFILE_TABLE, 0f);
        float previous = Float.MAX_VALUE;
        for (float fraction = 0f; fraction <= 1f; fraction += 0.05f) {
            float width = at(session, IslandSession.P_WIDTH, fraction);
            float height = at(session, IslandSession.P_HEIGHT, fraction);
            float radius = at(session, IslandSession.P_RADIUS_RATIO, fraction)
                    * (float) Math.hypot(width, height);
            float remaining = Math.abs(radius - ISLAND_H / 2f);
            assertTrue("radius moved away from the island radius at " + fraction,
                    remaining <= previous + EPS);
            previous = remaining;
        }
    }

    @Test
    public void windowStaysOpaqueUntilItIsBehindThePill() {
        IslandSession session = session(IslandPrefs.PROFILE_TABLE, 0f);
        for (int frame = 0; frame < 10; frame++) {
            float fraction = frame / 10f;
            assertEquals("alpha changed at " + fraction, 1f,
                    at(session, IslandSession.P_ALPHA, fraction), 1e-4f);
        }
        assertEquals(0f, at(session, IslandSession.P_ALPHA, 1f), 1e-4f);
    }

    @Test
    public void nativeAlphaFadesWithTheWindow() {
        IslandSession session = new IslandSession(new Object(), new Object(), IosProfile.load(),
                IslandPrefs.PROFILE_TABLE, 1f, SRC_W,
                SRC_W / 2f, SRC_H / 2f, SRC_W, SRC_H, 90f, 1f,
                ISLAND_CX, ISLAND_CY, ISLAND_W, ISLAND_H, ISLAND_H / 2f,
                0f, 0f, 0f, 0f, 0f, 0f, true);
        float alpha = at(session, IslandSession.P_ALPHA, 0.5f);
        assertTrue("native alpha should already be fading: " + alpha, alpha < 0.9f && alpha > 0f);
        assertEquals(0f, at(session, IslandSession.P_ALPHA, 1f), 1e-4f);
    }

    @Test
    public void springProfileFollowsTheAnalyticSpring() {
        IslandSession session = session(IslandPrefs.PROFILE_SPRING, 0f);
        IosProfile profile = IosProfile.load();
        session.value(IslandSession.P_WIDTH, 1_000L);
        float durationMs = session.clockDurationMs();
        float width = session.value(IslandSession.P_WIDTH, 1_000L + (long) (durationMs * 0.5f));
        float progress = (width - SRC_W) / (ISLAND_W - SRC_W);
        float expected = profile.spring.progress(durationMs / 1000f * 0.5f, 0.0);
        assertEquals(expected, progress, 0.01f);
    }

    @Test
    public void initialVelocityIsHonouredInTableMode() {
        IslandSession calm = session(IslandPrefs.PROFILE_TABLE, 0f);
        IslandSession flicked = session(IslandPrefs.PROFILE_TABLE, -6000f);
        float calmWidth = at(calm, IslandSession.P_WIDTH, 0.05f);
        float flickedWidth = at(flicked, IslandSession.P_WIDTH, 0.05f);
        assertTrue("a fast inward flick must shrink faster early on",
                flickedWidth < calmWidth - 1f);
        // The correction has to vanish by the end so both land on the island.
        assertEquals(ISLAND_W, at(flicked, IslandSession.P_WIDTH, 1f), EPS);
    }

    @Test
    public void phaseAlignmentContinuesFromAShrunkenHandOff() {
        float width0 = SRC_W * 0.8f;
        float height0 = SRC_H * 0.8f;
        float centerY0 = 1250f;
        IslandSession session = new IslandSession(new Object(), new Object(), IosProfile.load(),
                IslandPrefs.PROFILE_TABLE, 1f, SRC_W,
                SRC_W / 2f, centerY0, width0, height0, 70f, 1f,
                ISLAND_CX, ISLAND_CY, ISLAND_W, ISLAND_H, ISLAND_H / 2f,
                0f, 0f, 0f, 0f, 0f, 0f, false);
        assertTrue("phase should be past the start of the iOS curve", session.phase() > 0.1f);
        assertTrue("remaining time must be shorter than the full iOS duration",
                session.clockDurationMs() < IosProfile.load().durationMs - 20f);
        assertEquals(width0, session.value(IslandSession.P_WIDTH, 1_000L), EPS);
        assertEquals(height0, session.value(IslandSession.P_HEIGHT, 1_000L), EPS);
        assertEquals(centerY0, session.value(IslandSession.P_CENTER_Y, 1_000L), EPS);
        assertEquals(ISLAND_W, at(session, IslandSession.P_WIDTH, 1f), EPS);
        assertEquals(ISLAND_H, at(session, IslandSession.P_HEIGHT, 1f), EPS);
        assertEquals(ISLAND_CY, at(session, IslandSession.P_CENTER_Y, 1f), EPS);
    }
}
