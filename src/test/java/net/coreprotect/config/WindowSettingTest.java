package net.coreprotect.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class WindowSettingTest {
    @Test
    void flatDatabaseConfigHonorsUnitsAndRejectsInvalidDurations() throws Exception {
        Config config = new Config();
        for (String spec : new String[] { "'3D' # user override", "72h", "259200" }) {
            config.load(new ByteArrayInputStream(("timescaledb-hot-window: " + spec).getBytes(StandardCharsets.UTF_8)));
            assertEquals(259200, config.TIMESCALE_HOT_WINDOW_SECONDS);
        }
        for (String spec : new String[] { "Auto", "-1", "59m", "366d", "99999999d", "unknown", "" }) {
            assertEquals(WindowSetting.AUTO, WindowSetting.parse("test", spec, 3600, 365 * 86400));
        }
    }
}
