package net.coreprotect.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.TablePrefix;

class TablePrefixTest {

    @AfterEach
    void restorePrefix() {
        ConfigHandler.prefix = "hp_";
    }

    @Test
    void defaultPrefixIsHpAndExplicitCoRemainsBackwardCompatible() throws Exception {
        assertEquals("hp_", TablePrefix.DEFAULT.raw());
        assertEquals("hp_block", TablePrefix.DEFAULT.table("block"));

        Config defaults = new Config();
        defaults.loadDefaults();
        assertEquals("hp_", defaults.PREFIX);

        // Explicit legacy co_ prefix in config.yml must continue to be honored verbatim
        Config legacyCo = new Config();
        legacyCo.load(new java.io.ByteArrayInputStream("table-prefix: co_\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertEquals("co_", legacyCo.PREFIX);

        ConfigHandler.prefix = "co_";
        TablePrefix legacy = TablePrefix.current();
        assertEquals("co_", legacy.raw());
        assertEquals("co_block", legacy.table("block"));
        assertEquals("\"co_rollback_state\"", legacy.quotedTable("rollback_state", DatabaseType.POSTGRESQL));
        assertEquals("`co_block`", legacy.quotedTable("block", DatabaseType.MYSQL));
    }

    @Test
    void acceptsValidLowercasePrefixes() {
        assertTrue(TablePrefix.isValid("co_"));
        assertTrue(TablePrefix.isValid("_hp1_"));
        assertTrue(TablePrefix.isValid("a"));
        assertTrue(TablePrefix.isValid("a12345678901234567890")); // 21 chars max

        TablePrefix prefix = TablePrefix.of("hp_prod_");
        assertEquals("hp_prod_block", prefix.table("block"));
        assertEquals("\"hp_prod_block\"", prefix.quotedTable("block", DatabaseType.POSTGRESQL));
        assertEquals("\"hp_prod_block\"", prefix.quotedTable("block", DatabaseType.POSTGRESQL_TIMESCALEDB));
        assertEquals("`hp_prod_block`", prefix.quotedTable("block", DatabaseType.MYSQL));
    }

    @Test
    void rejectsSqlInjectionAndInvalidPrefixes() {
        String[] malicious = {
                null,
                "",
                "CO_",
                "1co_",
                "co_; DROP TABLE co_block;--",
                "co_' OR '1'='1",
                "co_\"block",
                "co_`block",
                "co block",
                "co-block",
                "a123456789012345678901" // 22 chars (> 21 limit)
        };
        for (String candidate : malicious) {
            assertFalse(TablePrefix.isValid(candidate), "Expected invalid prefix: " + candidate);
            assertThrows(IllegalArgumentException.class, () -> TablePrefix.of(candidate));
        }
    }

    @Test
    void rejectsTamperedGlobalPrefixAndOversizedIdentifiers() {
        ConfigHandler.prefix = "co_;DELETE FROM users;--";
        assertThrows(IllegalArgumentException.class, TablePrefix::current);

        ConfigHandler.prefix = "hp_";
        assertEquals(TablePrefix.DEFAULT, TablePrefix.current());

        ConfigHandler.prefix = "co_";
        assertEquals(TablePrefix.of("co_"), TablePrefix.current());

        TablePrefix maxPrefix = TablePrefix.of("a12345678901234567890");
        assertThrows(IllegalArgumentException.class,
                () -> maxPrefix.table("this_table_name_is_definitely_longer_than_forty_two_chars_total"));
        assertThrows(IllegalArgumentException.class, () -> maxPrefix.table("block; DROP TABLE x"));
    }
}
