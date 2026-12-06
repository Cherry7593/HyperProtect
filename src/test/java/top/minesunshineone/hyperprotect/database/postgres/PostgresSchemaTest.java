package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import com.zaxxer.hikari.HikariConfig;
import org.junit.jupiter.api.Test;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.DatabaseSqlDialect;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.TablePrefix;

class PostgresSchemaTest {

    @Test
    void databaseHotWindowUsesOnlyBoundedTiersAndHandlesEmptyData() {
        assertEquals(43200L, HotWindows.chooseLarge(4200, 0));
        assertEquals(7 * 86400L, HotWindows.chooseLarge(4200, 300));
        assertEquals(3 * 86400L, HotWindows.chooseLarge(4200, 700));
        assertEquals(86400L, HotWindows.chooseLarge(4200, 2100));
        assertEquals(43200L, HotWindows.chooseLarge(4200, 2101));
    }

    @Test
    void nativePostgres17SchemaUsesRangePartitioningAndUnifiedSpatialIndexes() {
        PostgresSchema.SchemaOptions options = PostgresSchema.SchemaOptions.defaults(true);
        List<String> core = PostgresSchema.buildCoreDdlStatements("co_", DatabaseType.POSTGRESQL, options);
        String joined = String.join("\n", core);

        // Native declarative time partitioning
        assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS co_block"));
        assertTrue(joined.contains("PARTITION BY RANGE (time)"));
        assertTrue(joined.contains("grid_x INTEGER GENERATED ALWAYS AS (x >> 7) STORED"));
        assertTrue(joined.contains("grid_z INTEGER GENERATED ALWAYS AS (z >> 7) STORED"));
        assertFalse(joined.contains(", y SMALLINT NOT NULL,"), "All event tables must use y INTEGER NOT NULL");
        assertEquals(9, joined.split(", y INTEGER NOT NULL,", -1).length - 1, "Expected all 9 event tables to declare y INTEGER NOT NULL");

        // Unified spatial index order (wid, x, z, y, time DESC, rowid DESC)
        assertTrue(joined.contains("ON co_block (wid, x, z, y, time DESC, rowid DESC)"));
        assertTrue(joined.contains("ON co_container (wid, x, z, y, time DESC, rowid DESC)"));
        assertTrue(joined.contains("ON co_item (wid, x, z, y, time DESC, rowid DESC)"));
        assertTrue(joined.contains("ON co_sign (wid, x, z, y, time DESC, rowid DESC)"));

        // co_sign 8 prefix indexes removed; no redundant full rolled_back index on co_block
        assertFalse(joined.contains("line_1_prefix_index"));
        assertFalse(joined.contains("ON co_block (rolled_back"));

        // co_entity_spawn uses native PG UUID and partial index WHERE removed = 0
        assertTrue(joined.contains("uuid UUID NOT NULL UNIQUE"));
        assertTrue(joined.contains("ON co_entity_spawn (current_wid, x, z) WHERE removed = 0"));

        // Plan B rollback override table & 3 content-addressed deduplication tables
        assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS co_rollback_state"));
        assertTrue(joined.contains("CHECK (rolled_back IN (1, 2, 3))"));
        assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS co_blockstate_map"));
        assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS co_item_meta_map"));
        assertTrue(joined.contains("CREATE TABLE IF NOT EXISTS co_skull_profile_map"));

        // Hi-Lo sequences INCREMENT BY 1000
        assertTrue(joined.contains("CREATE SEQUENCE IF NOT EXISTS co_block_rowid_seq AS BIGINT INCREMENT BY 1000"));

        // Auto pre-created native partitions (12h large, 7d small + _default catch-all)
        List<String> partitions = PostgresSchema.buildNativePartitionStatements("co_", 1_700_000_000L, options);
        String partsJoined = String.join("\n", partitions);
        assertTrue(partsJoined.contains("PARTITION OF co_block FOR VALUES FROM"));
        assertTrue(partsJoined.contains("co_block_default PARTITION OF co_block DEFAULT"));
        assertTrue(partsJoined.contains("co_sign_default PARTITION OF co_sign DEFAULT"));
    }

    @Test
    void timescaleDbSchemaGeneratesHypertablesCompressionAndHypercoreUserIndex() {
        PostgresSchema.SchemaOptions options = PostgresSchema.SchemaOptions.defaults(true);
        List<String> core = PostgresSchema.buildCoreDdlStatements("co_", DatabaseType.POSTGRESQL_TIMESCALEDB, options);
        // TimescaleDB creates hypertables on unpartitioned parent tables (no native PARTITION BY RANGE)
        assertFalse(String.join("\n", core).contains("PARTITION BY RANGE"));

        List<String> hypertables = PostgresSchema.buildTimescaleHypertableStatements("co_", options);
        String htJoined = String.join("\n", hypertables);
        assertTrue(htJoined.contains("create_hypertable('co_block', by_range('time', 43200), if_not_exists => TRUE)"));
        assertTrue(htJoined.contains("create_hypertable('co_sign', by_range('time', 604800), if_not_exists => TRUE)"));
        assertTrue(htJoined.contains("timescaledb.compress_segmentby = 'wid, grid_x, grid_z'"));
        assertTrue(htJoined.contains("timescaledb.compress_orderby = 'time DESC, rowid DESC, x, z'"));

        List<String> colIdx = PostgresSchema.buildHypercoreSecondaryIndexStatements("co_");
        assertEquals(9, colIdx.size());
        String colIdxJoined = String.join("\n", colIdx);
        assertTrue(colIdxJoined.contains("ALTER TABLE co_block SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), bloom(action), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_container SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_item SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_entity_container SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), bloom(entity_spawn_rowid), minmax(entity_spawn_rowid), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_entity_interaction SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(entity_spawn_rowid), minmax(entity_spawn_rowid), minmax(x), minmax(z), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_sign SET (timescaledb.sparse_index = 'bloom(\"user\"), minmax(x), minmax(z), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_chat SET (timescaledb.sparse_index = 'bloom(\"user\"), minmax(x), minmax(z), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_command SET (timescaledb.sparse_index = 'bloom(\"user\"), minmax(x), minmax(z), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_session SET (timescaledb.sparse_index = 'bloom(\"user\"), minmax(x), minmax(z), minmax(y)')"));

        List<String> chunkSkip = PostgresSchema.buildTimescaleChunkSkippingStatements("co_");
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_block', 'wid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_block', 'user', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_block', 'type', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_block', 'rowid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_container', 'rowid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_item', 'rowid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_entity_container', 'entity_spawn_rowid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_entity_container', 'rowid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_entity_interaction', 'wid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_entity_interaction', 'entity_spawn_rowid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_entity_interaction', 'rowid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_sign', 'wid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_sign', 'rowid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_chat', 'wid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_command', 'wid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_session', 'wid', if_not_exists => TRUE)"));

        List<String> policies = PostgresSchema.buildTimescaleCompressionPolicyStatements("co_", options);
        assertTrue(String.join("\n", policies).contains("add_compression_policy('co_block', compress_after => BIGINT '43200', if_not_exists => TRUE)"));
    }

    @Test
    void readViewsUseZeroDefaultRollbackStateAndIncludeSignReadView() {
        List<String> views = PostgresSchema.metadataReadViews("hp_");
        String joined = String.join("\n", views);

        for (String table : List.of("block", "container", "item", "entity_container")) {
            String view = PostgresSchema.eventReadView("hp_", table);
            assertTrue(view.contains("COALESCE(rs.rolled_back,0::smallint) AS rolled_back"), view);
            assertFalse(view.contains("e.rolled_back"), "Event read view must never fall back to base e.rolled_back: " + view);
        }

        assertTrue(joined.contains("CREATE OR REPLACE VIEW hp_sign_read AS SELECT e.rowid,e.time,e.\"user\",e.wid,e.x,e.y,e.z,e.action,"), joined);
        assertTrue(joined.contains("e.line_1,e.line_2,e.line_3,e.line_4,e.line_5,e.line_6,e.line_7,e.line_8,COALESCE(rs.rolled_back,0::smallint) AS rolled_back FROM hp_sign e LEFT JOIN hp_rollback_state rs ON rs.table_id=4 AND rs.event_rowid=e.rowid"), joined);

        TablePrefix prefix = TablePrefix.of("hp_");
        assertEquals("hp_sign_read", prefix.readTable("sign", DatabaseType.POSTGRESQL));
        assertEquals("hp_sign_read", prefix.readTable("sign", DatabaseType.POSTGRESQL_TIMESCALEDB));
        assertEquals("hp_sign", prefix.readTable("sign", DatabaseType.MYSQL));
    }

    @Test
    void optionalPgTrgmIndexesCreatedOnlyWhenExtensionInstalled() throws SQLException {
        Connection connWithTrgm = mock(Connection.class);
        Statement stmtWithTrgm = mock(Statement.class);
        ResultSet trgmPresent = mock(ResultSet.class);
        when(connWithTrgm.getAutoCommit()).thenReturn(true);
        when(connWithTrgm.createStatement()).thenReturn(stmtWithTrgm);
        when(stmtWithTrgm.executeQuery("SELECT 1 FROM pg_extension WHERE extname = 'pg_trgm' LIMIT 1")).thenReturn(trgmPresent);
        when(trgmPresent.next()).thenReturn(true);
        List<String> executedWithTrgm = new ArrayList<>();
        when(stmtWithTrgm.execute(anyString())).thenAnswer(inv -> {
            executedWithTrgm.add(inv.getArgument(0));
            return false;
        });

        PostgresSchema.initialize(connWithTrgm, "hp_", DatabaseType.POSTGRESQL, PostgresSchema.SchemaOptions.defaults(true));
        assertTrue(executedWithTrgm.contains("CREATE INDEX IF NOT EXISTS hp_chat_msg_trgm_idx ON hp_chat USING gin (LOWER(message) gin_trgm_ops)"));
        assertTrue(executedWithTrgm.contains("CREATE INDEX IF NOT EXISTS hp_command_msg_trgm_idx ON hp_command USING gin (LOWER(message) gin_trgm_ops)"));

        Connection connWithoutTrgm = mock(Connection.class);
        Statement stmtWithoutTrgm = mock(Statement.class);
        ResultSet trgmAbsent = mock(ResultSet.class);
        when(connWithoutTrgm.getAutoCommit()).thenReturn(true);
        when(connWithoutTrgm.createStatement()).thenReturn(stmtWithoutTrgm);
        when(stmtWithoutTrgm.executeQuery("SELECT 1 FROM pg_extension WHERE extname = 'pg_trgm' LIMIT 1")).thenReturn(trgmAbsent);
        when(trgmAbsent.next()).thenReturn(false);
        List<String> executedWithoutTrgm = new ArrayList<>();
        when(stmtWithoutTrgm.execute(anyString())).thenAnswer(inv -> {
            executedWithoutTrgm.add(inv.getArgument(0));
            return false;
        });

        PostgresSchema.initialize(connWithoutTrgm, "hp_", DatabaseType.POSTGRESQL, PostgresSchema.SchemaOptions.defaults(true));
        assertFalse(executedWithoutTrgm.stream().anyMatch(s -> s.contains("gin_trgm_ops")));
    }

    @Test
    void timescaleUnavailableGracefullyDegradesToNativePostgres17Partitioning() throws SQLException {
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        ResultSet emptyRs = mock(ResultSet.class);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.executeQuery(anyString())).thenReturn(emptyRs);
        when(emptyRs.next()).thenReturn(false);

        List<String> executed = new ArrayList<>();
        when(stmt.execute(anyString())).thenAnswer(inv -> {
            executed.add(inv.getArgument(0));
            return false;
        });

        PostgresSchema.InitializationResult result = PostgresSchema.initialize(
                conn, "co_", DatabaseType.POSTGRESQL_TIMESCALEDB, PostgresSchema.SchemaOptions.defaults(true));

        assertEquals(DatabaseType.POSTGRESQL_TIMESCALEDB, result.requestedMode());
        assertEquals(DatabaseType.POSTGRESQL, result.effectiveMode());
        assertFalse(result.timescaleExtensionAvailable());
        assertTrue(executed.stream().anyMatch(s -> s.contains("PARTITION BY RANGE (time)")));
        assertTrue(executed.stream().anyMatch(s -> s.contains("co_block_default PARTITION OF co_block DEFAULT")));
    }

    @Test
    void hypercoreSecondaryIndexFailureIsCaughtGracefullyOnOlderTimescale() throws SQLException {
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        ResultSet presentRs = mock(ResultSet.class);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.executeQuery("SELECT 1 FROM pg_extension WHERE extname = 'timescaledb' LIMIT 1")).thenReturn(presentRs);
        when(presentRs.next()).thenReturn(true);

        when(stmt.execute(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("timescaledb.sparse_index")) {
                throw new SQLException("unrecognized parameter \"timescaledb.sparse_index\"");
            }
            return false;
        });

        PostgresSchema.InitializationResult result = PostgresSchema.initialize(
                conn, "co_", DatabaseType.POSTGRESQL_TIMESCALEDB, PostgresSchema.SchemaOptions.defaults(true));

        assertEquals(DatabaseType.POSTGRESQL_TIMESCALEDB, result.effectiveMode());
        assertTrue(result.timescaleExtensionAvailable());
        assertFalse(result.hypercoreSecondaryIndexSupported());
    }

    @Test
    void legacySmallIntYAutoUpgradeDropsAndRecreatesViewsAndSkipsCompressedHypertables() throws SQLException {
        try {
            // 1. Native PG17 / uncompressed DB: upgrades block (with view), sign (with view), and session (no view)
            Connection pgConn = mock(Connection.class);
            Statement pgStmt = mock(Statement.class);
            ResultSet legacyPgRs = mock(ResultSet.class);
            when(pgConn.getAutoCommit()).thenReturn(true);
            when(pgConn.createStatement()).thenReturn(pgStmt);
            when(pgStmt.executeQuery(anyString())).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                if (sql.contains("t.typname = 'int2'")) {
                    return legacyPgRs;
                }
                return null;
            });
            when(legacyPgRs.next()).thenReturn(true, true, true, false);
            when(legacyPgRs.getString(1)).thenReturn("hp_block", "hp_sign", "hp_session");

            List<String> pgExecuted = new ArrayList<>();
            when(pgStmt.execute(anyString())).thenAnswer(inv -> {
                pgExecuted.add(inv.getArgument(0));
                return false;
            });

            PostgresSchema.initialize(pgConn, "hp_", DatabaseType.POSTGRESQL, PostgresSchema.SchemaOptions.defaults(true));

            assertTrue(pgExecuted.stream().anyMatch(s -> s.startsWith("DO $upgrade$ BEGIN DROP VIEW IF EXISTS hp_block_read; ALTER TABLE hp_block ALTER COLUMN y TYPE INTEGER; CREATE OR REPLACE VIEW hp_block_read")),
                    "Expected atomic view-drop + ALTER COLUMN y TYPE INTEGER + view recreate for hp_block: " + pgExecuted);
            assertTrue(pgExecuted.stream().anyMatch(s -> s.startsWith("DO $upgrade$ BEGIN DROP VIEW IF EXISTS hp_sign_read; ALTER TABLE hp_sign ALTER COLUMN y TYPE INTEGER; CREATE OR REPLACE VIEW hp_sign_read")),
                    "Expected atomic view-drop + ALTER COLUMN y TYPE INTEGER + view recreate for hp_sign: " + pgExecuted);
            assertTrue(pgExecuted.contains("ALTER TABLE hp_session ALTER COLUMN y TYPE INTEGER"),
                    "Expected direct ALTER COLUMN y TYPE INTEGER for viewless hp_session: " + pgExecuted);
            assertFalse(PostgresSchema.usesLegacySmallIntY("hp_", "block"));
            assertFalse(PostgresSchema.usesLegacySmallIntY("hp_", "sign"));
            assertFalse(PostgresSchema.usesLegacySmallIntY("hp_", "session"));

            // 2. TimescaleDB with compressed hp_block and uncompressed hp_session:
            //    skips hp_block (records legacy SMALLINT for clamping + 2-byte COPY), upgrades hp_session to INTEGER.
            Connection tsConn = mock(Connection.class);
            Statement tsStmt = mock(Statement.class);
            ResultSet extRs = mock(ResultSet.class);
            ResultSet compressedRs = mock(ResultSet.class);
            ResultSet legacyTsRs = mock(ResultSet.class);
            when(tsConn.getAutoCommit()).thenReturn(true);
            when(tsConn.createStatement()).thenReturn(tsStmt);
            when(tsStmt.executeQuery(anyString())).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                if (sql.contains("FROM pg_extension WHERE extname = 'timescaledb'")) {
                    return extRs;
                }
                if (sql.startsWith("SELECT DISTINCT hypertable_name FROM timescaledb_information.chunks")) {
                    return compressedRs;
                }
                if (sql.contains("t.typname = 'int2'")) {
                    return legacyTsRs;
                }
                return null;
            });
            when(extRs.next()).thenReturn(true);
            when(compressedRs.next()).thenReturn(true, false);
            when(compressedRs.getString(1)).thenReturn("hp_block");
            when(legacyTsRs.next()).thenReturn(true, true, false);
            when(legacyTsRs.getString(1)).thenReturn("hp_block", "hp_session");

            List<String> tsExecuted = new ArrayList<>();
            when(tsStmt.execute(anyString())).thenAnswer(inv -> {
                tsExecuted.add(inv.getArgument(0));
                return false;
            });

            PostgresSchema.initialize(tsConn, "hp_", DatabaseType.POSTGRESQL_TIMESCALEDB, PostgresSchema.SchemaOptions.defaults(true));

            assertFalse(tsExecuted.stream().anyMatch(s -> s.contains("ALTER TABLE hp_block ALTER COLUMN y TYPE INTEGER")),
                    "Compressed hypertable hp_block must skip online ALTER COLUMN y TYPE INTEGER");
            assertTrue(tsExecuted.contains("ALTER TABLE hp_session ALTER COLUMN y TYPE INTEGER"),
                    "Uncompressed hp_session must still upgrade online to y INTEGER");
            assertTrue(PostgresSchema.usesLegacySmallIntY("hp_", "block"));
            assertFalse(PostgresSchema.usesLegacySmallIntY("hp_", "session"));
            assertEquals(Short.MAX_VALUE, PostgresSchema.adaptYCoordinate("hp_", "block", 188_946));
            assertEquals(Short.MIN_VALUE, PostgresSchema.adaptYCoordinate("hp_", "block", -50_000));
            assertEquals(188_946, PostgresSchema.adaptYCoordinate("hp_", "session", 188_946));
            assertEquals(-50_000, PostgresSchema.adaptYCoordinate("hp_", "session", -50_000));
        }
        finally {
            PostgresSchema.clearLegacySmallIntYCacheForTesting();
        }
    }

    @Test
    void dialectHelpersSupportAllThreeBackends() {
        assertEquals("x = ANY(?::int[])", DatabaseSqlDialect.intListPredicate("x", 5, DatabaseType.POSTGRESQL));
        assertEquals("x = ANY(?::int[])", DatabaseSqlDialect.intListPredicate("x", 5, DatabaseType.POSTGRESQL_TIMESCALEDB));
        assertEquals("x IN (?,?,?)", DatabaseSqlDialect.intListPredicate("x", 3, DatabaseType.MYSQL));
        assertEquals("(wid, x, z, y, time DESC)", DatabaseSqlDialect.spatialIndexColumns(DatabaseType.POSTGRESQL));
        assertEquals("(wid, x, z, y, time)", DatabaseSqlDialect.spatialIndexColumns(DatabaseType.MYSQL));
        assertTrue(DatabaseSqlDialect.usesAppendOnlyRollbackState(DatabaseType.POSTGRESQL));
        assertTrue(DatabaseSqlDialect.usesAppendOnlyRollbackState(DatabaseType.POSTGRESQL_TIMESCALEDB));
        assertFalse(DatabaseSqlDialect.usesAppendOnlyRollbackState(DatabaseType.MYSQL));
    }

    @Test
    void dualHikariPoolsConfigureLongLifetimeNoTestQueryAndReadOnlyTimeouts() {
        HikariConfig mysqlWrite = ConfigHandler.createMysqlHikariConfig();
        assertEquals(ConfigHandler.HIKARI_MAX_LIFETIME_MS, mysqlWrite.getMaxLifetime());
        assertTrue(mysqlWrite.getMaxLifetime() >= 900_000L && mysqlWrite.getMaxLifetime() <= 1_500_000L);
        assertNull(mysqlWrite.getConnectionTestQuery());
        assertFalse(mysqlWrite.isReadOnly());

        HikariConfig mysqlRead = ConfigHandler.createMysqlReadOnlyHikariConfig();
        assertTrue(mysqlRead.isReadOnly());
        assertNull(mysqlRead.getConnectionTestQuery());

        HikariConfig pgWrite = ConfigHandler.createPostgresHikariConfig();
        assertEquals(ConfigHandler.HIKARI_MAX_LIFETIME_MS, pgWrite.getMaxLifetime());
        assertNull(pgWrite.getConnectionTestQuery());
        assertFalse(pgWrite.isReadOnly());

        HikariConfig pgRead = ConfigHandler.createPostgresReadOnlyHikariConfig();
        assertTrue(pgRead.isReadOnly());
        assertNull(pgRead.getConnectionTestQuery());
        String options = pgRead.getDataSourceProperties().getProperty("options");
        assertTrue(options.contains("statement_timeout=15000"));
        assertTrue(options.contains("lock_timeout=5000"));
        assertTrue(options.contains("idle_in_transaction_session_timeout=30000"));
    }
}
