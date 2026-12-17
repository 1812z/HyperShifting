package dev.island.iosanim.hooks;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.DisplayCutout;
import android.view.RoundedCorner;
import android.view.WindowManager;
import android.view.WindowMetrics;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import dev.island.iosanim.anim.IosProfile;
import dev.island.iosanim.anim.RateCurve;
import dev.island.iosanim.anim.NotificationOpenGatherMotion;
import dev.island.iosanim.config.IslandPrefs;
import io.github.libxposed.api.XposedInterface;

import static dev.island.iosanim.hooks.SystemUiOpenTrace.Stage.*;
import static dev.island.iosanim.hooks.SystemUiOpenTrace.note;

/** Correlates a fresh compact-island position with the launcher's synchronous close request. */
final class IslandFlightBridge {
    private static final String PLUGIN =
            "com.android.systemui.statusbar.notification.DynamicIslandPluginController";
    private static final String OVERVIEW = "com.android.systemui.recents.MiuiOverviewProxy";
    private static final String INTERFACE = "com.miui.systemui.shared.recents.IMiuiSystemUiProxy";
    private static final int CLOSE_START = 62;
    private static final int CONTINUE_OPEN = 69;
    private static final int OPEN_ANIM_START = 65;
    private static final int OPEN_ANIM_MAGIC = 0x4F50454E;
    private static final int OPEN_NO_CARD_TILT = 1 << 1;
    private static final int OPEN_HAS_GATHER = 1 << 2;
    private static final int EXPAND_TRIGGER = 0x00495345;
    private static final int EXPAND_MAGIC = 0x49534C45;
    private static final String ISLAND_CLOSE_FINISHED = "onDynamicPluginCallback_alreadyCloseAppEnd";
    private static final int MAX_AGE_MS = 750;
    private static final int MAGIC = 0x49534C44;
    private static final int CUTOUT = 0x484F4C45;
    private static final int BLUR = 0x424C5552;
    private static final int RATE = 0x52415445;
    private static final int SEED_POSITION = 0x504F534E;
    private static final int VERSION = 1;
    private static final int SPRING = 1, NATIVE_ALPHA = 2, LOG = 4, DEFER_EXPAND = 8, NO_CARD_TILT = 16;

    private record Target(String packageName, Rect rect, Rect small, long requestedAt,
                          Object pluginController) {}
    private record SeedGeometry(String packageName, Rect target, Rect hole, Rect small, long updatedAt) {}

    private final AtomicReference<Target> pending = new AtomicReference<>();
    private final AtomicReference<SeedGeometry> seedGeometry = new AtomicReference<>();
    private final SystemUiIslandRuntime.Host host;
    private final Method controller;
    private final Field context;
    private final Method sendWindowAnimEvent;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ThreadLocal<Boolean> dispatching = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private final DeferredExpandCoordinator coordinator;
    private final boolean canDeferHomeCompletion;
    private final IslandTransitionMotionHook transitionHook;
    private final OpeningShellTail shellTail;
    private Field fCurrentPlugin;
    private Method mStateFlowGetValue;
    private volatile boolean pluginAttachAttempted;
    private volatile int homeUid = -1;

    IslandFlightBridge(SystemUiIslandRuntime.Host host, ClassLoader loader) throws Exception {
        this.host = host;
        this.transitionHook = new IslandTransitionMotionHook(host);
        Class<?> overview = Class.forName(OVERVIEW, false, loader);
        controller = overview.getDeclaredMethod("getDynamicIslandController");
        controller.setAccessible(true);
        context = controller.getReturnType().getDeclaredField("context");
        context.setAccessible(true);
        Class<?> pluginControllerClass = Class.forName(PLUGIN, false, loader);
        Method transact = overview.getDeclaredMethod("onTransact", int.class, Parcel.class,
                Parcel.class, int.class);
        sendWindowAnimEvent = pluginControllerClass.getDeclaredMethod("sendWindowAnimEvent",
                String.class, boolean.class, boolean.class, Bundle.class);
        sendWindowAnimEvent.setAccessible(true);
        if (sendWindowAnimEvent.getReturnType() != Bundle.class || transact.getReturnType() != boolean.class
                || Modifier.isStatic(transact.getModifiers()) || !Binder.class.isAssignableFrom(overview)
                || !Context.class.isAssignableFrom(context.getType())) {
            throw new NoSuchMethodException("Unknown island IPC layout");
        }
        coordinator = new DeferredExpandCoordinator(new DeferredExpandCoordinator.Scheduler() {
            @Override
            public void post(Runnable action) {
                mainHandler.post(action);
            }

            @Override
            public void postDelayed(Runnable action, long delayMs) {
                mainHandler.postDelayed(action, delayMs);
            }

            @Override
            public void cancel(Runnable task) {
                if (task != null) mainHandler.removeCallbacks(task);
            }
        }, this::dispatchEvent);
        XposedInterface.HookHandle position = host.api().hook(sendWindowAnimEvent).setId("island_position")
                .intercept(this::observeEvent);
        try {
            host.api().hook(transact).setId("island_close_reply").intercept(this::onTransaction);
        } catch (Throwable error) {
            position.unhook();
            throw error;
        }
        shellTail = OpeningShellTail.install(host, loader);
        canDeferHomeCompletion = installHomeCompletionGuard(controller.getReturnType());
        installPluginLifecycleHooks(pluginControllerClass);
    }

    void setMiniWindowAvailable(boolean available) {
        transitionHook.setMiniWindowAvailable(available);
    }

    private boolean installHomeCompletionGuard(Class<?> controllerClass) {
        try {
            Method callback = controllerClass.getDeclaredMethod("onDynamicPluginCallback",
                    String.class, Bundle.class);
            if (callback.getReturnType() != void.class) return false;
            callback.setAccessible(true);
            host.api().hook(callback).setId("island_home_completion")
                    .intercept(chain -> {
                        if (ISLAND_CLOSE_FINISHED.equals(chain.getArg(0))
                                && chain.getArg(1) instanceof Bundle data) {
                            String pkg = data.getString("miui.pkg.name");
                            int userId = data.getInt("miui.user.id");
                            if (pkg != null) {
                                Object recipient = chain.getThisObject();
                                Bundle saved = new Bundle(data);
                                if (coordinator.deferHomeCompletion(pkg, userId, () -> {
                                    try {
                                        callback.invoke(recipient, ISLAND_CLOSE_FINISHED, saved);
                                        host.log(Log.INFO, "Home close completion released " + pkg, null);
                                    } catch (Throwable error) {
                                        host.log(Log.WARN, "Home close completion replay failed", error);
                                    }
                                })) {
                                    host.log(Log.INFO, "Home close completion deferred " + pkg, null);
                                    return null;
                                }
                            }
                        }
                        return chain.proceed();
                    });
            return true;
        } catch (Throwable error) {
            host.log(Log.WARN, "Home close completion guard unavailable", error);
            return false;
        }
    }

    private void installPluginLifecycleHooks(Class<?> pluginControllerClass) {
        try {
            fCurrentPlugin = pluginControllerClass.getDeclaredField("_currentPlugin");
            fCurrentPlugin.setAccessible(true);
            mStateFlowGetValue = fCurrentPlugin.getType().getMethod("getValue");
            mStateFlowGetValue.setAccessible(true);
        } catch (Throwable error) {
            fCurrentPlugin = null;
            mStateFlowGetValue = null;
            host.log(Log.WARN, "Plugin StateFlow reflection unavailable", error);
        }

        try {
            Method onLoaded = findMethodByArity(pluginControllerClass, "onPluginLoaded", 3);
            if (onLoaded != null) {
                host.api().hook(onLoaded).setId("island_plugin_loaded")
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            try {
                                if (chain.getArg(1) instanceof Context current) SystemUiOpenTrace.bind(current);
                                Object plugin = chain.getArg(0);
                                if (plugin != null) {
                                    ClassLoader pluginLoader = plugin.getClass().getClassLoader();
                                    transitionHook.attachIfNeeded(pluginLoader);
                                }
                            } catch (Throwable error) {
                                host.log(Log.WARN, "onPluginLoaded hook failed", error);
                            }
                            return result;
                        });
            }
            Method onUnloaded = findMethodByArity(pluginControllerClass, "onPluginUnloaded", 2);
            if (onUnloaded != null) {
                host.api().hook(onUnloaded).setId("island_plugin_unloaded")
                        .intercept(chain -> {
                            try {
                                pluginAttachAttempted = false;
                                transitionHook.detach();
                            } catch (Throwable error) {
                                host.log(Log.WARN, "onPluginUnloaded hook failed", error);
                            }
                            return chain.proceed();
                        });
            }
        } catch (Throwable error) {
            host.log(Log.WARN, "Plugin lifecycle hooks unavailable", error);
        }
    }

    private static Method findMethodByArity(Class<?> cls, String name, int arity) {
        for (Method m : cls.getDeclaredMethods()) {
            if (name.equals(m.getName()) && !m.isBridge() && m.getParameterCount() == arity) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private void tryAttachFromController(Object pluginController) {
        if (pluginController == null || transitionHook.isAttached() || pluginAttachAttempted
                || fCurrentPlugin == null || mStateFlowGetValue == null) {
            return;
        }
        pluginAttachAttempted = true;
        try {
            Object stateFlow = fCurrentPlugin.get(pluginController);
            Object holder = stateFlow != null ? mStateFlowGetValue.invoke(stateFlow) : null;
            if (holder == null) {
                pluginAttachAttempted = false;
                return;
            }
            Field pluginField = holder.getClass().getDeclaredField("plugin");
            pluginField.setAccessible(true);
            Object plugin = pluginField.get(holder);
            if (plugin != null) {
                ClassLoader pluginLoader = plugin.getClass().getClassLoader();
                transitionHook.attachIfNeeded(pluginLoader);
            } else {
                pluginAttachAttempted = false;
            }
        } catch (Throwable error) {
            host.log(Log.WARN, "Lazy plugin transition hook attach failed", error);
        }
    }

    private void dispatchEvent(Object pluginController, String eventName, Object bundleObj,
            DeferredExpandCoordinator.ExpandTiming timing) {
        if (pluginController == null) return;
        Bundle bundle = bundleObj instanceof Bundle b ? b : null;
        if ("close_app_no_anim".equals(eventName) && bundle != null) {
            String pkg = bundle.getString("packageName");
            if (pkg != null && !pkg.isEmpty()) {
                SeedGeometry geom = geometryFor(pkg);
                transitionHook.onNativeExpand(pkg, timing == null ? Float.NaN : timing.side(),
                        timing == null ? 0 : timing.overlapMs(),
                        geom != null ? new Rect(geom.hole) : null,
                        geom != null ? new Rect(geom.target) : null, timing != null && timing.early());
            }
        }
        dispatching.set(Boolean.TRUE);
        try {
            sendWindowAnimEvent.invoke(pluginController, eventName, false, false, bundle);
        } catch (Throwable error) {
            host.log(Log.WARN, "island " + eventName + " failed", error);
        } finally {
            dispatching.set(Boolean.FALSE);
        }
    }

    private SeedGeometry geometryFor(String pkg) {
        SeedGeometry geom = seedGeometry.get();
        if (geom == null || !pkg.equals(geom.packageName)) return null;
        if (SystemClock.uptimeMillis() - geom.updatedAt > 1500L) return null;
        return geom;
    }

    private Object observeEvent(XposedInterface.Chain chain) throws Throwable {
        if (!transitionHook.isAttached()) {
            tryAttachFromController(chain.getThisObject());
        }
        if (Boolean.TRUE.equals(dispatching.get())) {
            return chain.proceed();
        }
        String event = chain.getArg(0) instanceof String s ? s : null;
        if (event != null) switch (event) {
            case "request_open_position" -> {
                if (shellTail != null) shellTail.expect();
                note(OEM_POSITION_REQUEST);
            }
            case "open_app_start" -> note(OEM_OPEN_START);
            case "app_open_anim_start" -> note(OEM_APP_OPEN_START);
            case "open_app_no_anim" -> note(OEM_OPEN_NO_ANIMATION);
            case "open_app_error" -> note(OEM_OPEN_ERROR);
            case "open_app_timeout" -> note(OEM_OPEN_TIMEOUT);
            default -> { }
        }
        if (Boolean.TRUE.equals(chain.getArg(1))) return chain.proceed();
        boolean isInterrupted = Boolean.TRUE.equals(chain.getArg(2));
        if (shellTail != null && ("open_app_no_anim".equals(event) || "open_app_error".equals(event)
                || "open_app_timeout".equals(event) || "request_close_position".equals(event))) {
            shellTail.cancel();
        }
        Bundle request = chain.getArg(3) instanceof Bundle b ? b : null;
        String pkg = request == null ? null : request.getString("packageName");

        if ("request_close_position".equals(event)) {
            coordinator.onRequestClosePosition(pkg);
            mainHandler.post(() -> transitionHook.clearPendingSingleAppear(pkg));
            Object result = chain.proceed();
            if (isInterrupted) return result;
            try {
                Bundle position = result instanceof Bundle bundle ? bundle : null;
                Rect rect = position == null ? null : position.getParcelable("position", Rect.class);
                if (pkg == null || pkg.isEmpty() || pkg.length() > 255 || request.getBoolean("ignore")
                        || rect == null || rect.isEmpty()) {
                    pending.set(null);
                } else {
                    Rect small = position.getParcelable(IslandTransitionMotionHook.SMALL_FLIGHT_TARGET,
                            Rect.class);
                    pending.set(new Target(pkg, new Rect(rect), small, SystemClock.uptimeMillis(),
                            chain.getThisObject()));
                }
            } catch (Throwable error) {
                pending.set(null);
                host.log(Log.WARN, "island position unavailable", error);
            }
            return result;
        }

        if ("close_app_start".equals(event)) {
            if (!isInterrupted && pkg != null && !pkg.isEmpty()) {
                Bundle copy = request == null ? null : new Bundle(request);
                if (coordinator.captureStart(pkg, chain.getThisObject(), copy)) {
                    return null;
                }
            }
            return chain.proceed();
        }

        if ("close_app_end".equals(event)) {
            if (pkg != null && !pkg.isEmpty()) {
                Bundle end = !isInterrupted && !request.getBoolean("ignore") ? new Bundle(request) : null;
                if (end == null) coordinator.onInterrupt(pkg);
                else if (coordinator.onCloseEnd(pkg, end)) return null;
            }
            return chain.proceed();
        }

        if ("open_app_start".equals(event) || "request_open_position".equals(event)
                || "prepare_open_position".equals(event) || "app_open_anim_start".equals(event)
                || "open_app_no_anim".equals(event) || "close_to_expanded".equals(event)
                || "anim_paused".equals(event) || "close_app_no_anim".equals(event)
                || "open_app_error".equals(event) || "open_app_timeout".equals(event)) {
            coordinator.onInterrupt(pkg);
            mainHandler.post(() -> transitionHook.clearPendingSingleAppear(pkg));
        }
        return chain.proceed();
    }

    private Object onTransaction(XposedInterface.Chain chain) throws Throwable {
        int code = (int) chain.getArg(0);
        int flags = (int) chain.getArg(3);
        if (shellTail != null) {
            if (code == OpeningShellTail.SIGNAL) {
                try {
                    if (Binder.getCallingUid() != homeUid || homeUid <= 0
                            || (flags & IBinder.FLAG_ONEWAY) == 0
                            || !(chain.getThisObject() instanceof Binder proxy)
                            || !INTERFACE.equals(proxy.getInterfaceDescriptor())
                            || !(chain.getArg(1) instanceof Parcel p)) return Boolean.FALSE;
                    p.enforceInterface(INTERFACE);
                    return p.dataAvail() == 32 && p.readInt() == OpeningShellTail.MAGIC
                            && shellTail.confirm(p.readLong(), p.readLong(), p.readInt(), p.readInt(),
                                    p.readInt());
                } catch (Throwable ignored) { return Boolean.FALSE; }
            }
            if (code == CONTINUE_OPEN) shellTail.expect();
            if ((code == 61 || code == CLOSE_START || code == 67 || code == 68)
                    && Binder.getCallingUid() == homeUid && homeUid > 0) shellTail.cancel();
        }
        if (code == EXPAND_TRIGGER) {
            return handleExpandSignal(chain);
        }
        if (code == CONTINUE_OPEN || code == OPEN_ANIM_START) {
            return handleContinueOpen(chain);
        }
        if (code != CLOSE_START || (flags & IBinder.FLAG_ONEWAY) != 0) {
            return chain.proceed();
        }
        // Snapshot before dispatch. A request arriving while SystemUI posts the callback belongs
        // to the next flight, even when it comes from the same package.
        Target target = pending.get();
        int caller = Binder.getCallingUid();
        DeferredExpandCoordinator.Entry armed = maybeArmDeferred(target);
        Object result = chain.proceed();
        if (target == null || !Boolean.TRUE.equals(result)
                || SystemClock.uptimeMillis() - target.requestedAt > MAX_AGE_MS) {
            coordinator.onConfigResult(armed, false);
            return result;
        }
        long identity = Binder.clearCallingIdentity();
        boolean wroteDefer = false;
        int userId = -1;
        try {
            Binder proxy = (Binder) chain.getThisObject();
            Parcel data = (Parcel) chain.getArg(1);
            Parcel reply = (Parcel) chain.getArg(2);
            userId = requestUserId(data, target.packageName);
            if (!INTERFACE.equals(proxy.getInterfaceDescriptor()) || reply == null
                    || reply.dataPosition() != reply.dataSize() || reply.dataSize() < 4
                    || userId < 0) {
                return result;
            }
            Context sysui = (Context) context.get(controller.invoke(proxy));
            if (sysui != null && isSelectedHome(sysui, caller) && pending.compareAndSet(target, null)) {
                wroteDefer = appendConfig(sysui, reply, target, armed != null);
            }
        } catch (Throwable error) {
            host.log(Log.WARN, "island close configuration unavailable", error);
        } finally {
            coordinator.onConfigResult(armed, wroteDefer, userId);
            Binder.restoreCallingIdentity(identity);
        }
        return result;
    }

    private Object handleContinueOpen(XposedInterface.Chain chain) throws Throwable {
        boolean openStart = (int) chain.getArg(0) == OPEN_ANIM_START;
        note(openStart ? RX_65 : RX_69);
        Object result = chain.proceed();
        try {
            if (!Boolean.TRUE.equals(result)) {
                note(OEM_TRANSACTION_FAILED);
            } else if (chain.getThisObject() instanceof Binder proxy
                    && INTERFACE.equals(proxy.getInterfaceDescriptor())
                    && chain.getArg(2) instanceof Parcel reply) {
                Context sysui = (Context) context.get(controller.invoke(proxy));
                SystemUiOpenTrace.bind(sysui);
                if (sysui == null) {
                    note(CONTEXT_MISSING);
                } else if (!isSelectedHome(sysui, Binder.getCallingUid())) {
                    note(HOME_REJECTED);
                } else {
                    note(HOME_ACCEPTED);
                    appendOpenConfig(sysui, reply, (Parcel) chain.getArg(1), openStart);
                }
            } else {
                note(REPLY_MISSING);
            }
        } catch (Throwable error) {
            note(CONFIG_EXCEPTION);
            host.log(Log.WARN, "island open configuration unavailable", error);
        }
        return result;
    }

    private boolean appendOpenConfig(Context sysui, Parcel reply, Parcel request,
            boolean openStart) {
        SharedPreferences prefs = host.preferences();
        if (prefs == null || !prefs.getBoolean(IslandPrefs.KEY_ENABLED, IslandPrefs.DEFAULT_ENABLED)) {
            note(CONFIG_DISABLED);
            return false;
        }
        int mode = prefs.getInt(IslandPrefs.KEY_PROFILE, IslandPrefs.DEFAULT_PROFILE);
        if (mode != IslandPrefs.PROFILE_TABLE && mode != IslandPrefs.PROFILE_SPRING) {
            note(CONFIG_PROFILE_NATIVE);
            return false;
        }
        int durationPermille = Math.round(IslandPrefs.readDurationScale(prefs, IslandPrefs.KEY_DESKTOP_DURATION_SCALE) * 1000f);
        float duration = durationPermille / 1000f;
        WindowMetrics metrics = sysui.getSystemService(WindowManager.class).getMaximumWindowMetrics();
        Rect display = metrics.getBounds();
        if (display.width() >= display.height() || display.width() < 320) {
            note(CONFIG_UNSUPPORTED_DISPLAY);
            return false;
        }
        int cornerRadius = Math.round(display.width() * 0.095f);
        RoundedCorner tl = metrics.getWindowInsets().getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT);
        if (tl != null && tl.getRadius() > 0) {
            cornerRadius = tl.getRadius();
        }
        float density = sysui.getResources().getDisplayMetrics().density;
        int holeX = display.centerX();
        int holeY = Math.round(display.height() * 0.030f);
        int holeW = Math.round(28f * density);
        int holeH = Math.round(28f * density);
        DisplayCutout cutout = metrics.getWindowInsets().getDisplayCutout();
        if (cutout != null) {
            Rect hole = cutout.getBoundingRectTop();
            if (!hole.isEmpty()) {
                holeX = hole.centerX();
                holeW = hole.width();
                holeH = hole.height() <= hole.width() * 1.5f ? hole.height() : hole.width();
                holeY = hole.height() <= hole.width() * 1.5f ? hole.centerY() : Math.round(hole.top + holeH * 0.5f);
            }
        }
        int flags = prefs.getBoolean(IslandPrefs.KEY_LOGGING, IslandPrefs.DEFAULT_LOGGING) ? 1 : 0;
        NotificationOpenGather.Capture gather = null;
        if (!prefs.getBoolean(IslandPrefs.KEY_CARD_TILT, IslandPrefs.DEFAULT_CARD_TILT)) {
            flags |= OPEN_NO_CARD_TILT;
            note(CONFIG_TILT_OFF);
        } else {
            note(CONFIG_TILT_ON);
            if (openStart) {
                // The native launcher reads the package/user tail for OpenStart, not ContinueOpen.
                NotificationOpenGather.Capture candidate = transitionHook.notificationGatherCapture();
                if (candidate == null) {
                    note(CONFIG_GATHER_MISSING);
                } else if (requestUserId(request, candidate.packageName) < 0) {
                    note(CONFIG_GATHER_MISMATCH);
                } else {
                    gather = candidate;
                    flags |= OPEN_HAS_GATHER;
                    note(CONFIG_GATHER_MATCH);
                }
            }
        }
        long gatherStartNs = gather == null ? 0L
                : System.nanoTime() + NotificationOpenGatherMotion.PREPARE_DRAW_NS;
        int originalSize = reply.dataSize();
        try {
            RateCurve openRate = RateCurve.fromPreferences(prefs);
            if (!openRate.isLinear()) {
                reply.writeInt(0x4F524154); // ORAT; separate from the return curve suffix.
                for (int sample : openRate.toFixedPointSamples()) reply.writeInt(sample);
            }
            if (gather != null) {
                if (durationPermille > 1000 && shellTail != null) {
                    int task = shellTail.offer(gather.packageName, requestUserId(request, gather.packageName),
                            display, gatherStartNs, cornerRadius, openRate, durationPermille);
                    if (task > 0) {
                        reply.writeInt(OpeningShellTail.MAGIC);
                        reply.writeInt(task);
                    }
                }
                // Extension before the unchanged v4 tail, so a resident old
                // desktop can still parse v4 until its process is reloaded.
                reply.writeInt(0x4F56524C); // OVRL
                reply.writeInt(IslandPrefs.readOpenTriggerPercent(prefs));
                // The visual gather and Home reveal share one real draw clock.
                reply.writeLong(gatherStartNs);
            }
            reply.writeInt(OPEN_ANIM_MAGIC);
            reply.writeInt(4);
            reply.writeInt(flags);
            reply.writeInt(display.width());
            reply.writeInt(display.height());
            reply.writeInt(durationPermille);
            reply.writeInt(cornerRadius);
            reply.writeInt(holeX);
            reply.writeInt(holeY);
            reply.writeInt(holeW);
            reply.writeInt(holeH);
            reply.writeLong(gatherStartNs); // Zero when no outgoing notification gather was armed.
            reply.writeInt(IslandPrefs.readInitialBlur(prefs) * 10); // percent -> permille
        } catch (Throwable failure) {
            note(CONFIG_WRITE_FAILED);
            reply.setDataSize(originalSize);
            reply.setDataPosition(originalSize);
            throw failure;
        }
        note(openStart ? CONFIG_65_WRITTEN : CONFIG_69_WRITTEN);
        if (gather != null) transitionHook.acceptNotificationGather(gather,
                new NotificationOpenGatherMotion.Timeline(gatherStartNs,
                        NotificationOpenGatherMotion.durationMs(duration)));
        if ((flags & 1) != 0) {
            host.log(Log.INFO, "Home open target " + display.width() + "x" + display.height()
                    + " scale=" + duration + " corner=" + cornerRadius
                    + " hole=" + holeX + "," + holeY + " " + holeW + "x" + holeH, null);
        }
        return true;
    }

    private Boolean handleExpandSignal(XposedInterface.Chain chain) {
        int caller = Binder.getCallingUid();
        long identity = Binder.clearCallingIdentity();
        try {
            if (!(chain.getThisObject() instanceof Binder proxy)
                    || !INTERFACE.equals(proxy.getInterfaceDescriptor())) {
                return Boolean.FALSE;
            }
            Parcel data = (Parcel) chain.getArg(1);
            if (data == null) return Boolean.FALSE;
            data.enforceInterface(INTERFACE);
            if (data.readInt() != EXPAND_MAGIC) return Boolean.FALSE;
            int mode = data.readInt();
            byte[] rawPkg = data.createByteArray();
            if (rawPkg == null || rawPkg.length == 0 || rawPkg.length > 255) return Boolean.FALSE;
            float side = data.dataAvail() >= 4
                    ? Math.max(-1f, Math.min(1f, data.readInt() / 1000f)) : 0f;
            int overlapMs = data.dataAvail() >= 4 ? data.readInt() : 0;
            String pkg = new String(rawPkg, StandardCharsets.US_ASCII);
            Context sysui = (Context) context.get(controller.invoke(proxy));
            if (sysui == null || !isSelectedHome(sysui, caller)) return Boolean.FALSE;
            DeferredExpandCoordinator.ExpandTiming timing =
                    new DeferredExpandCoordinator.ExpandTiming(side, overlapMs);
            if (mode == DeferredExpandCoordinator.MODE_SEED_EMERGE) {
                long signalAt = SystemClock.uptimeMillis();
                DeferredExpandCoordinator.Entry flight = coordinator.acceptSeed(pkg, timing,
                        canDeferHomeCompletion);
                if (flight == null) return Boolean.FALSE;
                if (canDeferHomeCompletion) return Boolean.TRUE;
                SeedGeometry geom = geometryFor(pkg);
                Rect hole = geom != null ? new Rect(geom.hole) : null;
                Rect target = geom != null ? new Rect(geom.target) : null;
                mainHandler.post(() -> {
                    if (coordinator.isActiveFlight(flight)) {
                        transitionHook.onSeedEmerge(pkg, side, overlapMs, hole, target,
                                geom == null ? null : geom.small, signalAt, flight.handoffDelayMs);
                    }
                });
                return Boolean.TRUE;
            }
            return coordinator.onSignal(pkg, mode, timing);
        } catch (Throwable error) {
            host.log(Log.WARN, "island expand signal failed", error);
            return Boolean.FALSE;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private DeferredExpandCoordinator.Entry maybeArmDeferred(Target target) {
        if (target == null || SystemClock.uptimeMillis() - target.requestedAt > MAX_AGE_MS) {
            return null;
        }
        SharedPreferences prefs = host.preferences();
        if (prefs == null || !prefs.getBoolean(IslandPrefs.KEY_ENABLED, IslandPrefs.DEFAULT_ENABLED)) {
            return null;
        }
        int mode = prefs.getInt(IslandPrefs.KEY_PROFILE, IslandPrefs.DEFAULT_PROFILE);
        if (mode != IslandPrefs.PROFILE_TABLE && mode != IslandPrefs.PROFILE_SPRING) return null;
        float duration = IslandPrefs.readDurationScale(prefs, IslandPrefs.KEY_DESKTOP_DURATION_SCALE);
        if (IslandPrefs.nativeAlpha(prefs)) {
            return null;
        }
        boolean logging = prefs.getBoolean(IslandPrefs.KEY_LOGGING, IslandPrefs.DEFAULT_LOGGING);
        return coordinator.arm(target.packageName, duration, logging, target.pluginController,
                IslandPrefs.readHandoffDelayMs(prefs));
    }

    // The AIDL body ends with a UTF-16 package string (including NUL and padding) and user id.
    // Work on a copy to leave the framework parcel and its enforced interface header alone.
    private static int requestUserId(Parcel data, String pkg) {
        int size = 8 + ((2 * (pkg.length() + 1) + 3) & ~3);
        if (data == null || data.dataSize() < size || data.dataAvail() != 0) return -1;
        Parcel tail = Parcel.obtain();
        try {
            tail.appendFrom(data, data.dataSize() - size, size);
            tail.setDataPosition(0);
            return pkg.equals(tail.readString()) && tail.dataAvail() == 4 ? tail.readInt() : -1;
        } finally {
            tail.recycle();
        }
    }

    private boolean isSelectedHome(Context sysui, int caller) {
        if (caller == homeUid && caller > 0) return true;
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo home = sysui.getPackageManager().resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY);
        if (home == null || home.activityInfo == null || home.activityInfo.applicationInfo.uid != caller) {
            return false;
        }
        String pkg = home.activityInfo.packageName;
        if (!"com.miui.home".equals(pkg) && !"com.mi.android.globallauncher".equals(pkg)) return false;
        homeUid = caller;
        return true;
    }

    private boolean appendConfig(Context sysui, Parcel reply, Target flight,
            boolean deferExpand) {
        SharedPreferences prefs = host.preferences();
        if (prefs == null || !prefs.getBoolean(IslandPrefs.KEY_ENABLED, IslandPrefs.DEFAULT_ENABLED)) return false;
        int mode = prefs.getInt(IslandPrefs.KEY_PROFILE, IslandPrefs.DEFAULT_PROFILE);
        if (mode != IslandPrefs.PROFILE_TABLE && mode != IslandPrefs.PROFILE_SPRING) return false;
        float duration = IslandPrefs.readDurationScale(prefs, IslandPrefs.KEY_DESKTOP_DURATION_SCALE);
        Rect target = flight.rect;
        WindowMetrics metrics = sysui.getSystemService(WindowManager.class).getMaximumWindowMetrics();
        Rect display = metrics.getBounds();
        if (display.width() >= display.height() || !display.contains(target)) return false;
        DisplayMetrics resources = sysui.getResources().getDisplayMetrics();
        float density = resources.density;
        int cx = target.centerX(), cy = target.centerY();
        int seedHeight = Math.round(22f * density);
        int seedWidth = seedHeight;
        int maxSeedWidth = target.width();
        DisplayCutout cutout = metrics.getWindowInsets().getDisplayCutout();
        if (cutout != null) {
            Rect hole = cutout.getBoundingRectTop();
            if (!hole.isEmpty() && (target.contains(hole.centerX(), hole.centerY())
                    || Math.abs(target.centerY() - hole.centerY()) <= target.height())) {
                cx = hole.centerX();
                maxSeedWidth = Math.max(target.width(), hole.width());
                // Some Xiaomi ROMs report the entire top safe inset (0..150)
                // instead of the physical circular opening (74 px diameter).
                if (hole.height() <= hole.width() * 1.5f) {
                    cy = hole.centerY();
                    seedWidth = hole.width();
                    seedHeight = hole.height();
                } else {
                    seedWidth = hole.width();
                    seedHeight = hole.width();
                }
            }
        }
        seedWidth = Math.min(seedWidth, maxSeedWidth);
        seedHeight = Math.min(seedHeight, Math.min(seedWidth, target.height()));
        int flags = mode == IslandPrefs.PROFILE_SPRING ? SPRING : 0;
        if (IslandPrefs.nativeAlpha(prefs)) {
            flags |= NATIVE_ALPHA;
        } else if (deferExpand) {
            flags |= DEFER_EXPAND;
        }
        if (prefs.getBoolean(IslandPrefs.KEY_LOGGING, IslandPrefs.DEFAULT_LOGGING)) flags |= LOG;
        if (!prefs.getBoolean(IslandPrefs.KEY_CARD_TILT, IslandPrefs.DEFAULT_CARD_TILT)) {
            flags |= NO_CARD_TILT;
        }
        int pillWidth = target.width(), pillHeight = target.height();
        if (prefs.getInt(IslandPrefs.KEY_TARGET_MODE, IslandPrefs.DEFAULT_TARGET_MODE) == IslandPrefs.TARGET_IOS_PILL) {
            IosProfile profile = IosProfile.load();
            pillWidth = Math.round(prefs.getFloat(IslandPrefs.KEY_PILL_WIDTH_DP, profile.pillWidthDp) * density);
            pillHeight = Math.round(prefs.getFloat(IslandPrefs.KEY_PILL_HEIGHT_DP, profile.pillHeightDp) * density);
        }
        // The Rust proxy consumes only the original status. The native hook reads the fixed-size
        // tail with AParcel_marshal, without moving the status reader's cursor. See flight.cpp.
        // Prepend the optional cutout information. A still-running 0.2 launcher
        // can read its original twelve words during a SystemUI hot reload.
        int blur = IslandPrefs.readInitialBlur(prefs);
        int position = IslandPrefs.readSeedPositionPercent(prefs);
        RateCurve rateCurve = RateCurve.fromPreferences(prefs);
        int[] rateSamples = rateCurve.toFixedPointSamples();
        int[] suffix = {BLUR, blur, CUTOUT, cx, cy, seedWidth, seedHeight,
                MAGIC, VERSION, flags, display.width(), display.height(), target.left,
                target.top, target.right, target.bottom, Math.round(duration * 1000f), pillWidth, pillHeight};
        int[] words = new int[2 + 1 + rateSamples.length + suffix.length];
        words[0] = SEED_POSITION;
        words[1] = position;
        words[2] = RATE;
        System.arraycopy(rateSamples, 0, words, 3, rateSamples.length);
        System.arraycopy(suffix, 0, words, 3 + rateSamples.length, suffix.length);
        int originalSize = reply.dataSize();
        try {
            for (int word : words) reply.writeInt(word);
        } catch (Throwable failure) {
            reply.setDataSize(originalSize);
            reply.setDataPosition(originalSize);
            throw failure;
        }
        boolean wroteDefer = (flags & DEFER_EXPAND) != 0;
        if (wroteDefer) {
            int halfW = seedWidth / 2;
            int halfH = seedHeight / 2;
            seedGeometry.set(new SeedGeometry(flight.packageName, target,
                    new Rect(cx - halfW, cy - halfH, cx - halfW + seedWidth, cy - halfH + seedHeight),
                    flight.small, SystemClock.uptimeMillis()));
        }
        if ((flags & LOG) != 0) {
            host.log(Log.INFO, "Home close target " + target.toShortString()
                    + " hole=" + cx + "," + cy + " seed=" + seedWidth + "x" + seedHeight
                    + " defer=" + wroteDefer + " blur=" + blur + "%"
                    + " previewAt=" + position + "% small=" + flight.small, null);
        }
        return wroteDefer;
    }
}
