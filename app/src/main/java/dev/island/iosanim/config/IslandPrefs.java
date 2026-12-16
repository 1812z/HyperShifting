package dev.island.iosanim.config;

import android.content.SharedPreferences;

/** Keys and defaults of the module's remote preference group. */
public final class IslandPrefs {

    /** Remote preference group shared between the module app and the hooked SystemUI process. */
    public static final String GROUP = "island_anim";

    public static final String KEY_ENABLED = "enabled";
    public static final boolean DEFAULT_ENABLED = true;

    /** 0 = iOS measured curve table, 1 = analytic spring, 2 = HyperOS native (pass-through). */
    public static final String KEY_PROFILE = "profile";
    public static final int PROFILE_TABLE = 0;
    public static final int PROFILE_SPRING = 1;
    public static final int PROFILE_NATIVE = 2;
    public static final int DEFAULT_PROFILE = PROFILE_TABLE;
    public static final String KEY_MINI_WINDOW_ENABLED = "mini_window_enabled";
    public static final boolean DEFAULT_MINI_WINDOW_ENABLED = false;

    // The original setting follows the app window. Individual island scales start at 1.0x.
    public static final String KEY_DESKTOP_DURATION_SCALE = "duration_scale";
    public static final String KEY_DURATION_SCALE = KEY_DESKTOP_DURATION_SCALE;
    public static final String KEY_ISLAND_DURATION_SCALE = "island_duration_scale";
    public static final float DEFAULT_DURATION_SCALE = 1.0f;
    public static final String KEY_ISLAND_HORIZONTAL_FOLLOW = "island_horizontal_follow";
    public static final boolean DEFAULT_ISLAND_HORIZONTAL_FOLLOW = true;
    public static final String KEY_HANDOFF_OFFSET_MS = "handoff_offset_ms";
    public static final int MAX_HANDOFF_OFFSET_MS = 300;
    public static final int DEFAULT_HANDOFF_OFFSET_MS = 0;
    public static final String KEY_SEED_POSITION_PERCENT = "seed_position_percent";
    public static final int MIN_SEED_POSITION_PERCENT = 10;
    public static final int MAX_SEED_POSITION_PERCENT = 90;
    public static final int DEFAULT_SEED_POSITION_PERCENT = 65;

    /** Multiplies the single-island emergence & Q-bounce duration (ms). */
    public static final String KEY_SINGLE_APPEAR_DURATION_SCALE = "single_appear_duration_scale";
    public static final float DEFAULT_SINGLE_APPEAR_DURATION_SCALE = 1.0f;

    /** Multiplies the two-island metaball split & impact bounce duration (ms). */
    public static final String KEY_SPLIT_DURATION_SCALE = "split_duration_scale";
    public static final float DEFAULT_SPLIT_DURATION_SCALE = 1.0f;

    public static final String KEY_INITIAL_BLUR = "initial_blur_percent";
    public static final String KEY_OPEN_TRIGGER_PERCENT = "open_trigger_percent";
    public static final int MIN_OPEN_TRIGGER_PERCENT = 10;
    public static final int MAX_OPEN_TRIGGER_PERCENT = 100;
    public static final int DEFAULT_OPEN_TRIGGER_PERCENT = 50;
    public static final float DEFAULT_INITIAL_BLUR = 100f;
    public static final float MAX_INITIAL_BLUR = 200f;

    /** 0 = shrink into an iOS-proportioned pill, 1 = keep HyperOS' own island end rect. */
    public static final String KEY_TARGET_MODE = "target_mode";
    public static final int TARGET_IOS_PILL = 0;
    public static final int TARGET_NATIVE = 1;
    /**
     * Native by default: HyperOS cross-fades the island content surface with the same transform
     * as the window, so a re-proportioned end rect makes the hand-off jump. The pill mode is
     * available for device testing but is not the default.
     */
    public static final int DEFAULT_TARGET_MODE = TARGET_NATIVE;

    public static final String KEY_PILL_WIDTH_DP = "pill_width_dp";
    public static final String KEY_PILL_HEIGHT_DP = "pill_height_dp";
    /** 0 = keep the window opaque until the hand-off, 1 = HyperOS native alpha curve. */
    public static final String KEY_ALPHA_MODE = "alpha_mode";
    public static final int ALPHA_IOS = 0;
    public static final int ALPHA_NATIVE = 1;
    public static final int DEFAULT_ALPHA_MODE = ALPHA_IOS;

    public static final String KEY_LOGGING = "logging";
    public static final boolean DEFAULT_LOGGING = true;

    public static final String KEY_CARD_TILT = "card_tilt";
    public static final boolean DEFAULT_CARD_TILT = true;

    public static final String KEY_RATE_PRESET = "rate_preset";
    public static final int DEFAULT_RATE_PRESET = 0;

    public static final String KEY_RATE_CURVE = "rate_curve";
    public static final String DEFAULT_RATE_CURVE = "0.0000,0.0000;1.0000,1.0000";

    public static boolean miniWindowEnabled(SharedPreferences preferences) {
        if (preferences == null || !preferences.getBoolean(KEY_ENABLED, DEFAULT_ENABLED)
                || !preferences.getBoolean(KEY_MINI_WINDOW_ENABLED, DEFAULT_MINI_WINDOW_ENABLED)) {
            return false;
        }
        return supportsMiniWindowProfile(preferences.getInt(KEY_PROFILE, DEFAULT_PROFILE));
    }

    public static boolean supportsMiniWindowProfile(int profile) {
        return profile == PROFILE_TABLE || profile == PROFILE_SPRING;
    }

    public static int readOpenTriggerPercent(SharedPreferences preferences) {
        float stored = preferences.getFloat(KEY_OPEN_TRIGGER_PERCENT, DEFAULT_OPEN_TRIGGER_PERCENT);
        return Float.isFinite(stored) && stored >= MIN_OPEN_TRIGGER_PERCENT &&
                stored <= MAX_OPEN_TRIGGER_PERCENT ? Math.round(stored) : DEFAULT_OPEN_TRIGGER_PERCENT;
    }

    public static int readInitialBlur(SharedPreferences preferences) {
        float blur = preferences.getFloat(KEY_INITIAL_BLUR, DEFAULT_INITIAL_BLUR);
        return Math.round(blur >= 0 && blur <= MAX_INITIAL_BLUR ? blur : DEFAULT_INITIAL_BLUR);
    }

    public static boolean nativeAlpha(SharedPreferences preferences) {
        return preferences.getInt(KEY_ALPHA_MODE, DEFAULT_ALPHA_MODE) == ALPHA_NATIVE;
    }

    public static float readDurationScale(SharedPreferences preferences, String key) {
        return readDurationScale(preferences, key, DEFAULT_DURATION_SCALE);
    }

    public static float readDurationScale(SharedPreferences preferences, String key, float fallback) {
        float scale = preferences == null ? fallback : preferences.getFloat(key, fallback);
        return Float.isFinite(scale) && scale >= 0.5f && scale <= 2f ? scale : fallback;
    }

    public static float readSingleAppearScale(SharedPreferences preferences) {
        if (preferences != null && preferences.contains(KEY_SINGLE_APPEAR_DURATION_SCALE)) {
            return readDurationScale(preferences, KEY_SINGLE_APPEAR_DURATION_SCALE,
                    DEFAULT_SINGLE_APPEAR_DURATION_SCALE);
        }
        return readDurationScale(preferences, KEY_ISLAND_DURATION_SCALE, DEFAULT_DURATION_SCALE);
    }

    public static float readSplitScale(SharedPreferences preferences) {
        if (preferences != null && preferences.contains(KEY_SPLIT_DURATION_SCALE)) {
            return readDurationScale(preferences, KEY_SPLIT_DURATION_SCALE,
                    DEFAULT_SPLIT_DURATION_SCALE);
        }
        return readDurationScale(preferences, KEY_ISLAND_DURATION_SCALE, DEFAULT_DURATION_SCALE);
    }

    public static int readHandoffDelayMs(SharedPreferences preferences) {
        int offset = preferences == null ? DEFAULT_HANDOFF_OFFSET_MS
                : Math.round(preferences.getFloat(KEY_HANDOFF_OFFSET_MS, DEFAULT_HANDOFF_OFFSET_MS));
        return Math.max(0, Math.min(MAX_HANDOFF_OFFSET_MS, offset));
    }

    public static int readSeedPositionPercent(SharedPreferences preferences) {
        int percent = preferences == null ? DEFAULT_SEED_POSITION_PERCENT
                : Math.round(preferences.getFloat(KEY_SEED_POSITION_PERCENT, DEFAULT_SEED_POSITION_PERCENT));
        return percent >= MIN_SEED_POSITION_PERCENT && percent <= MAX_SEED_POSITION_PERCENT
                ? percent : DEFAULT_SEED_POSITION_PERCENT;
    }

    private IslandPrefs() {
    }
}
