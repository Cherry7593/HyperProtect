package net.coreprotect.database;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.bukkit.Location;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupPage;
import net.coreprotect.model.lookup.LookupRollbackState;

class PostgresLookupOptimizationTest {

    private static final TablePrefix PREFIX = TablePrefix.of("hp_");
    private static final Integer[] RADIUS_5 = new Integer[] { 5, 100, 110, 60, 70, 200, 210 };

    private record SpawnRow(int rowId, Long blockRowId, Long time) {}

    private record MockEntitySpawnDb(Connection connection, List<String> preparedSqls, List<List<Object>> boundParams) {}

    @AfterEach
    void tearDown() {
        LookupRaw.setPostgresRollbackStateTableEnabled(true);
        ConfigHandler.playerIdCache.remove("pg_opt_actor");
        ConfigHandler.playerIdCacheReversed.remove(77);
    }

    private static MockEntitySpawnDb mockSpawnConnection(List<SpawnRow> rows) throws SQLException {
        Connection conn = mock(Connection.class);
        List<String> sqls = new ArrayList<>();
        List<List<Object>> allParams = new ArrayList<>();

        when(conn.createArrayOf(anyString(), any(Object[].class))).thenAnswer(inv -> {
            Array arr = mock(Array.class);
            when(arr.getBaseTypeName()).thenReturn(inv.getArgument(0));
            when(arr.getArray()).thenReturn(inv.getArgument(1));
            return arr;
        });

        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            sqls.add(sql);
            List<Object> params = new ArrayList<>();
            allParams.add(params);

            PreparedStatement ps = mock(PreparedStatement.class);
            org.mockito.stubbing.Answer<Void> recordParam = pInv -> {
                int idx = pInv.getArgument(0);
                while (params.size() < idx) {
                    params.add(null);
                }
                params.set(idx - 1, pInv.getArgument(1));
                return null;
            };
            org.mockito.Mockito.doAnswer(recordParam).when(ps).setInt(anyInt(), anyInt());
            org.mockito.Mockito.doAnswer(recordParam).when(ps).setLong(anyInt(), org.mockito.ArgumentMatchers.anyLong());
            org.mockito.Mockito.doAnswer(recordParam).when(ps).setShort(anyInt(), org.mockito.ArgumentMatchers.anyShort());
            org.mockito.Mockito.doAnswer(recordParam).when(ps).setString(anyInt(), anyString());
            org.mockito.Mockito.doAnswer(recordParam).when(ps).setObject(anyInt(), any());
            org.mockito.Mockito.doAnswer(recordParam).when(ps).setArray(anyInt(), any(Array.class));

            ResultSet rs = mock(ResultSet.class);
            AtomicInteger cursor = new AtomicInteger(-1);
            boolean[] lastWasNull = { false };
            when(rs.next()).thenAnswer(rInv -> cursor.incrementAndGet() < rows.size());
            when(rs.getInt("rowid")).thenAnswer(rInv -> {
                lastWasNull[0] = false;
                return rows.get(cursor.get()).rowId();
            });
            when(rs.getLong("block_rowid")).thenAnswer(rInv -> {
                Long val = rows.get(cursor.get()).blockRowId();
                lastWasNull[0] = (val == null);
                return val == null ? 0L : val.longValue();
            });
            when(rs.getLong("time")).thenAnswer(rInv -> {
                Long val = rows.get(cursor.get()).time();
                lastWasNull[0] = (val == null);
                return val == null ? 0L : val.longValue();
            });
            when(rs.wasNull()).thenAnswer(rInv -> lastWasNull[0]);
            when(ps.executeQuery()).thenReturn(rs);
            return ps;
        });

        return new MockEntitySpawnDb(conn, sqls, allParams);
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    @Test
    void nearLookupWithZeroEntitySpawnsSkipsBlockArm2AndEliminatesOrSubqueries() throws Exception {
        MockEntitySpawnDb db = mockSpawnConnection(List.of());

        LookupRaw.BoundSql bound = LookupRaw.buildLookupSql(
                db.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 5, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        // Pre-resolution ran once against hp_entity_spawn with LIMIT 501
        assertEquals(1, db.preparedSqls().size());
        String preSql = db.preparedSqls().get(0);
        assertTrue(preSql.startsWith("SELECT rowid, block_rowid, time FROM hp_entity_spawn WHERE ("), preSql);
        assertTrue(preSql.endsWith(" LIMIT ?"), preSql);
        assertEquals(LookupRaw.ENTITY_SPAWN_PRERESOLVE_LIMIT + 1, db.boundParams().get(0).getLast());

        String sql = bound.sql();
        // Zero embedded hp_entity_spawn subqueries!
        assertFalse(sql.contains("hp_entity_spawn"), "Should not embed entity_spawn subquery when 0 rows matched: " + sql);
        // Only ONE hp_block_read arm (Arm 2 completely skipped!)
        assertEquals(1, countOccurrences(sql, "FROM hp_block_read"), sql);
        assertFalse(sql.contains("coreprotect_block"), sql);
        // Only ONE hp_entity_container_read arm and ONE hp_entity_interaction arm — ZERO OR!
        assertEquals(1, countOccurrences(sql, "FROM hp_entity_container_read"), sql);
        assertEquals(1, countOccurrences(sql, "FROM hp_entity_interaction"), sql);
        assertFalse(sql.contains(" OR "), "Spatial lookup with 0 entities must contain zero OR clauses: " + sql);
        // Hypercore grid_x/grid_z pushdown preserved on all 4 large tables (block, container, entity_container, item)
        assertEquals(4, countOccurrences(sql, "grid_x BETWEEN ? AND ? AND grid_z BETWEEN ? AND ?"), sql);
        // Outer rollback state join preserved
        assertTrue(sql.contains("LEFT JOIN hp_rollback_state rs ON rs.table_id = q.rs_table_id AND rs.event_rowid = q.id"), sql);
    }

    @Test
    void nearLookupWithMatchedEntitySpawnsUsesExactRowIdTimePruningAndUnionAllArms() throws Exception {
        MockEntitySpawnDb db = mockSpawnConnection(List.of(
                new SpawnRow(101, 50001L, 1700001000L),
                new SpawnRow(102, 50002L, 1700002500L)
        ));

        LookupRaw.BoundSql bound = LookupRaw.buildLookupSql(
                db.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 5, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        String sql = bound.sql();
        // Zero embedded hp_entity_spawn subqueries!
        assertFalse(sql.contains("hp_entity_spawn"), sql);
        assertFalse(sql.contains(" OR "), "Must split into UNION ALL instead of OR: " + sql);
        assertFalse(sql.contains("coreprotect_block"), "PG should emit direct UNION ALL arms, not wrapped subquery: " + sql);

        // 2 direct hp_block_read arms: Arm 1 spatial, Arm 2 exact rowid = ANY(?::bigint[]) AND time BETWEEN ? AND ?
        assertEquals(2, countOccurrences(sql, "FROM hp_block_read"), sql);
        assertTrue(sql.contains("action = ? AND rowid = ANY(?::bigint[]) AND time BETWEEN ? AND ? AND NOT ("), sql);

        // 2 direct hp_entity_container_read arms + 2 direct hp_entity_interaction arms with time lower bound
        assertEquals(2, countOccurrences(sql, "FROM hp_entity_container_read"), sql);
        assertEquals(2, countOccurrences(sql, "FROM hp_entity_interaction"), sql);
        assertEquals(2, countOccurrences(sql, "entity_spawn_rowid = ANY(?::int[]) AND time >= ? AND NOT ("), sql);

        // Every arm pushes down ORDER BY time DESC, id DESC LIMIT ?
        // 2 block + 1 container + 2 entity_container + 1 item + 2 entity_interaction = 8 inner LIMITs
        assertEquals(8, countOccurrences(sql, "ORDER BY time DESC, id DESC LIMIT ?"), sql);

        // Verify bound parameter arrays and ±1s safe min/max time bounds for Arm 2
        List<Object> params = bound.parameters();
        boolean foundBlockIds = false;
        boolean foundEntityIds = false;
        for (int i = 0; i < params.size(); i++) {
            Object p = params.get(i);
            if (p instanceof LookupRaw.ArrayParam arr) {
                if ("int8".equals(arr.sqlTypeName())) {
                    assertArrayEquals(new Object[] { 50001L, 50002L }, arr.elements());
                    assertEquals(1700000999L, params.get(i + 1));
                    assertEquals(1700002501L, params.get(i + 2));
                    foundBlockIds = true;
                }
                else if ("int4".equals(arr.sqlTypeName()) && arr.elements().length == 2
                        && Integer.valueOf(101).equals(arr.elements()[0])) {
                    assertArrayEquals(new Object[] { 101, 102 }, arr.elements());
                    assertEquals(1700000999L, params.get(i + 1));
                    foundEntityIds = true;
                }
            }
        }
        assertTrue(foundBlockIds, "Expected int8 block_rowid array with exact time BETWEEN bounds");
        assertTrue(foundEntityIds, "Expected int4 entity_spawn_rowid array");
    }

    @Test
    void nullBlockRowIdsSkipBlockArm2WhilePreservingEntityContainerAndInteractionMatching() throws Exception {
        // Case A: All matched entity_spawn rows have block_rowid IS NULL
        MockEntitySpawnDb allNullDb = mockSpawnConnection(List.of(
                new SpawnRow(201, null, 1700001000L),
                new SpawnRow(202, null, 1700002000L)
        ));

        LookupRaw.BoundSql allNullSql = LookupRaw.buildLookupSql(
                allNullDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 5, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertEquals(1, countOccurrences(allNullSql.sql(), "FROM hp_block_read"), allNullSql.sql());
        assertEquals(2, countOccurrences(allNullSql.sql(), "FROM hp_entity_container_read"), allNullSql.sql());
        assertEquals(2, countOccurrences(allNullSql.sql(), "FROM hp_entity_interaction"), allNullSql.sql());
        assertFalse(allNullSql.sql().contains("hp_entity_spawn"), allNullSql.sql());

        // Case B: Mixed (1 non-null block_rowid + 1 null block_rowid)
        MockEntitySpawnDb mixedDb = mockSpawnConnection(List.of(
                new SpawnRow(301, 90001L, 1700005555L),
                new SpawnRow(302, null, 1700009999L)
        ));

        LookupRaw.BoundSql mixedSql = LookupRaw.buildLookupSql(
                mixedDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 5, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertEquals(2, countOccurrences(mixedSql.sql(), "FROM hp_block_read"), mixedSql.sql());
        assertTrue(mixedSql.sql().contains("action = ? AND rowid = ? AND time BETWEEN ? AND ? AND NOT ("), mixedSql.sql());
        assertTrue(mixedSql.parameters().contains(90001L));
        assertTrue(mixedSql.parameters().contains(1700005554L));
        assertTrue(mixedSql.parameters().contains(1700005556L));
        assertFalse(mixedSql.parameters().contains(1700009999L), "Null block_rowid row time must not widen block Arm 2 time range");
        assertEquals(2, countOccurrences(mixedSql.sql(), "entity_spawn_rowid = ANY(?::int[]) AND time >= ? AND NOT ("), mixedSql.sql());
    }

    @Test
    void nullConnectionAndOverflowGracefullyFallBackToSubqueryWithoutOr() throws Exception {
        // Fallback 1: connection == null
        LookupRaw.BoundSql nullConnSql = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 5, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertTrue(nullConnSql.sql().contains("FROM hp_entity_spawn"), nullConnSql.sql());
        assertEquals(2, countOccurrences(nullConnSql.sql(), "FROM hp_block_read"), nullConnSql.sql());
        assertEquals(2, countOccurrences(nullConnSql.sql(), "FROM hp_entity_container_read"), nullConnSql.sql());
        assertEquals(2, countOccurrences(nullConnSql.sql(), "FROM hp_entity_interaction"), nullConnSql.sql());
        assertFalse(nullConnSql.sql().contains(" OR entity_spawn_rowid IN"), "PG fallback must still avoid OR: " + nullConnSql.sql());

        // Fallback 2: > 500 rows returned by pre-resolution query
        List<SpawnRow> overflowRows = new ArrayList<>(LookupRaw.ENTITY_SPAWN_PRERESOLVE_LIMIT + 1);
        for (int i = 1; i <= LookupRaw.ENTITY_SPAWN_PRERESOLVE_LIMIT + 1; i++) {
            overflowRows.add(new SpawnRow(i, 10000L + i, 1700000000L + i));
        }
        MockEntitySpawnDb overflowDb = mockSpawnConnection(overflowRows);

        LookupRaw.BoundSql overflowSql = LookupRaw.buildLookupSql(
                overflowDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 5, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertTrue(overflowSql.sql().contains("FROM hp_entity_spawn"), overflowSql.sql());
        assertEquals(2, countOccurrences(overflowSql.sql(), "FROM hp_entity_container_read"), overflowSql.sql());
        assertFalse(overflowSql.sql().contains(" OR entity_spawn_rowid IN"), overflowSql.sql());
    }

    @Test
    void loadedEntityUuidsBindAsNativePostgresUuidAndMysqlVarchar() throws Exception {
        UUID u1 = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID u2 = UUID.fromString("22222222-2222-2222-2222-222222222222");
        UUID c1 = UUID.fromString("33333333-3333-3333-3333-333333333333");
        Set<UUID> inside = new LinkedHashSet<>(List.of(u1, u2));
        Set<UUID> candidates = Set.of(c1);

        // PG pre-resolution query binds native UUID / uuid[]
        MockEntitySpawnDb db = mockSpawnConnection(List.of());
        LookupRaw.buildLookupSql(
                db.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(inside, candidates),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 5, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertEquals(1, db.preparedSqls().size());
        String preSql = db.preparedSqls().get(0);
        assertTrue(preSql.contains("uuid <> ?"), preSql);
        assertTrue(preSql.contains("uuid = ANY(?::uuid[])"), preSql);
        assertFalse(preSql.contains("::text[]"), preSql);
        assertTrue(db.boundParams().get(0).contains(c1), "Single candidate UUID must bind as UUID object");

        // MySQL keeps string IN (?,?) without PG casts
        LookupRaw.BoundSql mysqlSql = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(inside, candidates),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 5, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.MYSQL);

        assertTrue(mysqlSql.sql().contains("uuid IN (?,?)"), mysqlSql.sql());
        assertFalse(mysqlSql.sql().contains("::uuid[]"), mysqlSql.sql());
        assertTrue(mysqlSql.parameters().contains(u1.toString()));
        assertTrue(mysqlSql.parameters().contains(c1.toString()));
    }

    @Test
    void countAndSummaryQueriesUseBaseHypertablesWithoutReadViewsOrMetadataColumns() throws Exception {
        MockEntitySpawnDb countDb = mockSpawnConnection(List.of());
        LookupRaw.BoundSql countSql = LookupRaw.buildLookupSql(
                countDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.COUNT, -1, -1, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertFalse(countSql.sql().contains("_read"), "COUNT must query base tables, not _read views: " + countSql.sql());
        assertFalse(countSql.sql().contains("hp_entity_spawn"), countSql.sql());
        assertFalse(countSql.sql().contains(" OR "), countSql.sql());
        assertTrue(countSql.sql().contains("FROM hp_block "), countSql.sql());
        assertTrue(countSql.sql().contains("FROM hp_container "), countSql.sql());
        assertTrue(countSql.sql().contains("FROM hp_entity_container "), countSql.sql());
        assertTrue(countSql.sql().contains("FROM hp_item "), countSql.sql());
        assertTrue(countSql.sql().contains("FROM hp_entity_interaction "), countSql.sql());
        assertTrue(countSql.parameters().contains(LookupRaw.COUNT_CAP + 1));

        // SUMMARY mode: uses base tables, projects ONLY user/type/amount/action (no meta/metadata/blockdata),
        // and skips hp_block entity_spawn pre-resolution on block-only summary!
        MockEntitySpawnDb blockSummaryDb = mockSpawnConnection(List.of());
        LookupRaw.BoundSql blockSummarySql = LookupRaw.buildLookupSql(
                blockSummaryDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.SUMMARY_PAGE, 0, 10, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertEquals(0, blockSummaryDb.preparedSqls().size(), "Block-only summary should not query hp_entity_spawn");
        assertFalse(blockSummarySql.sql().contains("_read"), blockSummarySql.sql());
        assertFalse(blockSummarySql.sql().contains("metadata"), blockSummarySql.sql());
        assertFalse(blockSummarySql.sql().contains("blockdata"), blockSummarySql.sql());
        assertTrue(blockSummarySql.sql().contains("FROM hp_block "), blockSummarySql.sql());

        // Full SUMMARY (all actions): uses base tables and slim columns across all 4 tables
        MockEntitySpawnDb allSummaryDb = mockSpawnConnection(List.of());
        LookupRaw.BoundSql allSummarySql = LookupRaw.buildLookupSql(
                allSummaryDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.SUMMARY, 0, 10, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertFalse(allSummarySql.sql().contains("_read"), allSummarySql.sql());
        assertFalse(allSummarySql.sql().contains("metadata"), allSummarySql.sql());
        assertFalse(allSummarySql.sql().contains("meta as"), allSummarySql.sql());
        assertFalse(allSummarySql.sql().contains("hp_entity_interaction"), "Summary never includes entity_interaction");
    }

    @Test
    void rollbackPreservesExactSemanticsForZeroAndMatchedEntities() throws Exception {
        // 0 entities in rollback mode: block keeps action <> 4 (ENTITY_SPAWN), entity_container short-circuits to 1=0
        MockEntitySpawnDb emptyDb = mockSpawnConnection(List.of());
        LookupRaw.BoundSql blockRollbackEmpty = LookupRaw.buildLookupSql(
                emptyDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE, LookupActions.ENTITY_SPAWN),
                EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 1700000000L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, -1, -1, true, false, null, LookupRollbackState.NOT_ROLLED_BACK, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertEquals(1, countOccurrences(blockRollbackEmpty.sql(), "FROM hp_block_read"), blockRollbackEmpty.sql());
        assertTrue(blockRollbackEmpty.sql().contains("AND action <> ?"), blockRollbackEmpty.sql());
        assertFalse(blockRollbackEmpty.sql().contains("hp_entity_spawn"), blockRollbackEmpty.sql());

        MockEntitySpawnDb emptyContainerDb = mockSpawnConnection(List.of());
        LookupRaw.BoundSql containerRollbackEmpty = LookupRaw.buildLookupSql(
                emptyContainerDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.CONTAINER), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 1700000000L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, -1, -1, true, false, null, LookupRollbackState.NOT_ROLLED_BACK, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertTrue(containerRollbackEmpty.sql().contains("FROM hp_entity_container_read WHERE 1=0"), containerRollbackEmpty.sql());

        // 1 entity matched in rollback mode: block splits with action <> 4 vs action = 4 AND rowid = ? AND time BETWEEN ? AND ? (NO NOT(spatial))
        MockEntitySpawnDb oneEntityDb = mockSpawnConnection(List.of(new SpawnRow(55, 88888L, 1700001234L)));
        LookupRaw.BoundSql blockRollbackOne = LookupRaw.buildLookupSql(
                oneEntityDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE, LookupActions.ENTITY_SPAWN),
                EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 1700000000L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, -1, -1, true, false, null, LookupRollbackState.NOT_ROLLED_BACK, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertEquals(2, countOccurrences(blockRollbackOne.sql(), "FROM hp_block_read"), blockRollbackOne.sql());
        assertTrue(blockRollbackOne.sql().contains("action = ? AND rowid = ? AND time BETWEEN ? AND ?"), blockRollbackOne.sql());
        assertFalse(blockRollbackOne.sql().contains("AND NOT ("), "Rollback Arm 2 must not exclude originalLocation: " + blockRollbackOne.sql());
    }

    @Test
    void userFilteredSpatialBlockLookupWithKeysetCursorSplitsCleanlyOnPostgres() throws Exception {
        ConfigHandler.playerIdCache.put("pg_opt_actor", 77);
        MockEntitySpawnDb db = mockSpawnConnection(List.of(
                new SpawnRow(11, 70001L, 1700000100L),
                new SpawnRow(12, 70002L, 1700000200L)
        ));
        LookupCursor cursor = new LookupCursor(2, 10, 1700000500L, 0, 99999L, true);

        LookupRaw.BoundSql bound = LookupRaw.buildLookupSql(
                db.connection(), null, List.of(), List.of("pg_opt_actor"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.ENTITY_SPAWN), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 10, 10, true, true, null, LookupRollbackState.ANY, cursor, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        String sql = bound.sql();
        assertEquals(2, countOccurrences(sql, "FROM hp_block_read"), sql);
        assertEquals(2, countOccurrences(sql, "(time, rowid) < (?, ?)"), "Keyset cursor must push into both split block arms: " + sql);
        assertEquals(3, countOccurrences(sql, "ORDER BY time DESC, id DESC LIMIT ?"),
                "Expected 2 per-arm LIMITs plus 1 outer keyset LIMIT: " + sql);
        assertTrue(sql.contains("LEFT JOIN hp_rollback_state rs ON rs.table_id = ? AND rs.event_rowid = q.id"), sql);
        assertFalse(sql.contains(" OR "), sql);
    }

    @Test
    void inspectContainerEliminatesOrOnPostgres() throws Exception {
        Location singleChest = new Location(null, 10.0, 64.0, 20.0);
        LookupRaw.BoundSql singleSql = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.INSPECT_CONTAINER), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                singleChest, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, false, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertTrue(singleSql.sql().contains("wid = ? AND x = ? AND z = ? AND y = ?"), singleSql.sql());
        assertTrue(singleSql.sql().contains("grid_x BETWEEN ? AND ? AND grid_z BETWEEN ? AND ?"), singleSql.sql());
        assertFalse(singleSql.sql().contains(" OR "), singleSql.sql());

        Location doubleChest = new Location(null, 10.5, 64.0, 20.0);
        LookupRaw.BoundSql doubleSql = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.INSPECT_CONTAINER), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                doubleChest, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, false, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertTrue(doubleSql.sql().contains("wid = ? AND x = ANY(?::int[]) AND z = ? AND y = ?"), doubleSql.sql());
        assertFalse(doubleSql.sql().contains(" OR "), doubleSql.sql());
    }

    @Test
    void mysqlSpatialLookupRetainsLegacyDialectWithoutPostgresPreResolution() throws Exception {
        Connection mockConn = mock(Connection.class);
        LookupRaw.BoundSql mysqlSql = LookupRaw.buildLookupSql(
                mockConn, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 5, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.MYSQL);

        verify(mockConn, never()).prepareStatement(anyString());
        assertTrue(mysqlSql.sql().contains("USE INDEX(PRIMARY)"), mysqlSql.sql());
        assertTrue(mysqlSql.sql().contains("AS coreprotect_block"), mysqlSql.sql());
        assertFalse(mysqlSql.sql().contains("_read"), mysqlSql.sql());
        assertFalse(mysqlSql.sql().contains("grid_x"), mysqlSql.sql());
        assertTrue(mysqlSql.sql().contains("hp_entity_spawn"), mysqlSql.sql());
    }

    @Test
    void timescaleDetailPageProbesRecent24hWindowForSpatialLookupsAndFallsBackWhenSparse() throws Exception {
        DatabaseType prevType = ConfigHandler.databaseType;
        String prevPrefix = ConfigHandler.prefix;
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        ConfigHandler.prefix = "hp_";
        ConfigHandler.playerIdCacheReversed.put(77, "pg_opt_actor");
        try {
            // Case 1: Recent 24h probe returns 5 rows (> page size 4) -> returns immediately without full history scan!
            Connection connHit = mock(Connection.class);
            Statement stmtHit = mock(Statement.class);
            when(stmtHit.getConnection()).thenReturn(connHit);
            when(stmtHit.getQueryTimeout()).thenReturn(20);
            when(connHit.createArrayOf(anyString(), any(Object[].class))).thenAnswer(inv -> mock(Array.class));

            List<String> executedSqlsHit = new ArrayList<>();
            when(connHit.prepareStatement(anyString())).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                executedSqlsHit.add(sql);
                PreparedStatement ps = mock(PreparedStatement.class);
                ResultSet rs = mock(ResultSet.class);
                if (sql.contains("FROM hp_entity_spawn")) {
                    when(rs.next()).thenReturn(false);
                }
                else {
                    AtomicInteger rowNum = new AtomicInteger(0);
                    when(rs.next()).thenAnswer(r -> rowNum.incrementAndGet() <= 5);
                    when(rs.getInt("tbl")).thenReturn(0);
                    when(rs.getLong("id")).thenAnswer(r -> 1000L - rowNum.get());
                    when(rs.getLong("time")).thenAnswer(r -> 1_800_000_000L - rowNum.get());
                    when(rs.getInt("user")).thenReturn(77);
                    when(rs.getInt("action")).thenReturn(LookupActions.BLOCK_PLACE);
                    when(rs.getInt("effective_rolled_back")).thenReturn(0);
                    when(rs.getInt("type")).thenReturn(1);
                    when(rs.getInt("x")).thenReturn(105);
                    when(rs.getInt("y")).thenReturn(64);
                    when(rs.getInt("z")).thenReturn(205);
                    when(rs.getInt("wid")).thenReturn(1);
                    when(rs.getInt("data")).thenReturn(0);
                    when(rs.getInt("amount")).thenReturn(-1);
                    when(rs.getInt("entity_spawn_rowid")).thenReturn(0);
                }
                when(ps.executeQuery()).thenReturn(rs);
                return ps;
            });

            LookupPage hitPage = Lookup.detailPage(
                    stmtHit, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                    List.of(), EntityActionFilter.DEFAULT, List.of(),
                    EntityLookupContext.legacy(Set.of(), Set.of()),
                    null, RADIUS_5, new Long[5], 0L, 0L, 0, 4, true,
                    null, LookupRollbackState.ANY, null, 1, 1);

            assertEquals(4, hitPage.getRows().size());
            assertNotNull(hitPage.getNextCursor());
            // Exactly 1 entity_spawn pre-resolution + 1 bounded 24h probe query (NO fallback full-history scan!)
            long mainQueriesHit = executedSqlsHit.stream().filter(s -> s.contains("FROM hp_block_read")).count();
            assertEquals(1L, mainQueriesHit, "Full 24h probe hit must avoid full-history fallback query");
            assertTrue(executedSqlsHit.stream().filter(s -> s.contains("FROM hp_block_read")).findFirst().orElse("").contains("AND time > ?"),
                    "Spatial probe query must apply time > probeStart for TimescaleDB chunk pruning");

            // Case 2: Recent 24h probe returns 2 rows (<= page size 4) -> seamlessly falls back to full history!
            Connection connMiss = mock(Connection.class);
            Statement stmtMiss = mock(Statement.class);
            when(stmtMiss.getConnection()).thenReturn(connMiss);
            when(stmtMiss.getQueryTimeout()).thenReturn(20);
            when(connMiss.createArrayOf(anyString(), any(Object[].class))).thenAnswer(inv -> mock(Array.class));

            AtomicInteger mainCallCount = new AtomicInteger(0);
            List<String> mainSqlsMiss = new ArrayList<>();
            when(connMiss.prepareStatement(anyString())).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                PreparedStatement ps = mock(PreparedStatement.class);
                ResultSet rs = mock(ResultSet.class);
                if (sql.contains("FROM hp_entity_spawn")) {
                    when(rs.next()).thenReturn(false);
                }
                else {
                    int call = mainCallCount.incrementAndGet();
                    mainSqlsMiss.add(sql);
                    int rowsToReturn = (call == 1) ? 2 : 3;
                    AtomicInteger rowNum = new AtomicInteger(0);
                    when(rs.next()).thenAnswer(r -> rowNum.incrementAndGet() <= rowsToReturn);
                    when(rs.getInt("tbl")).thenReturn(0);
                    when(rs.getLong("id")).thenAnswer(r -> 500L - rowNum.get());
                    when(rs.getLong("time")).thenAnswer(r -> 1_750_000_000L - rowNum.get());
                    when(rs.getInt("user")).thenReturn(77);
                    when(rs.getInt("action")).thenReturn(LookupActions.BLOCK_PLACE);
                    when(rs.getInt("effective_rolled_back")).thenReturn(0);
                    when(rs.getInt("type")).thenReturn(1);
                    when(rs.getInt("x")).thenReturn(105);
                    when(rs.getInt("y")).thenReturn(64);
                    when(rs.getInt("z")).thenReturn(205);
                    when(rs.getInt("wid")).thenReturn(1);
                    when(rs.getInt("data")).thenReturn(0);
                    when(rs.getInt("amount")).thenReturn(-1);
                    when(rs.getInt("entity_spawn_rowid")).thenReturn(0);
                }
                when(ps.executeQuery()).thenReturn(rs);
                return ps;
            });

            LookupPage missPage = Lookup.detailPage(
                    stmtMiss, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                    List.of(), EntityActionFilter.DEFAULT, List.of(),
                    EntityLookupContext.legacy(Set.of(), Set.of()),
                    null, RADIUS_5, new Long[5], 0L, 0L, 0, 4, true,
                    null, LookupRollbackState.ANY, null, 1, 1);

            assertEquals(3, missPage.getRows().size());
            assertEquals(2, mainSqlsMiss.size(), "Sparse 24h probe must fall back to unrestricted history query");
            assertTrue(mainSqlsMiss.get(0).contains("AND time > ?"));
            assertFalse(mainSqlsMiss.get(1).contains("AND time > ?"));
        }
        finally {
            ConfigHandler.databaseType = prevType;
            ConfigHandler.prefix = prevPrefix;
        }
    }
}
