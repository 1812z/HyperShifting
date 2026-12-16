package dev.island.iosanim.anim;

import dev.island.iosanim.anim.IslandMetaballMath.PillRect;

/** Shared open phase contract: the app waits only for a prepared notification gather. */
public final class NotificationOpenGatherMotion {
    private NotificationOpenGatherMotion() {}

    // Keep with kNotificationGatherMs in open_motion.cpp.
    public static final float GATHER_MS = 150f;

    public static float durationMs(float openScale) {
        return GATHER_MS * (Float.isFinite(openScale) && openScale > 0f ? openScale : 1f);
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
        if (width >= expanded.width() || height >= expanded.height()) {
            width = Math.min(expanded.width() * .84f, 132f * density);
            height = Math.min(expanded.height() * .84f, 36f * density);
        }
        float cx = Math.max(expanded.left + width * .5f,
                Math.min(expanded.right - width * .5f, valid(compact) ? compact.centerX() : expanded.centerX()));
        float top = valid(compact) ? Math.min(compact.top, expanded.top) : expanded.top;
        return new PillRect(cx - width / 2f, top, cx + width / 2f, top + height, height / 2f, 1f);
    }

    public static PillRect sample(PillRect start, PillRect end, float elapsed, float duration) {
        float t = Math.min(1f, Math.max(0f, elapsed / duration));
        float p = t * t * (3f - 2f * t);
        float fade = Math.max(0f, (t - .8f) / .2f);
        return new PillRect(mix(start.left, end.left, p), mix(start.top, end.top, p),
                mix(start.right, end.right, p), mix(start.bottom, end.bottom, p),
                mix(start.cornerRadius, end.cornerRadius, p), 1f - fade * fade);
    }

    private static float mix(float start, float end, float alpha) {
        return start + (end - start) * alpha;
    }
}
