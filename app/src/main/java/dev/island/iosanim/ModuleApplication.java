package dev.island.iosanim;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/** Module-app entry: keeps the bound LSPosed service available to the settings screen. */
public final class ModuleApplication extends Application
        implements XposedServiceHelper.OnServiceListener {

    public interface ServiceListener {
        void onServiceChanged(XposedService service);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<ServiceListener> LISTENERS = new ArrayList<>();
    private static volatile XposedService current;

    @Override
    public void onCreate() {
        super.onCreate();
        XposedServiceHelper.registerListener(this);
    }

    @Override
    public void onServiceBind(XposedService service) {
        current = service;
        notifyListeners(service);
    }

    @Override
    public void onServiceDied(XposedService service) {
        if (current == service) {
            current = null;
        }
        notifyListeners(null);
    }

    private static void notifyListeners(XposedService service) {
        MAIN.post(() -> {
            for (ServiceListener listener : new ArrayList<>(LISTENERS)) {
                listener.onServiceChanged(service);
            }
        });
    }

    public static XposedService getService() {
        return current;
    }

    public static void addListener(ServiceListener listener) {
        LISTENERS.add(listener);
        listener.onServiceChanged(current);
    }

    public static void removeListener(ServiceListener listener) {
        LISTENERS.remove(listener);
    }
}
