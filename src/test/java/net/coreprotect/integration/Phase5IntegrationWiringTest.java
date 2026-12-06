package net.coreprotect.integration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import net.coreprotect.command.CommandExecutorPool;
import net.coreprotect.command.CommandRouter;
import net.coreprotect.command.Subcommand;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Consumer;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import top.minesunshineone.hyperprotect.database.postgres.PostgresCopyWriteBatch;
import top.minesunshineone.hyperprotect.database.postgres.PostgresRollbackState;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;

/**
 * Cross-module wiring tests verifying Phase 2 (pg-engine), Phase 3 (farm-engine),
 * and Phase 4 (security-query) integration contracts.
 */
class Phase5IntegrationWiringTest {

    @Test
    void commandRouterRegistersMigrateWithPermissionGateAndOmitsFarmTop() {
        CommandRouter router = CommandRouter.createDefault();
        assertNull(router.find("farmtop"), "farmtop subcommand must be removed");
        assertNull(router.find("farms"), "farms alias must be removed");

        Subcommand migrate = router.find("migrate");
        assertNotNull(migrate, "migrate subcommand must be registered");

        CommandSender none = Mockito.mock(CommandSender.class);
        assertFalse(migrate.canUse(none), "Sender without coreprotect.migrate permission must be denied");

        CommandSender migratePerm = Mockito.mock(CommandSender.class);
        Mockito.when(migratePerm.hasPermission("coreprotect.migrate")).thenReturn(true);
        assertTrue(migrate.canUse(migratePerm), "coreprotect.migrate permission must allow /hp migrate");
    }

    @Test
    void lookupRawGridPruningMatchesPostgresSchemaColumns100Percent() {
        List<String> pgDdl = PostgresSchema.buildCoreDdlStatements(
                "co_", DatabaseType.POSTGRESQL, PostgresSchema.SchemaOptions.defaults(true));
        List<String> tsDdl = PostgresSchema.buildCoreDdlStatements(
                "co_", DatabaseType.POSTGRESQL_TIMESCALEDB, PostgresSchema.SchemaOptions.defaults(true));

        Set<String> schemaTablesWithGridPg = extractTablesWithGridColumns(pgDdl);
        Set<String> schemaTablesWithGridTs = extractTablesWithGridColumns(tsDdl);
        assertEquals(schemaTablesWithGridPg, schemaTablesWithGridTs,
                "PG17 and TimescaleDB schemas must define grid_x/grid_z on identical tables");

        for (String table : PostgresSchema.ALL_EVENT_TABLES) {
            boolean inSchema = schemaTablesWithGridPg.contains(table);
            assertEquals(inSchema, LookupRaw.supportsGridPruning(DatabaseType.POSTGRESQL, table),
                    "LookupRaw.supportsGridPruning(POSTGRESQL, " + table + ") must match PostgresSchema DDL");
            assertEquals(inSchema, LookupRaw.supportsGridPruning(DatabaseType.POSTGRESQL_TIMESCALEDB, table),
                    "LookupRaw.supportsGridPruning(POSTGRESQL_TIMESCALEDB, " + table + ") must match PostgresSchema DDL");
            assertFalse(LookupRaw.supportsGridPruning(DatabaseType.MYSQL, table),
                    "MySQL must never enable PG grid_x/grid_z pruning");
        }
    }

    @Test
    void rollbackStateTableIdsMatchBetweenLookupRawAndPostgresRollbackState() {
        List<String> rollbackTables = List.of(
                "block", "container", "item", "entity_container", "sign", "entity_interaction");
        for (String table : rollbackTables) {
            short expected = PostgresRollbackState.tableIdForTableName(table);
            short actual = LookupRaw.rollbackStateTableId(table);
            assertEquals(expected, actual, "table_id mismatch for table " + table);
        }
    }

    @Test
    void defaultConfigResourceParsesCleanlyForBothLegacyFlatConfigAndNestedFarmControl(@TempDir Path tempDir) throws Exception {
        byte[] configBytes;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("config.yml")) {
            assertNotNull(in, "src/main/resources/config.yml must be packaged on classpath");
            configBytes = in.readAllBytes();
        }

        // 1. Legacy flat Config must parse top-level keys without nested logging.entity-change shadowing entity-change
        Config flat = new Config();
        flat.load(new ByteArrayInputStream(configBytes));
        assertEquals("postgresql", flat.DATABASE_TYPE);
        assertEquals("hp_", flat.PREFIX);
        assertEquals(5432, flat.POSTGRES_PORT);
        assertEquals("hyperprotect", flat.POSTGRES_DATABASE);
        assertTrue(flat.ENTITY_CHANGE, "Nested logging.entity-change must not shadow top-level entity-change: true");

        // 2. Nested FarmControlConfig must load cleanly from the exact same config.yml
        File yamlFile = tempDir.resolve("config.yml").toFile();
        Files.write(yamlFile.toPath(), configBytes);
        FarmControlConfig fc = FarmControlConfig.loadFromFile(yamlFile);
        assertTrue(fc.isEnabled());
        assertTrue(fc.isNeverSuppressPlayers());
        assertFalse(fc.isHopperPickup());
        assertTrue(fc.isHopperPickupKeepPlayerDrops());
        assertEquals(120, fc.getLiquidTrackingMaxAgeSeconds());
        assertTrue(fc.isContainerCoalescingEnabled());
        assertEquals(0, fc.getContainerCoalescingWindowSeconds(), "Bundled config selects auto");

        // 3. Reloading FarmControlEngine with loaded config succeeds without error
        FarmControlEngine.reload(fc);
        assertEquals(fc, FarmControlEngine.active().config());

        // 4. Fresh Config.addMissingOptions generates a config.yml parseable by both loaders
        File generated = tempDir.resolve("generated-config.yml").toFile();
        Config fresh = new Config();
        fresh.loadDefaults();
        fresh.addMissingOptions(generated);
        String generatedText = Files.readString(generated.toPath(), StandardCharsets.UTF_8);
        assertTrue(generatedText.contains("database-type: postgresql"));
        assertTrue(generatedText.contains("table-prefix: hp_"));
        assertTrue(generatedText.contains("memory:"));
        assertTrue(generatedText.contains("logging:"));
        assertTrue(generatedText.contains("farm-control:"));

        Config reloadedFlat = new Config();
        reloadedFlat.load(new ByteArrayInputStream(generatedText.getBytes(StandardCharsets.UTF_8)));
        assertTrue(reloadedFlat.ENTITY_CHANGE);
        assertTrue(FarmControlConfig.loadFromFile(generated).isEnabled());
    }

    @Test
    void postgresHikariPoolsAndShutdownCleanupAreWired() {
        var writeCfg = ConfigHandler.createPostgresHikariConfig();
        var readCfg = ConfigHandler.createPostgresReadOnlyHikariConfig();
        assertEquals(org.postgresql.Driver.class.getName(), writeCfg.getDriverClassName());
        assertEquals(org.postgresql.Driver.class.getName(), readCfg.getDriverClassName());
        assertFalse(writeCfg.isReadOnly());
        assertTrue(readCfg.isReadOnly());
        assertEquals(ConfigHandler.HIKARI_MAX_LIFETIME_MS, writeCfg.getMaxLifetime());
        assertEquals(ConfigHandler.HIKARI_MAX_LIFETIME_MS, readCfg.getMaxLifetime());

        // Idempotent shutdown cleanup hooks
        CommandExecutorPool.shutdown();
        Consumer.shutdownCleanup();
        Database.deduplicationStore().clearCaches();
        PostgresCopyWriteBatch.sharedHiLo().reset();
    }

    private static Set<String> extractTablesWithGridColumns(List<String> ddlStatements) {
        Set<String> result = new HashSet<>();
        for (String sql : ddlStatements) {
            String lower = sql.toLowerCase(Locale.ROOT);
            if (!lower.startsWith("create table if not exists co_")) {
                continue;
            }
            int nameStart = "create table if not exists co_".length();
            int nameEnd = lower.indexOf(' ', nameStart);
            if (nameEnd < 0) {
                nameEnd = lower.indexOf('(', nameStart);
            }
            String tableName = lower.substring(nameStart, nameEnd).trim();
            if (lower.contains("grid_x ") && lower.contains("grid_z ")) {
                result.add(tableName);
            }
        }
        return result;
    }
}
