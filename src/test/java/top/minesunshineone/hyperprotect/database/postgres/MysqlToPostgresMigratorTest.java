package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class MysqlToPostgresMigratorTest {

    private record RollbackInsertCall(short tableId, Long[] rowIds, Long[] times, Short[] states) {}

    @Test
    void migratorWritesZeroBaseRolledBackAndBatchInsertsNonZeroRollbackStatesIncludingSign() throws Exception {
        Connection mysql = mock(Connection.class);
        Connection pg = mock(Connection.class);
        when(pg.getAutoCommit()).thenReturn(true);

        Set<String> presentTables = Set.of(
                "co_block", "co_container", "co_entity_container", "co_item", "co_entity_interaction", "co_sign");
        Set<String> presentColumns = Set.of(
                "co_block.blockdata", "co_sign.waxed", "co_sign.rolled_back");

        // MySQL table/column existence probes & event queries
        when(mysql.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            PreparedStatement ps = mock(PreparedStatement.class);

            if (sql.contains("information_schema.tables")) {
                String[] boundTable = new String[1];
                doAnswer(a -> { boundTable[0] = a.getArgument(1); return null; }).when(ps).setString(anyInt(), anyString());
                when(ps.executeQuery()).thenAnswer(q -> singleRowBooleanResultSet(presentTables.contains(boundTable[0])));
                return ps;
            }
            if (sql.contains("information_schema.columns")) {
                String[] bound = new String[2];
                doAnswer(a -> { bound[(int) a.getArgument(0) - 1] = a.getArgument(1); return null; }).when(ps).setString(anyInt(), anyString());
                when(ps.executeQuery()).thenAnswer(q -> singleRowBooleanResultSet(presentColumns.contains(bound[0] + "." + bound[1])));
                return ps;
            }
            if (sql.contains("FROM co_block ")) {
                // row 1: rolled_back=0, row 2: rolled_back=1, row 3: rolled_back=3, row 4: invalid rolled_back=9 (ignored)
                ResultSet rs = rowsResultSet(List.of(
                        new Object[] { 10L, 1_700_000_100L, 1, (short) 1, 10, (short) 64, 20, 1, 0, null, null, (short) 1, (short) 0 },
                        new Object[] { 11L, 1_700_000_200L, 1, (short) 1, 11, (short) 64, 20, 1, 0, null, null, (short) 0, (short) 1 },
                        new Object[] { 12L, 1_700_000_300L, 1, (short) 1, 12, (short) 64, 20, 1, 0, null, null, (short) 0, (short) 3 },
                        new Object[] { 13L, 1_700_000_400L, 1, (short) 1, 13, (short) 64, 20, 1, 0, null, null, (short) 0, (short) 9 }
                ));
                when(ps.executeQuery()).thenReturn(rs);
                return ps;
            }
            if (sql.contains("FROM co_container ")) {
                ResultSet rs = rowsResultSet(List.<Object[]>of(
                        new Object[] { 20L, 1_700_001_000L, 1, (short) 1, 1, (short) 64, 2, 5, 0, 16, null, (short) 1, (short) 2 }
                ));
                when(ps.executeQuery()).thenReturn(rs);
                return ps;
            }
            if (sql.contains("FROM co_entity_container ")) {
                ResultSet rs = rowsResultSet(List.<Object[]>of(
                        new Object[] { 30L, 1_700_002_000L, 1, 77, (short) 1, 1, (short) 64, 2, 5, 0, 4, null, (short) 0, (short) 1 }
                ));
                when(ps.executeQuery()).thenReturn(rs);
                return ps;
            }
            if (sql.contains("FROM co_item ")) {
                ResultSet rs = rowsResultSet(List.<Object[]>of(
                        new Object[] { 40L, 1_700_003_000L, 1, (short) 1, 1, (short) 64, 2, 9, null, 2, (short) 1, (short) 1 }
                ));
                when(ps.executeQuery()).thenReturn(rs);
                return ps;
            }
            if (sql.contains("FROM co_entity_interaction ")) {
                ResultSet rs = rowsResultSet(List.<Object[]>of(
                        new Object[] { 50L, 1_700_004_000L, 1, 88, (short) 1, 1, (short) 64, 2, 12, (short) 2, null, (short) 1 }
                ));
                when(ps.executeQuery()).thenReturn(rs);
                return ps;
            }
            if (sql.contains("FROM co_sign ")) {
                ResultSet rs = rowsResultSet(List.of(
                        new Object[] { 60L, 1_700_005_000L, 1, (short) 1, 3, (short) 65, 4, (short) 1, 0, 0, (short) 0, (short) 0, (short) 0,
                                "a", "b", "c", "d", null, null, null, null, (short) 0 },
                        new Object[] { 61L, 1_700_005_500L, 1, (short) 1, 3, (short) 65, 4, (short) 1, 0, 0, (short) 0, (short) 1, (short) 1,
                                "x", "y", "z", "w", null, null, null, null, (short) 1 }
                ));
                when(ps.executeQuery()).thenReturn(rs);
                return ps;
            }
            ResultSet emptyRs = rowsResultSet(List.of());
            when(ps.executeQuery()).thenReturn(emptyRs);
            return ps;
        });

        // PG mock capturing DDL, event INSERT SQLs, and rollback_state UNNEST inserts
        List<String> pgStatementSqls = new ArrayList<>();
        Statement pgStmt = mock(Statement.class);
        when(pg.createStatement()).thenReturn(pgStmt);
        when(pgStmt.execute(anyString())).thenAnswer(inv -> {
            pgStatementSqls.add(inv.getArgument(0));
            return false;
        });

        when(pg.createArrayOf(anyString(), any(Object[].class))).thenAnswer(inv -> {
            Array arr = mock(Array.class);
            when(arr.getBaseTypeName()).thenReturn(inv.getArgument(0));
            when(arr.getArray()).thenReturn(inv.getArgument(1));
            return arr;
        });

        List<String> eventInsertSqls = new ArrayList<>();
        Map<Short, RollbackInsertCall> rollbackInserts = new HashMap<>();

        when(pg.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            PreparedStatement ps = mock(PreparedStatement.class);
            if (sql.startsWith("INSERT INTO hp_rollback_state")) {
                short[] tableId = new short[1];
                Array[] arrays = new Array[3];
                doAnswer(a -> { tableId[0] = a.getArgument(1); return null; }).when(ps).setShort(anyInt(), anyShort());
                doAnswer(a -> {
                    int idx = a.getArgument(0);
                    arrays[idx - 2] = a.getArgument(1);
                    return null;
                }).when(ps).setArray(anyInt(), any(Array.class));
                when(ps.executeUpdate()).thenAnswer(u -> {
                    Long[] ids = (Long[]) arrays[0].getArray();
                    Long[] times = (Long[]) arrays[1].getArray();
                    Short[] states = (Short[]) arrays[2].getArray();
                    rollbackInserts.put(tableId[0], new RollbackInsertCall(tableId[0], ids, times, states));
                    return ids.length;
                });
            }
            else {
                eventInsertSqls.add(sql);
                when(ps.executeUpdate()).thenReturn(1);
                when(ps.executeBatch()).thenReturn(new int[] { 1 });
            }
            return ps;
        });

        MysqlToPostgresMigrator.Options opts = new MysqlToPostgresMigrator.Options(
                "co_", 0L, MysqlToPostgresMigrator.FilterMode.CLEAN, 500, null);
        MysqlToPostgresMigrator.execute(mysql, pg, "hp_", false, opts, null);

        // 1. Every UNNEST event INSERT forces rolled_back = 0::smallint in base event table
        for (String table : List.of("hp_block", "hp_container", "hp_entity_container", "hp_item", "hp_entity_interaction")) {
            String sql = eventInsertSqls.stream().filter(s -> s.startsWith("INSERT INTO " + table + " ")).findFirst().orElseThrow();
            assertTrue(sql.contains("SELECT u.*, 0::smallint FROM UNNEST("), "Base event table must hardcode rolled_back=0: " + sql);
        }
        String signSql = eventInsertSqls.stream().filter(s -> s.startsWith("INSERT INTO hp_sign ")).findFirst().orElseThrow();
        assertTrue(signSql.contains(", 0) ON CONFLICT DO NOTHING"), signSql);

        // 2. Non-zero rolled_back (1, 2, 3) rows migrated into hp_rollback_state for all 6 tables (including sign!)
        assertEquals(6, rollbackInserts.size());

        RollbackInsertCall blockRb = rollbackInserts.get(PostgresRollbackState.TABLE_BLOCK);
        assertArrayEquals(new Long[] { 11L, 12L }, blockRb.rowIds());
        assertArrayEquals(new Long[] { 1_700_000_200L, 1_700_000_300L }, blockRb.times());
        assertArrayEquals(new Short[] { (short) 1, (short) 3 }, blockRb.states());

        RollbackInsertCall containerRb = rollbackInserts.get(PostgresRollbackState.TABLE_CONTAINER);
        assertArrayEquals(new Long[] { 20L }, containerRb.rowIds());
        assertArrayEquals(new Short[] { (short) 2 }, containerRb.states());

        RollbackInsertCall ecRb = rollbackInserts.get(PostgresRollbackState.TABLE_ENTITY_CONTAINER);
        assertArrayEquals(new Long[] { 30L }, ecRb.rowIds());
        assertArrayEquals(new Short[] { (short) 1 }, ecRb.states());

        RollbackInsertCall itemRb = rollbackInserts.get(PostgresRollbackState.TABLE_ITEM);
        assertArrayEquals(new Long[] { 40L }, itemRb.rowIds());
        assertArrayEquals(new Short[] { (short) 1 }, itemRb.states());

        RollbackInsertCall eiRb = rollbackInserts.get(PostgresRollbackState.TABLE_ENTITY_INTERACTION);
        assertArrayEquals(new Long[] { 50L }, eiRb.rowIds());
        assertArrayEquals(new Short[] { (short) 1 }, eiRb.states());

        RollbackInsertCall signRb = rollbackInserts.get(PostgresRollbackState.TABLE_SIGN);
        assertArrayEquals(new Long[] { 61L }, signRb.rowIds());
        assertArrayEquals(new Long[] { 1_700_005_500L }, signRb.times());
        assertArrayEquals(new Short[] { (short) 1 }, signRb.states());

        // 3. Sequences synced at the end
        assertTrue(pgStatementSqls.stream().anyMatch(s -> s.contains("setval('hp_block_rowid_seq'")));
        assertTrue(pgStatementSqls.stream().anyMatch(s -> s.contains("setval('hp_sign_rowid_seq'")));
    }

    @Test
    void nativePartitionsMatchPostgresSchemaIntervalsAndNamesExactly() throws SQLException {
        long now = 1_700_000_000L;
        PostgresSchema.SchemaOptions options = PostgresSchema.SchemaOptions.defaults(true);

        // Collect all partition DDL statements that PostgresSchema creates around `now`
        Set<String> schemaPartitions = new HashSet<>(PostgresSchema.buildNativePartitionStatements("hp_", now, options));

        // Verify Migrator's ensureNativePartitions generates the EXACT same DDL for every event table
        for (String table : PostgresSchema.ALL_EVENT_TABLES) {
            Connection pg = mock(Connection.class);
            Statement stmt = mock(Statement.class);
            when(pg.createStatement()).thenReturn(stmt);
            List<String> created = new ArrayList<>();
            when(stmt.execute(anyString())).thenAnswer(inv -> {
                created.add(inv.getArgument(0));
                return false;
            });

            MysqlToPostgresMigrator.ensureNativePartitions(pg, "hp_", table, false, now, now + 86_400L);
            assertFalse(created.isEmpty(), "Expected partitions for table " + table);
            for (String ddl : created) {
                assertTrue(schemaPartitions.contains(ddl),
                        "Migrator partition DDL must match PostgresSchema exactly (zero overlap) for " + table + ": " + ddl);
            }

            // Verify step interval matches PostgresSchema.chunkIntervalSecondsForTable
            long expectedStep = PostgresSchema.chunkIntervalSecondsForTable(table, options);
            long expectedStart = Math.floorDiv(now, expectedStep) * expectedStep;
            String expectedName = PostgresSchema.partitionName("hp_" + table, expectedStart);
            assertTrue(created.get(0).contains(expectedName + " PARTITION OF hp_" + table
                    + " FOR VALUES FROM (" + expectedStart + ") TO (" + (expectedStart + expectedStep) + ")"), created.get(0));
        }

        // Verify TimescaleDB mode is a no-op
        Connection tsPg = mock(Connection.class);
        MysqlToPostgresMigrator.ensureNativePartitions(tsPg, "hp_", "block", true, now, now + 86_400L);
    }

    @Test
    void syncSequencesResetsSharedHiLoCache() throws SQLException {
        // Populate sharedHiLo() with a cached block sequence range [1..1000]
        PostgresHiLoSequence shared = PostgresCopyWriteBatch.sharedHiLo();
        shared.reset();

        String seq = PostgresHiLoSequence.sequenceName("hp_", "block");
        AtomicInteger fetches = new AtomicInteger(0);
        PostgresHiLoSequence.NextValFetcher fetcher = ignored -> fetches.incrementAndGet() == 1 ? 1000L : 50_000L;

        assertEquals(1L, shared.nextId(seq, fetcher));
        assertEquals(2L, shared.nextId(seq, fetcher)); // served from in-memory cache
        assertEquals(1, fetches.get());

        // Run syncSequences -> must reset sharedHiLo() so next allocation queries DB again
        Connection syncPg = mock(Connection.class);
        Statement syncStmt = mock(Statement.class);
        when(syncPg.createStatement()).thenReturn(syncStmt);
        when(syncStmt.execute(anyString())).thenReturn(false);

        MysqlToPostgresMigrator.syncSequences(syncPg, "hp_");

        assertEquals(49_001L, shared.nextId(seq, fetcher),
                "syncSequences must reset sharedHiLo() so live writes immediately see post-migration sequence values");
        assertEquals(2, fetches.get());
        shared.reset();
    }

    @Test
    void migratorPreservesLargeYCoordinatesLosslesslyAndClampsLegacySmallIntTables() throws Exception {
        try {
            // 1. INTEGER target: y = 188946 and y = -50000 migrate losslessly via ?::int[] (session, block) and setInt (sign)
            Connection mysql = mock(Connection.class);
            Connection pg = mock(Connection.class);
            when(pg.getAutoCommit()).thenReturn(true);

            Set<String> presentTables = Set.of("co_block", "co_sign", "co_session");
            Set<String> presentColumns = Set.of("co_block.blockdata", "co_sign.waxed", "co_sign.rolled_back");
            when(mysql.prepareStatement(anyString())).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                PreparedStatement ps = mock(PreparedStatement.class);
                if (sql.contains("information_schema.tables")) {
                    String[] boundTable = new String[1];
                    doAnswer(a -> { boundTable[0] = a.getArgument(1); return null; }).when(ps).setString(anyInt(), anyString());
                    when(ps.executeQuery()).thenAnswer(q -> singleRowBooleanResultSet(presentTables.contains(boundTable[0])));
                    return ps;
                }
                if (sql.contains("information_schema.columns")) {
                    String[] bound = new String[2];
                    doAnswer(a -> { bound[(int) a.getArgument(0) - 1] = a.getArgument(1); return null; }).when(ps).setString(anyInt(), anyString());
                    when(ps.executeQuery()).thenAnswer(q -> singleRowBooleanResultSet(presentColumns.contains(bound[0] + "." + bound[1])));
                    return ps;
                }
                if (sql.contains("FROM co_block ")) {
                    ResultSet rs = rowsResultSet(List.<Object[]>of(
                            new Object[] { 10L, 1_700_000_100L, 1, (short) 1, 10, 188_946, 20, 1, 0, null, null, (short) 1, (short) 0 }
                    ));
                    when(ps.executeQuery()).thenReturn(rs);
                    return ps;
                }
                if (sql.contains("FROM co_sign ")) {
                    ResultSet rs = rowsResultSet(List.<Object[]>of(
                            new Object[] { 60L, 1_700_005_000L, 1, (short) 1, 3, 188_946, 4, (short) 1, 0, 0, (short) 0, (short) 0, (short) 0,
                                    "a", "b", "c", "d", null, null, null, null, (short) 0 }
                    ));
                    when(ps.executeQuery()).thenReturn(rs);
                    return ps;
                }
                if (sql.contains("FROM co_session ")) {
                    ResultSet rs = rowsResultSet(List.of(
                            new Object[] { 70L, 1_700_006_000L, 1, (short) 1, 5, 188_946, 6, (short) 1 },
                            new Object[] { 71L, 1_700_006_100L, 1, (short) 1, 5, -50_000, 6, (short) 0 }
                    ));
                    when(ps.executeQuery()).thenReturn(rs);
                    return ps;
                }
                ResultSet emptyRs = rowsResultSet(List.of());
                when(ps.executeQuery()).thenReturn(emptyRs);
                return ps;
            });

            Statement pgStmt = mock(Statement.class);
            ResultSet emptyLegacyRs = mock(ResultSet.class);
            when(emptyLegacyRs.next()).thenReturn(false);
            when(pg.createStatement()).thenReturn(pgStmt);
            when(pgStmt.executeQuery(anyString())).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                return sql.contains("t.typname = 'int2'") ? emptyLegacyRs : null;
            });
            when(pg.createArrayOf(anyString(), any(Object[].class))).thenAnswer(inv -> {
                Array arr = mock(Array.class);
                when(arr.getBaseTypeName()).thenReturn(inv.getArgument(0));
                when(arr.getArray()).thenReturn(inv.getArgument(1));
                return arr;
            });

            Map<String, String> insertSqlByTable = new HashMap<>();
            Map<String, Object[]> yArrayByTable = new HashMap<>();
            Map<String, String> yArrayTypeByTable = new HashMap<>();
            AtomicInteger signYBound = new AtomicInteger();

            when(pg.prepareStatement(anyString())).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                PreparedStatement ps = mock(PreparedStatement.class);
                String matchedTable = sql.startsWith("INSERT INTO hp_session ") ? "session"
                        : sql.startsWith("INSERT INTO hp_block ") ? "block"
                        : sql.startsWith("INSERT INTO hp_sign ") ? "sign" : null;
                if (matchedTable != null) {
                    insertSqlByTable.put(matchedTable, sql);
                    doAnswer(a -> {
                        if ((int) a.getArgument(0) == 6) {
                            Array arr = a.getArgument(1);
                            yArrayTypeByTable.put(matchedTable, arr.getBaseTypeName());
                            yArrayByTable.put(matchedTable, (Object[]) arr.getArray());
                        }
                        return null;
                    }).when(ps).setArray(anyInt(), any(Array.class));
                    if ("sign".equals(matchedTable)) {
                        doAnswer(a -> {
                            if ((int) a.getArgument(0) == 6) {
                                signYBound.set(a.getArgument(1));
                            }
                            return null;
                        }).when(ps).setInt(anyInt(), anyInt());
                    }
                }
                when(ps.executeUpdate()).thenReturn(1);
                when(ps.executeBatch()).thenReturn(new int[] { 1 });
                return ps;
            });

            MysqlToPostgresMigrator.Options noneOpts = new MysqlToPostgresMigrator.Options(
                    "co_", 0L, MysqlToPostgresMigrator.FilterMode.NONE, 500, null);
            MysqlToPostgresMigrator.execute(mysql, pg, "hp_", true, noneOpts, null);

            assertTrue(insertSqlByTable.get("session").contains("?::smallint[], ?::int[], ?::int[], ?::int[], ?::smallint[]"), insertSqlByTable.get("session"));
            assertEquals("int4", yArrayTypeByTable.get("session"));
            assertArrayEquals(new Integer[] { 188_946, -50_000 }, yArrayByTable.get("session"));
            assertEquals("int4", yArrayTypeByTable.get("block"));
            assertArrayEquals(new Integer[] { 188_946 }, yArrayByTable.get("block"));
            assertEquals(188_946, signYBound.get());

            // 2. Legacy SMALLINT target on hp_session (detected via pg_attribute): clamps to [-32768, 32767] with int2[]
            ResultSet legacySessionRs = mock(ResultSet.class);
            when(legacySessionRs.next()).thenReturn(true, false);
            when(legacySessionRs.getString(1)).thenReturn("hp_session");
            when(pgStmt.executeQuery(anyString())).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                return sql.contains("t.typname = 'int2'") ? legacySessionRs : null;
            });
            insertSqlByTable.clear();
            yArrayByTable.clear();
            yArrayTypeByTable.clear();

            MysqlToPostgresMigrator.execute(mysql, pg, "hp_", true, noneOpts, null);

            assertTrue(insertSqlByTable.get("session").contains("?::smallint[], ?::int[], ?::smallint[], ?::int[], ?::smallint[]"), insertSqlByTable.get("session"));
            assertEquals("int2", yArrayTypeByTable.get("session"));
            assertArrayEquals(new Short[] { Short.MAX_VALUE, Short.MIN_VALUE }, yArrayByTable.get("session"));
            // Uncompressed hp_block still uses int4 losslessly
            assertEquals("int4", yArrayTypeByTable.get("block"));
            assertArrayEquals(new Integer[] { 188_946 }, yArrayByTable.get("block"));
        }
        finally {
            PostgresSchema.clearLegacySmallIntYCacheForTesting();
        }
    }

    private static ResultSet singleRowBooleanResultSet(boolean present) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        AtomicInteger calls = new AtomicInteger(0);
        when(rs.next()).thenAnswer(inv -> calls.getAndIncrement() == 0 && present);
        return rs;
    }

    private static ResultSet rowsResultSet(List<Object[]> rows) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        AtomicInteger idx = new AtomicInteger(-1);
        when(rs.next()).thenAnswer(inv -> idx.incrementAndGet() < rows.size());
        when(rs.getLong(anyInt())).thenAnswer(inv -> ((Number) rows.get(idx.get())[(int) inv.getArgument(0) - 1]).longValue());
        when(rs.getInt(anyInt())).thenAnswer(inv -> ((Number) rows.get(idx.get())[(int) inv.getArgument(0) - 1]).intValue());
        when(rs.getShort(anyInt())).thenAnswer(inv -> ((Number) rows.get(idx.get())[(int) inv.getArgument(0) - 1]).shortValue());
        when(rs.getBytes(anyInt())).thenAnswer(inv -> (byte[]) rows.get(idx.get())[(int) inv.getArgument(0) - 1]);
        when(rs.getString(anyInt())).thenAnswer(inv -> (String) rows.get(idx.get())[(int) inv.getArgument(0) - 1]);
        return rs;
    }
}
