package dev.island.iosanim.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

import dev.island.iosanim.ModuleApplication;
import dev.island.iosanim.R;
import dev.island.iosanim.anim.IosProfile;
import dev.island.iosanim.anim.NotificationOpenGatherMotion;
import dev.island.iosanim.anim.RateCurve;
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
    private float baseDurationMs = 333f;
    private CurveEditorView curveEditor;
    private Spinner presetSpinner;
    private int presetSelection = RateCurve.PRESET_DEFAULT;
    private boolean updatingCurveUi;
    private TextView curveDetail;
    private Button addPointBtn;
    private Button removePointBtn;
    private Button editPointBtn;
    private Button resetCurveBtn;
    private final Map<String, Consumer<Object>> controls = new LinkedHashMap<>();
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
        baseDurationMs = profile.durationMs;
        addHeader("上岛动画");
        addCheck("启用模块", IslandPrefs.KEY_ENABLED, IslandPrefs.DEFAULT_ENABLED);
        addChoice("曲线来源", IslandPrefs.KEY_PROFILE, IslandPrefs.DEFAULT_PROFILE,
                new String[]{"iOS 实测曲线", "iOS 弹簧拟合", "HyperOS 原生"});
        if (Build.VERSION.SDK_INT >= 37) {
            miniWindow = addCheck(getString(R.string.mini_window_entry), IslandPrefs.KEY_MINI_WINDOW_ENABLED,
                    IslandPrefs.DEFAULT_MINI_WINDOW_ENABLED);
        }
        addSlider("卡片上岛时长", IslandPrefs.KEY_DURATION_SCALE, IslandPrefs.DEFAULT_DURATION_SCALE,
                0.5f, 2.0f, 0.05f, "×");
        addSlider("单岛弹出时长", IslandPrefs.KEY_SINGLE_APPEAR_DURATION_SCALE,
                IslandPrefs.DEFAULT_SINGLE_APPEAR_DURATION_SCALE, 0.5f, 2.0f, 0.05f, "×");
        addSlider("融球动效时长", IslandPrefs.KEY_SPLIT_DURATION_SCALE,
                IslandPrefs.DEFAULT_SPLIT_DURATION_SCALE, 0.5f, 2.0f, 0.05f, "×");
        addSlider(getString(R.string.open_duration_scale), IslandPrefs.KEY_OPEN_DURATION_SCALE,
                IslandPrefs.DEFAULT_OPEN_DURATION_SCALE, 0.5f, 2.0f, 0.05f, "×");
        label(getString(R.string.open_duration_detail));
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
        addCheck("卡片倾斜效果（类神奇效果）", IslandPrefs.KEY_CARD_TILT, IslandPrefs.DEFAULT_CARD_TILT);
        addCheck("输出调试日志", IslandPrefs.KEY_LOGGING, IslandPrefs.DEFAULT_LOGGING);
        addRateCurveEditor();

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
                setViewTreeEnabled(child, preferences != null);
            }
        }
        refresh(null);
        updateCurveButtons();
    }

    private static void setViewTreeEnabled(View view, boolean enabled) {
        view.setEnabled(enabled);
        if (view instanceof ViewGroup group && !(view instanceof Spinner)) {
            for (int i = 0; i < group.getChildCount(); i++) {
                setViewTreeEnabled(group.getChildAt(i), enabled);
            }
        }
    }

    private void refresh(String key) {
        Map<String, ?> values = preferences == null ? Collections.emptyMap() : preferences.getAll();
        if (key == null) {
            controls.forEach((name, restore) -> restore.accept(values.get(name)));
        } else {
            Consumer<Object> restore = controls.get(key);
            if (restore != null) restore.accept(values.get(key));
            if (IslandPrefs.KEY_CARD_TILT.equals(key) || IslandPrefs.KEY_PROFILE.equals(key)
                    || IslandPrefs.KEY_ENABLED.equals(key)) {
                Consumer<Object> restoreOpen = controls.get(IslandPrefs.KEY_OPEN_DURATION_SCALE);
                if (restoreOpen != null) restoreOpen.accept(values.get(IslandPrefs.KEY_OPEN_DURATION_SCALE));
            }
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

    private String sliderTitle(String text, String key, float value, String unit) {
        if (!IslandPrefs.KEY_OPEN_DURATION_SCALE.equals(key)) return text + " " + trim(value) + " " + unit;
        if (preferences != null
                && (!preferences.getBoolean(IslandPrefs.KEY_ENABLED, IslandPrefs.DEFAULT_ENABLED)
                || preferences.getInt(IslandPrefs.KEY_PROFILE, IslandPrefs.DEFAULT_PROFILE) == IslandPrefs.PROFILE_NATIVE)) {
            return getString(R.string.open_duration_native, text);
        }
        if (preferences == null || preferences.getBoolean(IslandPrefs.KEY_CARD_TILT, IslandPrefs.DEFAULT_CARD_TILT)) {
            return getString(R.string.open_duration_genie_value, text,
                    NotificationOpenGatherMotion.nominalExpandedMs(value));
        }
        return getString(R.string.open_duration_legacy_value, text, trim(value));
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
            title.setText(sliderTitle(text, key, current, unit));
            if (IslandPrefs.KEY_DURATION_SCALE.equals(key) && curveEditor != null) {
                curveEditor.setDurationMs(baseDurationMs * current);
                updateCurveDetail(curveEditor.getCurve(), curveEditor.getSelectedIndex());
            }
        });
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            private boolean tracking;
            private SharedPreferences dragSource;
            private int startProgress;

            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                float current = min + progress * step;
                title.setText(sliderTitle(text, key, current, unit));
                if (IslandPrefs.KEY_DURATION_SCALE.equals(key) && curveEditor != null) {
                    curveEditor.setDurationMs(baseDurationMs * current);
                    updateCurveDetail(curveEditor.getCurve(), curveEditor.getSelectedIndex());
                }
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

    private void addRateCurveEditor() {
        addHeader("回岛速率曲线");
        label("只影响应用回到岛，不影响点击通知打开应用");
        label("速率预设");
        presetSpinner = new Spinner(this);
        ArrayAdapter<String> presetAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, RateCurve.PRESET_NAMES);
        presetSpinner.setAdapter(presetAdapter);
        root.addView(presetSpinner);

        curveEditor = new CurveEditorView(this);
        curveEditor.setDurationMs(baseDurationMs);
        LinearLayout.LayoutParams editorLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(268));
        editorLp.topMargin = dp(10);
        editorLp.bottomMargin = dp(6);
        root.addView(curveEditor, editorLp);

        curveDetail = new TextView(this);
        curveDetail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        curveDetail.setTextColor(Color.GRAY);
        curveDetail.setPadding(0, dp(2), 0, dp(8));
        root.addView(curveDetail);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        addPointBtn = actionButton("+ 加点", view -> {
            if (canEdit()) curveEditor.addMidpoint();
        });
        removePointBtn = actionButton("- 删点", view -> {
            if (canEdit()) curveEditor.removeSelectedPoint();
        });
        editPointBtn = actionButton("精确数值", view -> {
            if (canEdit()) showExactPointDialog();
        });
        resetCurveBtn = actionButton("恢复默认", view -> {
            if (!canEdit()) return;
            RateCurve def = RateCurve.preset(RateCurve.PRESET_DEFAULT);
            applyPresetChoice(RateCurve.PRESET_DEFAULT, def, true);
        });
        for (Button btn : new Button[]{addPointBtn, removePointBtn, editPointBtn, resetCurveBtn}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = dp(2);
            lp.rightMargin = dp(2);
            actions.addView(btn, lp);
        }
        root.addView(actions);

        presetSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (updatingCurveUi || !canEdit() || pos == presetSelection
                        || pos != parent.getSelectedItemPosition()) {
                    return;
                }
                if (pos < RateCurve.PRESET_CUSTOM) {
                    applyPresetChoice(pos, RateCurve.preset(pos), true);
                } else {
                    presetSelection = RateCurve.PRESET_CUSTOM;
                    preferences.edit().putInt(IslandPrefs.KEY_RATE_PRESET, pos).apply();
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        curveEditor.setListener(new CurveEditorView.Listener() {
            @Override
            public void onSelectionChanged(RateCurve curve, int selectedIndex) {
                updateCurveDetail(curve, selectedIndex);
                updateCurveButtons();
            }

            @Override
            public void onCurveChanging(RateCurve curve, int selectedIndex) {
                updateCurveDetail(curve, selectedIndex);
                updateCurveButtons();
            }

            @Override
            public void onCurveCommitted(RateCurve curve, int selectedIndex) {
                int nextPreset = curve.isLinear() ? RateCurve.PRESET_DEFAULT
                        : RateCurve.PRESET_CUSTOM;
                applyPresetChoice(nextPreset, curve, false);
                updateCurveDetail(curve, selectedIndex);
                updateCurveButtons();
            }
        });

        controls.put(IslandPrefs.KEY_RATE_PRESET, value -> {
            int p = value instanceof Integer idx && idx >= 0
                    && idx <= RateCurve.PRESET_CUSTOM ? idx : IslandPrefs.DEFAULT_RATE_PRESET;
            updatingCurveUi = true;
            presetSelection = p;
            presetSpinner.setSelection(p);
            updatingCurveUi = false;
        });

        controls.put(IslandPrefs.KEY_RATE_CURVE, value -> {
            RateCurve parsed = value instanceof String s ? RateCurve.parse(s) : null;
            if (parsed == null) {
                parsed = RateCurve.preset(presetSelection);
            }
            updatingCurveUi = true;
            curveEditor.setCurve(parsed);
            updatingCurveUi = false;
            updateCurveDetail(curveEditor.getCurve(), curveEditor.getSelectedIndex());
            updateCurveButtons();
        });
    }

    private Button actionButton(String text, View.OnClickListener onClick) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        button.setOnClickListener(onClick);
        return button;
    }

    private void applyPresetChoice(int presetIndex, RateCurve curve, boolean updateEditor) {
        updatingCurveUi = true;
        presetSelection = presetIndex;
        presetSpinner.setSelection(presetIndex);
        if (updateEditor) {
            curveEditor.setCurve(curve);
        }
        updatingCurveUi = false;
        if (canEdit()) {
            preferences.edit()
                    .putInt(IslandPrefs.KEY_RATE_PRESET, presetIndex)
                    .putString(IslandPrefs.KEY_RATE_CURVE, curve.serialize())
                    .apply();
        }
        updateCurveDetail(curveEditor.getCurve(), curveEditor.getSelectedIndex());
        updateCurveButtons();
    }

    private void updateCurveDetail(RateCurve curve, int selectedIndex) {
        if (curveDetail == null || curve == null) return;
        float totalSec = curveEditor.getDurationMs() / 1000f;
        if (selectedIndex > 0 && selectedIndex < curve.pointCount() - 1) {
            float x = curve.pointX(selectedIndex);
            float y = curve.pointY(selectedIndex);
            curveDetail.setText(String.format(Locale.US,
                    "点#%d：第 %.3fs (%.0f%%) → 进度 %.2f | 共 %d 点（点击精确数值可微调）",
                    selectedIndex, x * totalSec, x * 100f, y, curve.pointCount()));
        } else {
            curveDetail.setText(String.format(Locale.US,
                    "当前总时长 %.2fs · 拖动已有控制点或点击空白处添加点（共 %d/%d 点）",
                    totalSec, curve.pointCount(), RateCurve.MAX_POINTS));
        }
    }

    private void updateCurveButtons() {
        boolean editable = canEdit();
        if (curveEditor == null || addPointBtn == null) return;
        RateCurve curve = curveEditor.getCurve();
        int sel = curveEditor.getSelectedIndex();
        addPointBtn.setEnabled(editable && curve.pointCount() < RateCurve.MAX_POINTS);
        removePointBtn.setEnabled(editable && sel > 0 && sel < curve.pointCount() - 1
                && curve.pointCount() > 2);
        editPointBtn.setEnabled(editable);
        resetCurveBtn.setEnabled(editable);
    }

    private void showExactPointDialog() {
        if (!canEdit()) return;
        RateCurve curve = curveEditor.getCurve();
        int sel = curveEditor.getSelectedIndex();
        boolean editingExisting = sel > 0 && sel < curve.pointCount() - 1;
        float totalSec = Math.max(0.05f, curveEditor.getDurationMs() / 1000f);
        float initX = editingExisting ? curve.pointX(sel) : 0.30f;
        float initY = editingExisting ? curve.pointY(sel) : 0.20f;

        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        form.setPadding(pad, dp(10), pad, 0);

        float minX = editingExisting ? Math.max(RateCurve.MIN_GAP, curve.pointX(sel - 1) + RateCurve.MIN_GAP)
                : RateCurve.MIN_GAP;
        float maxX = editingExisting ? Math.min(1f - RateCurve.MIN_GAP, curve.pointX(sel + 1) - RateCurve.MIN_GAP)
                : (1f - RateCurve.MIN_GAP);

        EditText timeInput = new EditText(this);
        timeInput.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        timeInput.setHint(String.format(Locale.US, "时间(秒), 例如 0.10 (范围 %.2f~%.2f)",
                minX * totalSec, maxX * totalSec));
        timeInput.setText(String.format(Locale.US, "%.3f", initX * totalSec));

        EditText progInput = new EditText(this);
        progInput.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        progInput.setHint("进度(0.00 ~ 1.00), 例如 0.20");
        progInput.setText(String.format(Locale.US, "%.2f", initY));

        TextView timeLabel = new TextView(this);
        timeLabel.setText(String.format(Locale.US, "时间（秒，当前总时长 %.2fs）", totalSec));
        TextView progLabel = new TextView(this);
        progLabel.setText("目标进度（0 ~ 1）");
        progLabel.setPadding(0, dp(10), 0, 0);

        form.addView(timeLabel);
        form.addView(timeInput);
        form.addView(progLabel);
        form.addView(progInput);

        String title = editingExisting ? ("修改控制点 #" + sel) : "添加/设置控制点";
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(form)
                .setPositiveButton("确定", (dialog, which) -> {
                    try {
                        float sec = Float.parseFloat(timeInput.getText().toString().trim());
                        float prog = Float.parseFloat(progInput.getText().toString().trim());
                        if (!Float.isFinite(sec) || !Float.isFinite(prog)) return;
                        float normX = sec / totalSec;
                        float normY = Math.max(0f, Math.min(1f, prog));
                        if (editingExisting) {
                            curveEditor.updateSelectedPoint(normX, normY);
                        } else if (curve.pointCount() < RateCurve.MAX_POINTS) {
                            RateCurve added = curve.withPointAdded(normX, normY);
                            if (added != curve) {
                                curveEditor.setCurve(added);
                                int best = 1;
                                float bestDist = Float.MAX_VALUE;
                                for (int i = 1; i < added.pointCount() - 1; i++) {
                                    float d = Math.abs(added.pointX(i) - normX);
                                    if (d < bestDist) {
                                        bestDist = d;
                                        best = i;
                                    }
                                }
                                curveEditor.selectPoint(best);
                                applyPresetChoice(RateCurve.PRESET_CUSTOM, added, false);
                            }
                        }
                    } catch (NumberFormatException ignored) {
                    }
                })
                .setNegativeButton("取消", null)
                .show();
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
