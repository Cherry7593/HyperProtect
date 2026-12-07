package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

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
        assertTrue(htJoined.contains("create_hypertable('co_block', by_range('time', 86400), if_not_exists => TRUE)"));
        assertTrue(htJoined.contains("create_hypertable('co_sign', by_range('time', 604800), if_not_exists => TRUE)"));
        assertTrue(htJoined.contains("timescaledb.compress_segmentby = 'wid, grid_x, grid_z'"));
        assertTrue(htJoined.contains("timescaledb.compress_orderby = 'time DESC, rowid DESC, x, z'"));
        assertFalse(htJoined.toLowerCase().contains("set access method hypercore"),
                "Must never emit deprecated/removed SET ACCESS METHOD hypercore");

        List<String> colIdx = PostgresSchema.buildHypercoreSecondaryIndexStatements("co_");
        assertEquals(9, colIdx.size());
        String colIdxJoined = String.join("\n", colIdx);
        assertTrue(colIdxJoined.contains("ALTER TABLE co_block SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), bloom(action), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_container SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), bloom(action), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_item SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), bloom(action), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_entity_container SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), bloom(action), bloom(entity_spawn_rowid), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_entity_interaction SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(action), bloom(entity_spawn_rowid), minmax(x), minmax(z), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_sign SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(action), minmax(x), minmax(z), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_chat SET (timescaledb.sparse_index = 'bloom(\"user\"), minmax(x), minmax(z), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_command SET (timescaledb.sparse_index = 'bloom(\"user\"), minmax(x), minmax(z), minmax(y)')"));
        assertTrue(colIdxJoined.contains("ALTER TABLE co_session SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(action), minmax(x), minmax(z), minmax(y)')"));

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
        assertTrue(executedWithTrgm.contains("CREATE INDEX IF NOT EXISTS hp_chat_msg_trgm_idx ON hp_chat USING gin (message gin_trgm_ops)"));
        assertTrue(executedWithTrgm.contains("CREATE INDEX IF NOT EXISTS hp_command_msg_trgm_idx ON hp_command USING gin (message gin_trgm_ops)"));
        assertFalse(executedWithTrgm.stream().anyMatch(s -> s.contains("LOWER(message) gin_trgm_ops")));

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
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.executeQuery("SELECT extversion FROM pg_extension WHERE extname = 'timescaledb' LIMIT 1")).thenReturn(presentRs);
        when(presentRs.next()).thenReturn(true);
        when(presentRs.getString(1)).thenReturn("2.22.0");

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
            when(extRs.getString(1)).thenReturn("2.22.0");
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
        assertTrue(options.contains("statement_timeout=" + ConfigHandler.READ_STATEMENT_TIMEOUT_MS));
        assertTrue(options.contains("lock_timeout=5000"));
        assertTrue(options.contains("idle_in_transaction_session_timeout=30000"));
    }

    @Test
    void timescaleVersionSemVerParsingAndFeatureGatingWorkAcross217To226() {
        assertEquals(new PostgresSchema.TimescaleVersion(2, 17, 1), PostgresSchema.TimescaleVersion.parse("2.17.1"));
        assertEquals(new PostgresSchema.TimescaleVersion(2, 22, 0), PostgresSchema.TimescaleVersion.parse("2.22.0"));
        assertEquals(new PostgresSchema.TimescaleVersion(2, 26, 1), PostgresSchema.TimescaleVersion.parse("2.26.1-dev"));
        assertEquals(new PostgresSchema.TimescaleVersion(2, 18, 0), PostgresSchema.TimescaleVersion.parse("2.18"));
        assertNull(PostgresSchema.TimescaleVersion.parse(null));
        assertNull(PostgresSchema.TimescaleVersion.parse(" "));
        assertNull(PostgresSchema.TimescaleVersion.parse("invalid"));

        var v2170 = new PostgresSchema.TimescaleVersion(2, 17, 0);
        var v2171 = new PostgresSchema.TimescaleVersion(2, 17, 1);
        var v2180 = new PostgresSchema.TimescaleVersion(2, 18, 0);
        var v2220 = new PostgresSchema.TimescaleVersion(2, 22, 0);
        var v2260 = new PostgresSchema.TimescaleVersion(2, 26, 0);

        // enable_chunk_skipping gated on >= 2.17.1
        assertTrue(PostgresSchema.buildTimescaleChunkSkippingStatements("hp_", v2170).isEmpty());
        assertFalse(PostgresSchema.buildTimescaleChunkSkippingStatements("hp_", v2171).isEmpty());
        assertFalse(PostgresSchema.buildTimescaleChunkSkippingStatements("hp_", v2260).isEmpty());

        // timescaledb.sparse_index gated on >= 2.22.0
        assertTrue(PostgresSchema.buildHypercoreSecondaryIndexStatements("hp_", v2171).isEmpty());
        assertTrue(PostgresSchema.buildHypercoreSecondaryIndexStatements("hp_", v2180).isEmpty());

        List<String> sparse222 = PostgresSchema.buildHypercoreSecondaryIndexStatements("hp_", v2220);
        assertEquals(9, sparse222.size());
        String joined222 = String.join("\n", sparse222);
        assertTrue(joined222.contains("hp_container SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), bloom(action), minmax(y)')"));
        assertFalse(joined222.contains("bloom(\"user\", type)"), "2.22 must not emit 2.26 composite bloom");
        assertFalse(joined222.contains("bloom(\"user\", action)"), "2.22 must not emit 2.26 composite bloom");

        // Composite multi-column bloom(col1, col2) gated on >= 2.26.0
        List<String> sparse226 = PostgresSchema.buildHypercoreSecondaryIndexStatements("hp_", v2260);
        assertEquals(9, sparse226.size());
        String joined226 = String.join("\n", sparse226);
        assertTrue(joined226.contains("hp_block SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), bloom(action), bloom(\"user\", type), bloom(\"user\", action), minmax(y)')"));
        assertTrue(joined226.contains("hp_container SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), bloom(action), bloom(\"user\", type), bloom(\"user\", action), minmax(y)')"));
        assertTrue(joined226.contains("hp_item SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), bloom(action), bloom(\"user\", type), bloom(\"user\", action), minmax(y)')"));
        assertTrue(joined226.contains("hp_entity_container SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), bloom(action), bloom(\"user\", type), bloom(\"user\", action), bloom(entity_spawn_rowid), minmax(y)')"));
        assertTrue(joined226.contains("hp_entity_interaction SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(action), bloom(\"user\", action), bloom(entity_spawn_rowid), minmax(x), minmax(z), minmax(y)')"));
        assertTrue(joined226.contains("hp_sign SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(action), bloom(\"user\", action), minmax(x), minmax(z), minmax(y)')"));
        assertTrue(joined226.contains("hp_session SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(action), bloom(\"user\", action), minmax(x), minmax(z), minmax(y)')"));
        assertTrue(joined226.contains("hp_chat SET (timescaledb.sparse_index = 'bloom(\"user\"), minmax(x), minmax(z), minmax(y)')"));
        assertTrue(joined226.contains("hp_command SET (timescaledb.sparse_index = 'bloom(\"user\"), minmax(x), minmax(z), minmax(y)')"));
    }

    @Test
    void applyTimescaleChunkSkippingContinuesPastPerStatementFailures() throws SQLException {
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        when(conn.getAutoCommit()).thenReturn(true);

        List<String> expected = PostgresSchema.buildTimescaleChunkSkippingStatements("hp_", PostgresSchema.CHUNK_SKIPPING_MIN_VERSION);
        List<String> attempted = new ArrayList<>();
        AtomicInteger callCount = new AtomicInteger();
        when(stmt.execute(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            attempted.add(sql);
            int n = callCount.incrementAndGet();
            // Fail on the first enable_chunk_skipping statement and the 5th statement
            if (n == 2 || n == 6) {
                throw new SQLException("simulated per-column chunk skipping failure");
            }
            return false;
        });

        int applied = PostgresSchema.applyTimescaleChunkSkipping(conn, stmt, "hp_", new PostgresSchema.TimescaleVersion(2, 22, 0));
        assertEquals(expected.size() + 1, attempted.size(),
                "Must attempt SET GUC plus ALL chunk-skipping statements without early return");
        assertEquals(expected.size() - 2, applied);

        // Older TimescaleDB 2.17.0 skips cleanly without executing any statement
        List<String> olderAttempted = new ArrayList<>();
        Statement olderStmt = mock(Statement.class);
        when(olderStmt.execute(anyString())).thenAnswer(inv -> {
            olderAttempted.add(inv.getArgument(0));
            return false;
        });
        assertEquals(0, PostgresSchema.applyTimescaleChunkSkipping(conn, olderStmt, "hp_", new PostgresSchema.TimescaleVersion(2, 17, 0)));
        assertTrue(olderAttempted.isEmpty());
    }

    @Test
    void freshInstallTupleAlignmentPlacesFixedSmallIntColumnsBeforeVariableLengthByteaAndText() {
        List<String> core = PostgresSchema.buildCoreDdlStatements("hp_", DatabaseType.POSTGRESQL, PostgresSchema.SchemaOptions.defaults(false));
        for (String ddl : core) {
            if (ddl.startsWith("CREATE TABLE IF NOT EXISTS hp_block ")) {
                assertTrue(ddl.indexOf("action SMALLINT") < ddl.indexOf("meta BYTEA"), ddl);
                assertTrue(ddl.indexOf("rolled_back SMALLINT") < ddl.indexOf("meta BYTEA"), ddl);
                assertTrue(ddl.indexOf("rolled_back SMALLINT") < ddl.indexOf("blockdata BYTEA"), ddl);
                assertTrue(ddl.contains("state_id INTEGER NOT NULL DEFAULT 0"), ddl);
            }
            else if (ddl.startsWith("CREATE TABLE IF NOT EXISTS hp_container ")
                    || ddl.startsWith("CREATE TABLE IF NOT EXISTS hp_entity_container ")
                    || ddl.startsWith("CREATE TABLE IF NOT EXISTS hp_entity_interaction ")) {
                assertTrue(ddl.indexOf("action SMALLINT") < ddl.indexOf("metadata BYTEA"), ddl);
                assertTrue(ddl.indexOf("rolled_back SMALLINT") < ddl.indexOf("metadata BYTEA"), ddl);
            }
            else if (ddl.startsWith("CREATE TABLE IF NOT EXISTS hp_item ")) {
                assertTrue(ddl.indexOf("amount INTEGER") < ddl.indexOf("data BYTEA"), ddl);
                assertTrue(ddl.indexOf("action SMALLINT") < ddl.indexOf("data BYTEA"), ddl);
                assertTrue(ddl.indexOf("rolled_back SMALLINT") < ddl.indexOf("data BYTEA"), ddl);
            }
            else if (ddl.startsWith("CREATE TABLE IF NOT EXISTS hp_sign ")) {
                assertTrue(ddl.indexOf("rolled_back SMALLINT") < ddl.indexOf("line_1 TEXT"), ddl);
            }
            else if (ddl.startsWith("CREATE TABLE IF NOT EXISTS hp_entity_spawn ")) {
                assertTrue(ddl.indexOf("removed SMALLINT") < ddl.indexOf("data BYTEA"), ddl);
            }
        }
    }

    @Test
    void autoUpgradeMigrationsRunIdempotentlyAndHandleCompressedHypertablesSafely() throws SQLException {
        // 1. Existing PG17 DB with legacy non-covering _grid_idx and legacy LOWER(message) trgm indexes
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        ResultSet trgmRs = mock(ResultSet.class);
        ResultSet emptyMigrationsRs = mock(ResultSet.class);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.createStatement()).thenReturn(stmt);
        when(emptyMigrationsRs.next()).thenReturn(false);
        when(trgmRs.next()).thenReturn(true);

        when(stmt.executeQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.equals("SELECT 1 FROM pg_extension WHERE extname = 'pg_trgm' LIMIT 1")) {
                return trgmRs;
            }
            if (sql.equals("SELECT name FROM hp_schema_migrations")) {
                return emptyMigrationsRs;
            }
            if (sql.contains("pg_get_indexdef") && sql.contains("_grid_idx")) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.next()).thenReturn(true);
                when(rs.getString(1)).thenReturn("CREATE INDEX hp_block_grid_idx ON public.hp_block USING btree (wid, grid_x, grid_z, \"time\" DESC, rowid DESC)");
                return rs;
            }
            if (sql.contains("pg_get_indexdef") && sql.contains("_msg_trgm_idx")) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.next()).thenReturn(true);
                when(rs.getString(1)).thenReturn("CREATE INDEX hp_chat_msg_trgm_idx ON public.hp_chat USING gin (lower(message) gin_trgm_ops)");
                return rs;
            }
            return null;
        });

        List<String> executed = new ArrayList<>();
        when(stmt.execute(anyString())).thenAnswer(inv -> {
            executed.add(inv.getArgument(0));
            return false;
        });

        PostgresSchema.initialize(conn, "hp_", DatabaseType.POSTGRESQL, PostgresSchema.SchemaOptions.defaults(true));

        // Verify the 5 non-block _rowid_idx dropped, while block_rowid_idx is NOT dropped and IS restored
        assertFalse(PostgresSchema.ROWID_INDEX_DROP_TABLES.contains("block"));
        for (String table : PostgresSchema.ROWID_INDEX_DROP_TABLES) {
            assertTrue(executed.contains("DROP INDEX IF EXISTS hp_" + table + "_rowid_idx"), "Expected drop of " + table + "_rowid_idx");
        }
        assertFalse(executed.contains("DROP INDEX IF EXISTS hp_block_rowid_idx"));
        assertTrue(executed.contains("CREATE INDEX IF NOT EXISTS hp_block_rowid_idx ON hp_block (rowid)"));
        // Verify covering _grid_idx rebuilt atomically
        assertTrue(executed.stream().anyMatch(s -> s.contains("DROP INDEX IF EXISTS hp_block_grid_idx") && s.contains("INCLUDE (x, y, z)")));
        // Verify legacy LOWER(message) trgm index rebuilt to message gin_trgm_ops
        assertTrue(executed.stream().anyMatch(s -> s.contains("DROP INDEX IF EXISTS hp_chat_msg_trgm_idx") && s.contains("USING gin (message gin_trgm_ops)")));
        // Verify storage params & extended stats executed (and native PG17 skipped partitioned parent ALTER TABLE)
        assertFalse(executed.contains("ALTER TABLE hp_block SET (" + PostgresSchema.APPEND_ONLY_STORAGE_PARAMS + ")"),
                "Native PG17 must not ALTER TABLE partitioned parent with storage params");
        assertTrue(executed.contains("ALTER TABLE hp_rollback_state SET (fillfactor = 85, autovacuum_vacuum_scale_factor = 0.05, autovacuum_analyze_scale_factor = 0.02)"));
        assertTrue(executed.contains("CREATE STATISTICS IF NOT EXISTS hp_entity_spawn_spatial_stats (dependencies, ndistinct, mcv) ON current_wid, x, z, removed FROM hp_entity_spawn"));
        // Verify migrations recorded
        assertTrue(executed.stream().anyMatch(s -> s.contains(PostgresSchema.MIGRATION_DROP_ROWID_IDX)));
        assertTrue(executed.stream().anyMatch(s -> s.contains(PostgresSchema.MIGRATION_RESTORE_BLOCK_ROWID_IDX)));
        assertTrue(executed.stream().anyMatch(s -> s.contains(PostgresSchema.MIGRATION_SKULL_PROFILE_IDX)));
        assertTrue(executed.stream().anyMatch(s -> s.contains(PostgresSchema.MIGRATION_GRID_COVERING_IDX)));
        assertTrue(executed.stream().anyMatch(s -> s.contains(PostgresSchema.MIGRATION_TRGM_MESSAGE_IDX)));
        assertTrue(executed.stream().anyMatch(s -> s.contains(PostgresSchema.MIGRATION_STORAGE_PARAMS_AND_STATS)));

        // 2. Idempotency: when all migrations are already in schema_migrations, none re-execute
        Connection idempConn = mock(Connection.class);
        Statement idempStmt = mock(Statement.class);
        ResultSet appliedRs = mock(ResultSet.class);
        ResultSet tsExtRs = mock(ResultSet.class);
        when(idempConn.getAutoCommit()).thenReturn(true);
        when(idempConn.createStatement()).thenReturn(idempStmt);
        when(tsExtRs.next()).thenReturn(true);
        when(tsExtRs.getString(1)).thenReturn("2.26.0");
        when(appliedRs.next()).thenReturn(true, true, true, true, true, true, true, false);
        when(appliedRs.getString(1)).thenReturn(
                PostgresSchema.MIGRATION_BLOCK_CHUNK_24H,
                PostgresSchema.MIGRATION_DROP_ROWID_IDX,
                PostgresSchema.MIGRATION_RESTORE_BLOCK_ROWID_IDX,
                PostgresSchema.MIGRATION_SKULL_PROFILE_IDX,
                PostgresSchema.MIGRATION_GRID_COVERING_IDX,
                PostgresSchema.MIGRATION_TRGM_MESSAGE_IDX,
                PostgresSchema.MIGRATION_STORAGE_PARAMS_AND_STATS);
        when(idempStmt.executeQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("FROM pg_extension WHERE extname = 'timescaledb'")) {
                return tsExtRs;
            }
            if (sql.equals("SELECT name FROM hp_schema_migrations")) {
                return appliedRs;
            }
            return null;
        });
        List<String> idempExecuted = new ArrayList<>();
        when(idempStmt.execute(anyString())).thenAnswer(inv -> {
            idempExecuted.add(inv.getArgument(0));
            return false;
        });

        PostgresSchema.initialize(idempConn, "hp_", DatabaseType.POSTGRESQL_TIMESCALEDB, PostgresSchema.SchemaOptions.defaults(true));
        assertFalse(idempExecuted.stream().anyMatch(s -> s.startsWith("DROP INDEX IF EXISTS")));
        assertFalse(idempExecuted.stream().anyMatch(s -> s.contains("set_chunk_time_interval")));
        assertFalse(idempExecuted.stream().anyMatch(s -> s.contains("CREATE STATISTICS")));
        assertFalse(idempExecuted.stream().anyMatch(s -> s.contains("pg_opt_v1_")));

        // 3. Compressed legacy TimescaleDB hypertable rejecting grid index rebuild:
        //    must NOT crash startup and must NOT record pg_opt_v1_grid_covering_idx as complete
        Connection legacyTsConn = mock(Connection.class);
        Statement legacyTsStmt = mock(Statement.class);
        ResultSet legacyExtRs = mock(ResultSet.class);
        ResultSet compressedRs = mock(ResultSet.class);
        Savepoint sp = mock(Savepoint.class);
        when(legacyTsConn.getAutoCommit()).thenReturn(false);
        when(legacyTsConn.setSavepoint()).thenReturn(sp);
        when(legacyTsConn.createStatement()).thenReturn(legacyTsStmt);
        when(legacyExtRs.next()).thenReturn(true);
        when(legacyExtRs.getString(1)).thenReturn("2.17.1");
        when(compressedRs.next()).thenReturn(true, false);
        when(compressedRs.getString(1)).thenReturn("hp_block");

        when(legacyTsStmt.executeQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("FROM pg_extension WHERE extname = 'timescaledb'")) {
                return legacyExtRs;
            }
            if (sql.startsWith("SELECT DISTINCT hypertable_name FROM timescaledb_information.chunks")) {
                return compressedRs;
            }
            if (sql.contains("pg_get_indexdef") && sql.contains("hp_block_grid_idx")) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.next()).thenReturn(true);
                when(rs.getString(1)).thenReturn("CREATE INDEX hp_block_grid_idx ON public.hp_block USING btree (wid, grid_x, grid_z, \"time\" DESC, rowid DESC)");
                return rs;
            }
            return null;
        });

        List<String> legacyTsExecuted = new ArrayList<>();
        when(legacyTsStmt.execute(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            legacyTsExecuted.add(sql);
            if (sql.contains("DROP INDEX IF EXISTS hp_block_grid_idx")) {
                throw new SQLException("cannot create index on compressed hypertable chunk");
            }
            return false;
        });

        PostgresSchema.InitializationResult tsRes = PostgresSchema.initialize(
                legacyTsConn, "hp_", DatabaseType.POSTGRESQL_TIMESCALEDB, PostgresSchema.SchemaOptions.defaults(true));
        assertEquals(DatabaseType.POSTGRESQL_TIMESCALEDB, tsRes.effectiveMode());
        assertTrue(legacyTsExecuted.contains("SELECT set_chunk_time_interval('hp_block', 86400)"));
        assertTrue(legacyTsExecuted.stream().anyMatch(s -> s.contains(PostgresSchema.MIGRATION_BLOCK_CHUNK_24H)));
        assertFalse(legacyTsExecuted.stream().anyMatch(s -> s.contains(PostgresSchema.MIGRATION_GRID_COVERING_IDX)),
                "Failed compressed-chunk index rebuild must NOT be recorded as completed migration");
        verify(legacyTsConn, org.mockito.Mockito.atLeastOnce()).rollback(sp);
    }

    @Test
    void storageParamsMigrationDoesNotRecordCompletionOnChildPartitionQueryOrTimescaleEventFailure() throws SQLException {
        // Case A: PG17 child partition ALTER TABLE fails -> migration MUST stay unrecorded for retry
        Connection childFailConn = mock(Connection.class);
        Statement childFailStmt = mock(Statement.class);
        when(childFailConn.getAutoCommit()).thenReturn(true);
        when(childFailConn.createStatement()).thenReturn(childFailStmt);
        when(childFailStmt.executeQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("FROM pg_inherits")) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.next()).thenReturn(true, true, false);
                when(rs.getString(1)).thenReturn("hp_block_p20260101", "hp_block_p20260102");
                return rs;
            }
            return null;
        });
        List<String> childFailExecuted = new ArrayList<>();
        when(childFailStmt.execute(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            childFailExecuted.add(sql);
            if (sql.startsWith("ALTER TABLE hp_block_p20260102 SET (")) {
                throw new SQLException("lock timeout on child partition");
            }
            return false;
        });
        PostgresSchema.initialize(childFailConn, "hp_", DatabaseType.POSTGRESQL, PostgresSchema.SchemaOptions.defaults(true));
        assertTrue(childFailExecuted.contains("ALTER TABLE hp_block_p20260101 SET (" + PostgresSchema.APPEND_ONLY_STORAGE_PARAMS + ")"));
        assertTrue(childFailExecuted.contains("ALTER TABLE hp_block_p20260102 SET (" + PostgresSchema.APPEND_ONLY_STORAGE_PARAMS + ")"));
        assertFalse(childFailExecuted.contains("ALTER TABLE hp_block SET (" + PostgresSchema.APPEND_ONLY_STORAGE_PARAMS + ")"),
                "Native PG17 must skip parent ALTER TABLE SET storage params");
        assertFalse(childFailExecuted.stream().anyMatch(s -> s.contains(PostgresSchema.MIGRATION_STORAGE_PARAMS_AND_STATS)),
                "Failed child partition ALTER TABLE must NOT record pg_opt_v1_storage_params_and_stats");

        // Case B: PG17 findExistingNativeChildPartitions throws SQLException -> migration MUST stay unrecorded
        Connection listFailConn = mock(Connection.class);
        Statement listFailStmt = mock(Statement.class);
        when(listFailConn.getAutoCommit()).thenReturn(true);
        when(listFailConn.createStatement()).thenReturn(listFailStmt);
        when(listFailStmt.executeQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("FROM pg_inherits")) {
                throw new SQLException("permission denied for pg_inherits");
            }
            return null;
        });
        List<String> listFailExecuted = new ArrayList<>();
        when(listFailStmt.execute(anyString())).thenAnswer(inv -> {
            listFailExecuted.add(inv.getArgument(0));
            return false;
        });
        PostgresSchema.initialize(listFailConn, "hp_", DatabaseType.POSTGRESQL, PostgresSchema.SchemaOptions.defaults(true));
        assertFalse(listFailExecuted.stream().anyMatch(s -> s.contains(PostgresSchema.MIGRATION_STORAGE_PARAMS_AND_STATS)),
                "SQLException in findExistingNativeChildPartitions must NOT record pg_opt_v1_storage_params_and_stats");

        // Case C: TimescaleDB event-table ALTER TABLE fails -> migration MUST stay unrecorded
        Connection tsEventFailConn = mock(Connection.class);
        Statement tsEventFailStmt = mock(Statement.class);
        ResultSet tsExtRs = mock(ResultSet.class);
        when(tsEventFailConn.getAutoCommit()).thenReturn(true);
        when(tsEventFailConn.createStatement()).thenReturn(tsEventFailStmt);
        when(tsExtRs.next()).thenReturn(true);
        when(tsExtRs.getString(1)).thenReturn("2.26.0");
        when(tsEventFailStmt.executeQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("FROM pg_extension WHERE extname = 'timescaledb'")) {
                return tsExtRs;
            }
            return null;
        });
        List<String> tsEventFailExecuted = new ArrayList<>();
        when(tsEventFailStmt.execute(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            tsEventFailExecuted.add(sql);
            if (sql.equals("ALTER TABLE hp_block SET (" + PostgresSchema.APPEND_ONLY_STORAGE_PARAMS + ")")) {
                throw new SQLException("temporary lock contention on hp_block");
            }
            return false;
        });
        PostgresSchema.initialize(tsEventFailConn, "hp_", DatabaseType.POSTGRESQL_TIMESCALEDB, PostgresSchema.SchemaOptions.defaults(true));
        assertTrue(tsEventFailExecuted.contains("ALTER TABLE hp_block SET (" + PostgresSchema.APPEND_ONLY_STORAGE_PARAMS + ")"));
        assertFalse(tsEventFailExecuted.stream().anyMatch(s -> s.contains(PostgresSchema.MIGRATION_STORAGE_PARAMS_AND_STATS)),
                "Failed TimescaleDB event-table ALTER TABLE must NOT record pg_opt_v1_storage_params_and_stats");
    }

    @Test
    void indexInspectionSqlExceptionPreventsFalseCompletionOfGridAndTrgmMigrations() throws SQLException {
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        ResultSet trgmRs = mock(ResultSet.class);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.createStatement()).thenReturn(stmt);
        when(trgmRs.next()).thenReturn(true);
        when(stmt.executeQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.equals("SELECT 1 FROM pg_extension WHERE extname = 'pg_trgm' LIMIT 1")) {
                return trgmRs;
            }
            if (sql.contains("pg_get_indexdef")) {
                throw new SQLException("transient catalog query failure");
            }
            return null;
        });
        List<String> executed = new ArrayList<>();
        when(stmt.execute(anyString())).thenAnswer(inv -> {
            executed.add(inv.getArgument(0));
            return false;
        });

        PostgresSchema.initialize(conn, "hp_", DatabaseType.POSTGRESQL, PostgresSchema.SchemaOptions.defaults(true));
        assertFalse(executed.stream().anyMatch(s -> s.contains(PostgresSchema.MIGRATION_GRID_COVERING_IDX)),
                "SQLException in queryIndexDefinition must NOT record pg_opt_v1_grid_covering_idx");
        assertFalse(executed.stream().anyMatch(s -> s.contains(PostgresSchema.MIGRATION_TRGM_MESSAGE_IDX)),
                "SQLException in queryIndexDefinition must NOT record pg_opt_v1_trgm_message_idx");
    }

    @Test
    void ensureNativePartitionsGuardsDefaultPartitionConflictAndLegacyOverlap() throws SQLException {
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        Savepoint sp = mock(Savepoint.class);
        when(conn.getAutoCommit()).thenReturn(false);
        when(conn.setSavepoint()).thenReturn(sp);
        when(conn.createStatement()).thenReturn(stmt);

        List<String> allPlanned = PostgresSchema.buildNativePartitionStatements(
                "hp_", 1_700_000_000L, PostgresSchema.SchemaOptions.defaults(true));
        AtomicInteger idx = new AtomicInteger();
        List<String> attempted = new ArrayList<>();
        when(stmt.execute(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            attempted.add(sql);
            int n = idx.incrementAndGet();
            if (n == 1) {
                throw new SQLException("updated partition constraint for default partition \"hp_block_default\" would be violated by some row", "23514");
            }
            if (n == 2) {
                throw new SQLException("partition \"hp_block_p_20231114_0000\" would overlap partition \"hp_block_p_20231114_1200\"", "42P17");
            }
            return false;
        });

        int succeeded = PostgresSchema.ensureNativePartitions(
                conn, "hp_", 1_700_000_000L, PostgresSchema.SchemaOptions.defaults(true));
        assertEquals(allPlanned.size(), attempted.size(),
                "Default-partition and overlap conflicts must not abort remaining partition creation");
        assertEquals(allPlanned.size() - 2, succeeded);
        assertTrue(allPlanned.get(0).contains("WITH (fillfactor = 100, autovacuum_vacuum_insert_scale_factor = 0.02, autovacuum_vacuum_insert_threshold = 10000)"));
        verify(conn, org.mockito.Mockito.times(2)).rollback(sp);
    }
}
