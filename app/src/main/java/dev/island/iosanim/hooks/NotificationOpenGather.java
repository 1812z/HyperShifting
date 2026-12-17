package dev.island.iosanim.hooks;

import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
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
    private final Paint imagePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    static final class Capture {
        final WeakReference<View> window, owner, root;
        final String packageName;
        final long preparedAt;
        volatile Bitmap pixels; // Written once, before the original view is hidden.
        final PillRect start, end;
        final RectF drawRect = new RectF();
        final Path clip = new Path();
        volatile NotificationOpenGatherMotion.Timeline timeline;
        final int offsetX, offsetY;
        Drawable visual; // Main thread only.
        int frames;
        boolean playing; // Main thread only.

        Capture(View window, View owner, View root, int offsetX, int offsetY,
                String packageName, long now, PillRect start, PillRect end) {
            this.window = new WeakReference<>(window);
            this.owner = new WeakReference<>(owner);
            this.root = new WeakReference<>(root);
            this.offsetX = offsetX;
            this.offsetY = offsetY;
            this.packageName = packageName;
            this.preparedAt = now;
            this.start = start;
            this.end = end;
        }
    }

    boolean prepare(View window, View owner, View container, String packageName, PillRect drawn,
            Rect compact) {
        cancel();
        View root = window.getRootView();
        if (root.getLayoutParams() instanceof WindowManager.LayoutParams lp
                && (lp.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0) return false;
        if (Build.VERSION.SDK_INT < 34 || packageName.isEmpty()
                || !ValueAnimator.areAnimatorsEnabled() || !window.isHardwareAccelerated()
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
        int[] origin = new int[2];
        int[] rootPosition = new int[2];
        root.getLocationInWindow(rootPosition);
        window.getLocationInWindow(origin);
        Rect crop = new Rect(origin[0] + left, origin[1] + top,
                origin[0] + left + width, origin[1] + top + height);
        Rect source = new Rect(rootPosition[0], rootPosition[1],
                rootPosition[0] + root.getWidth(), rootPosition[1] + root.getHeight());
        if (!source.contains(crop) || (long) width * height > 2_000_000L) return false;
        float radius = Math.min(Math.max(0f, drawn.cornerRadius), height * .5f);
        Capture capture = new Capture(window, owner, root, origin[0] - rootPosition[0],
                origin[1] - rootPosition[1], packageName, SystemClock.uptimeMillis(),
                new PillRect(left, top, left + width, top + height, radius, 1f), end);
        pending.set(capture);
        try {
            // PixelCopy freezes the already-composited SystemUI crop. A
            // RenderNode would still reference children mutated by stock hide.
            PixelCopy.Request request = PixelCopy.Request.Builder.ofWindow(window)
                    .setSourceRect(crop).build();
            PixelCopy.request(request, main::post, result -> {
                if (pending.get() != capture || !owner.isAttachedToWindow() || !owner.isShown()) return;
                if (result.getStatus() != PixelCopy.SUCCESS || !hasCardPixels(result.getBitmap())) {
                    SystemUiOpenTrace.note(SystemUiOpenTrace.Stage.GATHER_PIXELS_REJECTED);
                    cancel(capture);
                    return;
                }
                Bitmap pixels = result.getBitmap();
                pixels.prepareToDraw();
                capture.pixels = pixels;
                SystemUiOpenTrace.note(SystemUiOpenTrace.Stage.GATHER_PIXELS_READY);
            });
        } catch (RuntimeException failure) {
            cancel(capture);
            return false;
        }
        main.postDelayed(() -> {
            if (!capture.playing) cancel(capture);
        }, MAX_PREPARE_AGE_MS);
        return true;
    }

    Capture preparedCapture() {
        Capture capture = pending.get();
        return capture != null && capture.pixels != null
                && SystemClock.uptimeMillis() - capture.preparedAt <= MAX_PREPARE_AGE_MS
                && capture.window.get() != null && capture.owner.get() != null
                && capture.root.get() != null ? capture : null;
    }

    void accept(Capture capture, NotificationOpenGatherMotion.Timeline timeline) {
        if (preparedCapture() != capture || capture.timeline != null) return;
        capture.timeline = timeline;

    }

    boolean onNativeOpen(View owner) {
        Capture capture = preparedCapture();
        if (capture == null || capture.owner.get() != owner) return false;
        return startIfReady(capture);
    }

    private boolean startIfReady(Capture capture) {
        NotificationOpenGatherMotion.Timeline timeline = capture.timeline;
        if (preparedCapture() != capture || timeline == null) return false;
        if (capture.playing) return true;
        View root = capture.root.get();
        long remainingNs = timeline.revealNs() - System.nanoTime();
        if (remainingNs <= 0L || root == null || !root.isAttachedToWindow() || !root.isShown()) {
            cancel(capture);
            return false;
        }
        // Root overlay survives the owner being hidden by the original method.
        // No extra window or input target; SystemUI remains above the app leash.
        Drawable visual = new Drawable() {
            @Override public void draw(Canvas canvas) {
                try {
                    drawGather(capture, root, canvas);
                } catch (RuntimeException error) {
                    cancel(capture);
                }
            }
            @Override public void setAlpha(int alpha) {}
            @Override public void setColorFilter(ColorFilter filter) {}
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
        visual.setBounds(0, 0, root.getWidth(), root.getHeight());
        capture.visual = visual;
        capture.playing = true;
        try {
            root.getOverlay().add(visual);
        } catch (RuntimeException failure) {
            cancel(capture);
            return false;
        }
        root.postOnAnimation(new Runnable() {
            @Override public void run() {
                if (pending.get() != capture || !root.isAttachedToWindow()
                        || System.nanoTime() >= timeline.revealNs()) {
                    cancel(capture);
                    return;
                }
                visual.invalidateSelf();
                root.postOnAnimation(this);
            }
        });
        main.postDelayed(() -> cancel(capture), (remainingNs + 999_999L) / 1_000_000L + 32L);
        return true;
    }

    private static boolean hasCardPixels(Bitmap bitmap) {
        int[] samples = new int[13 * 7];
        int count = 0;
        for (int i = 1; i <= 7; ++i) {
            int y = bitmap.getHeight() * i / 8;
            for (int j = 2; j <= 14; ++j) {
                int x = bitmap.getWidth() * j / 16;
                samples[count++] = bitmap.getPixel(x, y);
            }
        }
        return NotificationOpenGatherMotion.hasVisibleCardDetail(samples);
    }

    private void drawGather(Capture capture, View root, Canvas canvas) {
        Bitmap pixels = capture.pixels;
        if (pending.get() != capture || pixels == null || !capture.playing
                || !canvas.isHardwareAccelerated()) return;
        NotificationOpenGatherMotion.Timeline timeline = capture.timeline;
        float elapsed = timeline.elapsedMsAt(System.nanoTime());
        if (!root.isAttachedToWindow() || elapsed >= timeline.totalMs()) return;
        PillRect pose = NotificationOpenGatherMotion.sample(capture.start, capture.end,
                elapsed, timeline.gatherMs());
        capture.drawRect.set(pose.left + capture.offsetX, pose.top + capture.offsetY,
                pose.right + capture.offsetX, pose.bottom + capture.offsetY);
        capture.clip.rewind();
        capture.clip.addRoundRect(capture.drawRect, pose.cornerRadius, pose.cornerRadius, Path.Direction.CW);
        int save = canvas.save();
        try {
            canvas.clipPath(capture.clip);
            imagePaint.setAlpha(Math.round(255f * pose.alpha));
            canvas.drawBitmap(pixels, null, capture.drawRect, imagePaint);
        } finally {
            canvas.restoreToCount(save);
        }
        if (capture.frames++ == 0) SystemUiOpenTrace.note(SystemUiOpenTrace.Stage.GATHER_FIRST_DRAW);
    }

    void cancel() {
        Capture capture = pending.get();
        if (capture != null) cancel(capture);
    }

    private void cancel(Capture capture) {
        if (pending.compareAndSet(capture, null)) {
            Runnable cleanup = () -> {
                View root = capture.root.get();
                if (root != null && capture.visual != null) root.getOverlay().remove(capture.visual);
                if (capture.frames > 0) SystemUiOpenTrace.note(SystemUiOpenTrace.Stage.GATHER_LAST_DRAW);
                capture.visual = null;
            };
            if (Looper.getMainLooper().isCurrentThread()) cleanup.run();
            else main.post(cleanup);
        }
    }
}
