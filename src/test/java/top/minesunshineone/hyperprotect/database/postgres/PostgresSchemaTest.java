package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

import org.junit.jupiter.api.Test;

import net.coreprotect.database.DatabaseType;

class PostgresSchemaTest {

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
