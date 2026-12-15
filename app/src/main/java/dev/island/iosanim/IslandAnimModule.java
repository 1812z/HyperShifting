package dev.island.iosanim;

import android.content.SharedPreferences;
import android.util.Log;

import java.util.List;

import dev.island.iosanim.config.IslandPrefs;
import dev.island.iosanim.hooks.SystemUiIslandRuntime;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/** Java entry for SystemUI. The HYOS launcher uses the APK's separate native entry. */
public final class IslandAnimModule extends XposedModule {

    public static final String TAG = "IslandAnim";
    public static final String SYSTEM_UI = "com.android.systemui";

    private volatile boolean systemUiProcess;
    private volatile ClassLoader systemUiLoader;
    private volatile SystemUiIslandRuntime runtime;

    private final SystemUiIslandRuntime.Host host = new SystemUiIslandRuntime.Host() {
        @Override
        public XposedInterface api() {
            return IslandAnimModule.this;
        }

        @Override
        public SharedPreferences preferences() {
            try {
                return getRemotePreferences(IslandPrefs.GROUP);
            } catch (Throwable error) {
                IslandAnimModule.this.log(Log.WARN, TAG, "remote preferences unavailable", error);
                return null;
            }
        }

        @Override
        public void log(int priority, String message, Throwable error) {
            if (priority < Log.WARN && !loggingEnabled()) {
                return;
            }
            if (error == null) {
                IslandAnimModule.this.log(priority, TAG, message);
            } else {
                IslandAnimModule.this.log(priority, TAG, message, error);
            }
        }
    };

    public IslandAnimModule() {
        super();
    }

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        super.onModuleLoaded(param);
        systemUiProcess = !param.isSystemServer() && SYSTEM_UI.equals(param.getProcessName());
        log(Log.INFO, TAG, "module loaded in " + param.getProcessName()
                + ", systemServer=" + param.isSystemServer());
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        super.onPackageLoaded(param);
        if (systemUiProcess && SYSTEM_UI.equals(param.getPackageName())) {
            install(param.getDefaultClassLoader(), "package load");
        }
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        super.onPackageReady(param);
        // AppComponentFactory can replace the initial loader on some ROMs.
        if (systemUiProcess && SYSTEM_UI.equals(param.getPackageName())) {
            install(param.getClassLoader(), "package ready");
        }
    }

    @Override
    public boolean onHotReloading(XposedModuleInterface.HotReloadingParam param) {
        SystemUiIslandRuntime installed = runtime;
        if (installed != null && !installed.isMiniWindowIdle()) return false;
        if (systemUiLoader != null) param.setSavedInstanceState(systemUiLoader);
        return true;
    }

    @Override
    public void onHotReloaded(XposedModuleInterface.HotReloadedParam param) {
        // Hot reload does not replay onModuleLoaded. Preserve the host loader even if a
        // previous generation couldn't install hooks on this SystemUI build.
        systemUiProcess = !param.isSystemServer() && SYSTEM_UI.equals(param.getProcessName());
        ClassLoader loader = param.getSavedInstanceState() instanceof ClassLoader saved ? saved : null;
        List<XposedInterface.HookHandle> oldHandles = param.getOldHookHandles();
        int removed = 0;
        for (XposedInterface.HookHandle handle : oldHandles) {
            if (loader == null && systemUiProcess) {
                try {
                    loader = handle.getExecutable().getDeclaringClass().getClassLoader();
                } catch (Throwable error) {
                    log(Log.WARN, TAG, "old hook class loader unavailable", error);
                }
            }
            try {
                handle.unhook();
                removed++;
            } catch (Throwable error) {
                log(Log.WARN, TAG, "failed to remove an old hook: " + handle, error);
            }
        }
        log(Log.INFO, TAG, "hot reloaded, old hooks removed=" + removed + "/" + oldHandles.size());
        if (systemUiProcess && removed == oldHandles.size()) {
            if (loader == null) loader = Thread.currentThread().getContextClassLoader();
            install(loader, "hot reload");
        }
    }

    private synchronized void install(ClassLoader classLoader, String reason) {
        if (runtime != null || classLoader == null) {
            return;
        }
        systemUiLoader = classLoader;
        try {
            SystemUiIslandRuntime candidate = new SystemUiIslandRuntime(host, classLoader);
            if (candidate.install()) {
                runtime = candidate;
            } else {
                log(Log.WARN, TAG, "SystemUI hooks unavailable (" + reason + ")");
            }
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "SystemUI hook initialization failed (" + reason + ")", error);
        }
    }

    private boolean loggingEnabled() {
        try {
            SharedPreferences preferences = getRemotePreferences(IslandPrefs.GROUP);
            return preferences == null || preferences.getBoolean(IslandPrefs.KEY_LOGGING,
                    IslandPrefs.DEFAULT_LOGGING);
        } catch (Throwable ignored) {
            return true;
        }
    }
}
