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
import dev.island.iosanim.anim.IslandSingleAppearMotion;
import dev.island.iosanim.anim.IslandSplitMotion;
import dev.island.iosanim.anim.NotificationOpenGatherMotion;
import dev.island.iosanim.config.IslandPrefs;
import io.github.libxposed.api.XposedInterface;

import static dev.island.iosanim.hooks.SystemUiOpenTrace.Stage.*;
import static dev.island.iosanim.hooks.SystemUiOpenTrace.note;

/** Only overrides the rendered frames of a paired compact-island split. */
final class IslandTransitionMotionHook {

    static final String SMALL_FLIGHT_TARGET = "dev.island.iosanim.small_flight_target";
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
    private volatile boolean miniWindowAvailable;
    private final IslandMetaballRenderer renderer;
    private final NotificationOpenGather notificationGather = new NotificationOpenGather();
    private static final long OUTGOING_SELF_BLUR_LIMIT_MS = 400L;
    private volatile OutgoingSelfBlur outgoingSelfBlur;

    private static final class OutgoingSelfBlur {
        final WeakReference<View> window, owner, child;
        final long deadlineMs;
        final float baseline;
        boolean reported; // main-thread-only playback
        OutgoingSelfBlur(View window, View owner, View child, float baseline) {
            this.window = new WeakReference<>(window);
            this.owner = new WeakReference<>(owner);
            this.child = new WeakReference<>(child);
            this.deadlineMs = SystemClock.uptimeMillis() + OUTGOING_SELF_BLUR_LIMIT_MS;
            this.baseline = baseline;
        }
    }
    private final Object stateLock = new Object();
    private final List<XposedInterface.HookHandle> handles = new ArrayList<>();
    private final WeakHashMap<View, WindowState> windowStates = new WeakHashMap<>();
    private final ThreadLocal<ClosePosition> closePosition = new ThreadLocal<>();

    private WeakReference<ClassLoader> hookedLoader = new WeakReference<>(null);
    private WeakReference<View> latestWindow = new WeakReference<>(null);
    private PluginSymbols symbols;
    private PendingSingleAppear pendingSingle;
    private PendingSplitImpact pendingSplitImpact;
    private SplitLeadIn splitLeadIn;
    private WeakReference<View> lastExpandedHiddenView = new WeakReference<>(null);
    private long lastExpandedHiddenAtMs;
    private long lastWindowTouchMs;
    private long splitArmedUntilMs;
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
                if (resolved.splitApi.updaterView != null && resolved.splitApi.updateContainer != null) {
                    installed.add(host.api().hook(resolved.splitApi.updateContainer)
                            .setId("island_split_container_frame")
                            .intercept(resolved.splitApi::onContainerUpdate));
                }
                if (resolved.splitApi.updaterView != null && resolved.splitApi.updateBigIsland != null
                        && resolved.splitApi.updateSmallIsland != null) {
                    installed.add(host.api().hook(resolved.splitApi.updateBigIsland)
                            .setId("island_big_content_frame")
                            .intercept(resolved.splitApi::onContentUpdate));
                    installed.add(host.api().hook(resolved.splitApi.updateSmallIsland)
                            .setId("island_small_content_frame")
                            .intercept(resolved.splitApi::onContentUpdate));
                }
                if (resolved.mUpdateAppExpandedStateWhenAnimStart != null
                        && resolved.mExpandedToHiddenAnimation != null) {
                    installed.add(host.api().hook(resolved.mUpdateAppExpandedStateWhenAnimStart)
                            .setId("island_expanded_hidden_anim")
                            .intercept(this::onUpdateAppExpandedStateWhenAnimStart));
                    note(PLUGIN_TRANSITION_BOUND);
                } else {
                    note(PLUGIN_TRANSITION_BIND_FAILED);
                }
            } catch (Throwable error) {
                for (XposedInterface.HookHandle handle : installed) {
                    try {
                        handle.unhook();
                    } catch (Throwable ignored) {
                    }
                }
                throw error;
            }
            if (resolved.splitApi.updateContentBlur != null && resolved.splitApi.updaterView != null
                    && resolved.splitApi.expandedBlur != null && resolved.mGetExpandedView != null) {
                try {
                    installed.add(host.api().hook(resolved.splitApi.updateContentBlur)
                            .setId("island_old_expanded_self_blur")
                            .intercept(chain -> onOutgoingSelfBlur(chain, resolved)));
                    note(OUTGOING_SELF_BLUR_BOUND);
                } catch (Throwable error) {
                    host.log(Log.WARN, "Old expanded card blur hook unavailable", error);
                }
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
                note(PLUGIN_POSITION_BOUND);
                host.log(Log.INFO, "Plugin main island flight target installed", null);
                Method getCloseRect = PluginSymbols.optionalMethod(controller,
                        "getAppCloseRealIslandRect$miui_dynamicisland_release",
                        resolved.mGetState.getReturnType(),
                        resolved.mGetCurrentBigIslandState.getReturnType(), String.class, boolean.class);
                if (getCloseRect != null) {
                    installed.add(host.api().hook(getCloseRect).setId("island_confirmed_close_rect")
                            .intercept(this::captureCloseRect));
                }
            } catch (Throwable error) {
                note(PLUGIN_POSITION_BIND_FAILED);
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
                        .intercept(chain -> onIslandEvent(chain, resolved, getWindow, rebuilding)));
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
            note(PLUGIN_TRANSITION_BIND_FAILED);
            host.log(Log.WARN, "Plugin transition & metaball hooks unavailable", error);
        }
    }

    synchronized void detach() {
        notificationGather.cancel();
        outgoingSelfBlur = null;
        synchronized (stateLock) {
            pendingSingle = null;
            pendingSplitImpact = null;
            if (splitLeadIn != null) splitLeadIn.finish();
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
                    animate = !Boolean.TRUE.equals(chain.getArg(3)) && isFeatureEnabled()
                            && (!IslandSplitTrigger.isMiniWindowReturn(name) || miniWindowEnabled());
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
                && IslandSplitTrigger.isBigArrival(name)) {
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

    private Object onIslandEvent(XposedInterface.Chain chain, PluginSymbols sym, Method getWindow,
            Method rebuilding) throws Throwable {
        Object event = chain.getArg(0);
        String name = event == null ? "" : event.getClass().getSimpleName();
        if ("AddDynamicIsland".equals(name)) return onActivityAdded(chain, sym, getWindow, rebuilding);
        if (!"ExitMiniWindow".equals(name) || !Looper.getMainLooper().isCurrentThread() || !isFeatureEnabled()
                || !miniWindowEnabled() || !(chain.getArg(1) instanceof View arriving)) {
            return chain.proceed();
        }
        View window = null;
        Object oldMain = null;
        Object oldSmall = null;
        try {
            if (!Boolean.TRUE.equals(rebuilding.invoke(chain.getThisObject()))
                    && getWindow.invoke(chain.getThisObject()) instanceof View view) {
                String before = stateName(sym, arriving);
                if ("MiniWindowExpanded".equals(before) || "SubMiniWindowExpanded".equals(before)) {
                    window = view;
                    oldMain = sym.mGetCurrentBigIslandState.invoke(window);
                    oldSmall = sym.mGetCurrentSmallIslandState.invoke(window);
                }
            }
        } catch (Throwable error) {
            window = null;
            host.log(Log.WARN, "Island event lookup failed", error);
        }
        Object result = chain.proceed();
        if (window == null) return result;
        try {
            synchronized (stateLock) {
                startResolvedMiniWindowArrival(sym, window, arriving, oldMain, oldSmall);
            }
        } catch (Throwable error) {
            host.log(Log.WARN, "Island event animation failed", error);
        }
        return result;
    }

    private Object onActivityAdded(XposedInterface.Chain chain, PluginSymbols sym, Method getWindow,
            Method rebuilding) throws Throwable {
        Object result = chain.proceed();
        Object event = chain.getArg(0);
        if (event == null || !"AddDynamicIsland".equals(event.getClass().getSimpleName())
                || !Looper.getMainLooper().isCurrentThread()) {
            return result;
        }
        try {
            if (isFeatureEnabled() && chain.getArg(1) instanceof View added
                    && !Boolean.TRUE.equals(rebuilding.invoke(chain.getThisObject()))
                    && getWindow.invoke(chain.getThisObject()) instanceof View window) {
                synchronized (stateLock) {
                    armSplitLocked(SystemClock.uptimeMillis(), 900L);
                    startCurrentPair(sym, window, "AddDynamicIsland", added, false);
                }
            }
        } catch (Throwable error) {
            host.log(Log.WARN, "Island addition lookup failed", error);
        }
        return result;
    }

    private void startResolvedMiniWindowArrival(PluginSymbols sym, View window, View arriving,
            Object oldMain, Object oldSmall) throws Exception {
        View main = (View) sym.mGetCurrentBigIslandState.invoke(window);
        View small = (View) sym.mGetCurrentSmallIslandState.invoke(window);
        if (!IslandSplitTrigger.isVisibleAddition(arriving, main, small)
                || (main == oldMain && small == oldSmall)) return;
        if (small != null) {
            String transition = oldMain == small ? "BigIslandToSmallIsland" : "MiniWindowToSmallIsland";
            startCurrentPair(sym, window, transition, arriving, true);
        } else if (main == arriving && "BigIsland".equals(stateName(sym, main))) {
            maybeStartSingleAppear(sym, window, main, "MiniWindowToBigIsland", null);
        }
    }

    private Object onWindowEvent(XposedInterface.Chain chain, PluginSymbols sym, Method getView,
            Method getApps) throws Throwable {
        String eventName = chain.getArg(0) instanceof String s ? s : null;
        boolean freeform = Boolean.TRUE.equals(chain.getArg(1));
        boolean interrupted = Boolean.TRUE.equals(chain.getArg(2));
        if (interrupted || "close_app_start".equals(eventName) || "open_app_error".equals(eventName)
                || "open_app_timeout".equals(eventName) || "open_app_no_anim".equals(eventName)
                || "close_to_expanded".equals(eventName)) {
            notificationGather.cancel();
            outgoingSelfBlur = null;
        }
        if ("request_open_position".equals(eventName)) {
            note(PLUGIN_POSITION_REQUEST);
            notificationGather.cancel();
            outgoingSelfBlur = null;
            Object result = chain.proceed();
            if (freeform) note(POSITION_FREEFORM);
            else if (interrupted) note(POSITION_INTERRUPTED);
            else if (!isFeatureEnabled()) note(POSITION_FEATURE_OFF);
            else if (!Looper.getMainLooper().isCurrentThread()) note(POSITION_NOT_MAIN);
            else if (sym.mExpandedToHiddenAnimation == null) note(POSITION_METHOD_MISSING);
            else if (chain.getArg(3) instanceof Bundle request && request.getBoolean("ignore")) {
                note(POSITION_IGNORED);
            } else {
                try {
                    if (getView.invoke(chain.getThisObject()) instanceof View windowView) {
                        SystemUiOpenTrace.bind(windowView.getContext());
                        latestWindow = new WeakReference<>(windowView);
                        Object expanded = sym.mGetCurrentExpandedState.invoke(windowView);
                        if (expanded instanceof View view
                                && sym.mExpandedToHiddenAnimation.getParameterTypes()[0].isInstance(view)) {
                            boolean prepared = false;
                            if (isOpenTiltEnabled() && sym.mUpdateAppExpandedStateWhenAnimStart != null
                                    && sym.mGetPkgName != null
                                    && sym.mGetPkgName.invoke(view) instanceof String pkg
                                    && (!(chain.getArg(3) instanceof Bundle request)
                                            || pkg.equals(request.getString("packageName", pkg)))) {
                                prepared = prepareNotificationGather(sym, windowView, view, pkg);
                                note(prepared ? GATHER_PREPARED : GATHER_UNAVAILABLE);
                            } else {
                                note(GATHER_UNAVAILABLE);
                            }
                            // Leave the actual card visible until the matched app-open event.
                            // Only the fallback starts a stock collapse during position lookup.
                            if (prepared) return result;
                            Object delegate = sym.mGetAnimatorDelegate.invoke(view);
                            if (delegate != null) {
                                // Keep the real card animated while the launcher prepares the open.
                                // The capture is a timing ticket, never a second set of pixels here.
                                lastExpandedHiddenView = new WeakReference<>(view);
                                lastExpandedHiddenAtMs = SystemClock.uptimeMillis();
                                armOutgoingSelfBlur(sym, windowView, view, delegate);
                                sym.mExpandedToHiddenAnimation.invoke(delegate, view, false);
                                note(NATIVE_COLLAPSE);
                                host.log(Log.INFO, "Island expand: native animated collapse before open", null);
                            } else {
                                note(POSITION_DELEGATE_MISSING);
                                notificationGather.cancel();
                            }
                        } else {
                            note(POSITION_EXPANDED_MISSING);
                        }
                    } else {
                        note(POSITION_WINDOW_MISSING);
                    }
                } catch (Throwable error) {
                    note(NATIVE_COLLAPSE_FAILED);
                    outgoingSelfBlur = null;
                    notificationGather.cancel();
                    lastExpandedHiddenView = new WeakReference<>(null);
                    lastExpandedHiddenAtMs = 0L;
                    host.log(Log.WARN, "Immediate expanded-hidden animation failed", error);
                }
            }
            return result;
        }
        boolean position = "request_close_position".equals(eventName);
        boolean miniWindowPosition = position && freeform && miniWindowEnabled() && isFeatureEnabled();
        if ((!position && !"close_app_start".equals(chain.getArg(0)))
                || (freeform && !miniWindowPosition)
                || (Boolean.TRUE.equals(chain.getArg(2)) && !miniWindowPosition)) {
            if (!Boolean.TRUE.equals(chain.getArg(2))
                    && (position || "close_app_start".equals(chain.getArg(0)))) {
                synchronized (stateLock) {
                    armSplitLocked(SystemClock.uptimeMillis(), 1800L);
                }
            }
            return chain.proceed();
        }
        View window = null;
        String pkg = null;
        try {
            if (getView.invoke(chain.getThisObject()) instanceof View view) {
                latestWindow = new WeakReference<>(view);
                if (chain.getArg(3) instanceof Bundle request && !request.getBoolean("ignore")
                        && isFeatureEnabled()) {
                    pkg = request.getString("packageName", "");
                    if (!pkg.isEmpty() && (position || (Looper.getMainLooper().isCurrentThread()
                            && getApps.invoke(view, pkg) instanceof List<?> apps && !apps.isEmpty()))) {
                        window = view;
                    }
                }
            }
        } catch (Throwable error) {
            host.log(Log.WARN, "Island flight lookup failed", error);
        }
        if (window == null) return chain.proceed();
        ClosePosition query = position ? new ClosePosition(pkg) : null;
        Object result;
        if (query != null) closePosition.set(query);
        try {
            result = chain.proceed();
        } finally {
            if (query != null) closePosition.remove();
        }
        try {
            if (position && result instanceof Bundle bundle) {
                // The plugin retains its small-island rectangle for the split at contact.
                Bundle target = !miniWindowPosition || query.small != null
                        ? redirectSmallIslandTarget(sym, window, bundle) : bundle;
                if (query.small != null) {
                    if (target == bundle) target = new Bundle(bundle);
                    target.putParcelable(SMALL_FLIGHT_TARGET, query.small);
                }
                return target;
            }
            if (!position) {
                // The controller has now resolved priority, including a third app sent to Hidden.
                synchronized (stateLock) {
                    armSplitLocked(SystemClock.uptimeMillis(), 1800L);
                    startCurrentPair(sym, window, "close_app_start", null, false);
                }
            }
        } catch (Throwable error) {
            host.log(Log.WARN, "Island flight event failed", error);
        }
        return result;
    }

    private void armOutgoingSelfBlur(PluginSymbols sym, View window, View owner, Object delegate) {
        if (!isOpenTiltEnabled() || sym.mGetExpandedView == null || sym.splitApi.expandedBlur == null
                || sym.splitApi.updateContentBlur == null || sym.splitApi.updaterView == null) return;
        try {
            if (!window.isAttachedToWindow() || !owner.isAttachedToWindow()
                    || sym.mGetCurrentExpandedState.invoke(window) != owner
                    || !(sym.mGetExpandedView.invoke(owner) instanceof View child)
                    || !child.isShown() || !child.isAttachedToWindow()) return;
            Object properties = sym.splitApi.snapshot.invoke(delegate);
            float baseline = sym.splitApi.expandedBlur.getFloat(properties);
            if (!Float.isFinite(baseline) || baseline < 0f) return;
            outgoingSelfBlur = new OutgoingSelfBlur(window, owner, child, baseline);
            note(OUTGOING_SELF_BLUR_ARMED);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Never interfere with the stock collapse if the exact content cannot be identified.
        }
    }

    private Object onOutgoingSelfBlur(XposedInterface.Chain chain, PluginSymbols sym) throws Throwable {
        OutgoingSelfBlur hold = outgoingSelfBlur;
        if (hold == null || !Looper.getMainLooper().isCurrentThread()) return chain.proceed();
        View owner = hold.owner.get();
        View child = hold.child.get();
        View window = hold.window.get();
        if (SystemClock.uptimeMillis() >= hold.deadlineMs || owner == null || child == null || window == null
                || !window.isAttachedToWindow() || !owner.isAttachedToWindow() || !child.isShown()) {
            outgoingSelfBlur = null;
            return chain.proceed();
        }
        if (chain.getArg(0) != child || !(chain.getArg(1) instanceof Float radius)
                || !Float.isFinite(radius) || radius <= hold.baseline) return chain.proceed();
        boolean matchesOwner;
        try {
            matchesOwner = sym.splitApi.updaterView.get(chain.getThisObject()) == owner
                    && sym.mGetExpandedView.invoke(owner) == child;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            outgoingSelfBlur = null;
            matchesOwner = false;
        }
        if (!matchesOwner) return chain.proceed();
        if (!hold.reported) {
            hold.reported = true;
            note(OUTGOING_SELF_BLUR_HELD);
        }
        // This is the vendor View self blur, never window/wallpaper or incoming texture blur.
        return chain.proceed(new Object[]{child, hold.baseline});
    }

    private boolean prepareNotificationGather(PluginSymbols sym, View window, View owner, String pkg) {
        try {
            if (!(sym.mGetContainer.invoke(owner) instanceof View container)) return false;
            PillRect visual = sym.splitApi.readBounds(sym, owner);
            Object compactOwner = sym.mGetCurrentBigIslandState.invoke(window);
            Rect compact = compactOwner instanceof View compactView && compactView != owner
                    ? (Rect) sym.splitApi.bigRect.invoke(compactView, Boolean.TRUE) : null;
            return notificationGather.prepare(window, owner, container, pkg, visual, compact);
        } catch (Throwable error) {
            notificationGather.cancel();
            host.log(Log.WARN, "Expanded notification gather unavailable", error);
            return false;
        }
    }

    NotificationOpenGather.Capture notificationGatherCapture() {
        return notificationGather.preparedCapture();
    }

    void acceptNotificationGather(NotificationOpenGather.Capture capture,
            NotificationOpenGatherMotion.Timeline timeline) {
        notificationGather.accept(capture, timeline);
    }

    private boolean isOpenTiltEnabled() {
        SharedPreferences prefs = host.preferences();
        return prefs != null && prefs.getBoolean(IslandPrefs.KEY_CARD_TILT, IslandPrefs.DEFAULT_CARD_TILT);
    }

    private Object captureCloseRect(XposedInterface.Chain chain) throws Throwable {
        Object result = chain.proceed();
        ClosePosition query = closePosition.get();
        if (query != null && query.pkg.equals(chain.getArg(2))) {
            Object state = chain.getArg(0);
            query.small = state != null && "SmallIsland".equals(state.getClass().getSimpleName())
                    && result instanceof Rect rect && !rect.isEmpty() ? new Rect(rect) : null;
        }
        return result;
    }

    private static final class ClosePosition {
        final String pkg;
        Rect small;

        ClosePosition(String pkg) {
            this.pkg = pkg;
        }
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
        if (chain.getArg(0) instanceof MotionEvent event) {
            int action = event.getActionMasked();
            synchronized (stateLock) {
                lastWindowTouchMs = SystemClock.uptimeMillis();
                splitArmedUntilMs = 0L;
                pendingSingle = null;
                pendingSplitImpact = null;
                if (action == MotionEvent.ACTION_DOWN) {
                    notificationGather.cancel();
                    outgoingSelfBlur = null;
                    if (splitLeadIn != null && splitLeadIn.window == chain.getThisObject()) {
                        splitLeadIn.finish();
                    }
                    WindowState ws = windowStates.get(chain.getThisObject());
                    if (ws != null) {
                        if (ws.seed != null) ws.seed.finish(false);
                        if (ws.single != null) ws.single.finish(true);
                        if (ws.split != null) ws.split.finish();
                        windowStates.remove(chain.getThisObject());
                    }
                }
            }
        }
        return chain.proceed();
    }

    /**
     * Present a previously recorded expanded card while the original method commits Hidden.
     * If recording is unsupported, keep the existing native collapse animation fallback.
     */
    private Object onUpdateAppExpandedStateWhenAnimStart(XposedInterface.Chain chain)
            throws Throwable {
        note(APP_OPEN_HOOK);
        if (chain.getArg(0) instanceof View contextView) SystemUiOpenTrace.bind(contextView.getContext());
        PluginSymbols sym = symbols;
        if (sym == null || !isFeatureEnabled() || !Looper.getMainLooper().isCurrentThread()
                || !(chain.getArg(0) instanceof View view)) {
            note(APP_OPEN_ORIGINAL);
            return chain.proceed();
        }
        if (view == lastExpandedHiddenView.get()
                && SystemClock.uptimeMillis() - lastExpandedHiddenAtMs < 600L) {
            note(APP_OPEN_KEEP_COLLAPSE);
            return null;
        }
        if (isOpenTiltEnabled() && notificationGather.onNativeOpen(view)) {
            note(APP_OPEN_GATHER);
            try {
                return chain.proceed();
            } catch (Throwable error) {
                notificationGather.cancel();
                throw error;
            }
        }
        // If a frozen notification wasn't ready, let the real card animate.
        notificationGather.cancel();
        try {
            Object delegate = sym.mGetAnimatorDelegate.invoke(view);
            if (delegate != null) {
                lastExpandedHiddenView = new WeakReference<>(view);
                lastExpandedHiddenAtMs = SystemClock.uptimeMillis();
                sym.mExpandedToHiddenAnimation.invoke(delegate, view, false);
                note(APP_OPEN_FALLBACK_COLLAPSE);
                host.log(Log.INFO, "Island expand: system expandedToHiddenAnimation", null);
                return null;
            }
        } catch (Throwable error) {
            note(APP_OPEN_FALLBACK_FAILED);
            host.log(Log.WARN, "Island expanded-hidden animation failed", error);
        }
        note(APP_OPEN_ORIGINAL);
        return chain.proceed();
    }

    private Object onDispatchDraw(XposedInterface.Chain chain) throws Throwable {
        if (chain.getArg(0) instanceof Canvas canvas) {
            synchronized (stateLock) {
                if (splitLeadIn != null && splitLeadIn.window == chain.getThisObject()) {
                    splitLeadIn.draw(canvas);
                }
                WindowState ws = windowStates.get(chain.getThisObject());
                SplitPlayback split = ws == null ? null : ws.split;
                if (split != null && split.presentedMain != null
                        && renderer.drawSplit(canvas, split.fusion, split.presentedMain, split.presentedSmall)
                        && !loggedFirstDraw) {
                    loggedFirstDraw = true;
                    host.log(Log.INFO, "Metaball GPU shader draw verified", null);
                }
            }
        }
        Object result = chain.proceed();
        if (chain.getArg(0) instanceof Canvas canvas) {
            synchronized (stateLock) {
                WindowState ws = windowStates.get(chain.getThisObject());
                SingleSeedOverlay seed = ws == null ? null : ws.seed;
                if (seed != null && ws.split == null && ws.single == null) {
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
                if (split != null && split.presentedMain != null) {
                    for (Background background : split.backgrounds) {
                        if (view == background.stroke) return null;
                    }
                }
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
        if (splitLeadIn != null && view == splitLeadIn.main && !"BigIslandChanged".equals(name)
                && !IslandSplitTrigger.isMain(name) && !"BigIslandToSmallIsland".equals(name)) {
            splitLeadIn.finish();
        }
        if (ws != null && ws.split != null) {
            if ((view == ws.split.main && "BigIslandChanged".equals(name))
                    || (view == ws.split.small && IslandSplitTrigger.keepsSmallPlayback(name))
                    || (view != ws.split.main && view != ws.split.small
                            && IslandSplitTrigger.isRetiring(name))) return;
            // The incoming native transition is about to write this view. Restoring its
            // outgoing delegate snapshot here can briefly show fully opaque text.
            ws.split.finish(view);
            ws = windowStates.get(window);
        }
        if (ws != null && ws.single != null) {
            if (view == ws.single.main && IslandSplitTrigger.isMain(name)) {
                ws.single.updateTarget(sym, view, target);
                return;
            }
            if (view != ws.single.main && IslandSplitTrigger.isRetiring(name)) return;
            ws.single.finish(view != ws.single.main);
            ws = windowStates.get(window);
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
        if (ws != null && ws.seed == null && ws.single == null) {
            windowStates.remove(window);
        }
        if (!paired && !IslandSplitTrigger.isDirectArrival(name)) return;
        boolean miniReturn = IslandSplitTrigger.isMiniWindowReturn(name)
                || (paired && IslandSplitTrigger.isMiniWindowReturn(ws.event));
        if (!miniReturn && !isSplitArmedLocked(now)) return;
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
        startSplit(sym, window, main, view, end, x, y, name, miniReturn);
    }

    private void startCurrentPair(PluginSymbols sym, View window, String event, View added, boolean miniReturn)
            throws Exception {
        View main = (View) sym.mGetCurrentBigIslandState.invoke(window);
        View small = (View) sym.mGetCurrentSmallIslandState.invoke(window);
        Object expanded = sym.mGetCurrentExpandedState.invoke(window);
        if (main == null || small == null || main == small
                || (added != null && !IslandSplitTrigger.isVisibleAddition(added, main, small))
                || (expanded != null && (!miniReturn || expanded != added))
                || !"BigIsland".equals(stateName(sym, main))
                || !"SmallIsland".equals(stateName(sym, small))) return;
        WindowState current = windowStates.get(window);
        if (current != null && current.split != null
                && current.split.main == main && current.split.small == small) return;
        Rect bounds = (Rect) sym.splitApi.bigRect.invoke(main, Boolean.TRUE);
        if (bounds == null || bounds.isEmpty()) return;
        int gap = (int) sym.mGetSpace.invoke(main);
        Rect rect = (Rect) sym.mGetSmallIslandRect.invoke(small, bounds.right + gap);
        if (rect == null || rect.isEmpty()) return;
        PillRect end = new PillRect(rect.left, rect.top, rect.right, rect.bottom, rect.height() / 2f, 1);
        // The plugin clips the bubble around the display centre, then translates its container.
        float offset = rect.centerX() - window.getResources().getDisplayMetrics().widthPixels / 2;
        startSplit(sym, window, main, small, end, offset, 0, event, miniReturn);
    }

    private void startSplit(PluginSymbols sym, View window, View main, View small, PillRect end,
            float x, float y, String name, boolean miniReturn) throws Exception {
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
        View outgoing = demoting ? small : main;
        PillRect start = sym.splitApi.readBounds(sym, outgoing);
        if (start.width() < 1.5f * big.height() || start.alpha < .1f
                || Math.abs(start.centerY() - big.centerY()) > big.height() * .4f
                || Math.abs(start.height() - big.height()) > big.height() * .5f) start = big;
        Object delegate = sym.mGetAnimatorDelegate.invoke(small);
        float islandScale = sym.fDelegateAnimScale == null ? 1 : sym.fDelegateAnimScale.getFloat(delegate);
        if (!Float.isFinite(islandScale) || islandScale <= .1f) return;
        float scale = clamp(splitDurationScalePref() * islandScale, .5f, 2f);
        splitArmedUntilMs = 0L;
        PendingSplitImpact splitImpact = pendingSplitImpact;
        long nowMs = SystemClock.uptimeMillis();
        boolean recentImpact = splitImpact != null && nowMs - splitImpact.timeMs <= 1500L;
        View incoming = demoting ? main : small;
        String incomingPkg = sym.mGetPkgName == null ? null : (String) sym.mGetPkgName.invoke(incoming);
        boolean matchingImpact = !miniReturn && recentImpact
                && (incomingPkg == null || incomingPkg.isEmpty() || incomingPkg.equals(splitImpact.pkg));
        if (!recentImpact || matchingImpact) pendingSplitImpact = null;
        float splitSide = matchingImpact ? splitImpact.side : 0f;
        boolean desktopHandoff = matchingImpact && splitImpact.handoff && !splitImpact.early
                && nowMs - splitImpact.timeMs <= 150L;
        SplitLeadIn preview = null;
        if (splitLeadIn != null) {
            if (desktopHandoff && !demoting && splitLeadIn.window == window && splitLeadIn.main == main
                    && splitLeadIn.pkg.equals(splitImpact.pkg) && splitLeadIn.matches(big, end)) {
                preview = splitLeadIn;
                PillRect rim = preview.base;
                start = new PillRect(start.left, rim.top, rim.right, rim.bottom, rim.cornerRadius, 1f);
            }
        }
        WindowState existing = windowStates.get(window);
        if (existing != null) {
            if (existing.seed != null) existing.seed.finish(false);
            if (existing.single != null) {
                existing.single.finish(existing.single.main != main && existing.single.main != small);
            }
            if (existing.split != null) existing.split.finish(main, small);
        }
        pendingSingle = null;
        WindowState ws = existing != null ? existing : new WindowState(main, name, nowMs);
        ws.updateCandidate(main, name, nowMs);
        ws.split = new SplitPlayback(sym, ws, window, main, small, start, big, end, x, y,
                demoting, sym.splitApi.readBigContentAlpha(sym, outgoing), splitSide, scale, nowMs,
                desktopHandoff, islandHorizontalFollow(), preview, miniReturn);
        if (splitLeadIn != null && preview == null) splitLeadIn.finish();
        windowStates.put(window, ws);
        if (ws.split.wasSkippingDraw) window.setWillNotDraw(false);
        window.getViewTreeObserver().addOnPreDrawListener(ws.split);
        window.addOnAttachStateChangeListener(ws.split);
        window.invalidate();
        host.log(Log.INFO, "Island split " + name + " main=" + bounds.toShortString()
                + " small=" + end.left + ".." + end.right + " side=" + splitSide
                + " scale=" + scale + " desktopHandoff=" + desktopHandoff
                + " usedPreview=" + (preview != null), null);
    }

    void clearPendingSingleAppear(String pkg) {
        synchronized (stateLock) {
            if (pendingSingle != null && (pkg == null || pkg.isEmpty() || pkg.equals(pendingSingle.pkg))) {
                pendingSingle = null;
            }
            if (pendingSplitImpact != null
                    && (pkg == null || pkg.isEmpty() || pkg.equals(pendingSplitImpact.pkg))) {
                pendingSplitImpact = null;
                splitArmedUntilMs = 0L;
            }
            if (splitLeadIn != null && (pkg == null || pkg.isEmpty() || pkg.equals(splitLeadIn.pkg))) {
                splitLeadIn.finish();
            }
            for (WindowState ws : new ArrayList<>(windowStates.values())) {
                if (ws.seed != null && (pkg == null || pkg.isEmpty() || pkg.equals(ws.seed.pkg))) {
                    ws.seed.finish(true);
                }
            }
        }
    }

    void onSeedEmerge(String pkg, float side, int overlapMs, Rect holeRect, Rect targetRect,
            Rect smallTarget, long signalAt, int handoffDelayMs) {
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        synchronized (stateLock) {
            PluginSymbols sym = symbols;
            View window = latestWindow.get();
            if (sym == null || window == null || !window.isAttachedToWindow() || !isFeatureEnabled()) {
                return;
            }
            if (splitLeadIn != null) splitLeadIn.finish();
            try {
                Object existingBig = sym.mGetCurrentBigIslandState.invoke(window);
                Object existingSmall = sym.mGetCurrentSmallIslandState.invoke(window);
                Object existingExpanded = sym.mGetCurrentExpandedState.invoke(window);
                if (existingBig != null || existingSmall != null || existingExpanded != null) {
                    pendingSingle = null;
                    boolean expandedVisible = existingExpanded instanceof View expanded && expanded.isShown()
                            && "Expanded".equals(stateName(sym, expanded));
                    if (existingBig != null && !expandedVisible && Float.isFinite(side)) {
                        long nowMs = SystemClock.uptimeMillis();
                        pendingSplitImpact = new PendingSplitImpact(pkg, side, nowMs, false, false);
                        armSplitLocked(nowMs, 1800L);
                        View displaced = existingSmall instanceof View bubble && bubble.isShown()
                                && "SmallIsland".equals(stateName(sym, bubble)) ? bubble : null;
                        if (existingBig instanceof View main && (displaced == null || smallTarget != null)
                                && overlapMs > 0 && renderer.isAvailable()) {
                            startSplitLeadIn(sym, window, main, displaced, pkg, smallTarget,
                                    signalAt, Math.min(overlapMs, 600) + handoffDelayMs);
                        }
                    } else {
                        pendingSplitImpact = null;
                    }
                    return;
                }
            } catch (Throwable error) {
                host.log(Log.WARN, "Island preview state check failed", error);
                return;
            }
            if (holeRect == null || holeRect.isEmpty() || targetRect == null || targetRect.isEmpty()) {
                return;
            }
            WindowState ws = windowStates.get(window);
            if (ws != null && (ws.split != null || ws.single != null)) {
                pendingSingle = null;
                return;
            }
            float scale = clamp(singleAppearDurationScalePref(), 0.5f, 2f);
            lastWindowTouchMs = 0L;
            float resolvedOverlap = overlapMs > 0 ? Math.max(60f, Math.min(600f, overlapMs))
                    : IslandSingleAppearMotion.DEFAULT_OVERLAP_MS;
            long now = SystemClock.uptimeMillis();
            PillRect hole = toPillRect(holeRect);
            PillRect target = toPillRect(targetRect);
            if (ws == null) {
                ws = new WindowState(window, "SeedEmerge", now);
                windowStates.put(window, ws);
            } else if (ws.seed != null) {
                ws.seed.finish(false);
            }
            SingleSeedOverlay seed = new SingleSeedOverlay(
                    ws, window, pkg, target, hole, islandHorizontalFollow() ? side : 0f,
                    resolvedOverlap, scale, now, IslandPrefs.readHandoffDelayMs(host.preferences()));
            ws.seed = seed;
            pendingSingle = new PendingSingleAppear(pkg, side, resolvedOverlap, hole, target, now, now);
            if (seed.wasSkippingDraw) window.setWillNotDraw(false);
            window.addOnAttachStateChangeListener(seed);
            window.invalidate();
            host.log(Log.INFO, "Island single seed " + pkg + " side=" + side + " overlap="
                    + Math.round(resolvedOverlap) + " hole=" + holeRect.toShortString()
                    + " target=" + targetRect.toShortString(), null);
        }
    }

    private void startSplitLeadIn(PluginSymbols sym, View window, View main, View displaced, String pkg,
            Rect smallTarget, long signalAt, int leadMs) throws Exception {
        WindowState ws = windowStates.get(window);
        if (!main.isShown() || !"BigIsland".equals(stateName(sym, main))
                || (ws != null && (ws.split != null || ws.single != null))) {
            host.log(Log.INFO, "Island split preview skipped: mainShown=" + main.isShown()
                    + " mainState=" + stateName(sym, main), null);
            return;
        }
        Rect bounds = (Rect) sym.splitApi.bigRect.invoke(main, Boolean.TRUE);
        if (bounds == null || bounds.isEmpty()) return;
        if (smallTarget == null) smallTarget = predictSmallTarget(sym, window, main, pkg, bounds);
        if (smallTarget == null || smallTarget.isEmpty() || smallTarget.left < bounds.right
                || smallTarget.left - bounds.right >= .5f * bounds.height()) {
            host.log(Log.INFO, "Island split preview skipped: main=" + bounds.toShortString()
                    + " small=" + smallTarget, null);
            return;
        }
        float rightLimit = Float.POSITIVE_INFINITY;
        if (displaced != null) {
            PillRect occupied = sym.splitApi.readBounds(sym, displaced);
            float occupiedLeft = occupied.alpha > .1f && occupied.height() > 0f
                    ? Math.min(smallTarget.left, occupied.left) : smallTarget.left;
            rightLimit = occupiedLeft - Math.max(2f, bounds.height() * .04f);
            if (rightLimit <= bounds.right) return;
        }
        splitLeadIn = new SplitLeadIn(window, main, pkg, toPillRect(bounds), toPillRect(smallTarget),
                rightLimit, new IslandSplitMotion.DesktopTimeline(signalAt, leadMs));
        splitLeadIn.attach();
        host.log(Log.INFO, "Island split preview " + pkg + " small=" + smallTarget.toShortString()
                + " leadMs=" + leadMs + " occupiedSmall=" + (displaced != null), null);
    }

    private static Rect predictSmallTarget(PluginSymbols sym, View window, View main, String pkg,
            Rect bounds) throws Exception {
        if (sym.mCalculateCollapse == null || sym.mRequestHasIsland == null
                || !(sym.mRequestHasIsland.invoke(window, pkg) instanceof List<?> apps)) return null;
        // The launcher may be given a cutout rect even when the app will become SmallIsland.
        // Use the window's collapse calculation to distinguish a visible arrival from Hidden.
        for (Object incoming : apps) {
            if (incoming == null || !"AppExpanded".equals(stateName(sym, incoming))) continue;
            Object endState = sym.mCalculateCollapse.invoke(window, incoming, Boolean.FALSE);
            if (endState != null && "SmallIsland".equals(endState.getClass().getSimpleName())) {
                int gap = (int) sym.mGetSpace.invoke(main);
                return (Rect) sym.mGetSmallIslandRect.invoke(incoming, bounds.right + gap);
            }
        }
        return null;
    }

    void onNativeExpand(String pkg, float side, int overlapMs, Rect holeRect, Rect targetRect, boolean early) {
        if (pkg == null || pkg.isEmpty()) return;
        synchronized (stateLock) {
            long now = SystemClock.uptimeMillis();
            armSplitLocked(now, 1800L);
            float splitSide = Float.isFinite(side) ? side
                    : pendingSplitImpact != null && pkg.equals(pendingSplitImpact.pkg)
                            ? pendingSplitImpact.side : 0f;
            pendingSplitImpact = new PendingSplitImpact(pkg, splitSide, now, true, early);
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
            View window = latestWindow.get();
            WindowState ws = window != null ? windowStates.get(window) : null;
            if (ws != null && ws.seed != null && pkg.equals(ws.seed.pkg)) {
                startMs = ws.seed.startMs;
                effectiveOverlap = ws.seed.overlapMs;
                if (Float.isNaN(side)) effectiveSide = ws.seed.side;
            }
            pendingSingle = new PendingSingleAppear(
                    pkg, effectiveSide, effectiveOverlap, hole, target, early ? now : startMs, now);
        }
    }

    private void maybeStartSingleAppear(PluginSymbols sym, View window, View view, String name,
            Object target) throws Exception {
        if (!window.isAttachedToWindow()) return;
        WindowState ws = windowStates.get(window);
        if (ws != null && (ws.split != null || ws.single != null)) return;
        boolean miniReturn = IslandSplitTrigger.isMiniWindowReturn(name);
        Object expanded = sym.mGetCurrentExpandedState.invoke(window);
        if (sym.mGetCurrentSmallIslandState.invoke(window) != null
                || (expanded != null && (!miniReturn || expanded != view))) {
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
        boolean matchesPending = !miniReturn && pending != null && now - pending.timeMs <= 1200L
                && (viewPkg == null || viewPkg.isEmpty() || viewPkg.equals(pending.pkg));
        boolean matchesSeed = !miniReturn && seed != null && now - seed.startMs <= 900L + seed.handoffDelayMs
                && (viewPkg == null || viewPkg.isEmpty() || viewPkg.equals(seed.pkg));
        if (!matchesPending && !matchesSeed && !miniReturn) return;
        if (!miniReturn) pendingSingle = null;
        splitArmedUntilMs = 0L;

        float[] targetPos = readTargetBounds(sym, view, target);
        if (targetPos == null) return;
        PillRect big = new PillRect(targetPos[2], targetPos[3], targetPos[4], targetPos[5],
                (targetPos[5] - targetPos[3]) * 0.5f, 1f);
        float tx = targetPos[0];
        float ty = targetPos[1];

        Object delegate = sym.mGetAnimatorDelegate.invoke(view);
        float islandScale = sym.fDelegateAnimScale == null ? 1f : sym.fDelegateAnimScale.getFloat(delegate);
        if (!Float.isFinite(islandScale) || islandScale <= .1f) islandScale = 1f;
        float scale = clamp(singleAppearDurationScalePref() * islandScale, .5f, 2f);

        float side = 0f;
        float overlapMs = IslandSingleAppearMotion.DEFAULT_OVERLAP_MS * scale;
        PillRect hole = null;
        long startMs = now;
        if (matchesSeed) {
            side = seed.side;
            overlapMs = seed.overlapMs;
            hole = seed.hole;
            startMs = seed.handoffDelayMs > 0 ? now - Math.round(overlapMs) : seed.startMs;
        } else if (matchesPending) {
            side = islandHorizontalFollow() ? pending.side : 0f;
            overlapMs = pending.overlapMs;
            hole = pending.hole;
            startMs = pending.startMs > 0L ? pending.startMs : now - Math.round(overlapMs);
        }

        if (ws == null) {
            ws = new WindowState(view, name, now);
            windowStates.put(window, ws);
        }
        SingleAppearPlayback single = new SingleAppearPlayback(
                sym, ws, window, view, big, hole, tx, ty, side, overlapMs, scale, startMs, miniReturn);
        ws.single = single;
        try {
            if (!single.applyFrame(sym, now)) {
                single.finish(false);
                return;
            }
        } catch (Throwable error) {
            single.finish(true);
            throw error;
        }
        window.getViewTreeObserver().addOnPreDrawListener(single);
        window.addOnAttachStateChangeListener(single);
        window.invalidate();
        host.log(Log.INFO, "Island single appear " + name + " pkg=" + viewPkg
                + " side=" + side + " big=" + big.left + ".." + big.right
                + " msAtStart=" + (now - startMs) + " scale=" + scale, null);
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

    /** Draw a small extension of the main rim without changing the island views. */
    private final class SplitLeadIn implements View.OnAttachStateChangeListener {
        final View window, main;
        final String pkg;
        final PillRect base, end;
        final float rightLimit, extension;
        final IslandSplitMotion.DesktopTimeline timeline;
        final Runnable stop;
        boolean drewPreview;

        SplitLeadIn(View window, View main, String pkg, PillRect base, PillRect end,
                float rightLimit, IslandSplitMotion.DesktopTimeline timeline) {
            this.window = window;
            this.main = main;
            this.pkg = pkg;
            this.base = base;
            this.end = end;
            this.rightLimit = rightLimit;
            extension = Math.min(.28f * end.width(), rightLimit - base.right);
            this.timeline = timeline;
            stop = () -> {
                synchronized (stateLock) { finish(); }
            };
        }

        void attach() {
            window.addOnAttachStateChangeListener(this);
            window.invalidate();
            window.postDelayed(stop, Math.max(0L,
                    timeline.startsAt() + timeline.leadMs() + 180L - SystemClock.uptimeMillis()));
        }

        void draw(Canvas canvas) {
            if (!main.isShown() || !isFeatureEnabled() || !renderer.isAvailable()) {
                finish();
                return;
            }
            long now = SystemClock.uptimeMillis();
            float phase = timeline.phaseAt(now);
            window.postInvalidateOnAnimation();
            PillRect bud = IslandSplitMotion.desktopBud(phase, base, end, extension);
            if (bud.right - base.right < .5f) return;
            IslandMetaballMath.FusionState fusion = IslandMetaballMath.compute(base, bud,
                    window.getResources().getDisplayMetrics().density, 0);
            int saved = canvas.save();
            try {
                if (canvas.clipRect(base.right - .4f * base.height(), base.top,
                        Math.min(rightLimit, fusion.drawRight), base.bottom) && renderer.draw(canvas, fusion)) {
                    if (!drewPreview) {
                        host.log(Log.INFO, "Island split rim preview drawn " + pkg + " elapsed="
                                + (now - timeline.startsAt()) + "ms phase=" + phase, null);
                    }
                    drewPreview = true;
                }
            } finally {
                canvas.restoreToCount(saved);
            }
        }

        boolean matches(PillRect mainTarget, PillRect smallTarget) {
            float tolerance = end.height() * .08f;
            // The main island can relayout its left content while the right rim stays in place.
            return drewPreview && Math.abs(base.right - mainTarget.right) <= tolerance
                    && Math.abs(base.top - mainTarget.top) <= tolerance
                    && Math.abs(base.bottom - mainTarget.bottom) <= tolerance
                    && Math.abs(end.left - smallTarget.left) <= tolerance
                    && Math.abs(end.right - smallTarget.right) <= tolerance
                    && Math.abs(end.top - smallTarget.top) <= tolerance
                    && Math.abs(end.bottom - smallTarget.bottom) <= tolerance;
        }

        void finish() {
            if (splitLeadIn != this) return;
            splitLeadIn = null;
            window.removeOnAttachStateChangeListener(this);
            window.removeCallbacks(stop);
            window.invalidate();
        }

        @Override public void onViewDetachedFromWindow(View view) {
            synchronized (stateLock) { finish(); }
        }

        @Override public void onViewAttachedToWindow(View view) {}
    }

    private final class SplitPlayback implements ViewTreeObserver.OnPreDrawListener,
            View.OnAttachStateChangeListener {
        final WindowState ws;
        final View window, main, small;
        final PillRect start, big, end;
        final SplitLeadIn preview;
        final float targetX, targetY, outgoingAlpha, splitSide, scale;
        final boolean demoting, wasSkippingDraw, desktopHandoff, horizontalFollow, miniReturn;
        final long startMs;

        final SplitApi api;
        final List<Background> backgrounds = new ArrayList<>(4);
        final List<FakeLayer> miniFakeLayers = new ArrayList<>(2);
        final IslandMetaballMath.SplitBridge bridge = new IslandMetaballMath.SplitBridge();
        IslandMetaballMath.FusionState fusion = IslandMetaballMath.FusionState.INACTIVE;
        IslandSplitMotion.DesktopContinuation continuation;
        PillRect presentedMain, presentedSmall;
        boolean loggedFusionGeometry;
        boolean drewFrame;

        SplitPlayback(PluginSymbols sym, WindowState ws, View window, View main, View small,
                PillRect start, PillRect big, PillRect end, float targetX, float targetY,
                boolean demoting, float outgoingAlpha, float splitSide, float scale, long startMs,
                boolean desktopHandoff, boolean horizontalFollow, SplitLeadIn preview, boolean miniReturn)
                throws Exception {
            api = sym.splitApi;
            addBackground(sym, main);
            addBackground(sym, small);
            if (sym.mGetFakeView != null) {
                if (sym.mGetFakeView.invoke(main) instanceof View fake) {
                    addBackground(sym, fake);
                    if (miniReturn) miniFakeLayers.add(new FakeLayer(fake));
                }
                if (sym.mGetFakeView.invoke(small) instanceof View fake) {
                    addBackground(sym, fake);
                    if (miniReturn) miniFakeLayers.add(new FakeLayer(fake));
                }
            }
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
            this.outgoingAlpha = outgoingAlpha;
            this.splitSide = splitSide;
            this.scale = scale;
            this.startMs = startMs;
            this.desktopHandoff = desktopHandoff;
            this.horizontalFollow = horizontalFollow;
            this.preview = preview;
            this.miniReturn = miniReturn;
        }

        private void addBackground(PluginSymbols sym, View view) throws Exception {
            for (Background background : backgrounds) {
                if (background.view == view) return;
            }
            backgrounds.add(new Background(sym, view));
        }

        @Override public boolean onPreDraw() {
            synchronized (stateLock) {
                if (ws.split != this) return true;
                try {
                    PluginSymbols sym = symbols;
                    long now = SystemClock.uptimeMillis();
                    float elapsedMs = now - startMs;
                    if (sym == null || !isFeatureEnabled()) {
                        finish();
                        return true;
                    }
                    if (!main.isAttachedToWindow() || !small.isAttachedToWindow()
                            || (!miniReturn && (!main.isShown() || !small.isShown()))
                            || !"BigIsland".equals(stateName(sym, main))
                            || !"SmallIsland".equals(stateName(sym, small))) {
                        if (!drewFrame && preview != null && splitLeadIn == preview && elapsedMs < 120f) {
                            window.postInvalidateOnAnimation();
                            return true;
                        }
                        if (!drewFrame) {
                            host.log(Log.INFO, "Island split stopped before draw, main="
                                    + main.isShown() + "/" + stateName(sym, main) + " small="
                                    + small.isShown() + "/" + stateName(sym, small), null);
                        }
                        finish(main, small);
                        return true;
                    }
                    if (continuation == null && preview != null && splitLeadIn == preview) {
                        continuation = preview.timeline.handoff(now, scale);
                        preview.finish();
                        host.log(Log.INFO, "Island split timeline handoff " + preview.pkg + " phase="
                                + continuation.startPhase() + " rate=" + continuation.initialRate(), null);
                    }
                    float ms = continuation != null ? continuation.phaseAt(now)
                            : desktopHandoff ? IslandSplitMotion.timeAtDesktopHandoff(elapsedMs, scale)
                            : elapsedMs / scale;
                    if (ms >= IslandSplitMotion.DURATION_MS) {
                        finish();
                        return true;
                    }
                    if (miniReturn) {
                        for (FakeLayer layer : miniFakeLayers) layer.hide();
                        if (main.getVisibility() != View.VISIBLE) main.setVisibility(View.VISIBLE);
                        if (small.getVisibility() != View.VISIBLE) small.setVisibility(View.VISIBLE);
                    }
                    drewFrame = true;
                    IslandSplitMotion frame = new IslandSplitMotion(ms, start, big, end, splitSide,
                            horizontalFollow);
                    float release = continuation == null ? 1f : continuation.release(ms);
                    PillRect mainFrame = IslandSplitMotion.desktopMain(start, frame.main, release);
                    PillRect smallFrame = continuation == null ? frame.small
                            : IslandSplitMotion.desktopSmall(ms, mainFrame, preview.end, preview.extension,
                                    frame, release);
                    if (presentedMain == null) {
                        for (Background background : backgrounds) api.ownBackground(background);
                    }
                    presentedMain = mainFrame;
                    presentedSmall = smallFrame;
                    float mainTx = frame.impactDx * 0.85f * release;
                    float mainTy = frame.impactDy * release;
                    float areaFollow = horizontalFollow && Math.abs(splitSide) > 1e-3f
                            ? frame.impactDx * 0.35f * release : Float.NaN;
                    float reveal = frame.mainReveal * release;
                    float fadedOutgoing = outgoingAlpha * (1f - (1f - frame.outgoingAlpha) * release);
                    float oldAlpha = demoting ? 0 : fadedOutgoing;
                    float mainAlpha = oldAlpha + reveal;
                    float mainBlur = 1 - oldAlpha - reveal;
                    sym.splitApi.apply(sym, main, mainFrame, mainTx, mainTy, mainAlpha,
                            mainBlur, 0, 0, areaFollow);
                    if (demoting && frame.outgoingAlpha > 0) {
                        // Keep the original main content in place while it blurs away.
                        sym.splitApi.apply(sym, small, frame.main, mainTx, mainTy, fadedOutgoing,
                                1 - fadedOutgoing, 0, 0, Float.NaN);
                    } else {
                        float tx = targetX + smallFrame.centerX() - end.centerX();
                        float ty = targetY + smallFrame.centerY() - end.centerY();
                        float smallReveal = frame.smallReveal * release;
                        sym.splitApi.apply(sym, small, smallFrame, tx, ty, 0, 0,
                                smallReveal, 1 - smallReveal, Float.NaN);
                    }
                    fusion = bridge.sample(mainFrame, smallFrame,
                            window.getResources().getDisplayMetrics().density);
                    if (fusion.active && !loggedFusionGeometry) {
                        loggedFusionGeometry = true;
                        host.log(Log.INFO, "Island split fusion geometry active k="
                                + Math.round(fusion.k), null);
                    }
                    // Keep the same background owner after pinch-off while both edges settle.
                    for (Background background : backgrounds) background.hide();
                    window.postInvalidateOnAnimation();
                } catch (Throwable error) {
                    host.log(Log.WARN, "Island split frame failed", error);
                    finish();
                }
            }
            return true;
        }

        void finish(View... takingOver) {
            if (ws.split != this) return;
            ws.split = null;
            if (preview != null) preview.finish();
            ViewTreeObserver observer = window.getViewTreeObserver();
            if (observer.isAlive()) observer.removeOnPreDrawListener(this);
            window.removeOnAttachStateChangeListener(this);
            if (ws.seed == null && ws.single == null) windowStates.remove(window);
            for (Background background : backgrounds) api.releaseBackground(background);
            for (FakeLayer layer : miniFakeLayers) layer.restore();
            if (wasSkippingDraw && ws.seed == null) window.setWillNotDraw(true);
            window.invalidate();
            PluginSymbols sym = symbols;
            if (sym == null) return;
            sym.splitApi.releaseContentFrame(main);
            sym.splitApi.releaseContentFrame(small);
            for (View view : new View[]{main, small}) {
                boolean restore = true;
                for (View successor : takingOver) {
                    if (successor == view) restore = false;
                }
                if (!restore) continue;
                try {
                    Object delegate = sym.mGetAnimatorDelegate.invoke(view);
                    if (delegate != null) sym.splitApi.restore.invoke(delegate);
                } catch (Throwable error) {
                    host.log(Log.WARN, "Island split restore failed", error);
                }
            }
        }

        @Override public void onViewDetachedFromWindow(View view) {
            synchronized (stateLock) { finish(main, small); }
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
        final int handoffDelayMs;
        final boolean wasSkippingDraw;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF rect = new RectF();
        boolean waitingForHandoff;

        SingleSeedOverlay(WindowState ws, View window, String pkg, PillRect target, PillRect hole,
                float side, float overlapMs, float scale, long startMs, int handoffDelayMs) {
            this.ws = ws;
            this.window = window;
            this.pkg = pkg;
            this.target = target;
            this.hole = hole;
            this.side = side;
            this.overlapMs = overlapMs;
            this.scale = scale;
            this.startMs = startMs;
            this.handoffDelayMs = handoffDelayMs;
            this.wasSkippingDraw = window.willNotDraw();
            paint.setColor(Color.BLACK);
            paint.setStyle(Paint.Style.FILL);
        }

        void draw(Canvas canvas) {
            if (ws.seed != this || !window.isAttachedToWindow() || !isFeatureEnabled()) {
                finish(true);
                return;
            }
            float ms = SystemClock.uptimeMillis() - startMs;
            float expiry = IslandSingleAppearMotion.durationMsForOverlap(overlapMs, scale);
            boolean hold = handoffDelayMs > 0 && ms >= overlapMs;
            if (handoffDelayMs > 0) expiry = Math.max(expiry, overlapMs + handoffDelayMs + 150f);
            if (ms >= expiry) {
                finish(true);
                return;
            }
            IslandSingleAppearMotion frame = new IslandSingleAppearMotion(
                    hold ? overlapMs : ms, target, hole, side, overlapMs, scale);
            rect.set(frame.rect.left, frame.rect.top, frame.rect.right, frame.rect.bottom);
            canvas.drawRoundRect(rect, frame.rect.cornerRadius, frame.rect.cornerRadius, paint);
            if (!loggedFirstSeedDraw) {
                loggedFirstSeedDraw = true;
                host.log(Log.INFO, "Single seed canvas draw verified w="
                        + Math.round(rect.width()) + "x" + Math.round(rect.height()), null);
            }
            if (!hold) {
                window.postInvalidateOnAnimation();
            } else if (!waitingForHandoff) {
                waitingForHandoff = true;
                window.postInvalidateDelayed((long) Math.ceil(expiry - ms));
            }
        }

        void finish(boolean invalidateWindow) {
            if (ws.seed != this) return;
            ws.seed = null;
            window.removeOnAttachStateChangeListener(this);
            if (ws.split == null && ws.single == null) windowStates.remove(window);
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
        final FakeLayer miniFakeLayer;
        final PillRect hole;
        PillRect big;
        float targetX, targetY;
        final float side, overlapMs, scale;
        final int durationMs;
        final long startMs;

        SingleAppearPlayback(PluginSymbols sym, WindowState ws, View window, View main,
                PillRect big, PillRect hole, float targetX, float targetY,
                float side, float overlapMs, float scale, long startMs, boolean miniReturn) throws Exception {
            this.ws = ws;
            this.window = window;
            this.main = main;
            this.big = big;
            this.hole = hole;
            this.targetX = targetX;
            this.targetY = targetY;
            this.side = side;
            this.overlapMs = overlapMs;
            this.durationMs = IslandSingleAppearMotion.durationMsForOverlap(overlapMs, scale);
            this.scale = scale;
            this.startMs = startMs;
            this.bigIslandView = sym.mGetBigIslandView != null
                    ? (View) sym.mGetBigIslandView.invoke(main) : null;
            this.fakeView = sym.mGetFakeView != null
                    ? (View) sym.mGetFakeView.invoke(main) : null;
            this.miniFakeLayer = miniReturn && fakeView != null ? new FakeLayer(fakeView) : null;
        }

        void updateTarget(PluginSymbols sym, View view, Object target) throws Exception {
            float[] updated = readTargetBounds(sym, view, target);
            if (updated == null) return;
            targetX = updated[0];
            targetY = updated[1];
            big = new PillRect(updated[2], updated[3], updated[4], updated[5],
                    (updated[5] - updated[3]) * 0.5f, 1f);
        }

        boolean applyFrame(PluginSymbols sym, long now) throws Exception {
            float ms = Math.max(0f, now - startMs);
            if (ms >= durationMs) return false;
            IslandSingleAppearMotion frame = new IslandSingleAppearMotion(
                    ms, big, hole, side, overlapMs, scale);
            sym.splitApi.applySingle(sym, main, frame.rect, targetX, targetY,
                    frame.contentAlpha, frame.contentBlur, frame.contentScale,
                    frame.areaLeftOffset, frame.areaRightOffset);
            ensureViewsVisible();
            return true;
        }

        private void ensureViewsVisible() {
            if (main.getVisibility() != View.VISIBLE) main.setVisibility(View.VISIBLE);
            if (bigIslandView != null && bigIslandView.getVisibility() != View.VISIBLE) {
                bigIslandView.setVisibility(View.VISIBLE);
            }
            if (miniFakeLayer != null) {
                miniFakeLayer.hide();
            } else if (fakeView != null && fakeView.getVisibility() != View.INVISIBLE) {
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
                    if (!"BigIsland".equals(stateName(sym, main))) {
                        finish(false);
                        return true;
                    }
                    if (!applyFrame(sym, now)) {
                        finish(true);
                        return true;
                    }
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
            if (miniFakeLayer != null) miniFakeLayer.restore();
            if (ws.split == null) windowStates.remove(window);
            PluginSymbols sym = symbols;
            if (sym == null) return;
            sym.splitApi.releaseContentFrame(main);
            if (restoreDelegate) {
                try {
                    Object delegate = sym.mGetAnimatorDelegate.invoke(main);
                    if (delegate != null) sym.splitApi.restore.invoke(delegate);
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

    private record PendingSingleAppear(String pkg, float side, float overlapMs, PillRect hole,
            PillRect target, long startMs, long timeMs) {}

    private record PendingSplitImpact(String pkg, float side, long timeMs, boolean handoff, boolean early) {}

    /** The fake view still receives the plugin's native completion and visibility callbacks. */
    private static final class FakeLayer {
        private final View view;
        private float originalAlpha = 1f;
        private boolean owned;

        FakeLayer(View view) {
            this.view = view;
        }

        void hide() {
            float alpha = view.getTransitionAlpha();
            if (!owned || alpha != 0f) {
                originalAlpha = alpha;
                owned = true;
                view.setTransitionAlpha(0f);
            }
        }

        void restore() {
            if (owned && view.getTransitionAlpha() == 0f) view.setTransitionAlpha(originalAlpha);
            owned = false;
        }
    }

    private static final class Background {
        final View view, container, stroke;
        Drawable hidden;
        int originalAlpha;

        Background(PluginSymbols sym, View view) throws Exception {
            this.view = view;
            container = (View) sym.mGetContainer.invoke(view);
            stroke = (View) sym.mGetBackgroundView.invoke(view);
        }

        void hide() {
            Drawable current = container == null ? null : container.getBackground();
            if (current != hidden) {
                restoreDrawable();
                if (current != null) {
                    hidden = current.mutate();
                    originalAlpha = hidden.getAlpha();
                }
            }
            if (hidden != null && hidden.getAlpha() != 0) {
                originalAlpha = hidden.getAlpha();
                hidden.setAlpha(0);
            }
        }

        void restoreDrawable() {
            if (hidden == null) return;
            hidden.setAlpha(originalAlpha);
            hidden = null;
        }

        void invalidateStroke() {
            if (stroke != null) stroke.invalidate();
        }
    }

    void setMiniWindowAvailable(boolean available) {
        miniWindowAvailable = available;
    }

    private boolean miniWindowEnabled() {
        return miniWindowAvailable && IslandPrefs.miniWindowEnabled(host.preferences());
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

    private void armSplitLocked(long now, long durationMs) {
        splitArmedUntilMs = Math.max(splitArmedUntilMs, now + durationMs);
        lastWindowTouchMs = 0L;
    }

    private boolean isSplitArmedLocked(long now) {
        return now <= splitArmedUntilMs
                && (lastWindowTouchMs <= 0L || now - lastWindowTouchMs > 1200L);
    }

    private float singleAppearDurationScalePref() {
        return IslandPrefs.readSingleAppearScale(host.preferences());
    }

    private float splitDurationScalePref() {
        return IslandPrefs.readSplitScale(host.preferences());
    }

    private boolean islandHorizontalFollow() {
        SharedPreferences prefs = host.preferences();
        return prefs == null ? IslandPrefs.DEFAULT_ISLAND_HORIZONTAL_FOLLOW
                : prefs.getBoolean(IslandPrefs.KEY_ISLAND_HORIZONTAL_FOLLOW,
                        IslandPrefs.DEFAULT_ISLAND_HORIZONTAL_FOLLOW);
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    private final class WindowState {
        WeakReference<View> candidate;
        String event;
        long timeMs;
        SplitPlayback split;
        SingleSeedOverlay seed;
        SingleAppearPlayback single;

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
        final Method updateBigIsland, updateSmallIsland, updateContainer, updateContentBlur;
        final Field updaterView;
        private final IdentityWeakMap<Object> contentFrames = new IdentityWeakMap<>();
        private final IdentityWeakMap<WeakReference<Background>> backgrounds = new IdentityWeakMap<>();
        final Field updater;
        final Field x, y, alpha, left, right, top, bottom, bigAlpha, bigBlur, bigScale;
        final Field bigAreaLeft, bigAreaRight;
        final Field smallAlpha, smallBlur, smallScale, expandedBlur;

        SplitApi(Class<?> base, Class<?> delegate, Class<?> updaterClass, Class<?> props)
                throws Exception {
            bigRect = PluginSymbols.accessibleMethod(base, "getBigIslandRect", Boolean.class);
            snapshot = PluginSymbols.accessibleMethod(delegate, "snapshotProperties");
            restore = PluginSymbols.accessibleMethod(delegate, "scheduleUpdate");
            updater = PluginSymbols.accessibleField(delegate, "propertyUpdater");
            update = PluginSymbols.accessibleMethod(updaterClass, "update", props);
            updateContainer = PluginSymbols.optionalMethod(updaterClass, "updateContainer", props);
            updateContentBlur = PluginSymbols.optionalMethod(updaterClass, "updateContentBlur", View.class, float.class);
            updateBigIsland = PluginSymbols.optionalMethod(updaterClass, "updateBigIsland", props);
            updateSmallIsland = PluginSymbols.optionalMethod(updaterClass, "updateSmallIsland", props);
            updaterView = PluginSymbols.optionalField(updaterClass, "view");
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
            expandedBlur = PluginSymbols.optionalField(props, "expandedBlur");
        }

        Object onContentUpdate(XposedInterface.Chain chain) throws Throwable {
            // Folme continues to run its callbacks and update its own state. Its intermediate
            // text alpha and blur must agree with the last frame presented by the playback.
            Object frame = contentFrames.get(updaterView.get(chain.getThisObject()));
            return frame == null || frame == chain.getArg(0)
                    ? chain.proceed() : chain.proceed(new Object[]{frame});
        }

        Object onContainerUpdate(XposedInterface.Chain chain) throws Throwable {
            Object view = updaterView.get(chain.getThisObject());
            WeakReference<Background> ref = backgrounds.get(view);
            Background background = ref == null ? null : ref.get();
            if (background == null) return chain.proceed();
            Object presented = contentFrames.get(view);
            // Native callbacks continue, but their clip and drawable cannot replace our frame.
            if (presented != null && presented != chain.getArg(0)) return null;
            Object result = chain.proceed();
            if (backgrounds.get(view) == ref) background.hide();
            return result;
        }

        void ownBackground(Background background) {
            backgrounds.put(background.view, new WeakReference<>(background));
            background.hide();
            background.invalidateStroke();
        }

        void releaseBackground(Background background) {
            WeakReference<Background> ref = backgrounds.get(background.view);
            if (ref == null || ref.get() != background) return;
            backgrounds.remove(background.view);
            background.restoreDrawable();
            background.invalidateStroke();
        }

        void releaseContentFrame(View view) {
            contentFrames.remove(view);
        }

        float readBigContentAlpha(PluginSymbols sym, View view) throws Exception {
            if (sym.mGetBigIslandView == null
                    || !(sym.mGetBigIslandView.invoke(view) instanceof View content)) return 1f;
            float opacity = content.getAlpha();
            return Float.isFinite(opacity) ? clamp(opacity, 0f, 1f) : 1f;
        }

        private void present(View view, Object delegate, Object props) throws Exception {
            contentFrames.put(view, props);
            update.invoke(updater.get(delegate), props);
        }

        PillRect readBounds(PluginSymbols sym, View view) throws Exception {
            Object props = snapshot.invoke(sym.mGetAnimatorDelegate.invoke(view));
            float tx = x.getFloat(props);
            float ty = y.getFloat(props);
            return new PillRect(tx + left.getFloat(props), ty + top.getFloat(props),
                    tx + right.getFloat(props), ty + bottom.getFloat(props), 0, alpha.getFloat(props));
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
            present(view, delegate, props);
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
            present(view, delegate, props);
        }
    }

    private static final class PluginSymbols {
        final SplitApi splitApi;
        final Method executeMethod, touchMethod, dispatchDrawMethod, bgOnDrawMethod;
        final Field fExecutorDelegate, fDelegateView, fDelegateWindowView, fDelegateAnimScale;
        final Method mGetDispatchingTransition, mAnimStateGetFloat, mAnimStateContains;
        final Object pContainerX, pContainerTransY, pClipStart, pClipEnd, pClipTop, pClipBottom;
        final Method mGetState, mGetContainer, mGetBackgroundView, mGetAnimatorDelegate;
        final Method mGetPkgName, mGetBigIslandView, mGetFakeView, mGetExpandedView;
        final Method mGetSpace, mGetCurrentExpandedState;
        final Method mGetCurrentBigIslandState, mGetCurrentSmallIslandState, mGetSmallIslandRect;
        final Method mRequestHasIsland, mCalculateCollapse;
        final Method mUpdateAppExpandedStateWhenAnimStart, mExpandedToHiddenAnimation;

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
            mGetExpandedView = optionalMethod(baseContentCls, "getExpandedView");
            mGetFakeView = optionalMethod(baseContentCls, "getFakeView");
            mGetCurrentBigIslandState = accessibleMethod(windowViewCls, "getCurrentBigIslandState");
            mGetCurrentSmallIslandState = accessibleMethod(windowViewCls, "getCurrentSmallIslandState");
            mRequestHasIsland = optionalMethod(windowViewCls, "requestHasIsland", String.class);
            mCalculateCollapse = optionalMethod(windowViewCls, "calculateCollapse",
                    mGetCurrentBigIslandState.getReturnType(), Boolean.class);
            mGetSpace = accessibleMethod(baseContentCls, "getSpace");
            mGetCurrentExpandedState = accessibleMethod(windowViewCls, "getCurrentExpandedState");
            mGetSmallIslandRect = accessibleMethod(baseContentCls, "getSmallIslandRect", int.class);
            Class<?> contentViewCls = Class.forName(
                    PKG_DYNAMIC_ISLAND + "window.content.DynamicIslandContentView", false, loader);
            Class<?> animControllerCls =
                    Class.forName(PKG_DYNAMIC_ISLAND + "anim.DynamicIslandAnimationController",
                            false, loader);
            mUpdateAppExpandedStateWhenAnimStart = optionalMethod(animControllerCls,
                    "updateAppExpandedStateWhenAnimStart", contentViewCls);
            // expandedToTempHiddenAnimation targets getCutoutAnimState() (camera cutout center),
            // whereas expandedToHiddenAnimation targets createHiddenProperties() (small-island slot).
            Method tempHidden = optionalMethod(delegateCls,
                    "expandedToTempHiddenAnimation", contentViewCls, boolean.class);
            mExpandedToHiddenAnimation = tempHidden != null ? tempHidden : optionalMethod(
                    delegateCls, "expandedToHiddenAnimation", contentViewCls, boolean.class);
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
