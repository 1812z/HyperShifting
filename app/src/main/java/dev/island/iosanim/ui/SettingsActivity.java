package dev.island.iosanim.ui;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

import dev.island.iosanim.ModuleApplication;
import dev.island.iosanim.R;
import dev.island.iosanim.anim.IosProfile;
import dev.island.iosanim.config.IslandPrefs;
import io.github.libxposed.service.XposedService;

/**
 * Plain settings screen. Values are written to the LSPosed remote preference group that the
 * hooked SystemUI process reads through {@code XposedInterface.getRemotePreferences}.
 */
public final class SettingsActivity extends Activity implements ModuleApplication.ServiceListener {

    private LinearLayout root;
    private TextView status;
    private CheckBox miniWindow;
    private XposedService boundService;
    private SharedPreferences preferences;
    private final Map<String, Consumer<Object>> controls = new HashMap<>();
    private final SharedPreferences.OnSharedPreferenceChangeListener listener = (source, key) ->
            runOnUiThread(() -> {
                if (source == preferences) refresh(key);
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);

        status = new TextView(this);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        status.setTextColor(Color.DKGRAY);
        root.addView(status);

        IosProfile profile = IosProfile.load();
        addHeader("上岛动画");
        addCheck("启用模块", IslandPrefs.KEY_ENABLED, IslandPrefs.DEFAULT_ENABLED);
        addChoice("曲线来源", IslandPrefs.KEY_PROFILE, IslandPrefs.DEFAULT_PROFILE,
                new String[]{"iOS 实测曲线", "iOS 弹簧拟合", "HyperOS 原生"});
        if (Build.VERSION.SDK_INT >= 37) {
            miniWindow = addCheck(getString(R.string.mini_window_entry), IslandPrefs.KEY_MINI_WINDOW_ENABLED,
                    IslandPrefs.DEFAULT_MINI_WINDOW_ENABLED);
        }
        addSlider(getString(R.string.desktop_duration_scale), IslandPrefs.KEY_DESKTOP_DURATION_SCALE,
                IslandPrefs.DEFAULT_DURATION_SCALE, 0.5f, 2.0f, 0.05f, "×");
        addSlider(getString(R.string.island_duration_scale), IslandPrefs.KEY_ISLAND_DURATION_SCALE,
                IslandPrefs.DEFAULT_DURATION_SCALE, 0.5f, 2.0f, 0.05f, "×");
        addSlider(getString(R.string.seed_position_percent), IslandPrefs.KEY_SEED_POSITION_PERCENT,
                IslandPrefs.DEFAULT_SEED_POSITION_PERCENT, IslandPrefs.MIN_SEED_POSITION_PERCENT,
                IslandPrefs.MAX_SEED_POSITION_PERCENT, 5f, "%");
        addSlider(getString(R.string.handoff_offset_ms), IslandPrefs.KEY_HANDOFF_OFFSET_MS,
                IslandPrefs.DEFAULT_HANDOFF_OFFSET_MS, 0, IslandPrefs.MAX_HANDOFF_OFFSET_MS, 5f, "ms");
        addCheck(getString(R.string.island_horizontal_follow), IslandPrefs.KEY_ISLAND_HORIZONTAL_FOLLOW,
                IslandPrefs.DEFAULT_ISLAND_HORIZONTAL_FOLLOW);
        addSlider("初始模糊度", IslandPrefs.KEY_INITIAL_BLUR, IslandPrefs.DEFAULT_INITIAL_BLUR,
                0f, IslandPrefs.MAX_INITIAL_BLUR, 5f, "%");
        addChoice("收拢目标", IslandPrefs.KEY_TARGET_MODE, IslandPrefs.DEFAULT_TARGET_MODE,
                new String[]{"iOS 胶囊", "HyperOS 原生"});
        addSlider("胶囊宽度", IslandPrefs.KEY_PILL_WIDTH_DP, profile.pillWidthDp, 60f, 220f, 1f, "dp");
        addSlider("胶囊高度", IslandPrefs.KEY_PILL_HEIGHT_DP, profile.pillHeightDp, 20f, 80f, 1f, "dp");
        addChoice("透明度", IslandPrefs.KEY_ALPHA_MODE, IslandPrefs.DEFAULT_ALPHA_MODE,
                new String[]{"iOS（收拢末段再淡出）", "HyperOS 原生"});
        addCheck("输出调试日志", IslandPrefs.KEY_LOGGING, IslandPrefs.DEFAULT_LOGGING);

        ModuleApplication.addListener(this);
    }

    @Override
    protected void onDestroy() {
        ModuleApplication.removeListener(this);
        unbindPreferences();
        super.onDestroy();
    }

    private void unbindPreferences() {
        if (preferences != null) preferences.unregisterOnSharedPreferenceChangeListener(listener);
        preferences = null;
        boundService = null;
    }

    @Override
    public void onServiceChanged(XposedService service) {
        // A queued death notification can arrive after a replacement service has bound.
        if (service != ModuleApplication.getService()) return;
        unbindPreferences();
        if (service == null) {
            status.setText("LSPosed 服务未连接，请确认模块已激活。当前显示默认值。");
        } else {
            try {
                SharedPreferences remote = service.getRemotePreferences(IslandPrefs.GROUP);
                status.setText("已连接 " + service.getFrameworkName() + " " + service.getFrameworkVersion());
                boundService = service;
                preferences = remote;
                remote.registerOnSharedPreferenceChangeListener(listener);
            } catch (XposedService.ServiceException error) {
                unbindPreferences();
                status.setText("读取 LSPosed 配置失败，当前显示默认值。");
            }
        }
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child != status) {
                child.setEnabled(preferences != null);
            }
        }
        refresh(null);
    }

    private void refresh(String key) {
        Map<String, ?> values = preferences == null ? Collections.emptyMap() : preferences.getAll();
        if (key == null) {
            controls.forEach((name, restore) -> restore.accept(values.get(name)));
        } else {
            Consumer<Object> restore = controls.get(key);
            if (restore != null) restore.accept(values.get(key));
        }
        if (miniWindow != null) {
            Object enabled = values.get(IslandPrefs.KEY_ENABLED);
            Object profile = values.get(IslandPrefs.KEY_PROFILE);
            miniWindow.setEnabled(canEdit()
                    && (enabled instanceof Boolean saved ? saved : IslandPrefs.DEFAULT_ENABLED)
                    && IslandPrefs.supportsMiniWindowProfile(
                            profile instanceof Integer saved ? saved : IslandPrefs.DEFAULT_PROFILE));
        }
    }

    private boolean canEdit() {
        return preferences != null && boundService == ModuleApplication.getService();
    }

    private TextView label(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        view.setPadding(0, dp(14), 0, dp(4));
        root.addView(view);
        return view;
    }

    private void addHeader(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        view.setPadding(0, dp(18), 0, dp(6));
        root.addView(view);
    }

    private CheckBox addCheck(String text, String key, boolean fallback) {
        CheckBox box = new CheckBox(this);
        box.setText(text);
        controls.put(key, value -> box.setChecked(value instanceof Boolean checked ? checked : fallback));
        box.setOnClickListener(view -> {
            if (canEdit()) preferences.edit().putBoolean(key, box.isChecked()).apply();
        });
        root.addView(box);
        return box;
    }

    private void addChoice(String text, String key, int fallback, String[] options) {
        label(text);
        Spinner spinner = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, options);
        spinner.setAdapter(adapter);
        class Choice implements AdapterView.OnItemSelectedListener {
            private int selection = fallback;

            void restore(Object value) {
                selection = value instanceof Integer index && index >= 0 && index < options.length
                        ? index : fallback;
                spinner.setSelection(selection);
            }

            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                // Spinner can deliver the layout callback after a connection or refresh completes.
                if (!canEdit() || position == selection || position != parent.getSelectedItemPosition()) return;
                selection = position;
                preferences.edit().putInt(key, position).apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        }
        Choice choice = new Choice();
        controls.put(key, choice::restore);
        spinner.setOnItemSelectedListener(choice);
        root.addView(spinner);
    }

    private void addSlider(String text, String key, float fallback, float min, float max,
                           float step, String unit) {
        final TextView title = label(text);
        final int steps = Math.max(1, Math.round((max - min) / step));
        SeekBar bar = new SeekBar(this);
        bar.setMax(steps);
        controls.put(key, value -> {
            float current = value instanceof Float saved && saved >= min && saved <= max ? saved : fallback;
            bar.setProgress(Math.round((current - min) / step));
            title.setText(text + " " + trim(current) + " " + unit);
        });
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            private boolean tracking;
            private SharedPreferences dragSource;
            private int startProgress;

            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                float current = min + progress * step;
                title.setText(text + " " + trim(current) + " " + unit);
                // Keyboard and accessibility changes have no touch tracking callbacks.
                if (!tracking && canEdit()) preferences.edit().putFloat(key, current).apply();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                tracking = true;
                dragSource = preferences;
                startProgress = seekBar.getProgress();
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                tracking = false;
                if (canEdit() && dragSource == preferences && seekBar.getProgress() != startProgress) {
                    preferences.edit().putFloat(key, min + seekBar.getProgress() * step).apply();
                } else {
                    refresh(key);
                }
                dragSource = null;
            }
        });
        root.addView(bar);
    }

    private static String trim(float value) {
        String text = String.format(java.util.Locale.US, "%.2f", value);
        while (text.contains(".") && (text.endsWith("0") || text.endsWith("."))) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics()));
    }
}
