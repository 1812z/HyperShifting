package dev.island.iosanim.hooks;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderNode;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.WindowManager;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicReference;

import dev.island.iosanim.anim.IslandMetaballMath.PillRect;
import dev.island.iosanim.anim.NotificationOpenGatherMotion;

/** Presents the outgoing card only; the plugin still commits all visibility and app state. */
final class NotificationOpenGather {
    private static final long MAX_PREPARE_AGE_MS = 750L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicReference<Capture> pending = new AtomicReference<>();

    static final class Capture {
        final WeakReference<View> window, owner;
        final String packageName;
        final long preparedAt;
        final RenderNode recording;
        final PillRect start, end;
        final RectF drawRect = new RectF();
        final Path clip = new Path();
        volatile NotificationOpenGatherMotion.Timeline timeline;
        boolean openEvent; // Main thread only.
        boolean nativeCollapse; // Main thread only.
        volatile long nativeCollapseStartedNs;
        boolean playing; // Main thread only.

        Capture(View window, View owner, String packageName, long now, RenderNode recording,
                PillRect start, PillRect end) {
            this.window = new WeakReference<>(window);
            this.owner = new WeakReference<>(owner);
            this.packageName = packageName;
            this.preparedAt = now;
            this.recording = recording;
            this.start = start;
            this.end = end;
        }
    }

    boolean prepare(View window, View owner, View container, String packageName, PillRect drawn,
            Rect compact) {
        cancel();
        if (window.getRootView().getLayoutParams() instanceof WindowManager.LayoutParams lp
                && (lp.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0) return false;
        if (packageName.isEmpty() || !ValueAnimator.areAnimatorsEnabled() || !window.isHardwareAccelerated()
                || !window.isShown() || !owner.isShown() || container.getWidth() <= 0
                || container.getHeight() <= 0 || !NotificationOpenGatherMotion.valid(drawn)
                || drawn.alpha < .5f) return false;
        int left = Math.round(drawn.left), top = Math.round(drawn.top);
        int width = Math.round(drawn.width()), height = Math.round(drawn.height());
        if (width < 2 || height < 2 || width > window.getWidth() || height > window.getHeight()) {
            return false;
        }
        float density = window.getResources().getDisplayMetrics().density;
        PillRect end = NotificationOpenGatherMotion.compactTarget(drawn, compact == null ? null
                : new PillRect(compact.left, compact.top, compact.right, compact.bottom, 0f, 1f), density);
        if (end == null) return false;
        RenderNode node = new RenderNode("IslandNotificationOpenGather");
        node.setPosition(0, 0, width, height);
        int[] origin = new int[2];
        int[] containerPosition = new int[2];
        window.getLocationInWindow(origin);
        container.getLocationInWindow(containerPosition);
        Canvas recording = node.beginRecording(width, height);
        try {
            recording.translate(containerPosition[0] - origin[0] - left,
                    containerPosition[1] - origin[1] - top);
            container.draw(recording);
        } finally {
            node.endRecording();
        }
        if (!node.hasDisplayList()) return false;
        Capture capture = new Capture(window, owner, packageName, SystemClock.uptimeMillis(), node,
                new PillRect(left, top, left + width, top + height, Math.min(28f * density, height * .5f), 1f),
                end);
        pending.set(capture);
        main.postDelayed(() -> {
            if (!capture.playing) cancel(capture);
        }, MAX_PREPARE_AGE_MS);
        return true;
    }

    Capture preparedCapture() {
        Capture capture = pending.get();
        return capture != null && SystemClock.uptimeMillis() - capture.preparedAt <= MAX_PREPARE_AGE_MS
                && capture.window.get() != null && capture.owner.get() != null ? capture : null;
    }

    void accept(Capture capture, NotificationOpenGatherMotion.Timeline timeline) {
        if (preparedCapture() != capture || capture.timeline != null) return;
        capture.timeline = timeline;
        main.post(() -> startIfReady(capture));
    }

    void useNativeCollapse(View owner) {
        Capture capture = preparedCapture();
        if (capture != null && capture.owner.get() == owner) {
            capture.nativeCollapse = true;
            capture.nativeCollapseStartedNs = System.nanoTime();
        }
    }

    boolean onNativeOpen(View owner) {
        Capture capture = preparedCapture();
        if (capture == null || capture.owner.get() != owner || capture.nativeCollapse) return false;
        capture.openEvent = true;
        startIfReady(capture);
        return true;
    }

    private void startIfReady(Capture capture) {
        NotificationOpenGatherMotion.Timeline timeline = capture.timeline;
        if (preparedCapture() != capture || timeline == null || !capture.openEvent
                || capture.nativeCollapse || capture.playing) return;
        long remainingNs = timeline.revealNs() - System.nanoTime();
        if (remainingNs <= 0L) {
            cancel(capture);
            return;
        }
        View window = capture.window.get();
        if (window == null || !window.isAttachedToWindow()) {
            cancel(capture);
            return;
        }
        capture.playing = true;
        window.invalidate();
        main.postDelayed(() -> cancel(capture), (remainingNs + 999_999L) / 1_000_000L);
    }

    void draw(Object host, Canvas canvas) {
        Capture capture = pending.get();
        if (capture == null || !capture.playing || capture.window.get() != host) return;
        NotificationOpenGatherMotion.Timeline timeline = capture.timeline;
        if (timeline == null) return;
        View window = (View) host;
        float elapsed = timeline.elapsedMsAt(System.nanoTime());
        if (!canvas.isHardwareAccelerated() || !window.isAttachedToWindow()
                || elapsed >= timeline.totalMs()) {
            cancel(capture);
            return;
        }
        PillRect pose = NotificationOpenGatherMotion.sample(capture.start, capture.end,
                elapsed, timeline.gatherMs());
        capture.drawRect.set(pose.left, pose.top, pose.right, pose.bottom);
        capture.clip.rewind();
        capture.clip.addRoundRect(capture.drawRect, pose.cornerRadius, pose.cornerRadius, Path.Direction.CW);
        int save = canvas.save();
        try {
            canvas.clipPath(capture.clip);
            canvas.translate(pose.left, pose.top);
            canvas.scale(pose.width() / capture.start.width(), pose.height() / capture.start.height());
            capture.recording.setAlpha(pose.alpha);
            canvas.drawRenderNode(capture.recording);
        } finally {
            canvas.restoreToCount(save);
        }
        window.postInvalidateOnAnimation();
    }

    void cancel() {
        Capture capture = pending.get();
        if (capture != null) cancel(capture);
    }

    private void cancel(Capture capture) {
        if (pending.compareAndSet(capture, null)) {
            View window = capture.window.get();
            if (window != null) window.postInvalidateOnAnimation();
        }
    }
}
