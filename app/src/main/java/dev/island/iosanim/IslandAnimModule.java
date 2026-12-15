package dev.island.iosanim;

import android.content.SharedPreferences;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import dev.island.iosanim.anim.RateCurve;
import dev.island.iosanim.config.IslandPrefs;
import dev.island.iosanim.hooks.SystemUiIslandRuntime;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/** Java entry for SystemUI. The HYOS launcher uses the APK's separate native entry. */
public final class IslandAnimModule extends XposedModule {

    public static final String TAG = "IslandAnim";
    public static final String SYSTEM_UI = "com.android.systemui";
    private static final String HOME_MIUI = "com.miui.home";
    private static final String HOME_GLOBAL = "com.mi.android.globallauncher";

    private volatile boolean systemUiProcess;
    private volatile ClassLoader systemUiLoader;
    private volatile SystemUiIslandRuntime runtime;
    private volatile File homeRateCacheFile;
    private SharedPreferences homePrefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener homePrefListener =
            (prefs, key) -> {
                if (key == null || IslandPrefs.KEY_RATE_CURVE.equals(key)
                        || IslandPrefs.KEY_RATE_PRESET.equals(key)
                        || IslandPrefs.KEY_DURATION_SCALE.equals(key)) {
                    writeHomeRateCache(prefs);
                }
            };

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
        String pkg = param.getPackageName();
        if (systemUiProcess && SYSTEM_UI.equals(pkg)) {
            install(param.getClassLoader(), "package ready");
        } else if (HOME_MIUI.equals(pkg) || HOME_GLOBAL.equals(pkg)) {
            setupHomeRateCache(param);
            dev.island.iosanim.hooks.HomeGenieHost.install(this);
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

    private synchronized void setupHomeRateCache(XposedModuleInterface.PackageReadyParam param) {
        if (homeRateCacheFile == null && param.getApplicationInfo() != null
                && param.getApplicationInfo().dataDir != null) {
            homeRateCacheFile = new File(param.getApplicationInfo().dataDir,
                    "cache/.island_rate_curve");
        }
        try {
            if (homePrefs == null) {
                homePrefs = getRemotePreferences(IslandPrefs.GROUP);
                if (homePrefs != null) {
                    homePrefs.registerOnSharedPreferenceChangeListener(homePrefListener);
                }
            }
            writeHomeRateCache(homePrefs);
        } catch (Throwable error) {
            log(Log.WARN, TAG, "Home rate cache init failed", error);
        }
    }

    private void writeHomeRateCache(SharedPreferences prefs) {
        File target = homeRateCacheFile;
        if (target == null || prefs == null) return;
        try {
            File dir = target.getParentFile();
            if (dir != null && !dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            RateCurve curve = RateCurve.fromPreferences(prefs);
            int[] samples = curve.toFixedPointSamples();
            float duration = prefs.getFloat(IslandPrefs.KEY_DURATION_SCALE,
                    IslandPrefs.DEFAULT_DURATION_SCALE);
            if (!Float.isFinite(duration) || duration < 0.5f || duration > 2.0f) {
                duration = IslandPrefs.DEFAULT_DURATION_SCALE;
            }
            int durationMilli = Math.round(duration * 1000f);
            String payload = "ISLAND_RATE_V2 " + (curve.isLinear() ? 0 : 1) + " " + durationMilli
                    + " " + RateCurve.formatSampleTable(samples) + "\n";
            File tmp = new File(dir, ".island_rate_curve.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(payload.getBytes(StandardCharsets.US_ASCII));
            }
            if (!tmp.renameTo(target)) {
                try (FileOutputStream out = new FileOutputStream(target)) {
                    out.write(payload.getBytes(StandardCharsets.US_ASCII));
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Throwable error) {
            log(Log.WARN, TAG, "Home rate cache write failed", error);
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
