package dev.island.iosanim.hooks;

import android.graphics.Rect;
import android.os.SystemClock;

import dev.island.iosanim.anim.Curve;
import dev.island.iosanim.anim.IosProfile;
import dev.island.iosanim.anim.SpringModel;
import dev.island.iosanim.config.IslandPrefs;

/**
 * One app→island animation. The session owns the whole geometry model: every frame it turns the
 * elapsed time into the six values FOLME writes onto {@code DynamicWindowAnimator}
 * (centerX, centerY, width, height, radiusRatio, alpha).
 *
 * <p>The model follows what the iOS reference shows, which differs from HyperOS' native behaviour
 * in one structural way: the window stays a uniformly scaled miniature of the app for most of the
 * flight and is cropped to the island aspect only near the end, instead of the window height
 * being spring-driven from the first frame. The window is described by its <em>centre</em> and
 * its scale, because on iOS the centre rises more slowly than the window shrinks, so the top edge
 * first moves down and then comes back up to the island.
 *
 * <p><b>Table profile.</b> The measured iOS curves are replayed from the point the window was
 * handed over. If the window is already smaller than the task, the session finds the matching
 * phase on the iOS width curve, starts there and compresses the remainder into the remaining iOS
 * time; every other property is remapped so the first frame still reproduces the exact hand-off
 * state. The gesture velocity reported by the launcher is blended into the first ~80 ms so the
 * motion does not change speed at the hand-off.
 *
 * <p><b>Spring profile.</b> Each property follows an analytic spring (same ζ / response
 * parameterization as iOS and FOLME) from the hand-off state with the reported initial velocity.
 */
final class IslandSession {

    static final int P_CENTER_X = 0;
    static final int P_CENTER_Y = 1;
    static final int P_WIDTH = 2;
    static final int P_HEIGHT = 3;
    static final int P_RADIUS_RATIO = 4;
    static final int P_ALPHA = 5;
    private static final int PROPERTY_COUNT = 6;

    /** Seconds over which a mismatch between the real and the tabulated initial velocity decays. */
    private static final float VELOCITY_BLEND_SECONDS = 0.08f;
    private static final float MIN_DURATION_MS = 80f;
    /** The iOS window ends narrower than the island (progress ≈ 1.14), so allow overshoot. */
    private static final float MAX_PROGRESS = 1.25f;

    final Object controller;
    final Object animator;
    final long createdUptime;
    final long expireUptime;

    private final IosProfile profile;
    private final int mode;
    private final float durationMs;
    private final SpringModel spring;
    private final boolean nativeAlpha;

    private final float sourceWidth;
    private final float w0, h0, left0, centerY0, radius0, alpha0;
    private final float w1, h1, left1, centerY1, radius1;
    private final float velocityW, velocityLeft, velocityCenterY, velocityRadius;
    private final float cropStartProgress;
    private final float alphaFadeStartProgress;

    /** Normalized time on the iOS curve at which the hand-off happened (table profile). */
    private final float phase;
    private final float baseWidth, baseLeft, baseCenterY, baseRadius, baseCrop, baseAlpha;

    private long startUptime;
    private long lastFrameUptime = -1L;
    private final float[] frame = new float[PROPERTY_COUNT];

    IslandSession(Object controller, Object animator, IosProfile profile, int mode,
                  float durationScale, float sourceWidth,
                  float centerX0, float centerY0, float width0, float height0,
                  float radius0, float alpha0,
                  float centerX1, float centerY1, float width1, float height1, float radius1,
                  float velocityCenterX, float velocityCenterY, float velocityWidth,
                  float velocityHeight, float velocityRadiusRatio, float velocityAlpha,
                  boolean nativeAlpha) {
        this.controller = controller;
        this.animator = animator;
        this.profile = profile;
        this.mode = mode;
        this.spring = profile.spring;
        this.nativeAlpha = nativeAlpha;
        this.sourceWidth = sourceWidth;
        this.w0 = width0;
        this.h0 = height0;
        this.left0 = centerX0 - width0 / 2f;
        this.centerY0 = centerY0;
        this.radius0 = radius0;
        this.alpha0 = alpha0;
        this.w1 = width1;
        this.h1 = height1;
        this.left1 = centerX1 - width1 / 2f;
        this.centerY1 = centerY1;
        this.radius1 = radius1;
        this.velocityW = velocityWidth;
        this.velocityLeft = velocityCenterX;
        this.velocityCenterY = velocityCenterY;
        this.velocityRadius = velocityRadiusRatio;
        this.cropStartProgress = profile.cropStartProgress;
        this.alphaFadeStartProgress = profile.alphaFadeStartProgress;

        if (mode == IslandPrefs.PROFILE_SPRING) {
            float base = (float) (profile.spring.settleSeconds(0.004, 0.0) * 1000.0);
            this.phase = 0f;
            this.baseWidth = this.baseLeft = this.baseCenterY = 0f;
            this.baseRadius = this.baseCrop = this.baseAlpha = 0f;
            this.durationMs = Math.max(MIN_DURATION_MS, base * durationScale);
        } else {
            // Where on the iOS width curve is the window right now?
            float span = width1 - sourceWidth;
            float start = sourceWidth > 0f && Math.abs(span) > 1f
                    ? clamp((width0 - sourceWidth) / span, 0f, 0.9f)
                    : 0f;
            this.phase = profile.width.inverse(start);
            this.baseWidth = profile.width.at(phase);
            this.baseLeft = profile.left.at(phase);
            this.baseCenterY = profile.centerY.at(phase);
            this.baseRadius = profile.radius.at(phase);
            this.baseCrop = profile.crop.at(phase);
            this.baseAlpha = profile.alphaFade.at(phase);
            this.durationMs = Math.max(MIN_DURATION_MS,
                    profile.durationMs * (1f - phase) * durationScale);
        }
        this.createdUptime = SystemClock.uptimeMillis();
        this.expireUptime = createdUptime + (long) (durationMs * 3f) + 2000L;
    }

    boolean isExpired(long now) {
        return now > expireUptime;
    }

    /** Duration the FOLME clock has to run for, so the hand-off happens when the model is done. */
    float clockDurationMs() {
        return durationMs;
    }

    /** Normalized time on the iOS curve at which this session started (0 = full-screen). */
    float phase() {
        return phase;
    }

    /** Returns the value for {@code property} at {@code now}. */
    float value(int property, long now) {
        if (startUptime == 0L) {
            startUptime = now;
        }
        if (now != lastFrameUptime) {
            compute(now);
            lastFrameUptime = now;
        }
        return frame[property];
    }

    private void compute(long now) {
        float elapsedMs = Math.max(0L, now - startUptime);
        float t = Math.min(1f, elapsedMs / durationMs);
        float tSeconds = elapsedMs / 1000f;

        float progressWidth;
        float progressLeft;
        float progressCenterY;
        float progressRadius;
        float cropProgress;
        float alphaFade;
        if (mode == IslandPrefs.PROFILE_SPRING) {
            progressWidth = springProgress(tSeconds, velocityW, w1 - w0);
            progressLeft = springProgress(tSeconds, velocityLeft, left1 - left0);
            progressCenterY = springProgress(tSeconds, velocityCenterY, centerY1 - centerY0);
            progressRadius = springProgress(tSeconds, velocityRadius, radius1 - radius0);
            cropProgress = clamp01((progressWidth - cropStartProgress) / (1f - cropStartProgress));
            alphaFade = nativeAlpha ? clamp01(progressWidth) : fade(progressWidth);
        } else {
            progressWidth = tableProgress(profile.width, baseWidth, t, tSeconds, velocityW,
                    w1 - w0);
            progressLeft = tableProgress(profile.left, baseLeft, t, tSeconds, velocityLeft,
                    left1 - left0);
            progressCenterY = tableProgress(profile.centerY, baseCenterY, t, tSeconds,
                    velocityCenterY, centerY1 - centerY0);
            progressRadius = tableProgress(profile.radius, baseRadius, t, tSeconds, velocityRadius,
                    radius1 - radius0);
            cropProgress = clamp01(remap(profile.crop, baseCrop, t));
            alphaFade = nativeAlpha ? clamp01(progressWidth) : clamp01(remap(profile.alphaFade,
                    baseAlpha, t));
        }

        float width = lerp(w0, w1, progressWidth);
        float scale = sourceWidth > 0f ? width / sourceWidth : 1f;
        // Height in source pixels that is visible at the start and at the end. The window is
        // scaled by the width and cropped from the top, so the visible source height is what
        // turns the miniature app window into the island's aspect ratio.
        float cropStart = sourceWidth > 0f && w0 > 0f ? h0 * sourceWidth / w0 : h0;
        float cropEnd = sourceWidth > 0f && w1 > 0f ? sourceWidth * h1 / w1 : h1;
        float height = scale * lerp(cropStart, cropEnd, cropProgress);

        float left = lerp(left0, left1, progressLeft);
        float centerY = lerp(centerY0, centerY1, progressCenterY);
        float top = centerY - height / 2f;
        // The top edge may never rise above where the window started, and once the window is
        // cropped to the island aspect it may not rise above the island either: on iOS that part
        // is hidden behind the island, on HyperOS it would show as a sliver above it.
        float topEnd = centerY1 - h1 / 2f;
        float topFloor = cropProgress > 0f ? topEnd : Math.min(centerY0 - h0 / 2f, topEnd);
        if (top < topFloor) {
            top = topFloor;
            centerY = top + height / 2f;
        }
        float radius = lerp(radius0, radius1, progressRadius);
        float diagonal = (float) Math.hypot(width, height);

        frame[P_CENTER_X] = left + width / 2f;
        frame[P_CENTER_Y] = centerY;
        frame[P_WIDTH] = width;
        frame[P_HEIGHT] = height;
        frame[P_RADIUS_RATIO] = diagonal > 0f ? radius / diagonal : 0f;
        frame[P_ALPHA] = alpha0 + (0f - alpha0) * alphaFade;
    }

    /** Fade progress for the spring profile; a start of 1 means the window never fades. */
    private float fade(float progressWidth) {
        if (alphaFadeStartProgress >= 1f) {
            return 0f;
        }
        return clamp01((progressWidth - alphaFadeStartProgress)
                / (1f - alphaFadeStartProgress));
    }

    /** Curve value for session time {@code t}, shifted so the hand-off phase maps to 0. */
    private float remap(Curve curve, float base, float t) {
        float remaining = 1f - base;
        if (remaining < 1e-3f) {
            return 1f;
        }
        float u = phase + t * (1f - phase);
        return (curve.at(u) - base) / remaining;
    }

    private float springProgress(float tSeconds, float velocity, float delta) {
        double initial = Math.abs(delta) > 1e-3f ? velocity / delta : 0.0;
        float progress = spring.progress(tSeconds, initial);
        return clamp(progress, -0.05f, MAX_PROGRESS);
    }

    /**
     * Tabulated progress from the hand-off phase to the end, corrected so the first derivative
     * matches the gesture velocity the launcher reported. The correction fades out towards the
     * end so the curve still lands on its final value.
     */
    private float tableProgress(Curve curve, float base, float t, float tSeconds, float velocity,
                                float delta) {
        float remaining = 1f - base;
        if (remaining < 1e-3f) {
            return 1f;
        }
        float u = phase + t * (1f - phase);
        float value = (curve.at(u) - base) / remaining;
        float durationSeconds = durationMs / 1000f;
        float ahead = (curve.at(phase + 0.02f * (1f - phase)) - base) / remaining;
        float slope = durationSeconds > 0f ? ahead / (0.02f * durationSeconds) : 0f;
        float initial = Math.abs(delta) > 1e-3f ? velocity / delta : slope;
        float correction = (initial - slope) * VELOCITY_BLEND_SECONDS
                * (1f - (float) Math.exp(-tSeconds / VELOCITY_BLEND_SECONDS))
                * (1f - t) * (1f - t);
        return clamp(value + correction, 0f, MAX_PROGRESS);
    }

    private static float lerp(float from, float to, float progress) {
        return from + (to - from) * progress;
    }

    private static float clamp01(float value) {
        return clamp(value, 0f, 1f);
    }

    private static float clamp(float value, float min, float max) {
        return value < min ? min : Math.min(value, max);
    }

    String describe() {
        return "mode=" + (mode == IslandPrefs.PROFILE_SPRING ? "spring" : "table")
                + " duration=" + Math.round(durationMs) + "ms"
                + " phase=" + String.format(java.util.Locale.US, "%.3f", phase)
                + " start=" + Math.round(w0) + "x" + Math.round(h0)
                + "@(" + Math.round(left0) + "," + Math.round(centerY0 - h0 / 2f) + ")"
                + " end=" + Math.round(w1) + "x" + Math.round(h1)
                + "@(" + Math.round(left1) + "," + Math.round(centerY1 - h1 / 2f) + ")"
                + " radius=" + Math.round(radius0) + "->" + Math.round(radius1)
                + " sourceWidth=" + Math.round(sourceWidth);
    }

    /** Source rect helper for callers that need the task bounds. */
    static float rectWidth(Rect rect) {
        return rect == null ? 0f : rect.width();
    }
}
