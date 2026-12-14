package dev.island.iosanim.hooks;

import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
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
import dev.island.iosanim.anim.IslandMultiImpactMotion;
import dev.island.iosanim.anim.IslandSingleAppearMotion;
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
    private WeakReference<View> latestWindow = new WeakReference<>(null);
    private PluginSymbols symbols;
    private PendingSingleAppear pendingSingle;
    private volatile boolean loggedFirstDraw;
    private volatile boolean loggedFirstSeedDraw;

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
            pendingSingle = null;
            for (WindowState state : new ArrayList<>(windowStates.values())) {
                if (state.seed != null) state.seed.finish(false);
                if (state.single != null) state.single.finish(true);
                if (state.split != null) state.split.finish();
            }
            windowStates.clear();
        }
        latestWindow = new WeakReference<>(null);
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
        loggedFirstSeedDraw = false;
    }

    private Object onExecute(XposedInterface.Chain chain) throws Throwable {
        PluginSymbols sym = symbols;
        boolean animate = false;
        View window = null;
        View view = null;
        String name = "";
        Object target = chain.getArg(0);
        if (sym != null && Looper.getMainLooper().isCurrentThread()) {
            try {
                Object delegate = sym.fExecutorDelegate.get(chain.getThisObject());
                if (delegate != null && sym.fDelegateWindowView.get(delegate) instanceof View w
                        && sym.fDelegateView.get(delegate) instanceof View v) {
                    window = w;
                    view = v;
                    latestWindow = new WeakReference<>(window);
                    Object transition = sym.mGetDispatchingTransition.invoke(delegate);
                    name = transition == null ? "" : transition.getClass().getSimpleName();
                    animate = !Boolean.TRUE.equals(chain.getArg(3)) && isFeatureEnabled();
                    synchronized (stateLock) {
                        trackTransition(sym, window, view, animate ? name : "", target);
                    }
                }
            } catch (Throwable error) {
                host.log(Log.WARN, "Island split detection failed", error);
            }
        }
        // Keep Folme's start state, config and callbacks intact for gesture interruption.
        Object result = chain.proceed();
        if (sym != null && animate && window != null && view != null
                && Looper.getMainLooper().isCurrentThread()
                && ("AppExpandedToBigIsland".equals(name) || "InitToBigIsland".equals(name))) {
            try {
                synchronized (stateLock) {
                    maybeStartSingleAppear(sym, window, view, name, target);
                }
            } catch (Throwable error) {
                host.log(Log.WARN, "Single island appear start failed", error);
            }
        }
        return result;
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
            if (getView.invoke(chain.getThisObject()) instanceof View view) {
                latestWindow = new WeakReference<>(view);
                if (chain.getArg(3) instanceof Bundle request && !request.getBoolean("ignore")
                        && isFeatureEnabled()) {
                    String pkg = request.getString("packageName", "");
                    if (!pkg.isEmpty() && (position || (Looper.getMainLooper().isCurrentThread()
                            && getApps.invoke(view, pkg) instanceof List<?> apps && !apps.isEmpty()))) {
                        window = view;
                    }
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
                pendingSingle = null;
                WindowState ws = windowStates.get(chain.getThisObject());
                if (ws != null) {
                    if (ws.seed != null) ws.seed.finish(false);
                    if (ws.single != null) ws.single.finish(true);
                    if (ws.impact != null) ws.impact.finish(true);
                    if (ws.split != null) ws.split.finish();
                    windowStates.remove(chain.getThisObject());
                }
            }
        }
        return chain.proceed();
    }

    private Object onDispatchDraw(XposedInterface.Chain chain) throws Throwable {
        Object result = chain.proceed();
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
                SingleSeedOverlay seed = ws == null ? null : ws.seed;
                if (seed != null && split == null && ws.single == null) {
                    seed.draw(canvas);
                }
            }
        }
        return result;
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
            ws = windowStates.get(window);
        }
        if (ws != null && ws.single != null) {
            if (view == ws.single.main && "BigIslandChanged".equals(name)) {
                ws.single.updateTarget(sym, view, target);
                return;
            }
            if (view != ws.single.main && IslandSplitTrigger.isRetiring(name)) return;
            ws.single.finish(true);
            ws = windowStates.get(window);
        }
        if (ws != null && ws.impact != null) {
            if (view == ws.impact.main && "BigIslandChanged".equals(name)) {
                ws.impact.updateResting(sym, view, target);
                return;
            }
            if (!IslandSplitTrigger.isMain(name) && !IslandSplitTrigger.isDirectArrival(name)
                    && !"BigIslandToSmallIsland".equals(name)
                    && !"SmallIslandChanged".equals(name)
                    && !IslandSplitTrigger.isRetiring(name)) {
                ws.impact.finish(true);
                ws = windowStates.get(window);
            }
        }
        long now = SystemClock.uptimeMillis();
        if (IslandSplitTrigger.isMain(name)) {
            if (ws == null) {
                ws = new WindowState(view, name, now);
                windowStates.put(window, ws);
            } else {
                ws.updateCandidate(view, name, now);
            }
            return;
        }
        if (ws != null && view != ws.candidate.get()
                && IslandSplitTrigger.keepCandidate(name, now - ws.timeMs)) return;
        boolean paired = ws != null && IslandSplitTrigger.matches(ws.event, name, now - ws.timeMs);
        View mainCandidate = ws != null ? ws.candidate.get() : null;
        if (ws != null && ws.seed == null && ws.single == null && ws.impact == null) {
            windowStates.remove(window);
        }
        if (!paired && !IslandSplitTrigger.isDirectArrival(name)) return;
        View main = paired ? mainCandidate : (View) sym.mGetCurrentBigIslandState.invoke(window);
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
        WindowState existing = windowStates.get(window);
        MultiImpactPlayback impact = existing != null ? existing.impact : null;
        boolean carryImpact = impact != null && (impact.main == main || impact.main == small);
        PillRect impactSnapshot = carryImpact ? impact.currentRect() : null;
        float impactDx = carryImpact ? impact.currentDx() : 0f;
        float impactTx = carryImpact ? impact.currentOffsetX() : 0f;
        float impactTy = carryImpact ? impact.currentOffsetY() : 0f;
        float impactArea = carryImpact ? impact.currentAreaOffset() : 0f;
        boolean impactOnMain = carryImpact && impact.main == main;
        boolean impactOnSmall = carryImpact && impact.main == small;
        String mainPkg = sym.mGetPkgName != null ? (String) sym.mGetPkgName.invoke(main) : null;
        boolean keepMainContent = !demoting && !impactOnSmall
                && !(carryImpact && mainPkg != null && mainPkg.equals(impact.pkg));
        PillRect start = impactSnapshot != null
                ? new PillRect(impactSnapshot.left - impactDx, impactSnapshot.top,
                        impactSnapshot.right - impactDx, impactSnapshot.bottom,
                        impactSnapshot.cornerRadius, impactSnapshot.alpha)
                : sym.splitApi.readBounds(sym, demoting ? small : main);
        if (start.width() < (carryImpact ? 1f : 1.5f) * big.height() || start.alpha < .1f
                || Math.abs(start.centerY() - big.centerY()) > big.height() * .4f
                || Math.abs(start.height() - big.height()) > big.height() * .5f) start = big;
        Object delegate = sym.mGetAnimatorDelegate.invoke(small);
        float islandScale = sym.fDelegateAnimScale == null ? 1 : sym.fDelegateAnimScale.getFloat(delegate);
        if (!Float.isFinite(islandScale) || islandScale <= .1f) return;
        float scale = clamp(durationScalePref() * islandScale, .5f, 2f);
        long now = SystemClock.uptimeMillis();
        if (existing != null) {
            if (existing.seed != null) existing.seed.finish(false);
            if (existing.single != null) existing.single.finish(true);
            if (existing.impact != null) {
                if (carryImpact) {
                    existing.impact.finishKeep(main, small);
                } else {
                    existing.impact.finish(true);
                }
            }
            if (existing.split != null) existing.split.finish();
        }
        pendingSingle = null;
        WindowState ws = existing != null ? existing : new WindowState(main, name, now);
        ws.updateCandidate(main, name, now);
        ws.split = new SplitPlayback(sym, ws, window, main, small, start, big, end, x, y,
                demoting, keepMainContent, scale, now, impactDx, impactTx, impactTy, impactArea,
                impactOnMain, impactOnSmall);
        windowStates.put(window, ws);
        if (ws.split.wasSkippingDraw) window.setWillNotDraw(false);
        window.getViewTreeObserver().addOnPreDrawListener(ws.split);
        window.addOnAttachStateChangeListener(ws.split);
        window.invalidate();
        host.log(Log.INFO, "Island split " + name + " main=" + bounds.toShortString()
                + " small=" + end.left + ".." + end.right + " carryImpact=" + carryImpact
                + " scale=" + scale, null);
    }

    void clearPendingSingleAppear(String pkg) {
        synchronized (stateLock) {
            if (pendingSingle != null && (pkg == null || pkg.isEmpty() || pkg.equals(pendingSingle.pkg))) {
                pendingSingle = null;
            }
            for (WindowState ws : new ArrayList<>(windowStates.values())) {
                if (ws.seed != null && (pkg == null || pkg.isEmpty() || pkg.equals(ws.seed.pkg))) {
                    ws.seed.finish(true);
                }
                if (ws.impact != null && (pkg == null || pkg.isEmpty() || pkg.equals(ws.impact.pkg))) {
                    ws.impact.startReturn();
                }
            }
        }
    }

    void onSeedEmerge(String pkg, float side, int overlapMs, Rect holeRect, Rect targetRect) {
        if (pkg == null || pkg.isEmpty()) return;
        synchronized (stateLock) {
            PluginSymbols sym = symbols;
            View window = latestWindow.get();
            if (sym == null || window == null || !window.isAttachedToWindow() || !isFeatureEnabled()) {
                return;
            }
            Object existingBig;
            Object existingSmall;
            Object existingExpanded;
            String bigStateName = "";
            try {
                existingBig = sym.mGetCurrentBigIslandState.invoke(window);
                existingSmall = sym.mGetCurrentSmallIslandState.invoke(window);
                existingExpanded = sym.mGetCurrentExpandedState.invoke(window);
                if (existingBig != null) {
                    bigStateName = stateName(sym, existingBig);
                }
            } catch (Throwable error) {
                host.log(Log.WARN, "Single seed state check failed", error);
                return;
            }
            if (existingExpanded != null) {
                pendingSingle = null;
                return;
            }
            WindowState ws = windowStates.get(window);
            if (ws != null && (ws.split != null || ws.single != null)) {
                pendingSingle = null;
                return;
            }
            float scale = clamp(durationScalePref(), 0.5f, 2f);
            float resolvedOverlap = IslandMultiImpactMotion.clampOverlap(overlapMs);
            long now = SystemClock.uptimeMillis();
            if (existingBig != null) {
                pendingSingle = null;
                if (existingBig instanceof View bigView && bigView.isAttachedToWindow()
                        && "BigIsland".equals(bigStateName)) {
                    try {
                        View smallView = existingSmall instanceof View sv && sv != bigView
                                && sv.isAttachedToWindow()
                                && "SmallIsland".equals(stateName(sym, sv))
                                ? sv : null;
                        startMultiImpact(sym, ws, window, bigView, smallView, pkg, side,
                                resolvedOverlap, existingSmall != null, scale, now);
                    } catch (Throwable error) {
                        host.log(Log.WARN, "Multi impact start failed", error);
                    }
                }
                return;
            }
            if (existingSmall != null || holeRect == null || holeRect.isEmpty()
                    || targetRect == null || targetRect.isEmpty()) {
                pendingSingle = null;
                return;
            }
            PillRect hole = toPillRect(holeRect);
            PillRect target = toPillRect(targetRect);
            if (ws == null) {
                ws = new WindowState(window, "SeedEmerge", now);
                windowStates.put(window, ws);
            } else if (ws.seed != null) {
                ws.seed.finish(false);
            }
            SingleSeedOverlay seed = new SingleSeedOverlay(
                    ws, window, pkg, target, hole, side, resolvedOverlap, scale, now);
            ws.seed = seed;
            pendingSingle = new PendingSingleAppear(pkg, side, resolvedOverlap, hole, target, now, scale, now);
            if (seed.wasSkippingDraw) window.setWillNotDraw(false);
            window.addOnAttachStateChangeListener(seed);
            window.invalidate();
            host.log(Log.INFO, "Island single seed " + pkg + " side=" + side + " overlap="
                    + Math.round(resolvedOverlap) + " hole=" + holeRect.toShortString()
                    + " target=" + targetRect.toShortString(), null);
        }
    }

    private void startMultiImpact(PluginSymbols sym, WindowState ws, View window, View bigView,
            View smallView, String pkg, float side, float overlapMs, boolean hasSmall,
            float scale, long now) throws Exception {
        float baseTx;
        float baseTy;
        PillRect resting = null;
        float smallBaseTx = 0f;
        float smallBaseTy = 0f;
        PillRect smallResting = null;
        float smallGap = 12f;
        if (ws != null && ws.impact != null && ws.impact.main == bigView) {
            baseTx = ws.impact.baseTx;
            baseTy = ws.impact.baseTy;
            resting = ws.impact.resting;
            if (smallView != null && ws.impact.small == smallView) {
                smallBaseTx = ws.impact.smallBaseTx;
                smallBaseTy = ws.impact.smallBaseTy;
                smallResting = ws.impact.smallResting;
                smallGap = ws.impact.smallGap;
            }
            ws.impact.finishKeep(bigView, smallView);
            ws = windowStates.get(window);
        } else {
            if (ws != null && ws.impact != null) {
                ws.impact.finish(true);
                ws = windowStates.get(window);
            }
            float[] props = sym.splitApi.readPropsAndBounds(sym, bigView);
            baseTx = props[0];
            baseTy = props[1];
            float w = props[4] - props[2];
            float h = props[5] - props[3];
            if (h > 0f && w > 1.5f * h) {
                resting = new PillRect(props[2], props[3], props[4], props[5], h * 0.5f, 1f);
            }
        }
        Rect bigRect = (Rect) sym.splitApi.bigRect.invoke(bigView, Boolean.TRUE);
        if (bigRect != null && !bigRect.isEmpty()
                && (resting == null || Math.abs(resting.height() - bigRect.height()) > bigRect.height() * 0.4f)) {
            resting = new PillRect(bigRect.left, bigRect.top, bigRect.right, bigRect.bottom,
                    bigRect.height() * 0.5f, 1f);
        }
        if (resting == null || resting.width() <= 0f || resting.height() <= 0f) return;

        if (smallView != null && smallResting == null) {
            float[] sProps = sym.splitApi.readPropsAndBounds(sym, smallView);
            float sw = sProps[4] - sProps[2];
            float sh = sProps[5] - sProps[3];
            if (sh > 0f && sw > 0.5f * sh && sProps[2] >= resting.right) {
                smallBaseTx = sProps[0];
                smallBaseTy = sProps[1];
                smallResting = new PillRect(sProps[2], sProps[3], sProps[4], sProps[5],
                        Math.min(sw, sh) * 0.5f, 1f);
                smallGap = Math.max(6f, smallResting.left - resting.right);
            } else {
                smallView = null;
            }
        }
        boolean blockRightCollision = hasSmall && smallView == null;
        if (ws == null) {
            ws = new WindowState(bigView, "MultiImpact", now);
            windowStates.put(window, ws);
        } else if (ws.seed != null) {
            ws.seed.finish(false);
        }
        MultiImpactPlayback playback = new MultiImpactPlayback(
                sym, ws, window, bigView, smallView, pkg, resting, baseTx, baseTy,
                smallResting, smallBaseTx, smallBaseTy, smallGap,
                side, overlapMs, blockRightCollision, scale, now);
        ws.impact = playback;
        window.getViewTreeObserver().addOnPreDrawListener(playback);
        window.addOnAttachStateChangeListener(playback);
        bigView.invalidate();
        if (smallView != null) smallView.invalidate();
        window.invalidate();
        host.log(Log.INFO, "Island multi impact " + pkg + " side=" + side
                + " overlap=" + Math.round(overlapMs) + " hasSmall=" + hasSmall
                + " coupledSmall=" + (smallView != null)
                + " resting=" + Math.round(resting.left) + ".." + Math.round(resting.right)
                + "x" + Math.round(resting.height()), null);
    }

    void onNativeExpand(String pkg, float side, int overlapMs, Rect holeRect, Rect targetRect) {
        if (pkg == null || pkg.isEmpty()) return;
        synchronized (stateLock) {
            long now = SystemClock.uptimeMillis();
            float effectiveSide = Float.isFinite(side) ? side
                    : (pendingSingle != null && pkg.equals(pendingSingle.pkg) ? pendingSingle.side : 0f);
            float effectiveOverlap = overlapMs > 0 ? Math.max(60f, Math.min(600f, overlapMs))
                    : (pendingSingle != null && pkg.equals(pendingSingle.pkg)
                            ? pendingSingle.overlapMs : IslandSingleAppearMotion.DEFAULT_OVERLAP_MS);
            PillRect hole = holeRect != null && !holeRect.isEmpty() ? toPillRect(holeRect)
                    : (pendingSingle != null && pkg.equals(pendingSingle.pkg) ? pendingSingle.hole : null);
            PillRect target = targetRect != null && !targetRect.isEmpty() ? toPillRect(targetRect)
                    : (pendingSingle != null && pkg.equals(pendingSingle.pkg) ? pendingSingle.target : null);
            long startMs = pendingSingle != null && pkg.equals(pendingSingle.pkg)
                    ? pendingSingle.startMs : 0L;
            float scale = pendingSingle != null && pkg.equals(pendingSingle.pkg)
                    ? pendingSingle.scale : clamp(durationScalePref(), 0.5f, 2f);
            View window = latestWindow.get();
            WindowState ws = window != null ? windowStates.get(window) : null;
            if (ws != null && ws.seed != null && pkg.equals(ws.seed.pkg)) {
                startMs = ws.seed.startMs;
                scale = ws.seed.scale;
                effectiveOverlap = ws.seed.overlapMs;
                if (Float.isNaN(side)) effectiveSide = ws.seed.side;
            }
            pendingSingle = new PendingSingleAppear(
                    pkg, effectiveSide, effectiveOverlap, hole, target, startMs, scale, now);
        }
    }

    private void maybeStartSingleAppear(PluginSymbols sym, View window, View view, String name,
            Object target) throws Exception {
        if (!window.isAttachedToWindow()) return;
        WindowState ws = windowStates.get(window);
        if (ws != null && (ws.split != null || ws.impact != null)) return;
        if (sym.mGetCurrentSmallIslandState.invoke(window) != null
                || sym.mGetCurrentExpandedState.invoke(window) != null) {
            return;
        }
        Object existingBig = sym.mGetCurrentBigIslandState.invoke(window);
        if (existingBig != null && existingBig != view && "BigIsland".equals(stateName(sym, existingBig))) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        String viewPkg = sym.mGetPkgName != null ? (String) sym.mGetPkgName.invoke(view) : null;
        PendingSingleAppear pending = pendingSingle;
        SingleSeedOverlay seed = ws != null ? ws.seed : null;
        boolean matchesPending = pending != null && now - pending.timeMs <= 1200L
                && (viewPkg == null || viewPkg.isEmpty() || viewPkg.equals(pending.pkg));
        boolean matchesSeed = seed != null && now - seed.startMs <= 900L
                && (viewPkg == null || viewPkg.isEmpty() || viewPkg.equals(seed.pkg));
        if (!matchesPending && !matchesSeed) return;
        pendingSingle = null;

        float[] targetPos = readTargetBounds(sym, view, target);
        if (targetPos == null) return;
        PillRect big = new PillRect(targetPos[2], targetPos[3], targetPos[4], targetPos[5],
                (targetPos[5] - targetPos[3]) * 0.5f, 1f);
        float tx = targetPos[0];
        float ty = targetPos[1];

        Object delegate = sym.mGetAnimatorDelegate.invoke(view);
        float islandScale = sym.fDelegateAnimScale == null ? 1f : sym.fDelegateAnimScale.getFloat(delegate);
        if (!Float.isFinite(islandScale) || islandScale <= .1f) islandScale = 1f;
        float scale = clamp(durationScalePref() * islandScale, .5f, 2f);

        float side = matchesSeed ? seed.side : pending.side;
        float overlapMs = matchesSeed ? seed.overlapMs : pending.overlapMs;
        PillRect hole = matchesSeed ? seed.hole : pending.hole;
        long startMs;
        if (matchesSeed) {
            float elapsedScaled = (now - seed.startMs) / Math.max(0.1f, seed.scale);
            startMs = now - Math.round(elapsedScaled * scale);
        } else if (pending != null && pending.startMs > 0L) {
            float elapsedScaled = (now - pending.startMs) / Math.max(0.1f, pending.scale);
            startMs = now - Math.round(elapsedScaled * scale);
        } else {
            startMs = now - Math.round(overlapMs * scale);
        }

        if (ws != null && ws.single != null) ws.single.finish(true);
        ws = windowStates.get(window);
        if (ws == null) {
            ws = new WindowState(view, name, now);
            windowStates.put(window, ws);
        }
        SingleAppearPlayback single = new SingleAppearPlayback(
                sym, ws, window, view, big, hole, tx, ty, side, overlapMs, scale, startMs);
        ws.single = single;
        single.applyInitialFrame(sym, now);
        window.getViewTreeObserver().addOnPreDrawListener(single);
        window.addOnAttachStateChangeListener(single);
        window.invalidate();
        host.log(Log.INFO, "Island single appear " + name + " pkg=" + viewPkg
                + " side=" + side + " big=" + big.left + ".." + big.right
                + " msAtStart=" + Math.round((now - startMs) / scale) + " scale=" + scale, null);
    }

    private float[] readTargetBounds(PluginSymbols sym, View view, Object target) throws Exception {
        if (target != null && containsProp(sym, target, sym.pClipStart)
                && containsProp(sym, target, sym.pClipEnd)
                && containsProp(sym, target, sym.pClipTop)
                && containsProp(sym, target, sym.pClipBottom)) {
            float x = containsProp(sym, target, sym.pContainerX)
                    ? readStateFloat(sym, target, sym.pContainerX) : 0f;
            float y = containsProp(sym, target, sym.pContainerTransY)
                    ? readStateFloat(sym, target, sym.pContainerTransY) : 0f;
            float left = x + readStateFloat(sym, target, sym.pClipStart);
            float top = y + readStateFloat(sym, target, sym.pClipTop);
            float right = x + readStateFloat(sym, target, sym.pClipEnd);
            float bottom = y + readStateFloat(sym, target, sym.pClipBottom);
            if (right > left && bottom > top) {
                return new float[]{x, y, left, top, right, bottom};
            }
        }
        Rect bounds = (Rect) sym.splitApi.bigRect.invoke(view, Boolean.TRUE);
        if (bounds == null || bounds.isEmpty()) return null;
        return new float[]{0f, 0f, bounds.left, bounds.top, bounds.right, bounds.bottom};
    }

    private static PillRect toPillRect(Rect r) {
        return new PillRect(r.left, r.top, r.right, r.bottom, Math.min(r.width(), r.height()) * 0.5f, 1f);
    }

    private final class SplitPlayback implements ViewTreeObserver.OnPreDrawListener,
            View.OnAttachStateChangeListener {
        final WindowState ws;
        final View window, main, small;
        final PillRect start, big, end;
        final float targetX, targetY, scale;
        final float impactDx, impactTx, impactTy, impactArea;
        final boolean hasImpactOnMain, hasImpactOnSmall;
        final boolean demoting, keepMainContent, wasSkippingDraw;
        final long startMs;

        final Background mainBg, smallBg;
        IslandMetaballMath.FusionState fusion = IslandMetaballMath.FusionState.INACTIVE;
        boolean loggedFusionGeometry;
        boolean drewFrame;

        SplitPlayback(PluginSymbols sym, WindowState ws, View window, View main, View small,
                PillRect start, PillRect big, PillRect end, float targetX, float targetY,
                boolean demoting, boolean keepMainContent, float scale, long startMs,
                float impactDx, float impactTx, float impactTy, float impactArea,
                boolean hasImpactOnMain, boolean hasImpactOnSmall)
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
            this.keepMainContent = keepMainContent;
            this.scale = scale;
            this.startMs = startMs;
            this.impactDx = impactDx;
            this.impactTx = impactTx;
            this.impactTy = impactTy;
            this.impactArea = impactArea;
            this.hasImpactOnMain = hasImpactOnMain;
            this.hasImpactOnSmall = hasImpactOnSmall;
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
                    float follow = IslandMultiImpactMotion.followThroughFactor(ms);
                    float mainFollowDx = impactDx * follow;
                    if (frame.small.alpha > 0f && ms > 180f && mainFollowDx > 0f) {
                        mainFollowDx = Math.min(mainFollowDx,
                                Math.max(0f, frame.small.left - frame.main.right - 4f));
                    }
                    float smallFollowDx = impactDx * follow * (1f - smoothRange(ms, 80f, 260f));
                    PillRect shiftedMain = shiftPillX(frame.main, mainFollowDx);
                    PillRect shiftedSmall = frame.small.alpha > 0f
                            ? shiftPillX(frame.small, smallFollowDx) : frame.small;

                    float tyBlend = 1f - smoothRange(ms, 0f, 220f);
                    float mainImpactTx = keepMainContent
                            ? (shiftedMain.centerX() - big.centerX()) * 0.88f
                            : (hasImpactOnMain ? impactTx * follow : 0f);
                    float mainImpactTy = hasImpactOnMain ? impactTy * tyBlend : 0f;
                    float mainImpactArea = hasImpactOnMain ? impactArea * follow : Float.NaN;
                    float smallImpactTx = hasImpactOnSmall ? impactTx * follow : 0f;
                    float smallImpactTy = hasImpactOnSmall ? impactTy * tyBlend : 0f;
                    float smallImpactArea = hasImpactOnSmall ? impactArea * follow : Float.NaN;

                    float mainAlpha;
                    float mainBlur;
                    if (keepMainContent) {
                        // Continuing BigIsland app keeps its text visible with mild elastic squeeze/blur.
                        float dip = smoothRange(ms, 0f, 150f) * (1f - smoothRange(ms, 170f, 380f));
                        float pinchBlur = clamp((1f - shiftedMain.width() / Math.max(1f, big.width())) * 0.85f, 0f, 0.45f);
                        mainAlpha = 1f;
                        mainBlur = Math.max(0.24f * dip, pinchBlur);
                    } else {
                        float reveal = frame.mainReveal;
                        float oldAlpha = demoting ? 0 : frame.outgoingAlpha;
                        mainAlpha = oldAlpha + reveal;
                        mainBlur = 1 - oldAlpha - reveal;
                    }
                    sym.splitApi.apply(sym, main, shiftedMain, mainImpactTx, mainImpactTy, mainAlpha,
                            mainBlur, 0, 0, mainImpactArea);
                    if (demoting && frame.outgoingAlpha > 0) {
                        // Keep the original main content in place while it blurs away.
                        sym.splitApi.apply(sym, small, shiftedMain, smallImpactTx, smallImpactTy,
                                frame.outgoingAlpha, 1 - frame.outgoingAlpha, 0, 0, smallImpactArea);
                    } else {
                        float tx = targetX + shiftedSmall.centerX() - end.centerX() + smallImpactTx;
                        float ty = targetY + shiftedSmall.centerY() - end.centerY() + smallImpactTy;
                        sym.splitApi.apply(sym, small, shiftedSmall, tx, ty, 0, 0,
                                frame.smallReveal, 1 - frame.smallReveal, smallImpactArea);
                    }
                    fusion = IslandMetaballMath.compute(shiftedMain, shiftedSmall,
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
            if (ws.seed == null && ws.single == null && ws.impact == null) windowStates.remove(window);
            restoreBackgrounds();
            if (wasSkippingDraw && ws.seed == null) window.setWillNotDraw(true);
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

    private final class SingleSeedOverlay implements View.OnAttachStateChangeListener {
        final WindowState ws;
        final View window;
        final String pkg;
        final PillRect target, hole;
        final float side, overlapMs, scale;
        final long startMs;
        final boolean wasSkippingDraw;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF rect = new RectF();

        SingleSeedOverlay(WindowState ws, View window, String pkg, PillRect target, PillRect hole,
                float side, float overlapMs, float scale, long startMs) {
            this.ws = ws;
            this.window = window;
            this.pkg = pkg;
            this.target = target;
            this.hole = hole;
            this.side = side;
            this.overlapMs = overlapMs;
            this.scale = scale;
            this.startMs = startMs;
            this.wasSkippingDraw = window.willNotDraw();
            paint.setColor(Color.BLACK);
            paint.setStyle(Paint.Style.FILL);
        }

        void draw(Canvas canvas) {
            if (ws.seed != this || !window.isAttachedToWindow() || !isFeatureEnabled()) {
                finish(true);
                return;
            }
            float ms = (SystemClock.uptimeMillis() - startMs) / scale;
            if (ms >= Math.max(680f, overlapMs + 400f)) {
                finish(true);
                return;
            }
            IslandSingleAppearMotion frame = new IslandSingleAppearMotion(
                    ms, target, hole, side, overlapMs);
            rect.set(frame.rect.left, frame.rect.top, frame.rect.right, frame.rect.bottom);
            canvas.drawRoundRect(rect, frame.rect.cornerRadius, frame.rect.cornerRadius, paint);
            if (!loggedFirstSeedDraw) {
                loggedFirstSeedDraw = true;
                host.log(Log.INFO, "Single seed canvas draw verified w="
                        + Math.round(rect.width()) + "x" + Math.round(rect.height()), null);
            }
            window.postInvalidateOnAnimation();
        }

        void finish(boolean invalidateWindow) {
            if (ws.seed != this) return;
            ws.seed = null;
            window.removeOnAttachStateChangeListener(this);
            if (ws.split == null && ws.single == null && ws.impact == null) windowStates.remove(window);
            if (wasSkippingDraw && ws.split == null) window.setWillNotDraw(true);
            if (invalidateWindow) window.invalidate();
        }

        @Override public void onViewDetachedFromWindow(View view) {
            synchronized (stateLock) { finish(false); }
        }

        @Override public void onViewAttachedToWindow(View view) {}
    }

    private final class SingleAppearPlayback implements ViewTreeObserver.OnPreDrawListener,
            View.OnAttachStateChangeListener {
        final WindowState ws;
        final View window, main, bigIslandView, fakeView;
        final PillRect hole;
        PillRect big;
        float targetX, targetY;
        final float side, overlapMs, scale;
        final int durationMs;
        final long startMs;

        SingleAppearPlayback(PluginSymbols sym, WindowState ws, View window, View main,
                PillRect big, PillRect hole, float targetX, float targetY,
                float side, float overlapMs, float scale, long startMs) throws Exception {
            this.ws = ws;
            this.window = window;
            this.main = main;
            this.big = big;
            this.hole = hole;
            this.targetX = targetX;
            this.targetY = targetY;
            this.side = side;
            this.overlapMs = overlapMs;
            this.durationMs = IslandSingleAppearMotion.durationMsForOverlap(overlapMs);
            this.scale = scale;
            this.startMs = startMs;
            this.bigIslandView = sym.mGetBigIslandView != null
                    ? (View) sym.mGetBigIslandView.invoke(main) : null;
            this.fakeView = sym.mGetFakeView != null
                    ? (View) sym.mGetFakeView.invoke(main) : null;
        }

        void updateTarget(PluginSymbols sym, View view, Object target) throws Exception {
            float[] updated = readTargetBounds(sym, view, target);
            if (updated == null) return;
            targetX = updated[0];
            targetY = updated[1];
            big = new PillRect(updated[2], updated[3], updated[4], updated[5],
                    (updated[5] - updated[3]) * 0.5f, 1f);
        }

        void applyInitialFrame(PluginSymbols sym, long now) throws Exception {
            ensureViewsVisible();
            float ms = Math.max(0f, (now - startMs) / scale);
            if (ms >= durationMs) return;
            IslandSingleAppearMotion frame = new IslandSingleAppearMotion(
                    ms, big, hole, side, overlapMs);
            sym.splitApi.applySingle(sym, main, frame.rect, targetX, targetY,
                    frame.contentAlpha, frame.contentBlur, frame.contentScale,
                    frame.areaLeftOffset, frame.areaRightOffset);
        }

        private void ensureViewsVisible() {
            if (main.getVisibility() != View.VISIBLE) main.setVisibility(View.VISIBLE);
            if (bigIslandView != null && bigIslandView.getVisibility() != View.VISIBLE) {
                bigIslandView.setVisibility(View.VISIBLE);
            }
            if (fakeView != null && fakeView.getVisibility() != View.INVISIBLE) {
                fakeView.setVisibility(View.INVISIBLE);
            }
        }

        @Override public boolean onPreDraw() {
            synchronized (stateLock) {
                if (ws.single != this) return true;
                try {
                    PluginSymbols sym = symbols;
                    if (sym == null || !window.isAttachedToWindow() || !main.isAttachedToWindow()
                            || !isFeatureEnabled()) {
                        finish(false);
                        return true;
                    }
                    long now = SystemClock.uptimeMillis();
                    float ms = (now - startMs) / scale;
                    if (ms >= durationMs || !"BigIsland".equals(stateName(sym, main))) {
                        if (ws.seed != null) ws.seed.finish(false);
                        finish(true);
                        return true;
                    }
                    ensureViewsVisible();
                    IslandSingleAppearMotion frame = new IslandSingleAppearMotion(
                            ms, big, hole, side, overlapMs);
                    sym.splitApi.applySingle(sym, main, frame.rect, targetX, targetY,
                            frame.contentAlpha, frame.contentBlur, frame.contentScale,
                            frame.areaLeftOffset, frame.areaRightOffset);
                    if (ws.seed != null) ws.seed.finish(false);
                    main.invalidate();
                    window.postInvalidateOnAnimation();
                } catch (Throwable error) {
                    host.log(Log.WARN, "Single appear frame failed", error);
                    finish(true);
                }
            }
            return true;
        }

        void finish(boolean restoreDelegate) {
            if (ws.single != this) return;
            ws.single = null;
            ViewTreeObserver observer = window.getViewTreeObserver();
            if (observer.isAlive()) observer.removeOnPreDrawListener(this);
            window.removeOnAttachStateChangeListener(this);
            if (ws.seed != null) ws.seed.finish(false);
            if (ws.split == null && ws.impact == null) windowStates.remove(window);
            if (restoreDelegate && symbols != null) {
                ensureViewsVisible();
                try {
                    Object delegate = symbols.mGetAnimatorDelegate.invoke(main);
                    if (delegate != null) symbols.splitApi.restore.invoke(delegate);
                } catch (Throwable error) {
                    host.log(Log.WARN, "Single appear restore failed", error);
                }
            }
        }

        @Override public void onViewDetachedFromWindow(View view) {
            synchronized (stateLock) { finish(false); }
        }

        @Override public void onViewAttachedToWindow(View view) {}
    }

    private static PillRect shiftPillX(PillRect rect, float dx) {
        if (Math.abs(dx) < 1e-3f) return rect;
        return new PillRect(rect.left + dx, rect.top, rect.right + dx, rect.bottom,
                rect.cornerRadius, rect.alpha);
    }

    private final class MultiImpactPlayback implements ViewTreeObserver.OnPreDrawListener,
            View.OnAttachStateChangeListener {
        final WindowState ws;
        final View window, main;
        View small;
        final String pkg;
        PillRect resting;
        PillRect smallResting;
        float baseTx, baseTy;
        float smallBaseTx, smallBaseTy, smallGap;
        final float side, overlapMs, scale;
        final boolean blockRightCollision;
        final long startMs;
        boolean returning;
        long returnStartMs;
        IslandMultiImpactMotion returnFrom;
        IslandMultiImpactMotion lastFrame;

        MultiImpactPlayback(PluginSymbols sym, WindowState ws, View window, View main, View small,
                String pkg, PillRect resting, float baseTx, float baseTy,
                PillRect smallResting, float smallBaseTx, float smallBaseTy, float smallGap,
                float side, float overlapMs, boolean blockRightCollision, float scale, long startMs) {
            this.ws = ws;
            this.window = window;
            this.main = main;
            this.small = small;
            this.pkg = pkg;
            this.resting = resting;
            this.baseTx = baseTx;
            this.baseTy = baseTy;
            this.smallResting = smallResting;
            this.smallBaseTx = smallBaseTx;
            this.smallBaseTy = smallBaseTy;
            this.smallGap = smallGap;
            this.side = side;
            this.overlapMs = overlapMs;
            this.blockRightCollision = blockRightCollision;
            this.scale = scale;
            this.startMs = startMs;
            this.lastFrame = new IslandMultiImpactMotion(
                    0f, resting, side, overlapMs, blockRightCollision);
        }

        void updateResting(PluginSymbols sym, View view, Object target) throws Exception {
            float[] updated = readTargetBounds(sym, view, target);
            if (updated == null) return;
            baseTx = updated[0];
            baseTy = updated[1];
            resting = new PillRect(updated[2], updated[3], updated[4], updated[5],
                    (updated[5] - updated[3]) * 0.5f, 1f);
        }

        void startReturn() {
            if (ws.impact != this || returning) return;
            if (lastFrame == null) {
                finish(true);
                return;
            }
            returning = true;
            returnStartMs = SystemClock.uptimeMillis();
            returnFrom = lastFrame;
            window.postInvalidateOnAnimation();
        }

        PillRect currentRect() {
            return lastFrame != null ? lastFrame.rect : resting;
        }

        float currentDx() {
            return lastFrame != null ? lastFrame.dx : 0f;
        }

        float currentOffsetX() {
            return lastFrame != null ? lastFrame.offsetX : 0f;
        }

        float currentOffsetY() {
            return lastFrame != null ? lastFrame.offsetY : 0f;
        }

        float currentAreaOffset() {
            return lastFrame != null ? lastFrame.areaOffset : 0f;
        }

        @Override public boolean onPreDraw() {
            synchronized (stateLock) {
                if (ws.impact != this) return true;
                try {
                    PluginSymbols sym = symbols;
                    if (sym == null || !window.isAttachedToWindow() || !main.isAttachedToWindow()
                            || !isFeatureEnabled() || !"BigIsland".equals(stateName(sym, main))) {
                        finish(false);
                        return true;
                    }
                    long now = SystemClock.uptimeMillis();
                    IslandMultiImpactMotion frame;
                    if (returning) {
                        float retMs = Math.max(0f, (now - returnStartMs) / scale);
                        if (retMs >= IslandMultiImpactMotion.RETURN_MS) {
                            finish(true);
                            return true;
                        }
                        frame = IslandMultiImpactMotion.interpolateToRest(
                                retMs, returnFrom, resting, baseTx, baseTy);
                    } else {
                        // Home already stretches overlapMs with user speed, so drive impact 1:1 with wall-clock ms.
                        float ms = Math.max(0f, now - startMs);
                        float totalMs = IslandMultiImpactMotion.clampOverlap(overlapMs)
                                + IslandMultiImpactMotion.OVERTIME_SETTLE_MS;
                        if (ms >= totalMs) {
                            finish(true);
                            return true;
                        }
                        frame = new IslandMultiImpactMotion(
                                ms, resting, side, overlapMs, blockRightCollision);
                    }
                    lastFrame = frame;
                    sym.splitApi.applySingle(sym, main, frame.rect,
                            baseTx + frame.offsetX, baseTy + frame.offsetY,
                            1f, frame.contentBlur, frame.contentScale,
                            frame.areaOffset, frame.areaOffset);
                    main.invalidate();
                    if (small != null && smallResting != null) {
                        if (small.isAttachedToWindow() && "SmallIsland".equals(stateName(sym, small))) {
                            PillRect smallRect = frame.coupledSmallRect(smallResting, smallGap);
                            float sTx = smallBaseTx + (smallRect.centerX() - smallResting.centerX()) * 0.85f;
                            float sTy = smallBaseTy + frame.dy;
                            sym.splitApi.apply(sym, small, smallRect, sTx, sTy,
                                    0f, 0f, 1f, frame.smallBlurAmount(), Float.NaN);
                            small.invalidate();
                        } else {
                            small = null;
                        }
                    }
                    window.postInvalidateOnAnimation();
                } catch (Throwable error) {
                    host.log(Log.WARN, "Multi impact frame failed", error);
                    finish(true);
                }
            }
            return true;
        }

        void finish(boolean restoreDelegate) {
            finishInternal(restoreDelegate, null, null);
        }

        void finishKeep(View keepMain, View keepSmall) {
            finishInternal(true, keepMain, keepSmall);
        }

        private void finishInternal(boolean restoreDelegate, View keepMain, View keepSmall) {
            if (ws.impact != this) return;
            ws.impact = null;
            ViewTreeObserver observer = window.getViewTreeObserver();
            if (observer.isAlive()) observer.removeOnPreDrawListener(this);
            window.removeOnAttachStateChangeListener(this);
            if (ws.seed == null && ws.single == null && ws.split == null) {
                windowStates.remove(window);
            }
            if (restoreDelegate && symbols != null) {
                if (main != keepMain && main != keepSmall) {
                    restoreViewDelegate(symbols, main);
                }
                if (small != null && small != keepMain && small != keepSmall) {
                    restoreViewDelegate(symbols, small);
                }
            }
        }

        private void restoreViewDelegate(PluginSymbols sym, View view) {
            try {
                Object delegate = sym.mGetAnimatorDelegate.invoke(view);
                if (delegate != null) sym.splitApi.restore.invoke(delegate);
            } catch (Throwable error) {
                host.log(Log.WARN, "Multi impact restore failed", error);
            }
        }

        @Override public void onViewDetachedFromWindow(View view) {
            synchronized (stateLock) { finish(false); }
        }

        @Override public void onViewAttachedToWindow(View view) {}
    }

    private record PendingSingleAppear(String pkg, float side, float overlapMs, PillRect hole,
            PillRect target, long startMs, float scale, long timeMs) {}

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

    private static float smoothRange(float value, float start, float end) {
        float t = clamp((value - start) / (end - start), 0f, 1f);
        return t * t * (3f - 2f * t);
    }

    private final class WindowState {
        WeakReference<View> candidate;
        String event;
        long timeMs;
        SplitPlayback split;
        SingleSeedOverlay seed;
        SingleAppearPlayback single;
        MultiImpactPlayback impact;

        WindowState(View view, String event, long timeMs) {
            updateCandidate(view, event, timeMs);
        }

        void updateCandidate(View view, String event, long timeMs) {
            this.candidate = new WeakReference<>(view);
            this.event = event;
            this.timeMs = timeMs;
        }
    }

    /** Use a fresh plugin snapshot for presentation only. Folme owns the actual end state. */
    private static final class SplitApi {
        final Method bigRect, snapshot, restore, update;
        final Field updater;
        final Field x, y, alpha, left, right, top, bottom, bigAlpha, bigBlur, bigScale;
        final Field bigAreaLeft, bigAreaRight;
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
            bigAreaLeft = PluginSymbols.optionalField(props, "bigIslandAreaLeft");
            bigAreaRight = PluginSymbols.optionalField(props, "bigIslandAreaRight");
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

        float[] readPropsAndBounds(PluginSymbols sym, View view) throws Exception {
            Object props = snapshot.invoke(sym.mGetAnimatorDelegate.invoke(view));
            float tx = x.getFloat(props);
            float ty = y.getFloat(props);
            return new float[]{
                    tx, ty,
                    tx + left.getFloat(props), ty + top.getFloat(props),
                    tx + right.getFloat(props), ty + bottom.getFloat(props)
            };
        }

        void apply(PluginSymbols sym, View view, PillRect rect, float tx, float ty,
                float mainOpacity, float mainBlur, float smallOpacity, float bubbleBlur,
                float areaOffset) throws Exception {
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
            if (Float.isFinite(areaOffset)) {
                if (bigAreaLeft != null) bigAreaLeft.setFloat(props, areaOffset);
                if (bigAreaRight != null) bigAreaRight.setFloat(props, areaOffset);
            }
            smallAlpha.setFloat(props, smallOpacity);
            smallBlur.setFloat(props, bubbleBlur * .945f);
            smallScale.setFloat(props, 1 - .18f * bubbleBlur);
            update.invoke(updater.get(delegate), props);
        }

        void applySingle(PluginSymbols sym, View view, PillRect rect, float tx, float ty,
                float mainOpacity, float mainBlur, float mainScale, float areaLeft, float areaRight)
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
            bigBlur.setFloat(props, mainBlur);
            bigScale.setFloat(props, mainScale);
            if (bigAreaLeft != null) bigAreaLeft.setFloat(props, areaLeft);
            if (bigAreaRight != null) bigAreaRight.setFloat(props, areaRight);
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
        final Method mGetPkgName, mGetBigIslandView, mGetFakeView;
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
            mGetPkgName = optionalMethod(baseContentCls, "getPkgName");
            mGetBigIslandView = optionalMethod(baseContentCls, "getBigIslandView");
            mGetFakeView = optionalMethod(baseContentCls, "getFakeView");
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

        private static Method optionalMethod(Class<?> cls, String name, Class<?>... params) {
            try {
                Method m = cls.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                return null;
            }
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
