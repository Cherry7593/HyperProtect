package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.util.Properties;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import com.zaxxer.hikari.HikariConfig;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.DatabaseType;

class PostgresTuningAndSchemaTest {

    @Test
    void chunkIntervalsDifferentiateBlockMediumAndLowVolumeTables() {
        PostgresSchema.SchemaOptions defaults = PostgresSchema.SchemaOptions.defaults(true);

        assertEquals(86_400L, PostgresSchema.chunkIntervalSecondsForTable("block", defaults));
        assertEquals(259_200L, PostgresSchema.chunkIntervalSecondsForTable("container", defaults));
        assertEquals(259_200L, PostgresSchema.chunkIntervalSecondsForTable("item", defaults));
        assertEquals(604_800L, PostgresSchema.chunkIntervalSecondsForTable("entity_container", defaults));
        assertEquals(604_800L, PostgresSchema.chunkIntervalSecondsForTable("entity_interaction", defaults));
        assertEquals(604_800L, PostgresSchema.chunkIntervalSecondsForTable("sign", defaults));

        // Custom narrow smallChunkSeconds clamps medium tables cleanly
        PostgresSchema.SchemaOptions narrow = new PostgresSchema.SchemaOptions(43_200L, 86_400L, 43_200L, 7, true);
        assertEquals(43_200L, PostgresSchema.chunkIntervalSecondsForTable("block", narrow));
        assertEquals(86_400L, PostgresSchema.chunkIntervalSecondsForTable("container", narrow));
        assertEquals(86_400L, PostgresSchema.chunkIntervalSecondsForTable("item", narrow));

        List<String> hypertables = PostgresSchema.buildTimescaleHypertableStatements("hp_", defaults);
        String joined = String.join("\n", hypertables);
        assertTrue(joined.contains("create_hypertable('hp_block', by_range('time', 86400), if_not_exists => TRUE)"));
        assertTrue(joined.contains("create_hypertable('hp_container', by_range('time', 259200), if_not_exists => TRUE)"));
        assertTrue(joined.contains("create_hypertable('hp_item', by_range('time', 259200), if_not_exists => TRUE)"));
        assertTrue(joined.contains("create_hypertable('hp_entity_container', by_range('time', 604800), if_not_exists => TRUE)"));
        assertTrue(joined.contains("ALTER TABLE hp_entity_container SET (timescaledb.compress, timescaledb.compress_segmentby = 'wid, grid_x, grid_z'"));
    }

    @Test
    void standardIndexesAddHotChunkGridIndexesFullEntitySpawnSpatialAndSortFreeRollbackState() {
        List<String> indexes = PostgresSchema.buildStandardIndexStatements("hp_");
        String joined = String.join("\n", indexes);

        // Hot-chunk zero-sort covering grid spatial+time indexes on all 4 grid-segmented tables
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_block_grid_idx ON hp_block (wid, grid_x, grid_z, time DESC, rowid DESC) INCLUDE (x, y, z)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_container_grid_idx ON hp_container (wid, grid_x, grid_z, time DESC, rowid DESC) INCLUDE (x, y, z)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_item_grid_idx ON hp_item (wid, grid_x, grid_z, time DESC, rowid DESC) INCLUDE (x, y, z)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_entity_container_grid_idx ON hp_entity_container (wid, grid_x, grid_z, time DESC, rowid DESC) INCLUDE (x, y, z)"));

        // Redundant hp_block_time_idx and the 5 non-block _rowid_idx removed (block_rowid_idx retained for untimed entity_spawn lookups)
        assertFalse(joined.contains("hp_block_time_idx"));
        assertFalse(PostgresSchema.ROWID_INDEX_DROP_TABLES.contains("block"),
                "block must NOT be in ROWID_INDEX_DROP_TABLES");
        assertEquals(List.of("container", "entity_container", "item", "sign", "entity_interaction"),
                PostgresSchema.ROWID_INDEX_DROP_TABLES);
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_block_rowid_idx ON hp_block (rowid)"),
                "hp_block_rowid_idx must be present in standard DDL");
        for (String table : PostgresSchema.ROWID_INDEX_DROP_TABLES) {
            assertFalse(joined.contains("hp_" + table + "_rowid_idx"), "Obsolete _rowid_idx must be removed for " + table);
        }

        // Point inspector spatial, spawn, user, type, and session action indexes all include rowid DESC tie-breaker
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_block_spatial_idx ON hp_block (wid, x, z, y, time DESC, rowid DESC)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_block_user_idx ON hp_block (\"user\", time DESC, rowid DESC)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_block_type_idx ON hp_block (type, time DESC, rowid DESC)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_block_rare_action_idx ON hp_block (action, time DESC, rowid DESC) WHERE action IN (2, 3, 13)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_container_spatial_idx ON hp_container (wid, x, z, y, time DESC, rowid DESC)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_container_user_idx ON hp_container (\"user\", time DESC, rowid DESC)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_container_type_idx ON hp_container (type, time DESC, rowid DESC)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_entity_container_spawn_idx ON hp_entity_container (entity_spawn_rowid, time DESC, rowid DESC)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_entity_interaction_spawn_idx ON hp_entity_interaction (entity_spawn_rowid, time DESC, rowid DESC)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_item_type_idx ON hp_item (type, time DESC, rowid DESC)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_session_action_idx ON hp_session (action, time DESC, rowid DESC)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_sign_spatial_idx ON hp_sign (wid, x, z, y, time DESC, rowid DESC)"));

        // Chat & command prefix indexes (zero-extension LOWER(LEFT(message, 64)) text_pattern_ops)
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_chat_msg_prefix_idx ON hp_chat (LOWER(LEFT(message, 64)) text_pattern_ops, time DESC)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_command_msg_prefix_idx ON hp_command (LOWER(LEFT(message, 64)) text_pattern_ops, time DESC)"));

        // Optional pg_trgm GIN indexes target raw message (matching ILIKE directly)
        List<String> trgm = PostgresSchema.buildOptionalTrgmIndexStatements("hp_");
        assertTrue(trgm.contains("CREATE INDEX IF NOT EXISTS hp_chat_msg_trgm_idx ON hp_chat USING gin (message gin_trgm_ops)"));
        assertTrue(trgm.contains("CREATE INDEX IF NOT EXISTS hp_command_msg_trgm_idx ON hp_command USING gin (message gin_trgm_ops)"));

        // hp_entity_spawn has BOTH full spatial index, partial active index, and non-removed block_rowid index
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_entity_spawn_spatial_idx ON hp_entity_spawn (current_wid, x, z)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_entity_spawn_active_spatial_idx ON hp_entity_spawn (current_wid, x, z) WHERE removed = 0"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_entity_spawn_block_rowid_idx ON hp_entity_spawn (block_rowid) WHERE block_rowid IS NOT NULL"));

        // Skull purge time index, partial profile_id GC index, and username_log lookup indexes
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_skull_time_idx ON hp_skull (time DESC)"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_skull_profile_id_idx ON hp_skull (profile_id) WHERE profile_id IS NOT NULL"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_username_log_user_lower_idx ON hp_username_log (LOWER(\"user\"))"));
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_username_log_uuid_time_idx ON hp_username_log (uuid, time DESC, rowid DESC)"));

        // hp_rollback_state time index covers ORDER BY event_time DESC, event_rowid DESC
        assertTrue(joined.contains("CREATE INDEX IF NOT EXISTS hp_rollback_state_time_idx ON hp_rollback_state (table_id, event_time DESC, event_rowid DESC)"));

        // Storage params & extended statistics
        List<String> storageAndStats = PostgresSchema.buildStorageParamsAndStatsStatements("hp_");
        assertEquals(PostgresSchema.ALL_EVENT_TABLES.size() + 3, storageAndStats.size());
        for (String table : PostgresSchema.ALL_EVENT_TABLES) {
            assertTrue(storageAndStats.contains("ALTER TABLE hp_" + table
                    + " SET (fillfactor = 100, autovacuum_vacuum_insert_scale_factor = 0.02, autovacuum_vacuum_insert_threshold = 10000)"));
        }
        assertTrue(storageAndStats.contains("ALTER TABLE hp_rollback_state SET (fillfactor = 85, autovacuum_vacuum_scale_factor = 0.05, autovacuum_analyze_scale_factor = 0.02)"));
        assertTrue(storageAndStats.contains("ALTER TABLE hp_entity_spawn SET (fillfactor = 85, autovacuum_vacuum_scale_factor = 0.05, autovacuum_analyze_scale_factor = 0.02)"));
        assertTrue(storageAndStats.contains("CREATE STATISTICS IF NOT EXISTS hp_entity_spawn_spatial_stats (dependencies, ndistinct, mcv) ON current_wid, x, z, removed FROM hp_entity_spawn"));
    }

    @Test
    void hotWindowsAutoTiersWorkFor12GbAnd16GbBudgetsAndExtrapolatePartialCoverage() throws SQLException {
        long gib = 1024L * 1024L * 1024L;
        long mib = 1024L * 1024L;

        // 12 GB server -> shared_buffers = 3 GB -> budget = 1.5 GB
        assertEquals(7 * 86_400L, HotWindows.chooseLarge(3L * gib, 200L * mib));
        assertEquals(3 * 86_400L, HotWindows.chooseLarge(3L * gib, 450L * mib));
        assertEquals(86_400L, HotWindows.chooseLarge(3L * gib, 1_200L * mib));
        assertEquals(43_200L, HotWindows.chooseLarge(3L * gib, 2_000L * mib));
        assertEquals(43_200L, HotWindows.chooseLarge(0L, 200L * mib));

        // 16 GB ceiling -> shared_buffers = 4 GB -> budget = 2.0 GB
        assertEquals(7 * 86_400L, HotWindows.chooseLarge(4L * gib, 280L * mib));
        assertEquals(3 * 86_400L, HotWindows.chooseLarge(4L * gib, 650L * mib));
        assertEquals(86_400L, HotWindows.chooseLarge(4L * gib, 1_800L * mib));
        assertEquals(43_200L, HotWindows.chooseLarge(4L * gib, 2_500L * mib));

        // Verify resolve() SQL extrapolates partial uncompressed window coverage
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        when(conn.createStatement()).thenReturn(stmt);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(stmt.executeQuery(sqlCaptor.capture())).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getLong(1)).thenReturn(3L * gib);
        when(rs.getLong(2)).thenReturn(450L * mib);

        HotWindows resolved = HotWindows.resolve(conn, "hp_", 0);
        assertEquals(3 * 86_400L, resolved.large());
        assertEquals(PostgresSchema.DEFAULT_SMALL_CHUNK_SECONDS, resolved.small());
        String query = sqlCaptor.getValue();
        assertTrue(query.contains("covered_sec"));
        assertTrue(query.contains("greatest(3600, covered_sec)"));
    }

    @Test
    void lockCapacityDiagnosticWarnsOnLowMaxLocksAndRecommendsCorrectTier() {
        // Default PG 64 locks with 1,134 cloud chunks -> insufficient, recommends 4096
        PostgresMaintenance.LockCapacityDiagnostic cloudDefault =
                PostgresMaintenance.evaluateLockCapacity(64, 100, 1_134L);
        assertTrue(cloudDefault.insufficient());
        assertEquals(2_268, cloudDefault.requiredMinimum());
        assertEquals(4_096, cloudDefault.recommendedMaxLocks());
        assertTrue(cloudDefault.estimatedRecommendedShmemMiB() >= 140 && cloudDefault.estimatedRecommendedShmemMiB() <= 250);
        String warning = cloudDefault.toChineseWarning();
        assertTrue(warning.contains("max_locks_per_transaction = 64"));
        assertTrue(warning.contains("1134"));
        assertTrue(warning.contains("max_locks_per_transaction = 4096"));
        assertTrue(warning.contains("共享内存不足"));

        // Even with 0 chunks on fresh TimescaleDB, < 512 triggers warning
        PostgresMaintenance.LockCapacityDiagnostic freshLow =
                PostgresMaintenance.evaluateLockCapacity(64, 100, 0L);
        assertTrue(freshLow.insufficient());
        assertEquals(512, freshLow.requiredMinimum());
        assertEquals(4_096, freshLow.recommendedMaxLocks());

        // 4096 locks with 1,134 chunks is sufficient
        PostgresMaintenance.LockCapacityDiagnostic cloudFixed =
                PostgresMaintenance.evaluateLockCapacity(4_096, 100, 1_134L);
        assertFalse(cloudFixed.insufficient());

        // Unoptimized 1-year DB (2,920 chunks) requires >= 5,840 -> recommends 8,192
        PostgresMaintenance.LockCapacityDiagnostic hugeUnoptimized =
                PostgresMaintenance.evaluateLockCapacity(4_096, 120, 2_920L);
        assertTrue(hugeUnoptimized.insufficient());
        assertEquals(5_840, hugeUnoptimized.requiredMinimum());
        assertEquals(8_192, hugeUnoptimized.recommendedMaxLocks());
    }

    @Test
    void checkTimescaleLockCapacityLogsChineseWarningAndUsesSavepointInTransaction() throws SQLException {
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        ResultSet locksRs = mock(ResultSet.class);
        ResultSet connsRs = mock(ResultSet.class);
        Savepoint sp = mock(Savepoint.class);

        when(conn.getAutoCommit()).thenReturn(false);
        when(conn.setSavepoint()).thenReturn(sp);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.executeQuery("SHOW max_locks_per_transaction")).thenReturn(locksRs);
        when(locksRs.next()).thenReturn(true);
        when(locksRs.getString(1)).thenReturn("64");
        when(stmt.executeQuery("SHOW max_connections")).thenReturn(connsRs);
        when(connsRs.next()).thenReturn(true);
        when(connsRs.getString(1)).thenReturn("100");
        when(stmt.executeQuery("SELECT COUNT(*) FROM timescaledb_information.chunks WHERE hypertable_schema = current_schema()"))
                .thenThrow(new SQLException("permission denied for view chunks"));

        Logger testLogger = Logger.getLogger("HyperProtect.LockTest");
        testLogger.setUseParentHandlers(false);
        List<String> logged = new ArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                logged.add(record.getMessage());
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        testLogger.addHandler(capture);
        try {
            PostgresMaintenance.LockCapacityDiagnostic diag =
                    PostgresMaintenance.checkTimescaleLockCapacity(conn, testLogger);
            assertNotNull(diag);
            assertTrue(diag.insufficient());
            assertEquals(1, logged.size());
            assertTrue(logged.get(0).contains("max_locks_per_transaction = 64"));
            assertTrue(logged.get(0).contains("max_locks_per_transaction = 4096"));
            verify(conn).rollback(sp);
        }
        finally {
            testLogger.removeHandler(capture);
        }
    }

    @Test
    void tuningGeneratorIncludesMaxLocksPerTransactionForTimescaleAndNativePg() {
        var ts = PostgresTuningGenerator.compute(12L * PostgresTuningGenerator.GIB, 16, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertEquals(4_096, ts.recommendedMaxLocksPerTransaction());
        assertTrue(ts.toPostgresqlConfSnippet().contains("max_locks_per_transaction = 4096"));

        var pg = PostgresTuningGenerator.compute(12L * PostgresTuningGenerator.GIB, 16, DatabaseType.POSTGRESQL);
        assertEquals(512, pg.recommendedMaxLocksPerTransaction());
        assertTrue(pg.toPostgresqlConfSnippet().contains("max_locks_per_transaction = 512"));
    }

    @Test
    void postgresHikariPoolsConfigureKeepAliveStmtCacheAndWriteIdleTimeout() {
        int prevPool = ConfigHandler.maximumPoolSize;
        try {
            ConfigHandler.maximumPoolSize = 10;
            assertEquals(4, ConfigHandler.writePoolMaximumSize());
            assertEquals(6, ConfigHandler.readPoolMaximumSize());

            ConfigHandler.maximumPoolSize = 24;
            assertEquals(4, ConfigHandler.writePoolMaximumSize());
            assertEquals(20, ConfigHandler.readPoolMaximumSize());

            Properties base = ConfigHandler.postgresConnectionProperties();
            assertEquals("true", base.getProperty("tcpKeepAlive"));
            assertEquals("true", base.getProperty("reWriteBatchedInserts"));
            assertEquals("512", base.getProperty("preparedStatementCacheQueries"));
            assertEquals("16", base.getProperty("preparedStatementCacheSizeMiB"));
            assertEquals("10", base.getProperty("connectTimeout"));
            assertEquals("60", base.getProperty("socketTimeout"));

            HikariConfig writeCfg = ConfigHandler.createPostgresHikariConfig();
            assertEquals("true", writeCfg.getDataSourceProperties().getProperty("tcpKeepAlive"));
            assertEquals("512", writeCfg.getDataSourceProperties().getProperty("preparedStatementCacheQueries"));
            assertEquals("16", writeCfg.getDataSourceProperties().getProperty("preparedStatementCacheSizeMiB"));
            assertTrue(writeCfg.getDataSourceProperties().getProperty("options")
                    .contains("idle_in_transaction_session_timeout=60000"));

            HikariConfig readCfg = ConfigHandler.createPostgresReadOnlyHikariConfig();
            assertEquals("true", readCfg.getDataSourceProperties().getProperty("tcpKeepAlive"));
            int readSocketTimeout = Integer.parseInt(readCfg.getDataSourceProperties().getProperty("socketTimeout"));
            assertEquals(ConfigHandler.READ_SOCKET_TIMEOUT_SECONDS, readSocketTimeout);
            assertTrue(readSocketTimeout >= ((ConfigHandler.READ_STATEMENT_TIMEOUT_MS + 999) / 1000) + 10,
                    "Read socketTimeout must have >=10s headroom above PG statement_timeout to prevent orphaned backend queries");
            assertEquals("5", readCfg.getDataSourceProperties().getProperty("cancelSignalTimeout"));
            assertEquals("512", readCfg.getDataSourceProperties().getProperty("preparedStatementCacheQueries"));
            String readOpts = readCfg.getDataSourceProperties().getProperty("options");
            assertTrue(readOpts.contains("statement_timeout=" + ConfigHandler.READ_STATEMENT_TIMEOUT_MS));
            assertTrue(readOpts.contains("lock_timeout=5000"));
            assertTrue(readOpts.contains("idle_in_transaction_session_timeout=30000"));
        }
        finally {
            ConfigHandler.maximumPoolSize = prevPool;
        }
    }

    @Test
    void timescaleStartupChecksLocksFirstAndSkipsNewIndexesOnCompressedHypertables() throws SQLException {
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        ResultSet extRs = mock(ResultSet.class);
        ResultSet locksRs = mock(ResultSet.class);
        ResultSet connsRs = mock(ResultSet.class);
        ResultSet chunkCountRs = mock(ResultSet.class);
        ResultSet compressedRs = mock(ResultSet.class);
        ResultSet noIndexRs = mock(ResultSet.class);

        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.createStatement()).thenReturn(stmt);

        List<String> order = new ArrayList<>();
        when(stmt.executeQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            order.add(sql);
            if (sql.contains("FROM pg_extension")) {
                return extRs;
            }
            if (sql.equals("SHOW max_locks_per_transaction")) {
                return locksRs;
            }
            if (sql.equals("SHOW max_connections")) {
                return connsRs;
            }
            if (sql.startsWith("SELECT COUNT(*) FROM timescaledb_information.chunks")) {
                return chunkCountRs;
            }
            if (sql.startsWith("SELECT DISTINCT hypertable_name FROM timescaledb_information.chunks")) {
                return compressedRs;
            }
            if (sql.startsWith("SELECT 1 FROM pg_indexes")) {
                return noIndexRs;
            }
            return null;
        });
        when(extRs.next()).thenReturn(true);
        when(extRs.getString(1)).thenReturn("2.22.0");
        when(locksRs.next()).thenReturn(true);
        when(locksRs.getString(1)).thenReturn("64");
        when(connsRs.next()).thenReturn(true);
        when(connsRs.getString(1)).thenReturn("100");
        when(chunkCountRs.next()).thenReturn(true);
        when(chunkCountRs.getLong(1)).thenReturn(1134L);
        when(compressedRs.next()).thenReturn(true, false);
        when(compressedRs.getString(1)).thenReturn("hp_block");
        when(noIndexRs.next()).thenReturn(false);

        List<String> executedDdl = new ArrayList<>();
        when(stmt.execute(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            order.add(sql);
            executedDdl.add(sql);
            // Simulate a non-fatal index failure on another hypertable (e.g. lock exhaustion)
            if (sql.contains("hp_container_grid_idx")) {
                throw new SQLException("out of shared memory: You might need to increase max_locks_per_transaction");
            }
            return false;
        });

        PostgresSchema.InitializationResult result = PostgresSchema.initialize(
                conn, "hp_", DatabaseType.POSTGRESQL_TIMESCALEDB, PostgresSchema.SchemaOptions.defaults(true));

        assertEquals(DatabaseType.POSTGRESQL_TIMESCALEDB, result.effectiveMode());
        // 1. Lock capacity check ran BEFORE any CREATE TABLE / CREATE INDEX DDL
        int lockCheckIdx = order.indexOf("SHOW max_locks_per_transaction");
        int firstCreateTableIdx = -1;
        for (int i = 0; i < order.size(); i++) {
            if (order.get(i).startsWith("CREATE TABLE ")) {
                firstCreateTableIdx = i;
                break;
            }
        }
        assertTrue(lockCheckIdx >= 0 && firstCreateTableIdx > lockCheckIdx,
                "max_locks_per_transaction check must execute before core DDL");

        // 2. Compressed hypertable hp_block indexes were skipped safely (no blocking CREATE INDEX executed)
        assertFalse(executedDdl.stream().anyMatch(s -> s.contains("hp_block_grid_idx")),
                "Missing index on already-compressed hypertable must be skipped during startup");

        // 3. Non-hypertable OLTP index (hp_entity_spawn_spatial_idx) still executed cleanly
        assertTrue(executedDdl.stream().anyMatch(s -> s.contains("hp_entity_spawn_spatial_idx")));

        // 4. Even when hp_container_grid_idx threw SQLException, optionalDdl caught it and initialize() succeeded
        assertTrue(executedDdl.stream().anyMatch(s -> s.contains("hp_container_grid_idx")));
    }

    @Test
    void startupTuningDiagnosticsLogsActionableHintsFromTuningGeneratorAndStaysQuietWhenOptimal() throws SQLException {
        // 1. Suboptimal live TimescaleDB settings trigger concise actionable hints
        Connection badConn = mock(Connection.class);
        Statement badStmt = mock(Statement.class);
        when(badConn.getAutoCommit()).thenReturn(true);
        when(badConn.createStatement()).thenReturn(badStmt);
        when(badStmt.executeQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            ResultSet rs = mock(ResultSet.class);
            when(rs.next()).thenReturn(true);
            return switch (sql) {
                case "SHOW jit" -> { when(rs.getString(1)).thenReturn("on"); yield rs; }
                case "SHOW shared_buffers" -> { when(rs.getString(1)).thenReturn("128MB"); yield rs; }
                case "SHOW max_locks_per_transaction" -> { when(rs.getString(1)).thenReturn("64"); yield rs; }
                case "SHOW timescaledb.enable_chunk_skipping" -> { when(rs.getString(1)).thenReturn("off"); yield rs; }
                default -> null;
            };
        });

        Logger testLogger = Logger.getLogger("HyperProtect.StartupDiagTest");
        testLogger.setUseParentHandlers(false);
        List<String> logged = new ArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) { logged.add(record.getMessage()); }
            @Override
            public void flush() {}
            @Override
            public void close() {}
        };
        testLogger.addHandler(capture);
        try {
            PostgresMaintenance.StartupTuningDiagnostics diag =
                    PostgresMaintenance.checkStartupTuningDiagnostics(badConn, DatabaseType.POSTGRESQL_TIMESCALEDB, testLogger);
            assertTrue(diag.hasHints());
            assertEquals(4, diag.hints().size());
            assertEquals(1, logged.size());
            String msg = logged.get(0);
            assertTrue(msg.contains("jit = on"));
            assertTrue(msg.contains("timescaledb.enable_chunk_skipping = off"));
            assertTrue(msg.contains("shared_buffers = 128MB"));
            assertTrue(msg.contains("max_locks_per_transaction = 64"));
            assertFalse(msg.contains("plan_cache_mode='force_custom_plan'"), "Do not recommend forcing custom plans cluster-wide");
            assertTrue(msg.contains("timescaledb.enable_chunk_skipping=on"));

            // 2. Well-tuned PG17 settings log zero warnings
            logged.clear();
            Connection goodConn = mock(Connection.class);
            Statement goodStmt = mock(Statement.class);
            when(goodConn.getAutoCommit()).thenReturn(true);
            when(goodConn.createStatement()).thenReturn(goodStmt);
            when(goodStmt.executeQuery(anyString())).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                ResultSet rs = mock(ResultSet.class);
                when(rs.next()).thenReturn(true);
                return switch (sql) {
                    case "SHOW jit" -> { when(rs.getString(1)).thenReturn("off"); yield rs; }
                    case "SHOW shared_buffers" -> { when(rs.getString(1)).thenReturn("4GB"); yield rs; }
                    case "SHOW max_locks_per_transaction" -> { when(rs.getString(1)).thenReturn("512"); yield rs; }
                    default -> null;
                };
            });
            PostgresMaintenance.StartupTuningDiagnostics goodDiag =
                    PostgresMaintenance.checkStartupTuningDiagnostics(goodConn, DatabaseType.POSTGRESQL, testLogger);
            assertFalse(goodDiag.hasHints());
            assertTrue(logged.isEmpty());
        }
        finally {
            testLogger.removeHandler(capture);
        }
    }
}
