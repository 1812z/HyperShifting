package dev.island.iosanim.anim;

import dev.island.iosanim.anim.IslandMetaballMath.PillRect;

/** Compact-to-pair motion, in unscaled milliseconds and relative to the native end bounds. */
public final class IslandSplitMotion {
    public static final int DURATION_MS = 560;
    private static final float REVEAL_START_MS = 118f;
    private static final float DESKTOP_LEAD_LIMIT_MS = 72f;
    private static final float DESKTOP_SEED_PHASE = 68f;
    private static final float DESKTOP_ABSORBED_PHASE = 108f;
    private static final float DESKTOP_WAIT_PHASE = 120f;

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

    // Directional impact recoil & vertical Q-thud curves matching IslandSingleAppearMotion.
    private static final Curve RECOIL = Curve.of(
            0.000f, -0.340f, -0.780f, -1.000f, -0.880f, -0.560f,
            -0.200f, 0.080f, 0.175f, 0.145f, 0.075f, 0.025f, 0.000f);
    private static final Curve IMPACT_DY = Curve.of(
            0.000f, 0.420f, 0.900f, 1.000f, 0.760f, 0.380f,
            0.040f, -0.160f, -0.180f, -0.100f, -0.030f, 0.000f, 0.000f);

    public final PillRect main, small;
    public final float mainReveal, smallReveal, outgoingAlpha;
    public final float impactDx, impactDy;

    public IslandSplitMotion(float ms, PillRect start, PillRect big, PillRect end) {
        this(ms, start, big, end, 0f);
    }

    public IslandSplitMotion(float ms, PillRect start, PillRect big, PillRect end, float side) {
        this(ms, start, big, end, side, true);
    }

    public IslandSplitMotion(float ms, PillRect start, PillRect big, PillRect end, float side,
            boolean horizontalFollow) {
        float h = big.height();
        float settle = smooth(ms, 0, 148);
        float tuck = Math.min(.90f * h, big.width() * .22f);
        float clampedSide = Float.isFinite(side) ? Math.max(-1f, Math.min(1f, side)) : 0f;
        float shapedSide = clampedSide == 0f ? 0f
                : Math.copySign((float) Math.pow(Math.abs(clampedSide), 0.65f), clampedSide);
        float mag = Math.abs(shapedSide);
        float u = ms / 540f;
        impactDx = horizontalFollow ? shapedSide * 0.135f * big.width() * RECOIL.at(u) : 0f;
        impactDy = mag * 0.040f * h * IMPACT_DY.at(u);

        float left = mix(start.left, big.left, settle) + tuck * LEFT.at(u) + impactDx;
        float right = mix(start.right, big.right, settle) + impactDx;
        float height = mix(start.height(), h, settle) + (0.18f + 0.02f * mag) * h * HEIGHT.at(ms / 360f);
        float y = mix(start.centerY(), big.centerY(), settle) + impactDy;
        main = new PillRect(left, y - height / 2, right, y + height / 2, height / 2, 1);

        float bud = ms - 68f;
        float travel = TRAVEL.at(bud / 340f);
        float size = SIZE.at(bud / 300f);
        float followDecay = 1f - 0.55f * smooth(ms, 140f, 380f);
        float smallDx = impactDx * followDecay;
        float smallDy = impactDy * followDecay;
        float x = mix(right - .34f * end.width(), end.centerX() + smallDx, travel);
        float halfW = end.width() * size / 2;
        if (bud > 140f && x - halfW < right + 4f) {
            x = right + 4f + halfW;
        }
        float cy = mix(y, end.centerY() + smallDy, Math.min(1, travel));
        float halfH = end.height() * size / 2;
        small = new PillRect(x - halfW, cy - halfH, x + halfW, cy + halfH,
                Math.min(halfW, halfH), bud <= 0 ? 0 : 1);
        outgoingAlpha = 1f - smooth(ms, 0f, 68f);
        smallReveal = smooth(ms, REVEAL_START_MS, 301);
        mainReveal = smooth(ms, 224, 475);
    }

    public static float timeAtDesktopHandoff(float elapsedMs, float scale) {
        // Compress the initial tuck and bud emergence when Home has already reached the cutout.
        // Ease back to the selected rate before content reveal and the rebound.
        float leadMs = Math.min(REVEAL_START_MS * scale, DESKTOP_LEAD_LIMIT_MS);
        float remaining = 1f - Math.min(1f, elapsedMs / leadMs);
        float advance = REVEAL_START_MS - leadMs / scale;
        return elapsedMs / scale + advance * (1f - remaining * remaining);
    }

    public record DesktopTimeline(long startsAt, int leadMs) {
        public float phaseAt(long now) {
            float elapsed = Math.max(0L, now - startsAt);
            float rate = (DESKTOP_ABSORBED_PHASE - DESKTOP_SEED_PHASE) / Math.max(1, leadMs);
            if (elapsed <= leadMs) return DESKTOP_SEED_PHASE + elapsed * rate;
            // Late views can still advance the rim without detaching the incoming shape.
            float late = (elapsed - leadMs) * rate;
            float room = DESKTOP_WAIT_PHASE - DESKTOP_ABSORBED_PHASE;
            return DESKTOP_ABSORBED_PHASE + room * late / (room + late);
        }

        public DesktopContinuation handoff(long now, float scale) {
            float elapsed = Math.max(0L, now - startsAt);
            float rate = (DESKTOP_ABSORBED_PHASE - DESKTOP_SEED_PHASE) / Math.max(1, leadMs);
            float room = DESKTOP_WAIT_PHASE - DESKTOP_ABSORBED_PHASE;
            float ratio = room / (room + Math.max(0f, elapsed - leadMs) * rate);
            return new DesktopContinuation(now, phaseAt(now), rate * ratio * ratio, 1f / scale);
        }
    }

    public record DesktopContinuation(long startsAt, float startPhase, float initialRate, float rate) {
        private static final float RATE_RAMP_MS = 72f;

        public float phaseAt(long now) {
            float elapsed = Math.max(0L, now - startsAt);
            float t = Math.min(1f, elapsed / RATE_RAMP_MS);
            // Integrate a smooth change of rate so neither phase nor velocity jumps at takeover.
            float ramp = t * t * t * (1f - .5f * t);
            return startPhase + initialRate * Math.min(elapsed, RATE_RAMP_MS)
                    + (rate - initialRate) * RATE_RAMP_MS * ramp
                    + rate * Math.max(0f, elapsed - RATE_RAMP_MS);
        }

        public float release(float phase) {
            return smooth(phase, startPhase, Math.max(156f, startPhase + 56f));
        }
    }

    public static PillRect desktopBud(float phase, PillRect main, PillRect target, float extension) {
        float grow = Math.max(0f, Math.min(1f, (phase - DESKTOP_SEED_PHASE) / 68f));
        float right = main.right + extension * grow;
        float height = mix(.26f, .58f, grow) * target.height();
        return new PillRect(right - mix(.48f, .62f, grow) * target.width(), main.centerY() - height / 2f,
                right, main.centerY() + height / 2f, height / 2f, 1f);
    }

    public static PillRect desktopSmall(float phase, PillRect main, PillRect seedTarget, float extension,
            IslandSplitMotion motion, float release) {
        if (release >= 1f) return motion.small;
        PillRect bud = desktopBud(phase, main, seedTarget, extension);
        float dx = main.right - motion.main.right;
        float dy = main.centerY() - motion.main.centerY();
        float right = Math.max(bud.right, mix(bud.right, motion.small.right + dx, release));
        return new PillRect(right - mix(bud.width(), motion.small.width(), release),
                mix(bud.top, motion.small.top + dy, release), right,
                mix(bud.bottom, motion.small.bottom + dy, release),
                mix(bud.cornerRadius, motion.small.cornerRadius, release), 1f);
    }

    public static PillRect desktopMain(PillRect start, PillRect moving, float release) {
        if (release >= 1f) return moving;
        float top = mix(start.top, moving.top, release);
        float bottom = mix(start.bottom, moving.bottom, release);
        return new PillRect(mix(start.left, moving.left, release), top,
                mix(start.right, moving.right, release), bottom, (bottom - top) * .5f, 1f);
    }

    private static float mix(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float smooth(float time, float start, float end) {
        float t = Math.max(0, Math.min(1, (time - start) / (end - start)));
        return t * t * (3 - 2 * t);
    }
}
