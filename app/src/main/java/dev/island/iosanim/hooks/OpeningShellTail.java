package dev.island.iosanim.hooks;

import android.app.ActivityManager;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.Choreographer;
import android.view.SurfaceControl;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import dev.island.iosanim.BuildConfig;
import dev.island.iosanim.anim.OpeningTailMotion;
import dev.island.iosanim.anim.RateCurve;
import io.github.libxposed.api.XposedInterface;

import static dev.island.iosanim.hooks.SystemUiOpenTrace.Stage.*;
import static dev.island.iosanim.hooks.SystemUiOpenTrace.note;

/**
 * Continuation for OS4 expanded-notification opens only. The launcher hands
 * back its temporary target at ~675 ms, too early for a 1 s window reveal.
 * A matched Shell transition still owns the original task until onFinish.
 * Never defer a start transaction, hold an Xposed chain, or render after WM
 * has released a leash. Everything that draws runs on the Shell Looper.
 */
final class OpeningShellTail {
    static final int SIGNAL = 0x00495354, MAGIC = 0x54414c32;
    private static final String SHELL = "com.android.wm.shell.transition.Transitions";
    private final SystemUiIslandRuntime.Host host;
    private final Method finish;
    private final Method corner;
    private final Method layerId;
    private volatile boolean installed;
    private volatile long expectedUntil;
    private volatile Candidate current;
    private Continuation playing;

    private record Target(Object shell, Object active, IBinder token, Looper looper,
                          SurfaceControl root, SurfaceControl task, int layerId,
                          int taskId, int user, String pkg, Rect bounds, long seen) {}
    private record Ticket(long epoch, float corner, int[] curve, int permille) {}
    private record Handoff(long revealNs, int wrapperId, int windowMs) {
        long durationNs() { return windowMs * 1_000_000L; }
    }
    private static final class Candidate {
        final Target target;
        volatile Ticket ticket;
        volatile Handoff handoff;
        volatile boolean cancelled;
        Candidate(Target target) { this.target = target; }
    }

    static OpeningShellTail install(SystemUiIslandRuntime.Host host, ClassLoader loader) {
        try {
            return new OpeningShellTail(host, loader);
        } catch (Throwable e) {
            note(SHELL_UNAVAILABLE);
            host.log(Log.WARN, "Open tail unavailable; keeping Home timing", e);
            return null;
        }
    }

    private OpeningShellTail(SystemUiIslandRuntime.Host host, ClassLoader loader) throws Exception {
        this.host = host;
        Class<?> shell = Class.forName(SHELL, false, loader);
        Class<?> active = Class.forName(SHELL + "$ActiveTransition", false, loader);
        Class<?> wct = Class.forName("android.window.WindowContainerTransaction", false, loader);
        finish = shell.getDeclaredMethod("onFinish", IBinder.class, wct);
        if (finish.getReturnType() != void.class) throw new NoSuchMethodException("onFinish");
        finish.setAccessible(true);
        corner = SurfaceControl.Transaction.class.getMethod("setCornerRadius", SurfaceControl.class, float.class);
        layerId = SurfaceControl.class.getMethod("getLayerId");
        host.api().hook(shell.getDeclaredMethod("dispatchReady", active)).setId("hs_shell_interrupt")
                .intercept(chain -> {
                    interrupt();
                    return chain.proceed();
                });
        host.api().hook(shell.getDeclaredMethod("playTransition", active)).setId("hs_shell_play")
                .intercept(chain -> {
                    interrupt();
                    if (installed && System.nanoTime() <= expectedUntil) {
                        try {
                            Target target = inspect(chain.getThisObject(), chain.getArg(0));
                            if (target != null) {
                                current = new Candidate(target);
                                note(SHELL_CANDIDATE);
                            }
                        } catch (Throwable ignored) { note(SHELL_REJECTED); }
                    }
                    return chain.proceed();
                });
        host.api().hook(finish).setId("hs_shell_finish").intercept(this::finish);
        installed = true;
        note(SHELL_BOUND);
    }

    void expect() { expectedUntil = System.nanoTime() + 900_000_000L; }

    private static Object get(Object receiver, String name) throws Exception {
        Field field = receiver.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(receiver);
    }

    private static Object call(Object receiver, String name) throws Exception {
        return receiver.getClass().getMethod(name).invoke(receiver);
    }

    private Target inspect(Object shell, Object active) throws Exception {
        Object info = get(active, "mInfo");
        if (info == null || (int) call(info, "getRootCount") != 1 || Looper.myLooper() == null) return null;
        Object r = info.getClass().getMethod("getRoot", int.class).invoke(info, 0);
        if ((int) call(r, "getDisplayId") != 0 || !new Point().equals(call(r, "getOffset"))) return null;
        SurfaceControl root = (SurfaceControl) call(r, "getLeash");
        Target match = null;
        for (Object c : (List<?>) call(info, "getChanges")) {
            int mode = (int) call(c, "getMode");
            if (mode != 1 && mode != 3) continue; // OPEN, TO_FRONT
            if (!(call(c, "getTaskInfo") instanceof ActivityManager.RunningTaskInfo task)) continue;
            if (match != null || task.taskId <= 0 || task.topActivity == null || call(c, "getParent") != null
                    || (int) call(c, "getEndDisplayId") != 0
                    || !call(c, "getEndRotation").equals(call(c, "getStartRotation"))
                    || (int) call(task, "getWindowingMode") != 1 || (int) call(task, "getActivityType") != 1) return null;
            SurfaceControl layer = (SurfaceControl) call(c, "getLeash");
            Rect bounds = new Rect((Rect) call(c, "getEndAbsBounds"));
            if (root == null || !root.isValid() || layer == null || !layer.isValid()
                    || bounds.left != 0 || bounds.top != 0 || bounds.width() >= bounds.height()) return null;
            match = new Target(shell, active, (IBinder) get(active, "mToken"), Looper.myLooper(),
                    root, layer, (int) layerId.invoke(layer), task.taskId,
                    task.getClass().getField("userId").getInt(task), task.topActivity.getPackageName(),
                    bounds, System.nanoTime());
        }
        return match;
    }

    int offer(String pkg, int user, Rect screen, long epoch, int radius, RateCurve curve, int permille) {
        Candidate c = current;
        if (c == null || c.cancelled || c.ticket != null || c.target.user != user || !c.target.pkg.equals(pkg)
                || !c.target.bounds.equals(screen) || epoch - c.target.seen > 700_000_000L
                || epoch <= c.target.seen || c.target.layerId < 0 || c.target.token == null) return 0;
        c.ticket = new Ticket(epoch, radius, curve.isLinear() ? null : curve.toFixedPointSamples(), permille);
        expectedUntil = 0;
        note(SHELL_OFFER);
        return c.target.taskId;
    }

    boolean confirm(long epoch, long reveal, int task, int wrapper, int windowMs) {
        Candidate c = current;
        if (c == null || c.cancelled || c.ticket == null || c.ticket.epoch != epoch || c.handoff != null ||
                !OpeningTailMotion.accepts(epoch, reveal, System.nanoTime(), c.target.taskId,
                        task, c.target.layerId, wrapper, windowMs, c.ticket.permille)) return false;
        // 9262 wraps the task in a temporary container. The target id is NOT
        // generally the child id. The exact task, user, app and clock must match.
        c.handoff = new Handoff(reveal, wrapper, windowMs);
        note(SHELL_LIVE);
        return true;
    }

    void cancel() {
        expectedUntil = 0;
        Candidate c = current;
        if (c == null) return;
        c.cancelled = true;
        new Handler(c.target.looper).post(() -> {
            if (current == c) interrupt();
        });
    }

    private void interrupt() {
        current = null;
        if (playing != null) playing.complete(false);
    }

    private boolean alone(Target t) throws Exception {
        if (get(t.active, "mMerged") != null || (boolean) get(t.active, "mAborted")
                || (boolean) get(t.active, "mShouldAbortByRecents")
                || (boolean) get(t.active, "mShouldHideTargets")
                || get(t.active, "mFinishT") == null
                || !((List<?>) get(t.shell, "mMixpatchAnimations")).isEmpty()
                || !((List<?>) get(t.shell, "mReadyDuringSync")).isEmpty()
                || ((Map<?,?>) get(t.shell, "mKnownTransitions")).get(t.token) != t.active) return false;
        for (Object track : (List<?>) get(t.shell, "mTracks")) {
            if (get(track, "mActiveTransition") == t.active) {
                return ((List<?>) get(track, "mReadyTransitions")).isEmpty();
            }
        }
        return false;
    }

    private Object finish(XposedInterface.Chain chain) throws Throwable {
        Candidate c = current;
        if (c == null || c.target.token != chain.getArg(0) || c.target.shell != chain.getThisObject()
                || c.target.looper != Looper.myLooper()) return chain.proceed();
        if (playing != null && playing.c == c) {
            playing.complete(false); // terminal callback already owned; never send a duplicate
            return null;
        }
        try {
            Handoff h = c.handoff;
            long now = System.nanoTime();
            if (!c.cancelled && h != null && now - h.revealNs >= OpeningTailMotion.LIVE_NS
                    && now - h.revealNs < h.durationNs() && alone(c.target)) {
                Continuation tail = new Continuation(c, chain.getArg(1));
                if (tail.start(now)) {
                    playing = tail;
                    note(SHELL_TAIL_START);
                    if (BuildConfig.DEBUG) Log.d("IslandAnim", "shell_start " + c.target.layerId + " " + h.revealNs);
                    return null;
                }
            }
        } catch (Throwable ignored) { note(SHELL_REJECTED); }
        current = null;
        return chain.proceed();
    }

    private final class Continuation implements Choreographer.FrameCallback {
        final Candidate c;
        final Object wct;
        int frames;
        long lastDraw;
        final Handler handler = new Handler(Looper.myLooper());
        final Choreographer vsync = Choreographer.getInstance();
        final Runnable timeout = () -> complete(false);
        final SurfaceControl.Transaction tx = new SurfaceControl.Transaction();

        Continuation(Candidate c, Object wct) { this.c = c; this.wct = wct; }

        boolean start(long now) {
            try {
                long left = c.handoff.revealNs + c.handoff.durationNs() - now;
                if (handler.postDelayed(timeout, left / 1_000_000L + 48L)) {
                    vsync.postFrameCallback(this);
                    if (draw(now, true)) return true;
                }
            } catch (Throwable ignored) { note(SHELL_REJECTED); }
            dispose();
            return false;
        }

        private boolean draw(long now, boolean first) throws Exception {
            Target t = c.target;
            if (c.cancelled || !t.task.isValid() || !t.root.isValid() || current != c) return false;
            float u = (float) (now - c.handoff.revealNs) / c.handoff.durationNs();
            float sx = OpeningTailMotion.scale(
                    OpeningTailMotion.remap(u, c.ticket.curve), c.handoff.windowMs);
            float sy = sx;
            if (first) {
                // Put the REAL task back under its own WM root before changing
                // its absolute matrix. Otherwise the launcher wrapper scales it twice.
                if (c.handoff.wrapperId != t.layerId) tx.reparent(t.task, t.root);
                // Preserve OEM finishT's parent and final z-order. Restore the
                // properties written here even when Home only resets its wrapper.
                SurfaceControl.Transaction restore = (SurfaceControl.Transaction) get(t.active, "mFinishT");
                restore.setScale(t.task, 1f, 1f).setPosition(t.task, 0f, 0f);
                corner.invoke(restore, t.task, 0f);
                int count = ((List<?>) call(get(t.active, "mInfo"), "getChanges")).size();
                tx.setLayer(t.task, count * 3 + 1)
                        .setAlpha(t.task, 1f).setVisibility(t.task, true);
            }
            tx.setScale(t.task, sx, sy).setPosition(t.task,
                    .5f * (1f - sx) * t.bounds.width(),
                    OpeningTailMotion.topRatio(sy) * t.bounds.height());
            corner.invoke(tx, t.task, c.ticket.corner / sx);
            tx.apply();
            lastDraw = now;
            frames++;
            return true;
        }

        @Override public void doFrame(long time) {
            if (playing != this) return;
            try {
                if (time >= c.handoff.revealNs + c.handoff.durationNs()) {
                    complete(true);
                    return;
                }
                if (time <= lastDraw || draw(time, false)) {
                    vsync.postFrameCallback(this);
                    return;
                }
            } catch (Throwable ignored) { note(SHELL_REJECTED); }
            complete(false);
        }

        private void dispose() {
            handler.removeCallbacks(timeout);
            vsync.removeFrameCallback(this);
            tx.close();
        }

        void complete(boolean normal) {
            if (playing != this) return;
            playing = null;
            if (current == c) current = null;
            try {
                dispose();
                note(normal ? SHELL_TAIL_END : SHELL_INTERRUPTED);
                if (BuildConfig.DEBUG) Log.d("IslandAnim", (normal ? "shell_end " : "shell_cancel ") + c.target.layerId + " " + frames);
            } finally {
                // Original finishT restores the task's parent, crop, layer and
                // matrix. No transaction is submitted after onFinish.
                try { finish.invoke(c.target.shell, c.target.token, wct); }
                catch (Throwable error) { host.log(Log.ERROR, "Shell finish failed", error); }
            }
        }
    }
}
