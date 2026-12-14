package dev.island.iosanim.config;

import static org.junit.Assert.assertEquals;

import android.content.SharedPreferences;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

public final class IslandPrefsTest {
    @Test
    public void existingDurationIsRetainedForTheDesktopOnly() {
        Map<String, Float> values = new HashMap<>();
        values.put("duration_scale", 2f);
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(), new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> values.getOrDefault((String) args[0], (Float) args[1]));

        assertEquals(2f, IslandPrefs.readDurationScale(prefs, IslandPrefs.KEY_DESKTOP_DURATION_SCALE), 0f);
        assertEquals(1f, IslandPrefs.readDurationScale(prefs, IslandPrefs.KEY_ISLAND_DURATION_SCALE), 0f);

        values.put(IslandPrefs.KEY_ISLAND_DURATION_SCALE, .75f);
        assertEquals(2f, IslandPrefs.readDurationScale(prefs, IslandPrefs.KEY_DESKTOP_DURATION_SCALE), 0f);
        assertEquals(.75f, IslandPrefs.readDurationScale(prefs, IslandPrefs.KEY_ISLAND_DURATION_SCALE), 0f);
    }
}
