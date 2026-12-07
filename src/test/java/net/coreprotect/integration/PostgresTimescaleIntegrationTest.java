package net.coreprotect.integration;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import net.coreprotect.command.PurgeCommand;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.PurgeFilter;
import net.coreprotect.database.TablePrefix;
import top.minesunshineone.hyperprotect.database.postgres.PostgresCopyWriteBatch;
import top.minesunshineone.hyperprotect.database.postgres.PostgresHiLoSequence;
import top.minesunshineone.hyperprotect.database.postgres.PostgresPurgeExecutor;
import top.minesunshineone.hyperprotect.database.postgres.PostgresRollbackState;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.utility.serialize.BinaryCodecSupport;

/**
 * End-to-end integration tests against a real PostgreSQL 17 / TimescaleDB 2.18+ server.
 *
 * <p>Skipped automatically during offline {@code mvn test} unless {@code HYPERPROTECT_PG_INTEGRATION_URL}
 * (or {@code -Dhyperprotect.pg.url=...}) is configured.
 */
@Tag("integration")
class PostgresTimescaleIntegrationTest {

    private static String jdbcUrl() {
        String prop = System.getProperty("hyperprotect.pg.url");
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        String env = System.getenv("HYPERPROTECT_PG_INTEGRATION_URL");
        return env != null ? env.trim() : "";
    }

    private static String jdbcUser() {
        String prop = System.getProperty("hyperprotect.pg.user");
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        String env = System.getenv("HYPERPROTECT_PG_INTEGRATION_USER");
        return (env != null && !env.isBlank()) ? env.trim() : "postgres";
    }

    private static String jdbcPassword() {
        String prop = System.getProperty("hyperprotect.pg.password");
        if (prop != null) {
            return prop;
        }
        String env = System.getenv("HYPERPROTECT_PG_INTEGRATION_PASSWORD");
        return env != null ? env : "postgres";
    }

    static Connection openConnection() throws Exception {
        String url = jdbcUrl();
        assumeTrue(!url.isEmpty(), "Skipping PG/TimescaleDB integration test: HYPERPROTECT_PG_INTEGRATION_URL not set");
        return DriverManager.getConnection(url, jdbcUser(), jdbcPassword());
    }

    @Test
    void legacySchemaUpgradePreservesOverridesAndMismatchedSpawnTimes() throws Exception {
        try (Connection conn = openConnection(); Statement st = conn.createStatement()) {
            String schema = "hp_upgrade_" + UUID.randomUUID().toString().replace("-", "");
            DatabaseType previousType = ConfigHandler.databaseType;
            st.execute("CREATE SCHEMA " + schema);
            try {
                st.execute("SET search_path TO " + schema);
                var opts = PostgresSchema.SchemaOptions.defaults(true);
                // Seed the pre-upgrade layout without initializing the new migration ledger or indexes.
                for (String ddl : PostgresSchema.buildCoreDdlStatements("hp_", DatabaseType.POSTGRESQL,
                        PostgresSchema.SchemaOptions.defaults(false))) {
                    if (!ddl.contains("hp_schema_migrations")) {
                        st.execute(ddl);
                    }
                }
                st.execute("CREATE TABLE hp_block_default PARTITION OF hp_block DEFAULT");
                st.execute("ALTER TABLE hp_block ALTER COLUMN y TYPE SMALLINT");
                st.execute("CREATE VIEW hp_block_read AS SELECT e.rowid,e.time,e.\"user\",e.wid,e.x,e.y,e.z FROM hp_block e");
                st.execute("CREATE INDEX hp_block_spatial_idx ON hp_block (wid,x,z,y,time DESC)");
                st.execute("INSERT INTO hp_block(rowid,time,\"user\",wid,x,y,z,type,action,rolled_back) VALUES "
                        + "(10,100,1,1,0,64,0,1,13,1),(20,150,1,1,0,64,0,1,1,1)");
                st.execute("INSERT INTO hp_rollback_state VALUES (0,20,150,3)");
                st.execute("INSERT INTO hp_entity_spawn(time,block_rowid,uuid,wid,current_wid,origin_x,origin_y,origin_z,"
                        + "x,y,z,yaw,pitch) VALUES (90,10,gen_random_uuid(),1,1,0,64,0,0,64,0,0,0)");

                PostgresSchema.initialize(conn, "hp_", DatabaseType.POSTGRESQL, opts);
                assertFalse(PostgresSchema.usesLegacySmallIntY("hp_", "block"));
                st.execute("INSERT INTO hp_block(rowid,time,\"user\",wid,x,y,z,type,action,rolled_back) VALUES (30,175,1,1,0,188946,0,1,1,0)");
                try (ResultSet rs = st.executeQuery("SELECT y FROM hp_block_read WHERE rowid=30")) {
                    assertTrue(rs.next());
                    assertEquals(188_946, rs.getInt(1), "Upgraded y column must store values beyond SMALLINT range losslessly");
                }
                st.execute("DELETE FROM hp_block WHERE rowid=30");
                try (ResultSet rs = st.executeQuery("SELECT rolled_back FROM hp_block_read ORDER BY rowid")) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1));
                    assertTrue(rs.next());
                    assertEquals(3, rs.getInt(1));
                }
                try (ResultSet rs = st.executeQuery("SELECT indnkeyatts,pg_get_indexdef(indexrelid,6,false),pg_index_column_has_property(indexrelid,6,'desc') FROM pg_index "
                        + "WHERE indexrelid='hp_block_spatial_idx'::regclass")) {
                    assertTrue(rs.next());
                    assertEquals(6, rs.getInt(1));
                    assertEquals("rowid", rs.getString(2));
                    assertTrue(rs.getBoolean(3));
                }
                ConfigHandler.databaseType = DatabaseType.POSTGRESQL;
                var filter = new PurgeFilter(0, 200, 0, null, List.of(), List.of(), List.of(), false);
                PurgeCommand.deleteOrphanedEntityRows(conn, "hp_", filter);
                try (ResultSet rs = st.executeQuery("SELECT block_rowid FROM hp_entity_spawn")) {
                    assertTrue(rs.next());
                    assertEquals(10L, rs.getLong(1));
                }
                PostgresRollbackState.apply(conn, "hp_", PostgresRollbackState.TABLE_BLOCK, 0,
                        List.of(new PostgresRollbackState.EventRef(10, 100)));
                PostgresSchema.initialize(conn, "hp_", DatabaseType.POSTGRESQL, opts);
                try (ResultSet rs = st.executeQuery("SELECT rolled_back FROM hp_block_read WHERE rowid=10")) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1), "restart must not undo a restore");
                }
            }
            finally {
                ConfigHandler.databaseType = previousType;
                st.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    @Test
    void nativePostgres17PartitionedEndToEndFlow() throws Exception {
        try (Connection conn = openConnection()) {
            String schemaName = "hp_e2e_pg_" + Math.abs(UUID.randomUUID().hashCode());
            String prefix = "co_";
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA " + schemaName);
                st.execute("SET search_path TO " + schemaName);
            }
            try {
                // 1. Initialize full native PG17 partitioned schema
                PostgresSchema.SchemaOptions opts = PostgresSchema.SchemaOptions.defaults(true);
                PostgresSchema.InitializationResult init = PostgresSchema.initialize(
                        conn, prefix, DatabaseType.POSTGRESQL, opts);
                assertEquals(DatabaseType.POSTGRESQL, init.effectiveMode());
                assertTrue(init.statementsExecuted() > 20);

                // Also precreate a historical partition 20 days ago so purge detach/drop can be verified
                long nowSec = System.currentTimeMillis() / 1000L;
                long oldSec = nowSec - (20L * 86_400L);
                long oldStart = (oldSec / opts.largeChunkSeconds()) * opts.largeChunkSeconds();
                long oldEnd = oldStart + opts.largeChunkSeconds();
                try (Statement st = conn.createStatement()) {
                    st.execute("CREATE TABLE IF NOT EXISTS " + prefix + "block_p_old PARTITION OF "
                            + prefix + "block FOR VALUES FROM (" + oldStart + ") TO (" + oldEnd + ")");
                }

                // 2. Write >= 64 rows via PostgresCopyWriteBatch (forces real COPY BINARY + Hi-Lo sequence)
                byte[] largePayload = ("HyperProtect-LZ4-Test-Meta-Payload-".repeat(20)).getBytes(StandardCharsets.UTF_8);
                byte[] compressedMeta = BinaryCodecSupport.compressIfBeneficial(largePayload);
                assertTrue(compressedMeta.length < largePayload.length, "LZ4 payload must compress");
                String sanitizedText = BinaryCodecSupport.sanitizePostgresText("hello\u0000world");
                assertEquals("helloworld", sanitizedText);

                PostgresHiLoSequence hiLo = new PostgresHiLoSequence();
                List<Long> insertedHotRowIds = new ArrayList<>();
                try (PostgresCopyWriteBatch batch = new PostgresCopyWriteBatch(
                        conn, DatabaseType.POSTGRESQL, prefix, hiLo, 1000, 64)) {
                    batch.begin();
                    // 10 old rows in 20d-old partition
                    for (int i = 0; i < 10; i++) {
                        batch.addBlock(i, (int) (oldStart + 100 + i), 7, 1, 10 + i, 64, 20 + i,
                                1, 0, compressedMeta, null, 1, 0);
                    }
                    // 70 hot rows in current partition (total 80 >= 64 triggers COPY BINARY)
                    for (int i = 0; i < 70; i++) {
                        batch.addBlock(10 + i, (int) (nowSec - 300 + i), 7, 1, 100 + (i % 5), 64, 200 + (i % 5),
                                1, i, compressedMeta, null, 1, 0);
                    }
                    assertTrue(batch.commit(), "COPY BINARY batch commit must succeed");
                }

                // Verify written rows + generated grid_x/grid_z + LZ4 round-trip
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT rowid, time, grid_x, grid_z, meta FROM " + prefix + "block_read WHERE time >= ? ORDER BY time DESC, rowid DESC")) {
                    ps.setLong(1, nowSec - 600);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            insertedHotRowIds.add(rs.getLong("rowid"));
                            assertEquals(100 >> 7, rs.getInt("grid_x"));
                            assertEquals(200 >> 7, rs.getInt("grid_z"));
                            byte[] storedMeta = rs.getBytes("meta");
                            assertArrayEquals(largePayload, BinaryCodecSupport.decompress(storedMeta));
                        }
                    }
                }
                assertEquals(70, insertedHotRowIds.size());

                // 3. LookupRaw parameterized + = ANY + small-radius IN + grid_x/grid_z + Keyset cursor
                TablePrefix tp = TablePrefix.of(prefix);
                LookupRaw.SqlBuilder query = new LookupRaw.SqlBuilder();
                query.append("SELECT rowid AS id, time, \"user\", wid, x, y, z, type, data, action, 0 AS rolled_back FROM ")
                        .append(tp.table("block")).append(" WHERE ");
                LookupRaw.appendSpatialPredicate(query, "block", 1, 100, 104, 60, 70, 200, 204, DatabaseType.POSTGRESQL);
                query.append(" AND ");
                query.appendIntList("\"user\"", new int[] { 7 }, false, DatabaseType.POSTGRESQL);
                query.append(" AND time >= ?").addLong(nowSec - 600);
                query.append(" ORDER BY time DESC, rowid DESC LIMIT ?").addInt(20);

                LookupRaw.BoundSql wrappedPage1 = LookupRaw.wrapWithRollbackStateJoin(
                        query.build(), LookupRaw.ROLLBACK_TABLE_BLOCK, " ORDER BY q.time DESC, q.id DESC", tp, DatabaseType.POSTGRESQL);

                long page1LastTime = -1;
                long page1LastId = -1;
                int page1Count = 0;
                try (PreparedStatement ps = wrappedPage1.prepare(conn, 15);
                        ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        page1Count++;
                        assertEquals(0, rs.getInt("effective_rolled_back"));
                        page1LastTime = rs.getLong("time");
                        page1LastId = rs.getLong("id");
                    }
                }
                assertEquals(20, page1Count);

                // Page 2 using Keyset cursor
                LookupRaw.SqlBuilder page2 = new LookupRaw.SqlBuilder();
                page2.append("SELECT rowid AS id, time FROM ").append(tp.table("block"))
                        .append(" WHERE wid = ? AND time >= ? AND ").addInt(1).addLong(nowSec - 600);
                LookupRaw.appendKeysetPredicate(page2, "time", "rowid", null,
                        new LookupCursor(2, 20, page1LastTime, 0, page1LastId, true), DatabaseType.POSTGRESQL);
                page2.append(" ORDER BY time DESC, rowid DESC LIMIT ?").addInt(20);
                int page2Count = 0;
                try (PreparedStatement ps = page2.build().prepare(conn, 15);
                        ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        page2Count++;
                        long t = rs.getLong("time");
                        long id = rs.getLong("id");
                        assertTrue(t < page1LastTime || (t == page1LastTime && id < page1LastId));
                    }
                }
                assertEquals(20, page2Count);

                // 4. Plan B PostgresRollbackState rollback -> verify effective_rolled_back=1 -> restore -> verify 0
                List<Long> targetRowIds = insertedHotRowIds.subList(0, 5);
                PostgresRollbackState.applyByRowIds(conn, prefix, PostgresRollbackState.TABLE_BLOCK, 1, targetRowIds, nowSec);

                LookupRaw.SqlBuilder rbCheck = new LookupRaw.SqlBuilder();
                rbCheck.append("SELECT COUNT(*) FROM ").append(tp.table("block")).append(" b WHERE ");
                LookupRaw.appendRollbackStatePredicate(rbCheck, "block", "b", LookupRollbackState.ROLLED_BACK, false, tp, DatabaseType.POSTGRESQL);
                try (PreparedStatement ps = rbCheck.build().prepare(conn, 15);
                        ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(5, rs.getInt(1));
                }

                // Restore clears override rows
                PostgresRollbackState.applyByRowIds(conn, prefix, PostgresRollbackState.TABLE_BLOCK, 0, targetRowIds, nowSec);
                try (PreparedStatement ps = rbCheck.build().prepare(conn, 15);
                        ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1));
                }

                // 5. Online PostgresPurgeExecutor detach/drop old partition
                PurgeFilter pgFilter = new PurgeFilter(0L, nowSec - (10L * 86_400L), 0, null, List.of(), List.of(), List.of(), false);
                PostgresPurgeExecutor.PurgeSummary purgeResult = PostgresPurgeExecutor.executeOnlinePurge(
                        conn, DatabaseType.POSTGRESQL, prefix, pgFilter, () -> {});
                assertTrue(purgeResult.chunksOrPartitionsDropped() >= 1,
                        "Expected at least 1 expired native PG17 partition dropped");
            }
            finally {
                try (Statement st = conn.createStatement()) {
                    st.execute("DROP SCHEMA IF EXISTS " + schemaName + " CASCADE");
                }
            }
        }
    }

    @Test
    void timescaleDbHypertableColdHotMixedQueryAndZeroDecompressionRollback() throws Exception {
        try (Connection conn = openConnection()) {
            assumeTrue(PostgresSchema.detectAndEnsureTimescaleExtension(conn),
                    "Skipping TimescaleDB E2E test: timescaledb extension not available on server");

            String schemaName = "hp_e2e_ts_" + Math.abs(UUID.randomUUID().hashCode());
            String prefix = "co_";
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA " + schemaName);
                st.execute("SET search_path TO " + schemaName + ", public");
            }
            try {
                // 1. Initialize TimescaleDB hypertables + 128x128 segmentation + compression policies
                PostgresSchema.SchemaOptions opts = PostgresSchema.SchemaOptions.defaults(true);
                conn.setAutoCommit(false); // Unsupported optional DDL must not leave SQLSTATE 25P02.
                PostgresSchema.InitializationResult init = PostgresSchema.initialize(
                        conn, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB, opts, 0);
                assertEquals(DatabaseType.POSTGRESQL_TIMESCALEDB, init.effectiveMode());
                assertTrue(init.timescaleExtensionAvailable());
                conn.commit();
                conn.setAutoCommit(true);

                var version = PostgresSchema.detectTimescaleVersion(conn);
                if (version != null && version.isAtLeast(2, 26, 0)) {
                    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(
                            "SELECT count(*) FROM timescaledb_information.hypertable_columnstore_settings "
                            + "WHERE hypertable IN ('co_entity_container'::regclass, 'co_entity_interaction'::regclass) "
                            + "AND index::text LIKE '%entity_spawn_rowid%'")) {
                        assertTrue(rs.next());
                        assertEquals(2, rs.getInt(1), "Both entity tables must actually have their sparse index after boot");
                    }
                }

                long nowSec = System.currentTimeMillis() / 1000L;
                long cold9dSec = nowSec - (9L * 86_400L);
                long cold8dSec = nowSec - (8L * 86_400L);
                long hot4dSec = nowSec - (4L * 86_400L);
                long hot1dSec = nowSec - (1L * 86_400L);

                // 2. Insert cold (8-9d ago) + hot (1-4d ago) rows via COPY BINARY
                PostgresHiLoSequence hiLo = new PostgresHiLoSequence();
                try (PostgresCopyWriteBatch batch = new PostgresCopyWriteBatch(
                        conn, DatabaseType.POSTGRESQL_TIMESCALEDB, prefix, hiLo, 1000, 64)) {
                    batch.begin();
                    for (int i = 0; i < 40; i++) {
                        batch.addBlock(i, (int) (cold9dSec + i), 42, 1, 500 + (i % 4), 70, 600 + (i % 4),
                                1, i, null, null, 1, 0);
                    }
                    for (int i = 0; i < 40; i++) {
                        batch.addBlock(40 + i, (int) (cold8dSec + i), 42, 1, 500 + (i % 4), 70, 600 + (i % 4),
                                1, i, null, null, 1, 0);
                    }
                    for (int i = 0; i < 40; i++) {
                        batch.addBlock(80 + i, (int) (hot4dSec + i), 42, 1, 500 + (i % 4), 70, 600 + (i % 4),
                                1, i, null, null, 1, 0);
                    }
                    for (int i = 0; i < 40; i++) {
                        batch.addBlock(120 + i, (int) (hot1dSec + i), 42, 1, 500 + (i % 4), 70, 600 + (i % 4),
                                1, i, null, null, 1, 0);
                    }
                    assertTrue(batch.commit());
                }

                // Also insert a live entity_spawn row (removed=0) older than purge cutoff to verify live-entity protection
                UUID liveEntityUuid = UUID.randomUUID();
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO " + prefix + "entity_spawn (time, uuid, wid, current_wid, origin_x, origin_y, origin_z, x, y, z, yaw, pitch, removed) "
                                + "VALUES (?, ?, 1, 1, 0, 64, 0, 0, 64, 0, 0, 0, 0)")) {
                    ps.setLong(1, cold9dSec);
                    ps.setObject(2, liveEntityUuid);
                    ps.executeUpdate();
                }

                // 3. Manually compress cold chunks (>= 7d old) while keeping hot chunks (<= 5d old) uncompressed
                int compressedColdChunks = 0;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT compress_chunk(c, if_not_compressed => true) "
                                + "FROM show_chunks('" + schemaName + "." + prefix + "block', older_than => " + (nowSec - 6L * 86_400L) + "::bigint) c");
                        ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        compressedColdChunks++;
                    }
                }
                assertTrue(compressedColdChunks >= 1, "Expected >= 1 old chunk compressed into Hypercore columnstore");

                // Simulate a plugin restart on a separate JDBC session, after data entered columnstore.
                try (Connection restart = openConnection(); Statement boot = restart.createStatement()) {
                    boot.execute("SET search_path TO " + schemaName + ", public");
                    String jobSql = "SELECT job_id, (config->>'compress_after')::bigint FROM timescaledb_information.jobs "
                            + "WHERE hypertable_schema=current_schema() AND hypertable_name='co_chat' AND proc_name='policy_compression'";
                    int chatJob;
                    try (ResultSet rs = boot.executeQuery(jobSql)) {
                        assertTrue(rs.next());
                        chatJob = rs.getInt(1);
                        assertEquals(7 * 86400, rs.getLong(2));
                    }
                    var second = PostgresSchema.initialize(restart, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB, opts, 3 * 86400);
                    try (ResultSet rs = boot.executeQuery(jobSql)) {
                        assertTrue(rs.next());
                        assertEquals(chatJob, rs.getInt(1));
                        assertEquals(3 * 86400, rs.getLong(2));
                    }
                    boot.execute("CALL run_job(" + chatJob + ")");
                    PostgresSchema.refreshAutoHotWindow(restart, prefix);
                    try (ResultSet rs = boot.executeQuery(jobSql)) {
                        assertTrue(rs.next());
                        assertEquals(chatJob, rs.getInt(1));
                        assertEquals(7 * 86400, rs.getLong(2));
                    }
                    assertEquals(DatabaseType.POSTGRESQL_TIMESCALEDB, second.effectiveMode());
                    try (ResultSet rs = boot.executeQuery("SELECT count(*) FROM timescaledb_information.jobs WHERE "
                            + "hypertable_schema=current_schema() AND proc_name='policy_compression'")) {
                        assertTrue(rs.next());
                        assertEquals(PostgresSchema.ALL_EVENT_TABLES.size(), rs.getInt(1), "Exactly one policy per event table after restart");
                    }
                    try (ResultSet rs = boot.executeQuery("SELECT count(*) FROM timescaledb_information.chunks WHERE "
                            + "hypertable_schema=current_schema() AND hypertable_name='co_block' AND is_compressed")) {
                        assertTrue(rs.next());
                        assertTrue(rs.getInt(1) >= compressedColdChunks, "Restart must preserve compressed chunks");
                    }
                }

                // 4. Cross-boundary (3d-10d) cold+hot mixed query with grid_x/grid_z pruning
                TablePrefix tp = TablePrefix.of(prefix);
                LookupRaw.SqlBuilder mixed = new LookupRaw.SqlBuilder();
                mixed.append("SELECT rowid AS id, time, \"user\", x, y, z, 0 AS rolled_back FROM ")
                        .append(tp.table("block")).append(" WHERE ");
                LookupRaw.appendSpatialPredicate(mixed, "block", 1, 500, 503, 65, 75, 600, 603, DatabaseType.POSTGRESQL_TIMESCALEDB);
                mixed.append(" AND time >= ? AND time <= ?")
                        .addLong(nowSec - 10L * 86_400L).addLong(nowSec - 3L * 86_400L);
                mixed.append(" ORDER BY time DESC, rowid DESC");

                List<PostgresRollbackState.EventRef> crossBoundaryRefs = new ArrayList<>();
                try (PreparedStatement ps = mixed.build().prepare(conn, 15);
                        ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        crossBoundaryRefs.add(new PostgresRollbackState.EventRef(rs.getLong("id"), rs.getLong("time")));
                    }
                }
                // 40 (9d cold) + 40 (8d cold) + 40 (4d hot) = 120 rows across cold compressed + hot uncompressed chunks
                assertEquals(120, crossBoundaryRefs.size());

                // 5. Zero-decompression cross-boundary rollback via co_rollback_state (touches ZERO compressed chunks!)
                int upserted = PostgresRollbackState.apply(
                        conn, prefix, PostgresRollbackState.TABLE_BLOCK, 1, crossBoundaryRefs);
                assertEquals(120, upserted);

                // Verify outer LEFT JOIN merges effective_rolled_back = 1 on BOTH compressed cold and hot rows
                LookupRaw.BoundSql joined = LookupRaw.wrapWithRollbackStateJoin(
                        mixed.build(), LookupRaw.ROLLBACK_TABLE_BLOCK, " ORDER BY q.time DESC, q.id DESC", tp, DatabaseType.POSTGRESQL_TIMESCALEDB);
                int verifiedRolled = 0;
                try (PreparedStatement ps = joined.prepare(conn, 15);
                        ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        assertEquals(1, rs.getInt("effective_rolled_back"));
                        verifiedRolled++;
                    }
                }
                assertEquals(120, verifiedRolled);

                // Verify high-speed /co restore reverse lookup driven from co_rollback_state
                LookupRaw.BoundSql restoreSql = LookupRaw.buildRestoreReverseLookupSql(
                        tp, DatabaseType.POSTGRESQL_TIMESCALEDB, "block",
                        nowSec - 10L * 86_400L, nowSec - 3L * 86_400L, false, 200);
                int restoreCount = 0;
                try (PreparedStatement ps = restoreSql.prepare(conn, 15);
                        ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        assertEquals(1, rs.getInt("effective_rolled_back"));
                        restoreCount++;
                    }
                }
                assertEquals(120, restoreCount);

                // 6. Online drop_chunks purge (> 7d old) + verify live entity_spawn (removed=0) is PROTECTED!
                PurgeFilter tsFilter = new PurgeFilter(0L, nowSec - 7L * 86_400L, 0, null, List.of(), List.of(), List.of(), false);
                PostgresPurgeExecutor.PurgeSummary purgeResult = PostgresPurgeExecutor.executeOnlinePurge(
                        conn, DatabaseType.POSTGRESQL_TIMESCALEDB, prefix, tsFilter, () -> {});
                assertTrue(purgeResult.chunksOrPartitionsDropped() >= 1 || purgeResult.protectedSlicesWithTargetedDelete() >= 1,
                        "Expected >= 1 compressed chunk dropped or protected slice cleaned online");

                try (Statement st = conn.createStatement(); ResultSet remaining = st.executeQuery(
                        "SELECT count(*) FROM co_block b JOIN co_rollback_state rs ON rs.table_id=0 AND rs.event_rowid=b.rowid WHERE b.time >= " + (nowSec - 7L * 86_400L))) {
                    assertTrue(remaining.next());
                    assertEquals(40, remaining.getInt(1)); // rolled hot4d rows survive both cleanup paths
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT COUNT(*) FROM " + prefix + "entity_spawn WHERE uuid = ? AND removed = 0")) {
                    ps.setObject(1, liveEntityUuid);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertTrue(rs.next());
                        assertEquals(1, rs.getInt(1), "Live entity_spawn (removed=0) MUST be protected from purge");
                    }
                }
            }
            finally {
                try (Statement st = conn.createStatement()) {
                    st.execute("DROP SCHEMA IF EXISTS " + schemaName + " CASCADE");
                }
            }
        }
    }

    @Test
    void allTablesUnnestCopyAndDelegateEndToEndFlow() throws Exception {
        try (Connection conn = openConnection()) {
            String schemaName = "hp_e2e_all_" + Math.abs(UUID.randomUUID().hashCode());
            String prefix = "co_";
            String prevPrefix = ConfigHandler.prefix;
            DatabaseType prevType = ConfigHandler.databaseType;
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA " + schemaName);
                st.execute("SET search_path TO " + schemaName + ", public");
            }
            try {
                // A mixed batch must use its own namespace and dialect even for delegated inserts.
                ConfigHandler.prefix = "other_";
                ConfigHandler.databaseType = DatabaseType.MYSQL;
                PostgresSchema.SchemaOptions opts = PostgresSchema.SchemaOptions.defaults(true);
                PostgresSchema.initialize(conn, prefix, DatabaseType.POSTGRESQL, opts);

                int nowSec = (int) (System.currentTimeMillis() / 1000L);
                byte[] sampleMeta = BinaryCodecSupport.compressIfBeneficial(
                        ("SampleMeta-".repeat(20)).getBytes(StandardCharsets.UTF_8));
                PostgresHiLoSequence hiLo = new PostgresHiLoSequence();

                // Exercise small (<64) UNNEST path with both null and non-null bytea arrays,
                // plus RelationalConsumerWriteBatch delegate paths on real PG17
                try (PostgresCopyWriteBatch batch = new PostgresCopyWriteBatch(
                        conn, DatabaseType.POSTGRESQL, prefix, hiLo, 1000, 64)) {
                    batch.begin();
                    int userId = batch.resolveUserId("TestPlayer\u0000", UUID.randomUUID().toString());
                    assertTrue(userId > 0, "resolveUserId must return positive id");

                    batch.addBlock(0, nowSec, userId, 1, 10, 64, 20, 1, 0, sampleMeta, null, 1, 0);
                    batch.addBlock(1, nowSec + 1, userId, 1, 11, 64, 20, 1, 0, null, sampleMeta, 0, 0);

                    batch.addContainer(0, nowSec, userId, 1, 12, 64, 20, 5, 0, 16, sampleMeta, 1, 0);
                    batch.addContainer(1, nowSec + 1, userId, 1, 12, 64, 20, 5, 0, 4, null, 0, 0);

                    batch.addItem(0, nowSec, userId, 1, 13, 64, 20, 5, sampleMeta, 1, 2, 0);
                    batch.addItem(1, nowSec + 1, userId, 1, 13, 64, 20, 5, null, 1, 3, 0);

                    int entityId = batch.addEntity(nowSec, sampleMeta);
                    assertTrue(entityId > 0);
                    int spawnId = batch.addEntitySpawn(nowSec, null, null, UUID.randomUUID(),
                            1, 1, 10.5, 64.0, 20.5, 10.5, 64.0, 20.5, 0.0f, 0.0f, sampleMeta, 0);
                    assertTrue(spawnId > 0);
                    batch.addEntityContainer(0, nowSec, userId, spawnId, 1, 10, 64, 20, 5, 0, 1, sampleMeta, 1, 0);
                    batch.addEntityInteraction(nowSec, userId, spawnId, 1, 10, 64, 20, 1, 1, sampleMeta, 0);

                    batch.addChat(0, nowSec, userId, 1, 10, 64, 20, "hello\u0000chat");
                    batch.addCommand(0, nowSec, userId, 1, 10, 64, 20, "/co\u0000inspect");
                    batch.addSession(0, nowSec, userId, 1, 10, 64, 20, 1);
                    batch.addSign(0, nowSec, userId, 1, 10, 64, 20, 1, 0, 0, 0, 0, 0,
                            new String[] { "line1\u0000", "line2", "line3", "line4", "", "", "", "" });
                    int skullId = batch.addSkull(nowSec, "Owner\u0000", "SkinData");
                    assertTrue(skullId > 0);

                    assertTrue(batch.commit(), "Mixed UNNEST + delegate batch commit must succeed");
                }

                try (Statement st = conn.createStatement()) {
                    for (String table : List.of("container", "entity_container", "item", "block")) {
                        String col = table.equals("block") ? "meta" : table.equals("item") ? "data" : "metadata";
                        try (ResultSet r = st.executeQuery("SELECT " + col + " FROM co_" + table + "_read WHERE meta_id IS NOT NULL")) {
                            assertTrue(r.next());
                            assertArrayEquals(sampleMeta, r.getBytes(1));
                        }
                        try (ResultSet r = st.executeQuery("SELECT count(*) FROM co_" + table + " WHERE meta_id IS NOT NULL AND " + col + " IS NULL")) {
                            assertTrue(r.next());
                            assertEquals(1, r.getInt(1));
                        }
                    }
                    try (ResultSet r = st.executeQuery("SELECT count(*) FROM co_item_meta_map")) {
                        assertTrue(r.next());
                        assertEquals(1, r.getInt(1));
                    }
                    try (ResultSet r = st.executeQuery("SELECT owner,skin FROM co_skull_read WHERE profile_id IS NOT NULL")) {
                        assertTrue(r.next());
                        assertEquals("Owner", r.getString(1));
                        assertEquals("SkinData", r.getString(2));
                    }
                }
                // Both paths must preserve quantities beyond signed int16 for all three item-bearing tables.
                for (int size : List.of(1, 64)) {
                    int amount = 40000 + size;
                    try (var batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL, prefix, hiLo, 1000, 64)) {
                        batch.begin();
                        for (int n = 0; n < size; n++) {
                            batch.addContainer(n, nowSec, 1, 1, 0, 64, 0, 5, 0, amount, null, 1, 0);
                            batch.addEntityContainer(n, nowSec, 1, 1, 1, 0, 64, 0, 5, 0, amount, null, 1, 0);
                            batch.addItem(n, nowSec, 1, 1, 0, 64, 0, 5, null, amount, 1, 0);
                        }
                        assertTrue(batch.commit());
                    }
                    for (String table : List.of("container", "entity_container", "item")) {
                        try (var check = conn.prepareStatement("SELECT count(*) FROM co_" + table + "_read WHERE amount=?")) {
                            check.setInt(1, amount);
                            try (var rs = check.executeQuery()) { assertTrue(rs.next()); assertEquals(size, rs.getInt(1)); }
                        }
                    }
                }
                // Verify row counts in every table
                String[] tables = { "block", "container", "entity_container", "item", "chat", "command", "session", "sign", "entity", "entity_spawn", "entity_interaction", "skull", "user" };
                for (String t : tables) {
                    try (Statement st = conn.createStatement();
                            ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + prefix + t)) {
                        assertTrue(rs.next());
                        assertTrue(rs.getInt(1) >= 1, "Expected >= 1 row in " + prefix + t);
                    }
                }
            }
            finally {
                ConfigHandler.prefix = prevPrefix;
                ConfigHandler.databaseType = prevType;
                try (Statement st = conn.createStatement()) {
                    st.execute("DROP SCHEMA IF EXISTS " + schemaName + " CASCADE");
                }
            }
        }
    }
    @ParameterizedTest
    @ValueSource(strings = {"hp_", "co_"})
    void commandLookupPaginatesTiedTimestampsAcrossContainerTables(String prefix) throws Exception {
        var previous = ConfigHandler.databaseType;
        var previousPrefix = ConfigHandler.prefix;
        try (Connection conn = openConnection(); Statement stmt = conn.createStatement()) {
            ConfigHandler.databaseType = DatabaseType.POSTGRESQL;
            ConfigHandler.prefix = prefix;
            stmt.execute("CREATE TEMP TABLE " + prefix + "container(rowid bigint, time bigint, \"user\" int, wid int,x int,y int,z int,type int,data int,metadata bytea,amount int,action int,meta_id bigint)");
            stmt.execute("CREATE TEMP TABLE " + prefix + "entity_container (LIKE " + prefix + "container, entity_spawn_rowid int)");
            stmt.execute("CREATE TEMP TABLE " + prefix + "rollback_state(table_id smallint,event_rowid bigint,rolled_back smallint)");
            stmt.execute("CREATE TEMP TABLE " + prefix + "user(rowid int, \"user\" text,uuid text)");
            stmt.execute("CREATE TEMP TABLE " + prefix + "item_meta_map(id bigint PRIMARY KEY, data bytea)");
            stmt.execute("INSERT INTO " + prefix + "container SELECT g,77,1,1,g,64,0,1,0,NULL,1,0,NULL FROM generate_series(1,5) g");
            stmt.execute("INSERT INTO " + prefix + "entity_container SELECT *,42 FROM " + prefix + "container");
            LookupCursor cursor = null;
            List<Integer> visited = new ArrayList<>();
            for (int page = 1; page <= 5; page++) {
                var result = net.coreprotect.database.Lookup.detailPage(stmt, null, List.of(), List.of("#global"), List.of(),
                        java.util.Map.of(), List.of(), List.of(net.coreprotect.model.action.LookupActions.CONTAINER),
                        net.coreprotect.model.action.EntityActionFilter.DEFAULT, List.of(),
                        net.coreprotect.model.lookup.EntityLookupContext.legacy(java.util.Set.of(), java.util.Set.of()),
                        null, null, new Long[5], 0, 0, (page-1)*2, 2, false, null, LookupRollbackState.ANY, cursor, 0, page);
                for (String[] row : result.getRows()) {
                    visited.add(Integer.parseInt(row[2]) + (Integer.parseInt(row[14]) == 42 ? 10 : 0));
                }
                cursor = result.getNextCursor();
                if (page < 5) {
                    assertNotNull(cursor);
                }
            }
            assertEquals(List.of(15,14,13,12,11,5,4,3,2,1), visited);
        }
        finally {
            ConfigHandler.databaseType = previous;
            ConfigHandler.prefix = previousPrefix;
        }
    }

    @Test
    void signCommandShowsVisibleEditsAndReadsStateThroughRollbackAndRestore() throws Exception {
        String prefix = "hp_sign_test_";
        var previousType = ConfigHandler.databaseType;
        var previousPrefix = ConfigHandler.prefix;
        try (Connection conn = openConnection(); Statement st = conn.createStatement()) {
            ConfigHandler.databaseType = DatabaseType.POSTGRESQL;
            ConfigHandler.prefix = prefix;
            st.execute("CREATE TEMP TABLE " + prefix + "sign(rowid bigint,time bigint,\"user\" int,wid int,x int,y int,z int,face int,action int," +
                    "line_1 text,line_2 text,line_3 text,line_4 text,line_5 text,line_6 text,line_7 text,line_8 text)");
            st.execute("CREATE TEMP TABLE " + prefix + "rollback_state(table_id smallint,event_rowid bigint,event_time bigint,rolled_back smallint,PRIMARY KEY(table_id,event_rowid))");
            st.execute("CREATE TEMP TABLE " + prefix + "user(rowid int,\"user\" text,uuid text)");
            st.execute("INSERT INTO " + prefix + "sign(rowid,time,\"user\",wid,x,y,z,face,action,line_5) VALUES " +
                    "(10,77,1,1,0,64,0,1,2,'edited back'),(11,78,1,1,0,64,0,1,3,'before snapshot')");
            for (int state : List.of(0, 1, 0)) {
                PostgresRollbackState.applyByRowIds(conn, prefix, PostgresRollbackState.TABLE_SIGN, state, List.of(10L), 77L);
                var page = net.coreprotect.database.Lookup.detailPage(st, null, List.of(), List.of("#global"), List.of(),
                        java.util.Map.of(), List.of(), List.of(net.coreprotect.model.action.LookupActions.SIGN),
                        net.coreprotect.model.action.EntityActionFilter.NONE, List.of(),
                        net.coreprotect.model.lookup.EntityLookupContext.legacy(java.util.Set.of(), java.util.Set.of()),
                        null, null, new Long[5], 0, 0, 0, 20, false, null, LookupRollbackState.ANY, null, 0, 1);
                assertEquals(1, page.getRows().size());
                assertEquals("edited back", page.getRows().getFirst()[6].trim());
                assertEquals(Integer.toString(state), page.getRows().getFirst()[7]);
            }
        } finally {
            ConfigHandler.databaseType = previousType;
            ConfigHandler.prefix = previousPrefix;
        }
    }

    @Test
    void partitionLocalPhysicalIdsDoNotDeleteAnotherPartitionsEvent() throws Exception {
        try (Connection conn = openConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TEMP TABLE hp_events (time bigint, rowid bigint) PARTITION BY RANGE(time)");
            stmt.execute("CREATE TEMP TABLE hp_old PARTITION OF hp_events FOR VALUES FROM (0) TO (100)");
            stmt.execute("CREATE TEMP TABLE hp_new PARTITION OF hp_events FOR VALUES FROM (100) TO (200)");
            stmt.execute("INSERT INTO hp_events VALUES (10,1),(110,2)");
            assertEquals(1, PostgresPurgeExecutor.deleteBatched(conn, "hp_events", "time < 100", 10, null));
            try (ResultSet rs = stmt.executeQuery("SELECT rowid FROM hp_events")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
                assertFalse(rs.next());
            }
        }
    }

    @Test
    void rolledBackDedupInsertIsNeverPublishedAndPrefixesRemainIsolated() throws Exception {
        try (Connection conn = openConnection(); Statement stmt = conn.createStatement()) {
            var store = new top.minesunshineone.hyperprotect.database.postgres.DeduplicationStore();
            for (String prefix : List.of("hp_a_", "hp_b_")) {
                stmt.execute("CREATE TEMP TABLE " + prefix + "item_meta_map(id bigserial primary key, meta_hash bytea unique, data bytea)");
            }
            byte[] a = {1, 2, 3};
            conn.setAutoCommit(false);
            long aborted = store.resolveItemMetaId(conn, "hp_a_", a);
            conn.rollback();
            conn.setAutoCommit(true);
            long committed = store.resolveItemMetaId(conn, "hp_a_", a);
            assertTrue(committed > aborted);
            long other = store.resolveItemMetaId(conn, "hp_b_", a);
            assertEquals(1L, other);
            store.clearCaches();
            assertArrayEquals(a, store.loadItemMeta(conn, "hp_a_", committed));
            assertArrayEquals(a, store.loadItemMeta(conn, "hp_b_", other));
        }
    }

}
