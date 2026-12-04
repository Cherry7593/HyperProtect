package net.coreprotect.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ConfiguredTablePrefixTest {
    @ParameterizedTest
    @ValueSource(strings = {"", "UPPER_", "a123456789012345678901"})
    void rejectsPrefixesThatTheQueryLayerCannotUse(String value) throws Exception {
        Config config = new Config();
        config.load(new ByteArrayInputStream(("table-prefix: " + value + "\n").getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, config::validatedTablePrefix);
    }

    @Test
    void missingPrefixUsesDefault() {
        Config config = new Config();
        config.loadDefaults();
        assertEquals("hp_", config.validatedTablePrefix().raw());
    }
}
