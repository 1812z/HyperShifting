package dev.island.iosanim.hooks;

import android.content.Context;
import android.os.Process;
import android.os.SystemClock;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import dev.island.iosanim.BuildConfig;

/** Diagnostic-only, allowlisted event stages. No data derived from a notification is serialized. */
final class SystemUiOpenTrace {
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String CACHE_FILE = "hypershifting-open-sysui-v1.log";
    private static final int RECENT_LIMIT = 96;

    enum Stage {
        BRIDGE_BOUND, BRIDGE_BIND_FAILED,
        SHELL_BOUND, SHELL_UNAVAILABLE, SHELL_CANDIDATE, SHELL_REJECTED, SHELL_OFFER,
        SHELL_LIVE, SHELL_TAIL_START, SHELL_TAIL_END, SHELL_INTERRUPTED,
        PLUGIN_TRANSITION_BOUND, PLUGIN_TRANSITION_BIND_FAILED,
        PLUGIN_POSITION_BOUND, PLUGIN_POSITION_BIND_FAILED,
        OEM_POSITION_REQUEST, OEM_OPEN_START, OEM_APP_OPEN_START,
        OEM_OPEN_NO_ANIMATION, OEM_OPEN_ERROR, OEM_OPEN_TIMEOUT,
        PLUGIN_POSITION_REQUEST, POSITION_FREEFORM, POSITION_INTERRUPTED, POSITION_FEATURE_OFF,
        POSITION_NOT_MAIN, POSITION_METHOD_MISSING, POSITION_IGNORED, POSITION_WINDOW_MISSING,
        POSITION_EXPANDED_MISSING, POSITION_DELEGATE_MISSING,
        NATIVE_COLLAPSE, NATIVE_COLLAPSE_FAILED, GATHER_UNAVAILABLE, GATHER_PREPARED,
        GATHER_PIXELS_READY, GATHER_PIXELS_REJECTED, GATHER_FIRST_DRAW, GATHER_LAST_DRAW,
        APP_OPEN_HOOK, APP_OPEN_ORIGINAL, APP_OPEN_KEEP_COLLAPSE,
        APP_OPEN_GATHER, APP_OPEN_FALLBACK_COLLAPSE, APP_OPEN_FALLBACK_FAILED,
        OUTGOING_SELF_BLUR_BOUND, OUTGOING_SELF_BLUR_ARMED, OUTGOING_SELF_BLUR_HELD,
        RX_69, RX_65, OEM_TRANSACTION_FAILED, REPLY_MISSING,
        CONTEXT_MISSING, HOME_REJECTED, HOME_ACCEPTED, CONFIG_DISABLED, CONFIG_PROFILE_NATIVE,
        CONFIG_UNSUPPORTED_DISPLAY, CONFIG_TILT_ON, CONFIG_TILT_OFF,
        CONFIG_GATHER_MATCH, CONFIG_GATHER_MISSING, CONFIG_GATHER_MISMATCH,
        CONFIG_WRITE_FAILED, CONFIG_EXCEPTION, CONFIG_69_WRITTEN, CONFIG_65_WRITTEN
    }

    private record Event(long sequence, long elapsedMs, Stage stage) {}

    static final class Buffer {
        private final ArrayDeque<Event> recent = new ArrayDeque<>(RECENT_LIMIT);
        private final EnumMap<Stage, Long> totals = new EnumMap<>(Stage.class);
        private long sequence;

        void add(Stage stage, long elapsedMs) {
            sequence++;
            totals.merge(stage, 1L, Long::sum);
            if (recent.size() == RECENT_LIMIT) recent.removeFirst();
            recent.addLast(new Event(sequence, elapsedMs, stage));
        }

        String snapshot() {
            StringBuilder out = new StringBuilder(4096);
            totals.forEach((stage, count) -> out.append("count ").append(stage).append('=')
                    .append(count).append('\n'));
            for (Event event : recent) {
                out.append(event.sequence()).append(' ').append(event.elapsedMs()).append(' ')
                        .append(event.stage()).append('\n');
            }
            return out.toString();
        }
    }

    private static final class DebugState {
        static final SystemUiOpenTrace INSTANCE = new SystemUiOpenTrace();
    }

    private final long startedNs = SystemClock.elapsedRealtimeNanos();
    private final Buffer buffer = new Buffer();
    private final ScheduledThreadPoolExecutor writer = new ScheduledThreadPoolExecutor(1, action -> {
        Thread thread = new Thread(action, "HyperShiftingOpenTrace");
        thread.setDaemon(true);
        return thread;
    });
    private Context context;
    private AtomicFile file;
    private boolean queued;

    static void note(Stage stage) {
        if (!BuildConfig.DEBUG) return;
        try {
            DebugState.INSTANCE.append(stage);
        } catch (RuntimeException ignored) {
            // Diagnostics must never change the hooked code path.
        }
    }

    static void bind(Context context) {
        if (!BuildConfig.DEBUG || context == null) return;
        // Keep the existing host Application Context: no framework lookup or storage I/O here.
        try {
            Context app = context.getApplicationContext();
            if (app != null && SYSTEM_UI.equals(app.getPackageName())) DebugState.INSTANCE.setContext(app);
        } catch (RuntimeException ignored) {
            // A plugin Context may not expose the SystemUI Application on some builds.
        }
    }

    private synchronized void setContext(Context app) {
        if (context == null) context = app;
        schedule();
    }

    private synchronized void append(Stage stage) {
        buffer.add(stage, SystemClock.elapsedRealtime());
        schedule();
    }

    private void schedule() {
        if (context == null || queued) return;
        queued = true;
        writer.schedule(this::write, 50L, TimeUnit.MILLISECONDS);
    }

    private void write() {
        Context app;
        String body;
        synchronized (this) {
            queued = false;
            app = context;
            body = buffer.snapshot();
        }
        if (app == null) return;
        FileOutputStream stream = null;
        try {
            if (file == null) {
                File cache = app.createDeviceProtectedStorageContext().getCacheDir();
                file = new AtomicFile(new File(cache, CACHE_FILE));
            }
            String header = "schema=1 process=systemui pid=" + Process.myPid()
                    + " module=" + BuildConfig.VERSION_NAME + "/" + BuildConfig.VERSION_CODE
                    + " process_marker_ns=" + startedNs + " written_elapsed_ms="
                    + SystemClock.elapsedRealtime() + '\n';
            stream = file.startWrite();
            stream.write((header + body).getBytes(StandardCharsets.US_ASCII));
            file.finishWrite(stream);
        } catch (Exception ignored) {
            if (stream != null) file.failWrite(stream);
        }
    }
}
