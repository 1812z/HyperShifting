package dev.island.iosanim.hooks;

import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewTreeObserver;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;

import dev.island.iosanim.anim.IslandMetaballMath;
import dev.island.iosanim.anim.IslandMetaballMath.PillRect;
import dev.island.iosanim.anim.IslandSplitMotion;
import dev.island.iosanim.config.IslandPrefs;
import io.github.libxposed.api.XposedInterface;

/** Only overrides the rendered frames of a paired compact-island split. */
final class IslandTransitionMotionHook {

    private static final String PKG_DYNAMIC_ISLAND = "miui.systemui.dynamicisland.";
    private static final String EXECUTOR_CLASS =
            PKG_DYNAMIC_ISLAND + "anim.ui.animator.IslandTransitionExecutor";
    private static final String DELEGATE_CLASS =
            PKG_DYNAMIC_ISLAND + "anim.DynamicIslandAnimationDelegate";
    private static final String UPDATER_CLASS =
            PKG_DYNAMIC_ISLAND + "anim.ui.animator.IslandPropertyUpdater";
    private static final String PROPS_CLASS =
            PKG_DYNAMIC_ISLAND + "anim.model.IslandAnimProperties";
    private static final String BASE_CONTENT_CLASS =
            PKG_DYNAMIC_ISLAND + "window.content.DynamicIslandBaseContentView";
    private static final String WINDOW_VIEW_CLASS =
            PKG_DYNAMIC_ISLAND + "window.DynamicIslandWindowView";
    private static final String BACKGROUND_VIEW_CLASS =
            PKG_DYNAMIC_ISLAND + "DynamicIslandBackgroundView";
    private static final String TRANSITION_TYPE_CLASS =
            PKG_DYNAMIC_ISLAND + "anim.model.AnimTransitionType";

    private static final String ANIM_STATE_CLASS = "miuix.animation.controller.AnimState";
    private static final String ANIM_CONFIG_CLASS = "miuix.animation.base.AnimConfig";
    private static final String FLOAT_PROPERTY_CLASS = "miuix.animation.property.FloatProperty";

    private final SystemUiIslandRuntime.Host host;
    private final IslandMetaballRenderer renderer;
    private final Object stateLock = new Object();
    private final List<XposedInterface.HookHandle> handles = new ArrayList<>();
    private final WeakHashMap<View, WindowState> windowStates = new WeakHashMap<>();

    private WeakReference<ClassLoader> hookedLoader = new WeakReference<>(null);
    private PluginSymbols symbols;
    private volatile boolean loggedFirstDraw;

    IslandTransitionMotionHook(SystemUiIslandRuntime.Host host) {
        this.host = host;
        this.renderer = new IslandMetaballRenderer(host);
    }

    synchronized boolean isAttached() {
        return !handles.isEmpty() && hookedLoader.get() != null;
    }

    synchronized void attachIfNeeded(ClassLoader pluginLoader) {
        if (pluginLoader == null) {
            return;
        }
        if (hookedLoader.get() == pluginLoader && !handles.isEmpty()) {
            return;
        }
        detach();
        try {
            PluginSymbols resolved = new PluginSymbols(pluginLoader);
            List<XposedInterface.HookHandle> installed = new ArrayList<>(6);
            try {
                installed.add(host.api().hook(resolved.executeMethod)
                        .setId("island_transition_execute")
                        .intercept(this::onExecute));
                installed.add(host.api().hook(resolved.touchMethod)
                        .setId("island_split_touch")
                        .intercept(this::onTouch));
                installed.add(host.api().hook(resolved.dispatchDrawMethod)
                        .setId("island_metaball_draw")
                        .intercept(this::onDispatchDraw));
                installed.add(host.api().hook(resolved.bgOnDrawMethod)
                        .setId("island_metaball_stroke")
                        .intercept(this::onBackgroundDraw));
            } catch (Throwable error) {
                for (XposedInterface.HookHandle handle : installed) {
                    try {
                        handle.unhook();
                    } catch (Throwable ignored) {
                    }
                }
                throw error;
            }
            try {
                Class<?> controller = Class.forName(WINDOW_VIEW_CLASS + "Controller", false, pluginLoader);
                Method getView = PluginSymbols.accessibleMethod(controller.getSuperclass(), "getView");
                Method getApps = PluginSymbols.accessibleMethod(resolved.touchMethod.getDeclaringClass(),
                        "getCurrentAppExpandedState", String.class);
                Method event = PluginSymbols.accessibleMethod(controller, "sendWindowAnimEvent",
                        String.class, boolean.class, boolean.class, Bundle.class);
                installed.add(host.api().hook(event).setId("island_main_target")
                        .intercept(chain -> onWindowEvent(chain, resolved, getView, getApps)));
                host.log(Log.INFO, "Plugin main island flight target installed", null);
            } catch (Throwable error) {
                host.log(Log.WARN, "Island flight target unavailable", error);
            }
            try {
                Class<?> coordinator = Class.forName(PKG_DYNAMIC_ISLAND + "event.DynamicIslandEventCoordinator",
                        false, pluginLoader);
                Method getWindow = PluginSymbols.accessibleMethod(coordinator, "getWindowView");
                Method rebuilding = PluginSymbols.accessibleMethod(coordinator, "getInConfigRebuild");
                Method dispatch = PluginSymbols.accessibleMethod(coordinator, "dispatchEvent",
                        Class.forName(PKG_DYNAMIC_ISLAND + "event.DynamicIslandEvent", false, pluginLoader),
                        resolved.mGetCurrentBigIslandState.getReturnType());
                installed.add(host.api().hook(dispatch).setId("island_activity_added")
                        .intercept(chain -> onActivityAdded(chain, resolved, getWindow, rebuilding)));
                host.log(Log.INFO, "Plugin island addition hook installed", null);
            } catch (Throwable error) {
                host.log(Log.WARN, "Island addition hook unavailable", error);
            }
            handles.addAll(installed);
            symbols = resolved;
            hookedLoader = new WeakReference<>(pluginLoader);
            host.log(Log.INFO, "Plugin compact split hooks installed", null);
        } catch (Throwable error) {
            symbols = null;
            hookedLoader = new WeakReference<>(null);
            host.log(Log.WARN, "Plugin transition & metaball hooks unavailable", error);
        }
    }

    synchronized void detach() {
        synchronized (stateLock) {
            for (WindowState state : new ArrayList<>(windowStates.values())) {
                if (state.split != null) state.split.finish();
            }
            windowStates.clear();
        }
        for (XposedInterface.HookHandle handle : handles) {
            try {
                handle.unhook();
            } catch (Throwable error) {
                host.log(Log.WARN, "Plugin unhook failed", error);
            }
        }
        handles.clear();
        symbols = null;
        hookedLoader = new WeakReference<>(null);
        loggedFirstDraw = false;
    }

    private Object onExecute(XposedInterface.Chain chain) throws Throwable {
        PluginSymbols sym = symbols;
        if (sym != null && Looper.getMainLooper().isCurrentThread()) {
            try {
                Object delegate = sym.fExecutorDelegate.get(chain.getThisObject());
                if (delegate != null && sym.fDelegateWindowView.get(delegate) instanceof View window
                        && sym.fDelegateView.get(delegate) instanceof View view) {
                    Object transition = sym.mGetDispatchingTransition.invoke(delegate);
                    String name = transition == null ? "" : transition.getClass().getSimpleName();
                    boolean animate = !Boolean.TRUE.equals(chain.getArg(3)) && isFeatureEnabled();
                    synchronized (stateLock) {
                        trackTransition(sym, window, view, animate ? name : "", chain.getArg(0));
                    }
                }
            } catch (Throwable error) {
                host.log(Log.WARN, "Island split detection failed", error);
            }
        }
        // Keep Folme's start state, config and callbacks intact for gesture interruption.
        return chain.proceed();
    }

    private Object onActivityAdded(XposedInterface.Chain chain, PluginSymbols sym, Method getWindow,
            Method rebuilding) throws Throwable {
        Object result = chain.proceed();
        Object event = chain.getArg(0);
        if (event == null || !"AddDynamicIsland".equals(event.getClass().getSimpleName())
                || !Looper.getMainLooper().isCurrentThread()) return result;
        try {
            if (isFeatureEnabled() && chain.getArg(1) instanceof View added
                    && IslandSplitTrigger.isAddedActivity(stateName(sym, added),
                            Boolean.TRUE.equals(rebuilding.invoke(chain.getThisObject())))
                    && getWindow.invoke(chain.getThisObject()) instanceof View window) {
                synchronized (stateLock) {
                    startCurrentPair(sym, window, "AddDynamicIsland");
                }
            }
        } catch (Throwable error) {
            host.log(Log.WARN, "Island addition lookup failed", error);
        }
        return result;
    }

    private Object onWindowEvent(XposedInterface.Chain chain, PluginSymbols sym, Method getView,
            Method getApps) throws Throwable {
        boolean position = "request_close_position".equals(chain.getArg(0));
        if ((!position && !"close_app_start".equals(chain.getArg(0)))
                || Boolean.TRUE.equals(chain.getArg(1)) || Boolean.TRUE.equals(chain.getArg(2))) {
            return chain.proceed();
        }
        View window = null;
        try {
            if (chain.getArg(3) instanceof Bundle request && !request.getBoolean("ignore")
                    && isFeatureEnabled() && getView.invoke(chain.getThisObject()) instanceof View view) {
                String pkg = request.getString("packageName", "");
                if (!pkg.isEmpty() && (position || (Looper.getMainLooper().isCurrentThread()
                        && getApps.invoke(view, pkg) instanceof List<?> apps && !apps.isEmpty()))) {
                    window = view;
                }
            }
        } catch (Throwable error) {
            host.log(Log.WARN, "Island flight lookup failed", error);
        }
        Object result = chain.proceed();
        if (window == null) return result;
        try {
            if (position && result instanceof Bundle bundle) {
                return redirectSmallIslandTarget(sym, window, bundle);
            }
            if (!position) {
                // The controller has now resolved priority, including a third app sent to Hidden.
                synchronized (stateLock) {
                    startCurrentPair(sym, window, "close_app_start");
                }
            }
        } catch (Throwable error) {
            host.log(Log.WARN, "Island flight event failed", error);
        }
        return result;
    }

    private Bundle redirectSmallIslandTarget(PluginSymbols sym, View window, Bundle result)
            throws Exception {
        Rect target = result.getParcelable("position", Rect.class);
        if (target == null || target.isEmpty()) return result;
        Object main = sym.mGetCurrentBigIslandState.invoke(window);
        if (main == null || !"BigIsland".equals(stateName(sym, main))) return result;
        Rect bounds = (Rect) sym.splitApi.bigRect.invoke(main, Boolean.TRUE);
        if (bounds == null || bounds.isEmpty()) return result;
        // At position-query time the incoming app is still AppExpanded. Both views share
        // the same compact dimensions, so the main view can supply the future bubble rect.
        int gap = (int) sym.mGetSpace.invoke(main);
        Rect expected = (Rect) sym.mGetSmallIslandRect.invoke(main, bounds.right + gap);
        if (expected == null || !IslandTargetSelection.isSmallIslandTarget(
                target.left, target.top, target.right, target.bottom,
                expected.left, expected.top, expected.right, expected.bottom,
                bounds.left, bounds.top, bounds.right, bounds.bottom)) return result;
        Bundle redirected = new Bundle(result);
        redirected.putParcelable("position", new Rect(bounds));
        host.log(Log.INFO, "Island flight " + target.toShortString() + " -> "
                + bounds.toShortString(), null);
        return redirected;
    }

    private static String stateName(PluginSymbols sym, Object content) throws Exception {
        Object state = sym.mGetState.invoke(content);
        return state == null ? "" : state.getClass().getSimpleName();
    }

    private Object onTouch(XposedInterface.Chain chain) throws Throwable {
        if (chain.getArg(0) instanceof MotionEvent event
                && event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            synchronized (stateLock) {
                WindowState ws = windowStates.remove(chain.getThisObject());
                if (ws != null && ws.split != null) ws.split.finish();
            }
        }
        return chain.proceed();
    }

    private Object onDispatchDraw(XposedInterface.Chain chain) throws Throwable {
        if (chain.getArg(0) instanceof Canvas canvas) {
            synchronized (stateLock) {
                WindowState ws = windowStates.get(chain.getThisObject());
                SplitPlayback split = ws == null ? null : ws.split;
                if (split != null && split.fusion.active) {
                    if (!renderer.draw(canvas, split.fusion)) {
                        split.restoreBackgrounds();
                    } else if (!loggedFirstDraw) {
                        loggedFirstDraw = true;
                        host.log(Log.INFO, "Metaball GPU shader draw verified", null);
                    }
                }
            }
        }
        return chain.proceed();
    }

    private Object onBackgroundDraw(XposedInterface.Chain chain) throws Throwable {
        Object view = chain.getThisObject();
        synchronized (stateLock) {
            for (WindowState ws : windowStates.values()) {
                SplitPlayback split = ws.split;
                if (split != null && split.fusion.active
                        && (view == split.mainBg.stroke || view == split.smallBg.stroke)) return null;
            }
        }
        return chain.proceed();
    }

    private static boolean containsProp(PluginSymbols sym, Object state, Object prop)
            throws Exception {
        return prop != null && Boolean.TRUE.equals(sym.mAnimStateContains.invoke(state, prop));
    }

    private static float readStateFloat(PluginSymbols sym, Object state, Object prop)
            throws Exception {
        return ((Float) sym.mAnimStateGetFloat.invoke(state, prop)).floatValue();
    }

    private void trackTransition(PluginSymbols sym, View window, View view, String name,
            Object target) throws Exception {
        WindowState ws = windowStates.get(window);
        if (ws != null && ws.split != null) {
            if ((view == ws.split.main && "BigIslandChanged".equals(name))
                    || (view == ws.split.small && "SmallIslandChanged".equals(name))
                    || (view != ws.split.main && view != ws.split.small
                            && IslandSplitTrigger.isRetiring(name))) return;
            ws.split.finish();
            ws = null;
        }
        long now = SystemClock.uptimeMillis();
        if (IslandSplitTrigger.isMain(name)) {
            windowStates.put(window, new WindowState(view, name, now));
            return;
        }
        if (ws != null && view != ws.candidate.get()
                && IslandSplitTrigger.keepCandidate(name, now - ws.timeMs)) return;
        windowStates.remove(window);
        boolean paired = ws != null && IslandSplitTrigger.matches(ws.event, name, now - ws.timeMs);
        if (!paired && !IslandSplitTrigger.isDirectArrival(name)) return;
        View main = paired ? ws.candidate.get() : (View) sym.mGetCurrentBigIslandState.invoke(window);
        if (main == null || main == view || target == null
                || !containsProp(sym, target, sym.pClipStart)
                || !containsProp(sym, target, sym.pClipEnd)
                || !containsProp(sym, target, sym.pClipTop)
                || !containsProp(sym, target, sym.pClipBottom)) return;
        float x = containsProp(sym, target, sym.pContainerX)
                ? readStateFloat(sym, target, sym.pContainerX) : 0;
        float y = containsProp(sym, target, sym.pContainerTransY)
                ? readStateFloat(sym, target, sym.pContainerTransY) : 0;
        float top = y + readStateFloat(sym, target, sym.pClipTop);
        float bottom = y + readStateFloat(sym, target, sym.pClipBottom);
        PillRect end = new PillRect(x + readStateFloat(sym, target, sym.pClipStart), top,
                x + readStateFloat(sym, target, sym.pClipEnd), bottom, (bottom - top) / 2, 1);
        startSplit(sym, window, main, view, end, x, y, name);
    }

    private void startCurrentPair(PluginSymbols sym, View window, String event) throws Exception {
        View main = (View) sym.mGetCurrentBigIslandState.invoke(window);
        View small = (View) sym.mGetCurrentSmallIslandState.invoke(window);
        if (main == null || small == null || main == small
                || sym.mGetCurrentExpandedState.invoke(window) != null
                || !"BigIsland".equals(stateName(sym, main))
                || !"SmallIsland".equals(stateName(sym, small))) return;
        WindowState current = windowStates.get(window);
        if (current != null && current.split != null) {
            if (current.split.main == main && current.split.small == small) return;
            current.split.finish();
        }
        Rect bounds = (Rect) sym.splitApi.bigRect.invoke(main, Boolean.TRUE);
        if (bounds == null || bounds.isEmpty()) return;
        int gap = (int) sym.mGetSpace.invoke(main);
        Rect rect = (Rect) sym.mGetSmallIslandRect.invoke(small, bounds.right + gap);
        if (rect == null || rect.isEmpty()) return;
        PillRect end = new PillRect(rect.left, rect.top, rect.right, rect.bottom, rect.height() / 2f, 1);
        // The plugin clips the bubble around the display centre, then translates its container.
        float offset = rect.centerX() - window.getResources().getDisplayMetrics().widthPixels / 2;
        startSplit(sym, window, main, small, end, offset, 0, event);
    }

    private void startSplit(PluginSymbols sym, View window, View main, View small, PillRect end,
            float x, float y, String name) throws Exception {
        if (!window.isAttachedToWindow() || !renderer.isAvailable()) return;
        Rect bounds = (Rect) sym.splitApi.bigRect.invoke(main, Boolean.TRUE);
        if (bounds == null || bounds.isEmpty() || !(bounds.width() > 1.5f * bounds.height()
                && end.height() > 0 && end.width() > .75f * end.height()
                && end.width() < 1.3f * end.height() && end.left >= bounds.right
                && end.left - bounds.right < .5f * end.height()
                && Math.abs(end.centerY() - bounds.exactCenterY()) < .25f * end.height())) return;
        PillRect big = new PillRect(bounds.left, bounds.top, bounds.right, bounds.bottom,
                bounds.height() / 2f, 1);
        boolean demoting = "BigIslandToSmallIsland".equals(name);
        PillRect start = sym.splitApi.readBounds(sym, demoting ? small : main);
        if (start.width() < 1.5f * big.height() || start.alpha < .1f
                || Math.abs(start.centerY() - big.centerY()) > big.height() * .4f
                || Math.abs(start.height() - big.height()) > big.height() * .5f) start = big;
        Object delegate = sym.mGetAnimatorDelegate.invoke(small);
        float islandScale = sym.fDelegateAnimScale == null ? 1 : sym.fDelegateAnimScale.getFloat(delegate);
        if (!Float.isFinite(islandScale) || islandScale <= .1f) return;
        float scale = clamp(durationScalePref() * islandScale, .5f, 2f);
        long now = SystemClock.uptimeMillis();
        WindowState ws = new WindowState(main, name, now);
        ws.split = new SplitPlayback(sym, ws, window, main, small, start, big, end, x, y,
                demoting, scale, now);
        windowStates.put(window, ws);
        if (ws.split.wasSkippingDraw) window.setWillNotDraw(false);
        window.getViewTreeObserver().addOnPreDrawListener(ws.split);
        window.addOnAttachStateChangeListener(ws.split);
        window.invalidate();
        host.log(Log.INFO, "Island split " + name + " main=" + bounds.toShortString()
                + " small=" + end.left + ".." + end.right + " scale=" + scale, null);
    }

    private final class SplitPlayback implements ViewTreeObserver.OnPreDrawListener,
            View.OnAttachStateChangeListener {
        final WindowState ws;
        final View window, main, small;
        final PillRect start, big, end;
        final float targetX, targetY, scale;
        final boolean demoting, wasSkippingDraw;
        final long startMs;

        final Background mainBg, smallBg;
        IslandMetaballMath.FusionState fusion = IslandMetaballMath.FusionState.INACTIVE;
        boolean loggedFusionGeometry;
        boolean drewFrame;

        SplitPlayback(PluginSymbols sym, WindowState ws, View window, View main, View small,
                PillRect start, PillRect big, PillRect end, float targetX, float targetY,
                boolean demoting, float scale, long startMs)
                throws Exception {
            mainBg = new Background(sym, main);
            smallBg = new Background(sym, small);
            wasSkippingDraw = window.willNotDraw();
            this.ws = ws;
            this.window = window;
            this.main = main;
            this.small = small;
            this.start = start;
            this.big = big;
            this.end = end;
            this.targetX = targetX;
            this.targetY = targetY;
            this.demoting = demoting;
            this.scale = scale;
            this.startMs = startMs;
        }

        @Override public boolean onPreDraw() {
            synchronized (stateLock) {
                if (ws.split != this) return true;
                try {
                    PluginSymbols sym = symbols;
                    long now = SystemClock.uptimeMillis();
                    float ms = (now - startMs) / scale;
                    if (sym == null || ms >= IslandSplitMotion.DURATION_MS || !isFeatureEnabled()
                            || !renderer.isAvailable()) {
                        finish();
                        return true;
                    }
                    if (!main.isAttachedToWindow()
                            || !small.isAttachedToWindow() || !main.isShown() || !small.isShown()
                            || !"BigIsland".equals(stateName(sym, main))
                            || !"SmallIsland".equals(stateName(sym, small))) {
                        if (!drewFrame) {
                            host.log(Log.INFO, "Island split stopped before draw, main="
                                    + main.isShown() + "/" + stateName(sym, main) + " small="
                                    + small.isShown() + "/" + stateName(sym, small), null);
                        }
                        finish();
                        return true;
                    }
                    drewFrame = true;
                    IslandSplitMotion frame = new IslandSplitMotion(ms, start, big, end);
                    float reveal = frame.mainReveal;
                    float oldAlpha = demoting ? 0 : frame.outgoingAlpha;
                    float mainAlpha = oldAlpha + reveal;
                    float mainBlur = 1 - oldAlpha - reveal;
                    sym.splitApi.apply(sym, main, frame.main, 0, 0, mainAlpha,
                            mainBlur, 0, 0);
                    if (demoting && frame.outgoingAlpha > 0) {
                        // Keep the original main content in place while it blurs away.
                        sym.splitApi.apply(sym, small, frame.main, 0, 0, frame.outgoingAlpha,
                                1 - frame.outgoingAlpha, 0, 0);
                    } else {
                        float tx = targetX + frame.small.centerX() - end.centerX();
                        float ty = targetY + frame.small.centerY() - end.centerY();
                        sym.splitApi.apply(sym, small, frame.small, tx, ty, 0, 0,
                                frame.smallReveal, 1 - frame.smallReveal);
                    }
                    fusion = IslandMetaballMath.compute(frame.main, frame.small,
                            window.getResources().getDisplayMetrics().density, 0);
                    if (fusion.active && !loggedFusionGeometry) {
                        loggedFusionGeometry = true;
                        host.log(Log.INFO, "Island split fusion geometry active k="
                                + Math.round(fusion.k), null);
                    }
                    if (fusion.active) {
                        mainBg.hide();
                        smallBg.hide();
                    } else {
                        restoreBackgrounds();
                    }
                    window.postInvalidateOnAnimation();
                } catch (Throwable error) {
                    host.log(Log.WARN, "Island split frame failed", error);
                    finish();
                }
            }
            return true;
        }

        void finish() {
            if (ws.split != this) return;
            ws.split = null;
            ViewTreeObserver observer = window.getViewTreeObserver();
            if (observer.isAlive()) observer.removeOnPreDrawListener(this);
            window.removeOnAttachStateChangeListener(this);
            windowStates.remove(window);
            restoreBackgrounds();
            if (wasSkippingDraw) window.setWillNotDraw(true);
            window.invalidate();
            PluginSymbols sym = symbols;
            if (sym == null) return;
            for (View view : new View[]{main, small}) {
                try {
                    Object delegate = sym.mGetAnimatorDelegate.invoke(view);
                    if (delegate != null) sym.splitApi.restore.invoke(delegate);
                } catch (Throwable error) {
                    host.log(Log.WARN, "Island split restore failed", error);
                }
            }
        }

        void restoreBackgrounds() {
            fusion = IslandMetaballMath.FusionState.INACTIVE;
            mainBg.restore();
            smallBg.restore();
        }

        @Override public void onViewDetachedFromWindow(View view) {
            synchronized (stateLock) { finish(); }
        }

        @Override public void onViewAttachedToWindow(View view) {}
    }

    private static final class Background {
        final View container, stroke;
        Drawable hidden;
        int originalAlpha;

        Background(PluginSymbols sym, View view) throws Exception {
            container = (View) sym.mGetContainer.invoke(view);
            stroke = (View) sym.mGetBackgroundView.invoke(view);
        }

        void hide() {
            Drawable current = container == null ? null : container.getBackground();
            if (current != hidden) {
                restore();
                if (current != null) {
                    hidden = current.mutate();
                    originalAlpha = hidden.getAlpha();
                }
            }
            if (hidden != null) hidden.setAlpha(0);
            if (stroke != null) stroke.invalidate();
        }

        void restore() {
            if (hidden == null) return;
            hidden.setAlpha(originalAlpha);
            hidden = null;
            if (stroke != null) stroke.invalidate();
        }
    }

    private boolean isFeatureEnabled() {
        SharedPreferences prefs = host.preferences();
        if (prefs == null) {
            return IslandPrefs.DEFAULT_ENABLED;
        }
        if (!prefs.getBoolean(IslandPrefs.KEY_ENABLED, IslandPrefs.DEFAULT_ENABLED)) {
            return false;
        }
        int profile = prefs.getInt(IslandPrefs.KEY_PROFILE, IslandPrefs.DEFAULT_PROFILE);
        return profile != IslandPrefs.PROFILE_NATIVE;
    }

    private float durationScalePref() {
        SharedPreferences prefs = host.preferences();
        if (prefs == null) {
            return IslandPrefs.DEFAULT_DURATION_SCALE;
        }
        float scale = prefs.getFloat(IslandPrefs.KEY_DURATION_SCALE,
                IslandPrefs.DEFAULT_DURATION_SCALE);
        return Float.isFinite(scale) && scale >= 0.5f && scale <= 2.0f
                ? scale : IslandPrefs.DEFAULT_DURATION_SCALE;
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    private final class WindowState {
        final WeakReference<View> candidate;
        final String event;
        final long timeMs;
        SplitPlayback split;

        WindowState(View view, String event, long timeMs) {
            candidate = new WeakReference<>(view);
            this.event = event;
            this.timeMs = timeMs;
        }
    }

    /** Use a fresh plugin snapshot for presentation only. Folme owns the actual end state. */
    private static final class SplitApi {
        final Method bigRect, snapshot, restore, update;
        final Field updater;
        final Field x, y, alpha, left, right, top, bottom, bigAlpha, bigBlur, bigScale;
        final Field smallAlpha, smallBlur, smallScale;

        SplitApi(Class<?> base, Class<?> delegate, Class<?> updaterClass, Class<?> props)
                throws Exception {
            bigRect = PluginSymbols.accessibleMethod(base, "getBigIslandRect", Boolean.class);
            snapshot = PluginSymbols.accessibleMethod(delegate, "snapshotProperties");
            restore = PluginSymbols.accessibleMethod(delegate, "scheduleUpdate");
            updater = PluginSymbols.accessibleField(delegate, "propertyUpdater");
            update = PluginSymbols.accessibleMethod(updaterClass, "update", props);
            x = PluginSymbols.accessibleField(props, "containerX");
            y = PluginSymbols.accessibleField(props, "containerTransY");
            alpha = PluginSymbols.accessibleField(props, "containerAlpha");
            left = PluginSymbols.accessibleField(props, "containerClipStart");
            right = PluginSymbols.accessibleField(props, "containerClipEnd");
            top = PluginSymbols.accessibleField(props, "containerClipTop");
            bottom = PluginSymbols.accessibleField(props, "containerClipBottom");
            bigAlpha = PluginSymbols.accessibleField(props, "bigIslandAlpha");
            bigBlur = PluginSymbols.accessibleField(props, "bigIslandBlur");
            bigScale = PluginSymbols.accessibleField(props, "bigIslandScale");
            smallAlpha = PluginSymbols.accessibleField(props, "smallIslandAlpha");
            smallBlur = PluginSymbols.accessibleField(props, "smallIslandBlur");
            smallScale = PluginSymbols.accessibleField(props, "smallIslandScale");
        }

        PillRect readBounds(PluginSymbols sym, View view) throws Exception {
            Object props = snapshot.invoke(sym.mGetAnimatorDelegate.invoke(view));
            float tx = x.getFloat(props);
            float ty = y.getFloat(props);
            return new PillRect(tx + left.getFloat(props), ty + top.getFloat(props),
                    tx + right.getFloat(props), ty + bottom.getFloat(props), 0, alpha.getFloat(props));
        }

        void apply(PluginSymbols sym, View view, PillRect rect, float tx, float ty,
                float mainOpacity, float mainBlur, float smallOpacity, float bubbleBlur)
                throws Exception {
            Object delegate = sym.mGetAnimatorDelegate.invoke(view);
            Object props = snapshot.invoke(delegate);
            x.setFloat(props, tx);
            y.setFloat(props, ty);
            alpha.setFloat(props, rect.alpha);
            left.setFloat(props, rect.left - tx);
            right.setFloat(props, rect.right - tx);
            top.setFloat(props, rect.top - ty);
            bottom.setFloat(props, rect.bottom - ty);
            bigAlpha.setFloat(props, mainOpacity);
            bigBlur.setFloat(props, mainBlur * 1.155f);
            bigScale.setFloat(props, 1 - .09f * mainBlur);
            smallAlpha.setFloat(props, smallOpacity);
            smallBlur.setFloat(props, bubbleBlur * .945f);
            smallScale.setFloat(props, 1 - .18f * bubbleBlur);
            update.invoke(updater.get(delegate), props);
        }
    }

    private static final class PluginSymbols {
        final SplitApi splitApi;
        final Method executeMethod, touchMethod, dispatchDrawMethod, bgOnDrawMethod;
        final Field fExecutorDelegate, fDelegateView, fDelegateWindowView, fDelegateAnimScale;
        final Method mGetDispatchingTransition, mAnimStateGetFloat, mAnimStateContains;
        final Object pContainerX, pContainerTransY, pClipStart, pClipEnd, pClipTop, pClipBottom;
        final Method mGetState, mGetContainer, mGetBackgroundView, mGetAnimatorDelegate;
        final Method mGetSpace, mGetCurrentExpandedState;
        final Method mGetCurrentBigIslandState, mGetCurrentSmallIslandState, mGetSmallIslandRect;

        PluginSymbols(ClassLoader loader) throws Exception {
            Class<?> executorCls = Class.forName(EXECUTOR_CLASS, false, loader);
            Class<?> delegateCls = Class.forName(DELEGATE_CLASS, false, loader);
            Class<?> updaterCls = Class.forName(UPDATER_CLASS, false, loader);
            Class<?> propsCls = Class.forName(PROPS_CLASS, false, loader);
            Class<?> baseContentCls = Class.forName(BASE_CONTENT_CLASS, false, loader);
            Class<?> windowViewCls = Class.forName(WINDOW_VIEW_CLASS, false, loader);
            Class<?> bgViewCls = Class.forName(BACKGROUND_VIEW_CLASS, false, loader);
            Class<?> animStateCls = Class.forName(ANIM_STATE_CLASS, false, loader);
            Class<?> animConfigCls = Class.forName(ANIM_CONFIG_CLASS, false, loader);
            Class<?> floatPropCls = Class.forName(FLOAT_PROPERTY_CLASS, false, loader);
            splitApi = new SplitApi(baseContentCls, delegateCls, updaterCls, propsCls);
            executeMethod = findExecuteMethod(executorCls, animStateCls, animConfigCls);
            touchMethod = accessibleMethod(windowViewCls, "dispatchTouchEvent", MotionEvent.class);
            dispatchDrawMethod = accessibleMethod(windowViewCls, "dispatchDraw", Canvas.class);
            bgOnDrawMethod = accessibleMethod(bgViewCls, "onDraw", Canvas.class);
            fExecutorDelegate = accessibleField(executorCls, "delegate");
            mGetDispatchingTransition = findTransitionGetter(loader, delegateCls);
            fDelegateView = accessibleField(delegateCls, "view");
            fDelegateWindowView = accessibleField(delegateCls, "windowView");
            fDelegateAnimScale = optionalField(delegateCls, "islandAnimScale");
            mAnimStateGetFloat = accessibleMethod(animStateCls, "getFloat", floatPropCls);
            mAnimStateContains = accessibleMethod(animStateCls, "contains", Object.class);
            pContainerX = optionalStaticField(delegateCls, "CONTAINER_X");
            pContainerTransY = optionalStaticField(delegateCls, "CONTAINER_TRANS_Y");
            pClipStart = optionalStaticField(delegateCls, "CONTAINER_CLIP_START_PROGRESS");
            pClipEnd = optionalStaticField(delegateCls, "CONTAINER_CLIP_END_PROGRESS");
            pClipTop = optionalStaticField(delegateCls, "CONTAINER_CLIP_TOP_PROGRESS");
            pClipBottom = optionalStaticField(delegateCls, "CONTAINER_CLIP_BOTTOM_PROGRESS");
            mGetContainer = accessibleMethod(baseContentCls, "getContainer");
            mGetBackgroundView = accessibleMethod(baseContentCls, "getBackgroundView");
            mGetState = accessibleMethod(baseContentCls, "getState");
            mGetAnimatorDelegate = accessibleMethod(baseContentCls, "getAnimatorDelegate");
            mGetCurrentBigIslandState = accessibleMethod(windowViewCls, "getCurrentBigIslandState");
            mGetCurrentSmallIslandState = accessibleMethod(windowViewCls, "getCurrentSmallIslandState");
            mGetSpace = accessibleMethod(baseContentCls, "getSpace");
            mGetCurrentExpandedState = accessibleMethod(windowViewCls, "getCurrentExpandedState");
            mGetSmallIslandRect = accessibleMethod(baseContentCls, "getSmallIslandRect", int.class);
        }

        private static Method findExecuteMethod(Class<?> executorCls, Class<?> animStateCls,
                Class<?> animConfigCls) throws NoSuchMethodException {
            for (Method m : executorCls.getDeclaredMethods()) {
                if (!"execute".equals(m.getName()) || m.isBridge() || m.getParameterCount() != 10) {
                    continue;
                }
                Class<?>[] types = m.getParameterTypes();
                if (types[0] == animStateCls && types[1] == animConfigCls
                        && types[2] == animStateCls && types[3] == boolean.class) {
                    m.setAccessible(true);
                    return m;
                }
            }
            throw new NoSuchMethodException("IslandTransitionExecutor.execute(AnimState...)");
        }

        private static Method findTransitionGetter(ClassLoader loader, Class<?> delegateCls)
                throws Exception {
            try {
                Method m = delegateCls.getDeclaredMethod(
                        "getCurrentDispatchingTransition$miui_dynamicisland_release");
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                Class<?> transitionTypeCls = Class.forName(TRANSITION_TYPE_CLASS, false, loader);
                for (Method m : delegateCls.getDeclaredMethods()) {
                    if (m.getParameterCount() == 0 && m.getReturnType() == transitionTypeCls
                            && m.getName().contains("DispatchingTransition")) {
                        m.setAccessible(true);
                        return m;
                    }
                }
                throw new NoSuchMethodException("getCurrentDispatchingTransition");
            }
        }

        private static Method accessibleMethod(Class<?> cls, String name, Class<?>... params)
                throws NoSuchMethodException {
            Method m = cls.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return m;
        }

        private static Field accessibleField(Class<?> cls, String name)
                throws NoSuchFieldException {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        }

        private static Field optionalField(Class<?> cls, String name) {
            try {
                Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                return null;
            }
        }

        private static Object optionalStaticField(Class<?> cls, String name) {
            try {
                Field f = cls.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(null);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }
}
