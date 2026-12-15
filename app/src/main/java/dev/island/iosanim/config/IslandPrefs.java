package dev.island.iosanim.config;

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

    /** Multiplies the app-card flight duration (ms). */
    public static final String KEY_DURATION_SCALE = "duration_scale";
    public static final float DEFAULT_DURATION_SCALE = 1.0f;

    /** Multiplies the single-island emergence & Q-bounce duration (ms). */
    public static final String KEY_SINGLE_APPEAR_DURATION_SCALE = "single_appear_duration_scale";
    public static final float DEFAULT_SINGLE_APPEAR_DURATION_SCALE = 1.0f;

    /** Multiplies the two-island metaball split & impact bounce duration (ms). */
    public static final String KEY_SPLIT_DURATION_SCALE = "split_duration_scale";
    public static final float DEFAULT_SPLIT_DURATION_SCALE = 1.0f;

    public static final String KEY_INITIAL_BLUR = "initial_blur_percent";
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

    private IslandPrefs() {
    }
}
