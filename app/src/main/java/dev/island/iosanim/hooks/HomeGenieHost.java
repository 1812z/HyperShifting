package dev.island.iosanim.hooks;

import android.app.Activity;
import android.content.Intent;
import android.util.Log;
import android.view.AttachedSurfaceControl;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.Window;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;

/**
 * Anchors the native Genie overlay surface under the launcher's active window tree.
 *
 * <p>Creating a {@code SurfaceControl} off {@code SurfaceControl_get_main_surface_control()} places
 * it under SurfaceFlinger's Offscreen Hierarchy, where {@code LayerSnapshot::getIsVisible()}
 * culls it despite {@code set_relative_layer}. Reparenting it under a {@code SurfaceControl}
 * attached to {@code Launcher}'s {@link AttachedSurfaceControl} keeps it reachable from Display 0.
 */
public final class HomeGenieHost {

    private static final String TAG = "IslandAnim";
    private static final String HOST_URI = "island://genie-host";
    private static final String EXTRA_HOST = "host";

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static final Object LOCK = new Object();

    private static SurfaceControl hostSurface;
    private static AttachedSurfaceControl attachedRoot;
    private static WeakReference<View> pendingDecor = new WeakReference<>(null);
    private static boolean loggedAttach;

    private HomeGenieHost() {
    }

    public static void install(XposedInterface xposed) {
        if (xposed == null || !INSTALLED.compareAndSet(false, true)) {
            return;
        }
        try {
            Method onStart = Activity.class.getDeclaredMethod("onStart");
            Method onResume = Activity.class.getDeclaredMethod("onResume");
            Method onFocusChanged = Activity.class.getDeclaredMethod("onWindowFocusChanged",
                    boolean.class);
            Method parseUri = Intent.class.getDeclaredMethod("parseUri", String.class, int.class);

            xposed.hook(onStart).setId("home_genie_on_start").intercept(chain -> {
                Object result = chain.proceed();
                onActivityLifecycle(chain.getThisObject());
                return result;
            });

            xposed.hook(onResume).setId("home_genie_on_resume").intercept(chain -> {
                Object result = chain.proceed();
                onActivityLifecycle(chain.getThisObject());
                return result;
            });

            xposed.hook(onFocusChanged).setId("home_genie_on_focus").intercept(chain -> {
                Object result = chain.proceed();
                if (Boolean.TRUE.equals(chain.getArg(0))) {
                    onActivityLifecycle(chain.getThisObject());
                }
                return result;
            });

            xposed.hook(parseUri).setId("home_genie_host_uri").intercept(chain -> {
                if (HOST_URI.equals(chain.getArg(0))) {
                    Intent out = new Intent();
                    SurfaceControl host = currentAttachedHost();
                    if (host != null) {
                        out.putExtra(EXTRA_HOST, host);
                    }
                    return out;
                }
                return chain.proceed();
            });

            Log.i(TAG, "HomeGenieHost hooks installed");
        } catch (Throwable error) {
            Log.w(TAG, "HomeGenieHost hook setup failed", error);
        }
    }

    private static void onActivityLifecycle(Object self) {
        if (!(self instanceof Activity activity) || activity.isFinishing()) {
            return;
        }
        if (!shouldTrackActivity(activity)) {
            return;
        }
        try {
            Window window = activity.getWindow();
            View decor = window != null ? window.getDecorView() : null;
            if (decor == null) {
                return;
            }
            if (decor.isAttachedToWindow()) {
                attachToDecor(decor);
            }
            schedulePostRelayoutAttach(decor);
        } catch (Throwable error) {
            Log.w(TAG, "HomeGenieHost lifecycle hook failed", error);
        }
    }

    private static boolean shouldTrackActivity(Activity activity) {
        if (activity.getClass().getName().contains("Launcher")) {
            return true;
        }
        synchronized (LOCK) {
            return attachedRoot == null;
        }
    }

    private static void schedulePostRelayoutAttach(View decor) {
        if (pendingDecor.get() == decor) {
            return;
        }
        ViewTreeObserver observer = decor.getViewTreeObserver();
        if (observer == null || !observer.isAlive()) {
            return;
        }
        pendingDecor = new WeakReference<>(decor);
        observer.addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                if (pendingDecor.get() == decor) {
                    pendingDecor.clear();
                }
                ViewTreeObserver current = decor.getViewTreeObserver();
                if (current != null && current.isAlive()) {
                    current.removeOnPreDrawListener(this);
                }
                if (decor.isAttachedToWindow()) {
                    attachToDecor(decor);
                }
                return true;
            }
        });
    }

    private static void attachToDecor(View decor) {
        AttachedSurfaceControl root = decor.getRootSurfaceControl();
        if (root == null) {
            return;
        }
        synchronized (LOCK) {
            SurfaceControl host = ensureHostLocked();
            if (host == null) {
                return;
            }
            try (SurfaceControl.Transaction tx = root.buildReparentTransaction(host)) {
                if (tx == null) {
                    return;
                }
                tx.setVisibility(host, true).apply();
                attachedRoot = root;
                if (!loggedAttach) {
                    loggedAttach = true;
                    Log.i(TAG, "HomeGenieHost attached to " + root);
                }
            } catch (Throwable error) {
                Log.w(TAG, "HomeGenieHost reparent failed", error);
            }
        }
    }

    private static SurfaceControl ensureHostLocked() {
        if (hostSurface != null && hostSurface.isValid()) {
            return hostSurface;
        }
        attachedRoot = null;
        hostSurface = new SurfaceControl.Builder()
                .setName("IslandGenieHost")
                .setHidden(false)
                .build();
        return hostSurface;
    }

    private static SurfaceControl currentAttachedHost() {
        synchronized (LOCK) {
            if (attachedRoot != null && hostSurface != null && hostSurface.isValid()) {
                return hostSurface;
            }
            return null;
        }
    }
}
