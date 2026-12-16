package dev.island.iosanim.anim;

import dev.island.iosanim.anim.IslandMetaballMath.PillRect;

/** Shared open phase contract: the app waits only for a prepared notification gather. */
public final class NotificationOpenGatherMotion {
    private NotificationOpenGatherMotion() {}

    // Keep with kNotificationGatherMs in open_motion.cpp.
    public static final float GATHER_MS = 150f;
    // Leave time for the real app reveal before Home releases the transition leash.
    public static final float MAX_GATHER_MS = 205f;
    public static final float TERMINAL_FADE_MS = 16f;
    // Both processes use CLOCK_MONOTONIC. Allow the posted SystemUI draw to reach the next VSYNC.
    public static final long PREPARE_DRAW_NS = 24_000_000L;

    public record Timeline(long startNs, float gatherMs) {
        public float elapsedMsAt(long nowNs) {
            return (nowNs - startNs) / 1_000_000f;
        }

        public float totalMs() {
            return gatherMs + TERMINAL_FADE_MS;
        }

        public long revealNs() {
            return startNs + Math.round(totalMs() * 1_000_000d);
        }
    }

    public static float durationMs(float openScale) {
        return Math.min(MAX_GATHER_MS,
                GATHER_MS * (Float.isFinite(openScale) && openScale > 0f ? openScale : 1f));
    }

    public static boolean valid(PillRect rect) {
        return rect != null && Float.isFinite(rect.left) && Float.isFinite(rect.right)
                && Float.isFinite(rect.top) && Float.isFinite(rect.bottom)
                && rect.width() > 0f && rect.height() > 0f;
    }

    public static PillRect compactTarget(PillRect expanded, PillRect compact, float density) {
        if (!valid(expanded) || !Float.isFinite(density) || density <= 0f) return null;
        float width = valid(compact) ? compact.width() : 132f * density;
        float height = valid(compact) ? compact.height() : 36f * density;
        // A wide neighbouring big island isn't the notification's compact visual target.
        width = Math.min(width, expanded.width() * .64f);
        height = Math.min(height, expanded.height() * .64f);
        float cx = Math.max(expanded.left + width * .5f,
                Math.min(expanded.right - width * .5f, valid(compact) ? compact.centerX() : expanded.centerX()));
        float top = valid(compact) ? Math.min(compact.top, expanded.top) : expanded.top;
        return new PillRect(cx - width / 2f, top, cx + width / 2f, top + height, height / 2f, 1f);
    }

    public static PillRect sample(PillRect start, PillRect end, float elapsed, float duration) {
        float t = Math.min(1f, Math.max(0f, elapsed / duration));
        float p = t * t * (3f - 2f * t);
        // Keep the notification fully opaque while gathering. Fade only at compact size,
        // before the native open renderer starts the incoming app and its own blur.
        float fade = Math.min(1f, Math.max(0f, (elapsed - duration) / TERMINAL_FADE_MS));
        return new PillRect(mix(start.left, end.left, p), mix(start.top, end.top, p),
                mix(start.right, end.right, p), mix(start.bottom, end.bottom, p),
                mix(start.cornerRadius, end.cornerRadius, p), 1f - fade * fade);
    }

    private static float mix(float start, float end, float alpha) {
        return start + (end - start) * alpha;
    }
}
