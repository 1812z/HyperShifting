package dev.island.iosanim.hooks;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SystemUiOpenTraceTest {
    @Test public void keepsCountersAndBoundedRecentFixedStages() {
        var buffer = new SystemUiOpenTrace.Buffer();
        buffer.add(SystemUiOpenTrace.Stage.RX_65, 100L);
        for (int i = 0; i < 150; ++i) {
            buffer.add(SystemUiOpenTrace.Stage.CONFIG_TILT_ON, 101L + i);
        }
        String text = buffer.snapshot();
        assertTrue(text.contains("count RX_65=1\n"));
        assertTrue(text.contains("count CONFIG_TILT_ON=150\n"));
        assertTrue(text.contains("151 250 CONFIG_TILT_ON\n"));
        assertFalse(text.contains("1 100 RX_65\n"));
    }
}
