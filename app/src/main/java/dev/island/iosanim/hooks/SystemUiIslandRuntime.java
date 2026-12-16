package dev.island.iosanim.hooks;

import android.content.SharedPreferences;
import android.content.res.Resources;
import android.graphics.Rect;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import dev.island.iosanim.anim.IosProfile;
import dev.island.iosanim.config.IslandPrefs;
import dev.island.iosanim.miniwindow.MiniWindowEntryAnimationHook;
import io.github.libxposed.api.XposedInterface;

/**
 * Publishes the compact island geometry to the HYOS launcher. Older SystemUI builds
 * can also own a shrinking interrupt animation, driven by FOLME.
 *
 * <p>Everything is resolved by name at runtime and every hook is fail-closed: when a member is
 * missing, or a hook throws, the original method runs unchanged. Nothing here writes system
 * properties, touches the launcher process, or changes hand-off ownership.
 *
 * <p>Hook surface (see {@code analysis/xiaomi/sysui_island_report.md}):
 * <ul>
 *   <li>{@code DynamicIslandController.getOrCreateAnimController(int, String)} — after: remember
 *       which {@code AnimConfig} and {@code DynamicWindowAnimator} belong to the island.</li>
 *   <li>{@code AnimConfig.setEase(EaseStyle)} — before: when the island config is switched to
 *       {@code EASE_CLOSE_TO_EXPAND} for a shrinking window, open a session and replace the
 *       spring with a linear clock of the iOS duration.</li>
 *   <li>{@code AnimConfig.setSpecial(FloatProperty, long, float[])} — before: drop the per-property
 *       initial velocities while a session owns the values.</li>
 *   <li>{@code FloatProperty.setValue(Object, float)} of the island's {@code ANIM_*} properties —
 *       before: substitute the session's value for the frame.</li>
 * </ul>
 */
public final class SystemUiIslandRuntime {

    public interface Host {
        XposedInterface api();

        SharedPreferences preferences();

        void log(int priority, String message, Throwable error);
    }

    private static final String NOTIFICATION = "com.android.systemui.statusbar.notification.";
    private static final String ANIMATOR_CLASS = NOTIFICATION + "DynamicWindowAnimator";
    private static final String CONTROLLER_CLASS = NOTIFICATION + "DynamicIslandWindowAnimController";
    private static final String OWNER_CLASS = NOTIFICATION + "DynamicIslandController";
    private static final String ANIM_CONFIG_CLASS = "miuix.animation.base.AnimConfig";
    private static final String EASE_MANAGER_CLASS = "miuix.animation.utils.EaseManager";
    private static final String FLOAT_PROPERTY_CLASS = "miuix.animation.property.FloatProperty";
    private static final String ENTRY_STATE = "NORMAL_INTERRUPT_TO_ISLAND";
    private static final int LINEAR_STYLE = 1;

    private final Host host;
    private final ClassLoader classLoader;
    private volatile MiniWindowEntryAnimationHook miniWindow;
    private final List<XposedInterface.HookHandle> handles = new ArrayList<>();

    private final IdentityWeakMap<Object> configToController = new IdentityWeakMap<>();
    private final IdentityWeakMap<IslandSession> sessions = new IdentityWeakMap<>();

    private Method getOrCreateController;
    private Method setEase;
    private Method setSpecial;
    private Method getStyle;
    private final List<Method> propertySetters = new ArrayList<>();
    private final List<Method> cancelMethods = new ArrayList<>();

    private Field fControllerConfig;
    private Field fControllerAnimator;
    private Field fControllerState;
    private Field fControllerInfo;
    private Field fEndCenterX;
    private Field fEndCenterY;
    private Field fEndWidth;
    private Field fEndHeight;
    private Field fIslandRadius;

    private Field fInfoCenterX;
    private Field fInfoCenterY;
    private Field fInfoWidth;
    private Field fInfoHeight;
    private Field fInfoRadiusRatio;
    private Field fInfoAlpha;
    private Field fInfoTaskBounds;
    private Field fInfoCenterXVelocity;
    private Field fInfoCenterYVelocity;
    private Field fInfoWidthVelocity;
    private Field fInfoHeightVelocity;
    private Field fInfoRadiusRatioVelocity;
    private Field fInfoAlphaVelocity;

    private Object propCenterX;
    private Object propCenterY;
    private Object propWidth;
    private Object propHeight;
    private Object propRadiusRatio;
    private Object propAlpha;
    private Object entryStyle;

    public SystemUiIslandRuntime(Host host, ClassLoader classLoader) {
        this.host = host;
        this.classLoader = classLoader;
    }

    public boolean isMiniWindowIdle() {
        MiniWindowEntryAnimationHook hook = miniWindow;
        return hook == null || hook.isIdle();
    }

    public boolean install() {
        if (Build.VERSION.SDK_INT >= 37) {
            miniWindow = MiniWindowEntryAnimationHook.install(host, classLoader);
            try {
                IslandFlightBridge bridge = new IslandFlightBridge(host, classLoader);
                bridge.setMiniWindowAvailable(miniWindow != null);
                SystemUiOpenTrace.note(SystemUiOpenTrace.Stage.BRIDGE_BOUND);
                host.log(Log.INFO, "Home flight bridge installed", null);
                return true;
            } catch (Throwable error) {
                SystemUiOpenTrace.note(SystemUiOpenTrace.Stage.BRIDGE_BIND_FAILED);
                host.log(Log.WARN, "Home flight bridge unavailable", error);
                return miniWindow != null;
            }
        }
        try {
            if (!resolve()) {
                return false;
            }
            hook(getOrCreateController, "island_anim_controller", chain -> {
                Object result = chain.proceed();
                try {
                    if (result != null) {
                        remember(result);
                    }
                } catch (Throwable error) {
                    host.log(Log.WARN, "controller registration failed", error);
                }
                return result;
            });

            hook(setEase, "island_anim_ease", chain -> {
                Object replacement = null;
                try {
                    Object controller = configToController.get(chain.getThisObject());
                    if (controller != null) {
                        Object animator = fControllerAnimator.get(controller);
                        // Any reconfiguration of the island config starts a new animation: a
                        // session from a previous one must never leak into it.
                        sessions.remove(animator);
                        if (isEntryState(controller)) {
                            Object style = chain.getArg(0);
                            if (style != null && (entryStyle == null || style == entryStyle)) {
                                IslandSession session = createSession(controller);
                                if (session != null) {
                                    Object clock = linearStyle(session.clockDurationMs());
                                    if (clock != null) {
                                        sessions.put(session.animator, session);
                                        host.log(Log.INFO, "entry session: " + session.describe(),
                                                null);
                                        replacement = clock;
                                    }
                                }
                            }
                        }
                    }
                } catch (Throwable error) {
                    host.log(Log.WARN, "ease replacement failed", error);
                }
                return replacement == null ? chain.proceed() : chain.proceed(new Object[]{replacement});
            });

            hook(setSpecial, "island_anim_special", chain -> {
                try {
                    Object controller = configToController.get(chain.getThisObject());
                    if (controller != null) {
                        Object animator = fControllerAnimator.get(controller);
                        IslandSession session = sessions.get(animator);
                        if (session != null && !session.isExpired(SystemClock.uptimeMillis())) {
                            // The initial velocities only mean something to the native spring;
                            // the session carries its own velocity model.
                            return chain.getThisObject();
                        }
                    }
                } catch (Throwable error) {
                    host.log(Log.WARN, "special suppression failed", error);
                }
                return chain.proceed();
            });

            for (Method setter : propertySetters) {
                hook(setter, "island_anim_value", chain -> {
                    Object[] replacement = null;
                    try {
                        List<Object> args = chain.getArgs();
                        if (args.size() >= 2 && args.get(0) != null && args.get(1) instanceof Float) {
                            Object animator = args.get(0);
                            IslandSession session = sessions.get(animator);
                            if (session != null) {
                                long now = SystemClock.uptimeMillis();
                                if (session.isExpired(now)) {
                                    sessions.remove(animator);
                                } else {
                                    int property = propertyId(chain.getThisObject());
                                    if (property >= 0) {
                                        float value = session.value(property, now);
                                        if (Float.isFinite(value)) {
                                            replacement = new Object[]{animator, value};
                                        }
                                    }
                                }
                            }
                        }
                    } catch (Throwable error) {
                        host.log(Log.WARN, "per-frame override failed", error);
                    }
                    return replacement == null ? chain.proceed() : chain.proceed(replacement);
                });
            }
            for (Method cancel : cancelMethods) {
                hook(cancel, "island_anim_cancel", chain -> {
                    try {
                        Object animator = fControllerAnimator.get(chain.getThisObject());
                        sessions.remove(animator);
                    } catch (Throwable error) {
                        host.log(Log.WARN, "session invalidation failed", error);
                    }
                    return chain.proceed();
                });
            }
            host.log(Log.INFO, "hooks installed: " + handles.size(), null);
            return true;
        } catch (Throwable error) {
            host.log(Log.ERROR, "install failed; HyperOS behaviour is unchanged", error);
            uninstall();
            return false;
        }
    }

    /** Removes every hook this runtime installed and forgets all per-animation state. */
    public void uninstall() {
        for (XposedInterface.HookHandle handle : handles) {
            try {
                handle.unhook();
            } catch (Throwable error) {
                host.log(Log.WARN, "unhook failed: " + handle, error);
            }
        }
        handles.clear();
        sessions.clear();
        configToController.clear();
    }

    private void hook(Method method, String id, XposedInterface.Hooker hooker) {
        handles.add(host.api().hook(method).setId(id).intercept(hooker));
    }

    // ---------------------------------------------------------------- resolution

    private boolean resolve() throws Exception {
        Class<?> animatorClass = Class.forName(ANIMATOR_CLASS, false, classLoader);
        Class<?> controllerClass = Class.forName(CONTROLLER_CLASS, false, classLoader);
        Class<?> ownerClass = Class.forName(OWNER_CLASS, false, classLoader);
        Class<?> configClass = Class.forName(ANIM_CONFIG_CLASS, false, classLoader);
        Class<?> easeManagerClass = Class.forName(EASE_MANAGER_CLASS, false, classLoader);
        Class<?> floatPropertyClass = Class.forName(FLOAT_PROPERTY_CLASS, false, classLoader);
        Class<?> easeStyleClass = Class.forName(EASE_MANAGER_CLASS + "$EaseStyle", false,
                classLoader);

        propCenterX = staticField(animatorClass, "ANIM_CENTER_X");
        propCenterY = staticField(animatorClass, "ANIM_CENTER_Y");
        propWidth = staticField(animatorClass, "ANIM_WIDTH");
        propHeight = staticField(animatorClass, "ANIM_HEIGHT");
        propRadiusRatio = staticField(animatorClass, "ANIM_RADIUS_RATIO");
        propAlpha = staticField(animatorClass, "ANIM_ALPHA");
        entryStyle = staticField(animatorClass, "EASE_CLOSE_TO_EXPAND");
        if (propCenterX == null || propCenterY == null || propWidth == null || propHeight == null
                || propRadiusRatio == null || propAlpha == null) {
            throw new NoSuchFieldException("ANIM_* property objects are missing");
        }
        for (Object property : List.of(propCenterX, propCenterY, propWidth, propHeight,
                propRadiusRatio, propAlpha)) {
            Method setter = null;
            for (Method method : property.getClass().getDeclaredMethods()) {
                if (!"setValue".equals(method.getName()) || method.getParameterCount() != 2
                        || method.isBridge()) continue;
                Class<?>[] parameters = method.getParameterTypes();
                if (parameters[1] == float.class && parameters[0].isAssignableFrom(animatorClass)) {
                    if (setter != null) return false;
                    setter = method;
                }
            }
            if (setter == null) return false;
            if (!propertySetters.contains(setter)) propertySetters.add(setter);
        }

        fControllerConfig = field(controllerClass, "mWindowAnimConfig");
        fControllerAnimator = field(controllerClass, "dynamicWindowAnimator");
        fControllerState = field(controllerClass, "mAnimState");
        fControllerInfo = field(controllerClass, "interruptInfo");
        fEndCenterX = field(controllerClass, "endCenterX");
        fEndCenterY = field(controllerClass, "endCenterY");
        fEndWidth = field(controllerClass, "endWidth");
        fEndHeight = field(controllerClass, "endHeight");
        fIslandRadius = field(controllerClass, "islandRadius");

        Class<?> infoClass = fControllerInfo.getType();
        fInfoCenterX = field(infoClass, "centerX");
        fInfoCenterY = field(infoClass, "centerY");
        fInfoWidth = field(infoClass, "width");
        fInfoHeight = field(infoClass, "height");
        fInfoRadiusRatio = field(infoClass, "radiusRatio");
        fInfoAlpha = field(infoClass, "alpha");
        fInfoTaskBounds = field(infoClass, "taskBounds");
        fInfoCenterXVelocity = field(infoClass, "centerXVelocity");
        fInfoCenterYVelocity = field(infoClass, "centerYVelocity");
        fInfoWidthVelocity = field(infoClass, "widthVelocity");
        fInfoHeightVelocity = field(infoClass, "heightVelocity");
        fInfoRadiusRatioVelocity = field(infoClass, "radiusRatioVelocity");
        fInfoAlphaVelocity = field(infoClass, "alphaVelocity");

        getOrCreateController = ownerClass.getDeclaredMethod("getOrCreateAnimController",
                int.class, String.class);
        getOrCreateController.setAccessible(true);

        setEase = configClass.getDeclaredMethod("setEase", easeStyleClass);
        setEase.setAccessible(true);
        setSpecial = configClass.getDeclaredMethod("setSpecial", floatPropertyClass, long.class,
                float[].class);
        setSpecial.setAccessible(true);
        getStyle = easeManagerClass.getDeclaredMethod("getStyle", int.class, float[].class);
        getStyle.setAccessible(true);

        // Optional: an interrupted or cancelled animation must not keep a stale session alive.
        for (String name : new String[]{"pauseAnim", "finishInterruptAnim", "finishFreeformAnim"}) {
            try {
                Method method = controllerClass.getDeclaredMethod(name);
                method.setAccessible(true);
                cancelMethods.add(method);
            } catch (NoSuchMethodException ignored) {
                // Older or newer builds may not have this variant; the ease hook still guards.
            }
        }
        return true;
    }

    private static Object staticField(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    // ---------------------------------------------------------------- state

    private void remember(Object controller) throws Exception {
        Object config = fControllerConfig.get(controller);
        if (config != null) {
            configToController.put(config, controller);
        }
    }

    private boolean isEntryState(Object controller) throws Exception {
        Object state = fControllerState.get(controller);
        if (state instanceof Enum) {
            return ENTRY_STATE.equals(((Enum<?>) state).name());
        }
        return state != null && ENTRY_STATE.equals(state.toString());
    }

    private int propertyId(Object property) {
        if (property == propCenterX) {
            return IslandSession.P_CENTER_X;
        }
        if (property == propCenterY) {
            return IslandSession.P_CENTER_Y;
        }
        if (property == propWidth) {
            return IslandSession.P_WIDTH;
        }
        if (property == propHeight) {
            return IslandSession.P_HEIGHT;
        }
        if (property == propRadiusRatio) {
            return IslandSession.P_RADIUS_RATIO;
        }
        if (property == propAlpha) {
            return IslandSession.P_ALPHA;
        }
        return -1;
    }

    private IslandSession createSession(Object controller) throws Exception {
        SharedPreferences preferences = host.preferences();
        if (preferences == null || !preferences.getBoolean(IslandPrefs.KEY_ENABLED,
                IslandPrefs.DEFAULT_ENABLED)) {
            return null;
        }
        int mode = preferences.getInt(IslandPrefs.KEY_PROFILE, IslandPrefs.DEFAULT_PROFILE);
        if (mode != IslandPrefs.PROFILE_TABLE && mode != IslandPrefs.PROFILE_SPRING) {
            return null;
        }
        Object info = fControllerInfo.get(controller);
        Object animator = fControllerAnimator.get(controller);
        if (info == null || animator == null) {
            return null;
        }
        float width0 = fInfoWidth.getFloat(info);
        float height0 = fInfoHeight.getFloat(info);
        float width1 = fEndWidth.getFloat(controller);
        float height1 = fEndHeight.getFloat(controller);
        if (!(width0 > 0f) || !(height0 > 0f) || !(width1 > 0f) || !(height1 > 0f)) {
            return null;
        }
        if (!(width1 < width0)) {
            // The reverse (island → app) animation shares the state and the ease; leave it native.
            return null;
        }
        float density = Resources.getSystem().getDisplayMetrics().density;
        IosProfile profile = IosProfile.load();
        float pillHeightPx = preferences.getFloat(IslandPrefs.KEY_PILL_HEIGHT_DP,
                profile.pillHeightDp) * density;
        boolean pill = preferences.getInt(IslandPrefs.KEY_TARGET_MODE, IslandPrefs.DEFAULT_TARGET_MODE)
                == IslandPrefs.TARGET_IOS_PILL;
        float radius0 = fInfoRadiusRatio.getFloat(info)
                * (float) Math.hypot(width0, height0);
        if (pill) {
            width1 = preferences.getFloat(IslandPrefs.KEY_PILL_WIDTH_DP, profile.pillWidthDp) * density;
            height1 = pillHeightPx;
            if (!(width1 < width0 && width1 >= height1 && height1 > 0f)) return null;
        }
        float radius1 = pill ? pillHeightPx / 2f : fIslandRadius.getFloat(controller);
        Object bounds = fInfoTaskBounds.get(info);
        float sourceWidth = bounds instanceof Rect && ((Rect) bounds).width() > 0
                ? ((Rect) bounds).width() : width0;
        float durationScale = IslandPrefs.readDurationScale(preferences, IslandPrefs.KEY_DESKTOP_DURATION_SCALE);
        return new IslandSession(controller, animator, IosProfile.load(), mode, durationScale,
                sourceWidth,
                fInfoCenterX.getFloat(info), fInfoCenterY.getFloat(info), width0, height0,
                radius0, fInfoAlpha.getFloat(info),
                fEndCenterX.getFloat(controller), fEndCenterY.getFloat(controller), width1, height1,
                radius1,
                fInfoCenterXVelocity.getFloat(info), fInfoCenterYVelocity.getFloat(info),
                fInfoWidthVelocity.getFloat(info), fInfoHeightVelocity.getFloat(info),
                fInfoRadiusRatioVelocity.getFloat(info) * (float) Math.hypot(width0, height0),
                fInfoAlphaVelocity.getFloat(info),
                preferences.getInt(IslandPrefs.KEY_ALPHA_MODE, IslandPrefs.DEFAULT_ALPHA_MODE)
                        == IslandPrefs.ALPHA_NATIVE);
    }

    private Object linearStyle(float durationMs) {
        try {
            return getStyle.invoke(null, LINEAR_STYLE, new float[]{durationMs});
        } catch (Throwable error) {
            host.log(Log.WARN, "linear clock style unavailable", error);
            return null;
        }
    }

}
