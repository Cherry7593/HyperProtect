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

        // Unified spatial index order (wid, x, z, y, time DESC)
        assertTrue(joined.contains("ON co_block (wid, x, z, y, time DESC)"));
        assertTrue(joined.contains("ON co_container (wid, x, z, y, time DESC)"));
        assertTrue(joined.contains("ON co_item (wid, x, z, y, time DESC)"));
        assertTrue(joined.contains("ON co_sign (wid, x, z, y, time DESC)"));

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
        assertTrue(colIdx.get(0).contains("ALTER TABLE co_block SET (timescaledb.sparse_index = 'bloom(\"user\"), bloom(type), minmax(y)')"));

        List<String> chunkSkip = PostgresSchema.buildTimescaleChunkSkippingStatements("co_");
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_block', 'wid', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_block', 'user', if_not_exists => TRUE)"));
        assertTrue(chunkSkip.contains("SELECT enable_chunk_skipping('co_block', 'type', if_not_exists => TRUE)"));

        List<String> policies = PostgresSchema.buildTimescaleCompressionPolicyStatements("co_", options);
        assertTrue(String.join("\n", policies).contains("add_compression_policy('co_block', compress_after => BIGINT '43200', if_not_exists => TRUE)"));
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
