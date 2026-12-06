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
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.coreprotect.command.LookupCommand;
import net.coreprotect.command.lookup.StandardLookupThread;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupPage;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.model.lookup.LookupSummaryPage;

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
        // Zero embedded hp_entity_spawn subqueries and ZERO _read view expansion!
        assertFalse(sql.contains("hp_entity_spawn"), "Should not embed entity_spawn subquery when 0 rows matched: " + sql);
        assertFalse(sql.contains("_read"), "Inner arms must query base hypertables, not _read views: " + sql);
        // Only ONE hp_block arm (Arm 2 completely skipped!)
        assertEquals(1, countOccurrences(sql, "FROM hp_block "), sql);
        assertFalse(sql.contains("coreprotect_block"), sql);
        // Only ONE hp_entity_container arm and ONE hp_entity_interaction arm — ZERO OR!
        assertEquals(1, countOccurrences(sql, "FROM hp_entity_container "), sql);
        assertEquals(1, countOccurrences(sql, "FROM hp_entity_interaction "), sql);
        assertFalse(sql.contains(" OR "), "Spatial lookup with 0 entities must contain zero OR clauses: " + sql);
        // Hypercore grid_x/grid_z exact equality pushdown on all 4 large tables (100..110 -> grid 0, 200..210 -> grid 1)
        assertEquals(4, countOccurrences(sql, "grid_x = ? AND grid_z = ?"), sql);
        assertFalse(sql.contains("grid_x BETWEEN"), sql);
        // Deferred outer item_meta_map and rollback_state joins over final page rows only
        assertTrue(sql.contains("COALESCE(m.data, q.raw_metadata) AS metadata"), sql);
        assertTrue(sql.contains("LEFT JOIN hp_item_meta_map m ON m.id = q.meta_id"), sql);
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
        // Zero embedded hp_entity_spawn subqueries and ZERO _read views!
        assertFalse(sql.contains("hp_entity_spawn"), sql);
        assertFalse(sql.contains("_read"), sql);
        assertFalse(sql.contains(" OR "), "Must split into UNION ALL instead of OR: " + sql);
        assertFalse(sql.contains("coreprotect_block"), "PG should emit direct UNION ALL arms, not wrapped subquery: " + sql);

        // 2 direct hp_block arms: Arm 1 spatial, Arm 2 exact rowid = ANY(?::bigint[]) AND time BETWEEN ? AND ?
        assertEquals(2, countOccurrences(sql, "FROM hp_block "), sql);
        assertTrue(sql.contains("action = ? AND rowid = ANY(?::bigint[]) AND time BETWEEN ? AND ? AND NOT ("), sql);

        // 2 direct hp_entity_container arms + 2 direct hp_entity_interaction arms with time lower bound
        assertEquals(2, countOccurrences(sql, "FROM hp_entity_container "), sql);
        assertEquals(2, countOccurrences(sql, "FROM hp_entity_interaction "), sql);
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

        assertEquals(1, countOccurrences(allNullSql.sql(), "FROM hp_block "), allNullSql.sql());
        assertEquals(2, countOccurrences(allNullSql.sql(), "FROM hp_entity_container "), allNullSql.sql());
        assertEquals(2, countOccurrences(allNullSql.sql(), "FROM hp_entity_interaction "), allNullSql.sql());
        assertFalse(allNullSql.sql().contains("_read"), allNullSql.sql());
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

        assertEquals(2, countOccurrences(mixedSql.sql(), "FROM hp_block "), mixedSql.sql());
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
        assertFalse(nullConnSql.sql().contains("_read"), nullConnSql.sql());
        assertEquals(2, countOccurrences(nullConnSql.sql(), "FROM hp_block "), nullConnSql.sql());
        assertEquals(2, countOccurrences(nullConnSql.sql(), "FROM hp_entity_container "), nullConnSql.sql());
        assertEquals(2, countOccurrences(nullConnSql.sql(), "FROM hp_entity_interaction "), nullConnSql.sql());
        assertFalse(nullConnSql.sql().contains(" OR entity_spawn_rowid IN"), "PG fallback must still avoid OR: " + nullConnSql.sql());

        // Fallback 2: > ENTITY_SPAWN_PRERESOLVE_LIMIT rows returned by pre-resolution query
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
        assertEquals(2, countOccurrences(overflowSql.sql(), "FROM hp_entity_container "), overflowSql.sql());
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

        assertEquals(1, countOccurrences(blockRollbackEmpty.sql(), "FROM hp_block "), blockRollbackEmpty.sql());
        assertFalse(blockRollbackEmpty.sql().contains("_read"), blockRollbackEmpty.sql());
        assertTrue(blockRollbackEmpty.sql().contains("AND action <> ?"), blockRollbackEmpty.sql());
        assertFalse(blockRollbackEmpty.sql().contains("hp_entity_spawn"), blockRollbackEmpty.sql());
        assertTrue(blockRollbackEmpty.sql().contains("LEFT JOIN hp_item_meta_map m ON m.id = q.meta_id"), blockRollbackEmpty.sql());
        assertTrue(blockRollbackEmpty.sql().endsWith("ORDER BY q.time DESC, q.id DESC"), blockRollbackEmpty.sql());

        MockEntitySpawnDb emptyContainerDb = mockSpawnConnection(List.of());
        LookupRaw.BoundSql containerRollbackEmpty = LookupRaw.buildLookupSql(
                emptyContainerDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.CONTAINER), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 1700000000L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, -1, -1, true, false, null, LookupRollbackState.NOT_ROLLED_BACK, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertTrue(containerRollbackEmpty.sql().contains("FROM hp_entity_container WHERE 1=0"), containerRollbackEmpty.sql());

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

        assertEquals(2, countOccurrences(blockRollbackOne.sql(), "FROM hp_block "), blockRollbackOne.sql());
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
        assertEquals(2, countOccurrences(sql, "FROM hp_block "), sql);
        assertFalse(sql.contains("_read"), sql);
        assertEquals(2, countOccurrences(sql, "time <= ? AND (time, rowid) < (?, ?)"),
                "Keyset cursor with scalar time <= ? must push into both split block arms: " + sql);
        assertEquals(3, countOccurrences(sql, "ORDER BY time DESC, id DESC LIMIT ?"),
                "Expected 2 per-arm LIMITs plus 1 outer keyset LIMIT: " + sql);
        assertTrue(sql.contains("COALESCE(m.data, q.raw_metadata) AS meta"), sql);
        assertTrue(sql.contains("LEFT JOIN hp_item_meta_map m ON m.id = q.meta_id"), sql);
        assertTrue(sql.contains("LEFT JOIN hp_rollback_state rs ON rs.table_id = ? AND rs.event_rowid = q.id"), sql);
        assertFalse(sql.contains(" OR "), sql);
    }

    @Test
    void inspectContainerEliminatesOrAndUnnecessaryUnionOnPostgres() throws Exception {
        Location singleChest = new Location(null, 10.0, 64.0, 20.0);
        LookupRaw.BoundSql singleSql = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.INSPECT_CONTAINER), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                singleChest, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, false, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertTrue(singleSql.sql().contains("FROM hp_container WHERE"), singleSql.sql());
        assertFalse(singleSql.sql().contains("_read"), singleSql.sql());
        assertTrue(singleSql.sql().contains("wid = ? AND x = ? AND z = ? AND y = ? AND grid_x = ? AND grid_z = ?"), singleSql.sql());
        assertFalse(singleSql.sql().contains("BETWEEN"), singleSql.sql());
        assertFalse(singleSql.sql().contains(" OR "), singleSql.sql());
        // Single-chest u:#container avoids unnecessary useUnion=true double ORDER BY/LIMIT
        assertEquals(1, countOccurrences(singleSql.sql(), "LIMIT ?"), singleSql.sql());
        assertFalse(singleSql.sql().contains("rs_table_id"), singleSql.sql());
        assertTrue(singleSql.sql().contains("LEFT JOIN hp_rollback_state rs ON rs.table_id = ? AND rs.event_rowid = q.id"), singleSql.sql());

        Location doubleChest = new Location(null, 10.5, 64.0, 20.0);
        LookupRaw.BoundSql doubleSql = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.INSPECT_CONTAINER), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                doubleChest, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, false, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertTrue(doubleSql.sql().contains("wid = ? AND x = ANY(?::int[]) AND z = ? AND y = ? AND grid_x = ? AND grid_z = ?"), doubleSql.sql());
        assertFalse(doubleSql.sql().contains(" OR "), doubleSql.sql());
        assertEquals(1, countOccurrences(doubleSql.sql(), "LIMIT ?"), doubleSql.sql());

        // Single entity container (entityContainerId != null) also avoids unnecessary useUnion=true
        LookupRaw.BoundSql entityChestSql = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.INSPECT_CONTAINER), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                singleChest, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, false, true, 42, LookupRollbackState.ANY, null, 0),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(entityChestSql.sql().contains("FROM hp_entity_container WHERE entity_spawn_rowid = ?"), entityChestSql.sql());
        assertEquals(1, countOccurrences(entityChestSql.sql(), "LIMIT ?"), entityChestSql.sql());
        assertFalse(entityChestSql.sql().contains("rs_table_id"), entityChestSql.sql());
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
            long mainQueriesHit = executedSqlsHit.stream().filter(s -> s.contains("FROM hp_block ")).count();
            assertEquals(1L, mainQueriesHit, "Full 24h probe hit must avoid full-history fallback query");
            assertTrue(executedSqlsHit.stream().filter(s -> s.contains("FROM hp_block ")).findFirst().orElse("").contains("AND time > ?"),
                    "Spatial probe query must apply time > probeStart for TimescaleDB chunk pruning");

            // Case 2: Recent 24h probe returns 2 rows (<= page size 4) -> seamlessly falls back to full history
            // AND reuses pre-resolved entity spawns (only 1 hp_entity_spawn query, NOT 2)!
            Connection connMiss = mock(Connection.class);
            Statement stmtMiss = mock(Statement.class);
            when(stmtMiss.getConnection()).thenReturn(connMiss);
            when(stmtMiss.getQueryTimeout()).thenReturn(20);
            when(connMiss.createArrayOf(anyString(), any(Object[].class))).thenAnswer(inv -> mock(Array.class));

            AtomicInteger mainCallCount = new AtomicInteger(0);
            AtomicInteger spawnCallCount = new AtomicInteger(0);
            List<String> mainSqlsMiss = new ArrayList<>();
            when(connMiss.prepareStatement(anyString())).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                PreparedStatement ps = mock(PreparedStatement.class);
                ResultSet rs = mock(ResultSet.class);
                if (sql.contains("FROM hp_entity_spawn")) {
                    spawnCallCount.incrementAndGet();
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
            assertEquals(1, spawnCallCount.get(), "Probe miss must reuse pre-resolved hp_entity_spawn without re-querying");
            assertTrue(mainSqlsMiss.get(0).contains("AND time > ?"));
            assertFalse(mainSqlsMiss.get(1).contains("AND time > ?"));

            // Case 3: Native PG 17 with direct offset > 0 jump ALSO probes recent window!
            ConfigHandler.databaseType = DatabaseType.POSTGRESQL;
            Connection connPgOffset = mock(Connection.class);
            Statement stmtPgOffset = mock(Statement.class);
            when(stmtPgOffset.getConnection()).thenReturn(connPgOffset);
            when(stmtPgOffset.getQueryTimeout()).thenReturn(20);
            when(connPgOffset.createArrayOf(anyString(), any(Object[].class))).thenAnswer(inv -> mock(Array.class));
            List<String> pgOffsetSqls = new ArrayList<>();
            when(connPgOffset.prepareStatement(anyString())).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                pgOffsetSqls.add(sql);
                PreparedStatement ps = mock(PreparedStatement.class);
                ResultSet rs = mock(ResultSet.class);
                AtomicInteger rowNum = new AtomicInteger(0);
                when(rs.next()).thenAnswer(r -> rowNum.incrementAndGet() <= 5);
                when(rs.getInt("tbl")).thenReturn(0);
                when(rs.getLong("id")).thenAnswer(r -> 2000L - rowNum.get());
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
                when(ps.executeQuery()).thenReturn(rs);
                return ps;
            });

            LookupPage pgOffsetPage = Lookup.detailPage(
                    stmtPgOffset, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                    List.of(), EntityActionFilter.DEFAULT, List.of(),
                    EntityLookupContext.legacy(Set.of(), Set.of()),
                    null, null, new Long[5], 0L, 0L, 12, 4, false,
                    null, LookupRollbackState.ANY, null, 0, 4);

            assertEquals(4, pgOffsetPage.getRows().size());
            assertNotNull(pgOffsetPage.getNextCursor());
            assertEquals(1, pgOffsetSqls.size(), "Native PG 17 offset > 0 probe hit must finish in 1 query");
            assertTrue(pgOffsetSqls.get(0).contains("AND time > ?"), pgOffsetSqls.get(0));
            assertTrue(pgOffsetSqls.get(0).contains("LIMIT ? OFFSET ?"), pgOffsetSqls.get(0));
        }
        finally {
            ConfigHandler.databaseType = prevType;
            ConfigHandler.prefix = prevPrefix;
        }
    }

    @Test
    void globalUnfilteredLookupDropsDuplicateHistoryPageFloorSubquery() throws Exception {
        LookupRaw.BoundSql bound = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 5, false, true, null, LookupRollbackState.ANY, null, 0),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        String sql = bound.sql();
        assertFalse(sql.contains("_read"), "Global lookup must query base hypertables: " + sql);
        assertFalse(sql.contains("SELECT min(h.time)"), "appendHistoryPageFloor duplicate hypertable reference must be removed: " + sql);
        assertEquals(1, countOccurrences(sql, "FROM hp_block "), sql);
        assertEquals(1, countOccurrences(sql, "FROM hp_container "), sql);
        assertEquals(1, countOccurrences(sql, "FROM hp_entity_container "), sql);
        assertEquals(1, countOccurrences(sql, "FROM hp_item "), sql);
        assertEquals(1, countOccurrences(sql, "FROM hp_entity_interaction "), sql);
        assertTrue(sql.contains("LEFT JOIN hp_item_meta_map m ON m.id = q.meta_id"), sql);
        assertTrue(sql.contains("NULL::bigint as meta_id"), "entity_interaction arm must project NULL::bigint as meta_id: " + sql);
    }

    @Test
    void worldOnlyLookupRestrictsEntitySpawnResolutionToCrossWorldMoversOnlyForBlockSpawns() throws Exception {
        // Block-spawn-only world lookup (no entity_container / entity_interaction) restricts to cross-world movers
        MockEntitySpawnDb blockSpawnDb = mockSpawnConnection(List.of());
        LookupRaw.BoundSql blockSpawnWorldLookup = LookupRaw.buildLookupSql(
                blockSpawnDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE, LookupActions.ENTITY_SPAWN),
                EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertEquals(1, blockSpawnDb.preparedSqls().size());
        String blockPreSql = blockSpawnDb.preparedSqls().get(0);
        assertTrue(blockPreSql.contains("current_wid = ? AND wid <> current_wid"),
                "World-only block-spawn lookup must restrict hp_entity_spawn resolution to cross-world movers: " + blockPreSql);
        assertEquals(1, countOccurrences(blockSpawnWorldLookup.sql(), "FROM hp_block "), blockSpawnWorldLookup.sql());
        assertFalse(blockSpawnWorldLookup.sql().contains("hp_near_candidates"), blockSpawnWorldLookup.sql());

        // All-action, container, and interaction world lookups must NOT filter wid <> current_wid
        // so round-trip world-hopping entities (spawned in A -> interacted in B -> returned to A) are not dropped.
        for (List<Integer> actionsWithEntityEvents : List.of(
                List.<Integer>of(),
                List.of(LookupActions.CONTAINER),
                List.of(LookupActions.INTERACTION))) {
            MockEntitySpawnDb entityDb = mockSpawnConnection(List.of());
            LookupRaw.buildLookupSql(
                    entityDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                    actionsWithEntityEvents, EntityActionFilter.DEFAULT, List.of(),
                    EntityLookupContext.legacy(Set.of(), Set.of()),
                    null, null, 0L, 0L,
                    LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, true, true, null, LookupRollbackState.ANY, null, 1),
                    PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

            assertEquals(1, entityDb.preparedSqls().size());
            assertFalse(entityDb.preparedSqls().get(0).contains("wid <> current_wid"),
                    "World-only lookup with entity_container/entity_interaction must not exclude wid == current_wid: " + entityDb.preparedSqls().get(0));
        }

        // Rollback with world-only scope (lookup == false) must NOT restrict to wid <> current_wid because Arm 1 excludes ENTITY_SPAWN
        MockEntitySpawnDb rollbackDb = mockSpawnConnection(List.of());
        LookupRaw.buildLookupSql(
                rollbackDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE, LookupActions.ENTITY_SPAWN),
                EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, null, 1700000000L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, -1, -1, true, false, null, LookupRollbackState.NOT_ROLLED_BACK, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertEquals(1, rollbackDb.preparedSqls().size());
        assertFalse(rollbackDb.preparedSqls().get(0).contains("wid <> current_wid"),
                "World-only rollback must still include same-world entities: " + rollbackDb.preparedSqls().get(0));
    }

    @Test
    void entityContainerLookupAvoidsStandaloneParenthesizedSelectOnMysqlAndZeroSpawnPostgres() throws Exception {
        // MySQL/MariaDB with entityContainerId + world scope must emit plain SELECT (never standalone "(SELECT ... LIMIT ?) ORDER BY ... LIMIT ?")
        LookupRaw.BoundSql mysqlEntityContainer = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.CONTAINER), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, true, true, 42, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.MYSQL);

        String mysqlSql = mysqlEntityContainer.sql();
        assertTrue(mysqlSql.startsWith("SELECT "), "MySQL single entity_container must not emit standalone parenthesized SELECT: " + mysqlSql);
        assertFalse(mysqlSql.contains("UNION ALL"), mysqlSql);
        assertEquals(1, countOccurrences(mysqlSql, "LIMIT ?"), mysqlSql);
        assertTrue(mysqlSql.contains("FROM hp_entity_container WHERE"), mysqlSql);
        assertTrue(mysqlSql.contains("AND entity_spawn_rowid = ?"), mysqlSql);

        // PG with entityContainerId + world scope + 0 matched entity spawns also avoids unnecessary single-arm UNION wrapper
        MockEntitySpawnDb emptyPgDb = mockSpawnConnection(List.of());
        LookupRaw.BoundSql pgZeroSpawn = LookupRaw.buildLookupSql(
                emptyPgDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.CONTAINER), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, true, true, 42, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertFalse(pgZeroSpawn.sql().contains("UNION ALL"), pgZeroSpawn.sql());
        assertEquals(1, countOccurrences(pgZeroSpawn.sql(), "LIMIT ?"), pgZeroSpawn.sql());

        // PG with entityContainerId + spatial scope + matched entity spawns DOES split into 2 UNION ALL arms
        MockEntitySpawnDb matchedPgDb = mockSpawnConnection(List.of(new SpawnRow(42, 50001L, 1700001000L)));
        LookupRaw.BoundSql pgMatched = LookupRaw.buildLookupSql(
                matchedPgDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.CONTAINER), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, true, true, 42, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgMatched.sql().contains("UNION ALL"), pgMatched.sql());
        assertEquals(2, countOccurrences(pgMatched.sql(), "FROM hp_entity_container "), pgMatched.sql());
    }

    @Test
    void rolledBackLookupDrivesFromRollbackStateTableOnPostgres() throws Exception {
        // Single-table block #rolledback with keyset cursor
        LookupCursor cursor = new LookupCursor(2, 10, 1700000500L, 0, 9999L, true);
        LookupRaw.BoundSql blockRolledBack = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.BLOCK_PLACE), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, null, 1700000000L, 1700001000L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 10, 10, false, true, null, LookupRollbackState.ROLLED_BACK, cursor, 0),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        String blockSql = blockRolledBack.sql();
        assertTrue(blockSql.contains("FROM hp_rollback_state rs INNER JOIN hp_block e ON e.time = rs.event_time AND e.rowid = rs.event_rowid WHERE rs.table_id = ? AND rs.rolled_back = ANY(?::smallint[])"), blockSql);
        assertTrue(blockSql.contains("rs.event_time > ?"), blockSql);
        assertTrue(blockSql.contains("rs.event_time <= ?"), blockSql);
        assertTrue(blockSql.contains("rs.event_time <= ? AND (rs.event_time, rs.event_rowid) < (?, ?)"), blockSql);
        assertTrue(blockSql.contains("ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?"), blockSql);
        assertTrue(blockSql.contains("rs.rolled_back as effective_rolled_back"), blockSql);
        assertFalse(blockSql.contains("EXISTS (SELECT 1 FROM hp_rollback_state"), "Driven query must not emit redundant EXISTS: " + blockSql);
        assertFalse(blockSql.contains("LEFT JOIN hp_rollback_state"), "Driven query must not emit redundant outer LEFT JOIN hp_rollback_state: " + blockSql);
        assertTrue(blockSql.contains("LEFT JOIN hp_item_meta_map m ON m.id = q.meta_id"), "Deferred meta join still applies on outer page: " + blockSql);

        // Single-table sign #rolledback needs NO outer wrapper at all
        LookupRaw.BoundSql signRolledBack = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.SIGN), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, false, true, null, LookupRollbackState.ROLLED_BACK, null, 0),
                PREFIX, DatabaseType.POSTGRESQL);

        String signSql = signRolledBack.sql();
        assertTrue(signSql.contains("FROM hp_rollback_state rs INNER JOIN hp_sign e ON e.time = rs.event_time AND e.rowid = rs.event_rowid WHERE rs.table_id = ?"), signSql);
        assertTrue(signSql.contains("ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ? OFFSET ?"), signSql);
        assertFalse(signSql.contains("LEFT JOIN"), signSql);

        // Multi-table UNION #rolledback drives every arm from hp_rollback_state
        LookupRaw.BoundSql unionRolledBack = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, false, true, null, LookupRollbackState.ROLLED_BACK, null, 0),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        String unionSql = unionRolledBack.sql();
        assertEquals(5, countOccurrences(unionSql, "FROM hp_rollback_state rs INNER JOIN "), unionSql);
        assertEquals(5, countOccurrences(unionSql, "ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?"), unionSql);
        assertFalse(unionSql.contains("LEFT JOIN hp_rollback_state"), unionSql);
        assertTrue(unionSql.contains("LEFT JOIN hp_item_meta_map m ON m.id = q.meta_id"), unionSql);
    }

    @Test
    void rollbackNonLookupPathsUseTimeFirstOrderAndAvoidDoubleSortOnPostgres() throws Exception {
        // Unbounded rollback query (limitOffset=-1, limitCount=-1) wrapped with outer joins omits redundant inner ORDER BY
        LookupRaw.BoundSql unboundedRollback = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 1700000000L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, -1, -1, true, false, null, LookupRollbackState.NOT_ROLLED_BACK, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        String unboundedSql = unboundedRollback.sql();
        assertFalse(unboundedSql.contains("ORDER BY rowid DESC"), unboundedSql);
        assertEquals(1, countOccurrences(unboundedSql, "ORDER BY"), "Unbounded wrapped rollback must only sort once in outer query: " + unboundedSql);
        assertTrue(unboundedSql.endsWith("ORDER BY q.time DESC, q.id DESC"), unboundedSql);

        // Paginated #preview (lookup == false with LIMIT) keeps time DESC, rowid DESC inside LIMIT
        LookupRaw.BoundSql previewRollback = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE), EntityActionFilter.NONE, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 1700000000L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 20, true, false, null, LookupRollbackState.NOT_ROLLED_BACK, null, 1),
                PREFIX, DatabaseType.POSTGRESQL);

        assertTrue(previewRollback.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ? OFFSET ?"), previewRollback.sql());
        assertFalse(previewRollback.sql().contains("ORDER BY rowid DESC"), previewRollback.sql());
    }

    @Test
    void globalUnfilteredProbeExcludesSparseActionsFiltersWorldAndContainer() {
        assertTrue(Lookup.isGlobalUnfilteredProbe(List.of(), List.of("#global"), List.of(), List.of(), null, false, 0, null, LookupRollbackState.ANY));
        assertTrue(Lookup.isGlobalUnfilteredProbe(List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE), List.of("#global"), List.of(), List.of(), null, false, 0, null, LookupRollbackState.NOT_ROLLED_BACK));

        assertFalse(Lookup.isGlobalUnfilteredProbe(List.of(LookupActions.ENTITY_KILL), List.of("#global"), List.of(), List.of(), null, false, 0, null, LookupRollbackState.ANY));
        assertFalse(Lookup.isGlobalUnfilteredProbe(List.of(LookupActions.ENTITY_SPAWN), List.of("#global"), List.of(), List.of(), null, false, 0, null, LookupRollbackState.ANY));
        assertFalse(Lookup.isGlobalUnfilteredProbe(List.of(LookupActions.INTERACTION), List.of("#global"), List.of(), List.of(), null, false, 0, null, LookupRollbackState.ANY));
        assertFalse(Lookup.isGlobalUnfilteredProbe(List.of(LookupActions.SIGN), List.of("#global"), List.of(), List.of(), null, false, 0, null, LookupRollbackState.ANY));
        assertFalse(Lookup.isGlobalUnfilteredProbe(List.of(LookupActions.CHAT), List.of("#global"), List.of(), List.of(), null, false, 0, null, LookupRollbackState.ANY));
        assertFalse(Lookup.isGlobalUnfilteredProbe(List.of(LookupActions.COMMAND), List.of("#global"), List.of(), List.of(), null, false, 0, null, LookupRollbackState.ANY));
        assertFalse(Lookup.isGlobalUnfilteredProbe(List.of(LookupActions.SESSION), List.of("#global"), List.of(), List.of(), null, false, 0, null, LookupRollbackState.ANY));
        assertFalse(Lookup.isGlobalUnfilteredProbe(List.of(), List.of("#global"), List.of(), List.of("hello"), null, false, 0, null, LookupRollbackState.ANY));
        assertFalse(Lookup.isGlobalUnfilteredProbe(List.of(), List.of("#global"), List.of(), List.of(), null, false, 1, null, LookupRollbackState.ANY));
        assertFalse(Lookup.isGlobalUnfilteredProbe(List.of(), List.of("#global"), List.of(), List.of(), null, false, 0, 55, LookupRollbackState.ANY));
        assertFalse(Lookup.isGlobalUnfilteredProbe(List.of(), List.of("#container"), List.of(), List.of(), null, false, 0, null, LookupRollbackState.ANY));
        assertFalse(Lookup.isGlobalUnfilteredProbe(List.of(), List.of("#global"), List.of(), List.of(), null, false, 0, null, LookupRollbackState.ROLLED_BACK));
    }

    @Test
    void summaryPushesBlockActionFilterAndComputesWindowCountsOnAllPages() throws Exception {
        MockEntitySpawnDb summaryDb = mockSpawnConnection(List.of());
        LookupRaw.BoundSql page2Summary = LookupRaw.buildLookupSql(
                summaryDb.connection(), null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.DEFAULT, List.of(),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.SUMMARY_PAGE, 8, 8, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        String sql = page2Summary.sql();
        assertTrue(sql.contains("COUNT(*) OVER() AS total_count,SUM(group_rows) OVER() AS total_record_rows"), sql);
        assertTrue(sql.contains("COUNT(*) AS group_rows"), sql);
        assertTrue(sql.contains("LIMIT ? OFFSET ?"), sql);
        // Inner hp_block arm pushes action IN (0, 1) via PG ANY(?::int[])
        int blockArmStart = sql.indexOf("FROM hp_block ");
        int blockArmEnd = sql.indexOf("UNION ALL", blockArmStart);
        String blockArm = sql.substring(blockArmStart, blockArmEnd);
        assertTrue(blockArm.contains("AND action = ANY(?::int[])"), "hp_block summary arm must push action IN (0, 1): " + blockArm);

        // Verify Lookup.performSummaryLookupPage reads both total_count and total_record_rows
        DatabaseType prevType = ConfigHandler.databaseType;
        String prevPrefix = ConfigHandler.prefix;
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        ConfigHandler.prefix = "hp_";
        try {
            Connection conn = mock(Connection.class);
            Statement stmt = mock(Statement.class);
            when(stmt.getConnection()).thenReturn(conn);
            when(stmt.getQueryTimeout()).thenReturn(30);
            when(conn.createArrayOf(anyString(), any(Object[].class))).thenAnswer(inv -> mock(Array.class));
            when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
                PreparedStatement ps = mock(PreparedStatement.class);
                ResultSet rs = mock(ResultSet.class);
                AtomicInteger idx = new AtomicInteger(0);
                when(rs.next()).thenAnswer(r -> idx.incrementAndGet() == 1);
                when(rs.getLong("total_count")).thenReturn(15L);
                when(rs.getLong("total_record_rows")).thenReturn(420L);
                when(rs.getInt("user")).thenReturn(77);
                when(rs.getInt("type")).thenReturn(1);
                when(rs.getLong("removed_amount")).thenReturn(10L);
                when(rs.getLong("placed_amount")).thenReturn(25L);
                when(rs.getLong("amount")).thenReturn(15L);
                when(ps.executeQuery()).thenReturn(rs);
                return ps;
            });

            long[] recordRowsOut = new long[1];
            LookupSummaryPage page = Lookup.performSummaryLookupPage(
                    stmt, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                    List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE), EntityActionFilter.DEFAULT,
                    EntityLookupContext.legacy(Set.of(), Set.of()), null, RADIUS_5, 0L, 0L, 8, 8, true, null,
                    LookupRollbackState.ANY, 1, true, recordRowsOut);

            assertEquals(15L, page.getTotalRows());
            assertEquals(420L, recordRowsOut[0]);
            assertEquals(1, page.getRows().size());
        }
        finally {
            ConfigHandler.databaseType = prevType;
            ConfigHandler.prefix = prevPrefix;
        }
    }

    @Test
    void messageFiltersEmitIndexedPrefixLikeOnPostgresAndKeepSignAndMysqlSemantics() throws Exception {
        // Chat prefix filter <= 64 chars uses LOWER(LEFT(message, 64)) LIKE LOWER(?) ESCAPE '~'
        LookupRaw.BoundSql pgChat = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.CHAT), EntityActionFilter.NONE, List.of("Hello", "-spam"),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, false, true, null, LookupRollbackState.ANY, null, 0),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        assertTrue(pgChat.sql().contains("LOWER(LEFT(message, 64)) LIKE LOWER(?) ESCAPE '~'"), pgChat.sql());
        assertTrue(pgChat.sql().contains("LOWER(LEFT(message, 64)) NOT LIKE LOWER(?) ESCAPE '~'"), pgChat.sql());
        assertFalse(pgChat.sql().contains("ILIKE"), pgChat.sql());
        assertTrue(pgChat.parameters().contains("Hello%"));
        assertTrue(pgChat.parameters().contains("spam%"));

        // > 64-char filter falls back to ILIKE to avoid false negatives
        String longFilter = "x".repeat(70);
        LookupRaw.BoundSql pgLongChat = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.COMMAND), EntityActionFilter.NONE, List.of(longFilter),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, false, true, null, LookupRollbackState.ANY, null, 0),
                PREFIX, DatabaseType.POSTGRESQL);
        assertTrue(pgLongChat.sql().contains("message ILIKE ? ESCAPE '~'"), pgLongChat.sql());

        // Sign keeps ILIKE on line_1..line_8
        LookupRaw.BoundSql pgSign = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.SIGN), EntityActionFilter.NONE, List.of("shop"),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, false, true, null, LookupRollbackState.ANY, null, 0),
                PREFIX, DatabaseType.POSTGRESQL);
        assertTrue(pgSign.sql().contains("line_1 ILIKE ? ESCAPE '~'"), pgSign.sql());

        // MySQL keeps plain message LIKE
        LookupRaw.BoundSql mysqlChat = LookupRaw.buildLookupSql(
                null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.CHAT), EntityActionFilter.NONE, List.of("Hello"),
                EntityLookupContext.legacy(Set.of(), Set.of()),
                null, null, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, false, true, null, LookupRollbackState.ANY, null, 0),
                PREFIX, DatabaseType.MYSQL);
        assertTrue(mysqlChat.sql().contains("message LIKE ? ESCAPE '~'"), mysqlChat.sql());
        assertFalse(mysqlChat.sql().contains("LEFT(message"), mysqlChat.sql());
    }

    @Test
    void mixedBlockAndEntityFilterAddsRedundantTypeUnionAndSignAllowsRollbackState() throws Exception {
        ConfigHandler.materials.put("minecraft:pg_test_stone", 101);
        ConfigHandler.entities.put("creeper", 202);
        try {
            LookupRaw.BoundSql mixedFilter = LookupRaw.buildLookupSql(
                    null, null, List.of(), List.of("#global"),
                    List.of("minecraft:pg_test_stone", EntityType.CREEPER), Map.of(), List.of(),
                    List.of(LookupActions.BLOCK_BREAK, LookupActions.ENTITY_KILL), EntityActionFilter.DEFAULT, List.of(),
                    EntityLookupContext.legacy(Set.of(), Set.of()),
                    null, null, 0L, 0L,
                    LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 10, false, true, null, LookupRollbackState.ANY, null, 0),
                    PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

            String sql = mixedFilter.sql();
            assertTrue(sql.contains("AND type = ANY(?::int[]) AND ((NOT (action = ANY(?::int[])) AND type = ?) OR (action = ANY(?::int[]) AND type = ?))"),
                    "Mixed block+entity b: filter must prepend redundant type = ANY(union) for index/bloom pruning: " + sql);

            // Verify union parameter contains both 101 and 202
            boolean foundUnion = mixedFilter.parameters().stream()
                    .filter(p -> p instanceof LookupRaw.ArrayParam)
                    .map(p -> (LookupRaw.ArrayParam) p)
                    .anyMatch(a -> "int4".equals(a.sqlTypeName())
                            && a.elements().length == 2
                            && Integer.valueOf(101).equals(a.elements()[0])
                            && Integer.valueOf(202).equals(a.elements()[1]));
            assertTrue(foundUnion, "Expected redundant type union int4[] [101, 202]");
        }
        finally {
            ConfigHandler.materials.remove("minecraft:pg_test_stone");
            ConfigHandler.entities.remove("creeper");
        }

        // LookupCommand must allow #rolledback on a:sign while still rejecting #rolledback on a:chat
        List<String> chatMessages = new ArrayList<>();
        CommandSender sender = mock(CommandSender.class);
        Command cmd = mock(Command.class);
        when(cmd.getName()).thenReturn("co");
        when(sender.getName()).thenReturn("tester");
        when(sender.hasPermission(anyString())).thenReturn(true);
        org.mockito.Mockito.doAnswer(inv -> {
            chatMessages.add(inv.getArgument(0, String.class));
            return null;
        }).when(sender).sendMessage(anyString());

        LookupCommand.runCommand(sender, cmd, "co", true, new String[] { "l", "a:chat", "#rolledback" });
        assertFalse(chatMessages.isEmpty());
        assertTrue(chatMessages.get(0).contains("#rolledback"), "a:chat #rolledback must be rejected: " + chatMessages);

        chatMessages.clear();
        // a:sign #rolledback passes line 207 rollbackState check and proceeds to later validation (f:a too short)
        LookupCommand.runCommand(sender, cmd, "co", true, new String[] { "l", "a:sign", "f:a", "#rolledback" });
        assertFalse(chatMessages.isEmpty());
        assertTrue(chatMessages.stream().noneMatch(m -> m.contains("#rolledback")),
                "a:sign #rolledback must NOT be rejected as incompatible action: " + chatMessages);

        chatMessages.clear();
        LookupCommand.runCommand(sender, cmd, "co", true, new String[] { "l", "a:sign", "f:a", "#restored" });
        assertFalse(chatMessages.isEmpty());
        assertTrue(chatMessages.stream().noneMatch(m -> m.contains("#restored")),
                "a:sign #restored must NOT be rejected as incompatible action: " + chatMessages);
    }

    @Test
    void standardLookupDetailSkipsEagerCountOnPostgresAndRetainsBoundedCountOnMysql() {
        AtomicInteger countCalls = new AtomicInteger(0);
        java.util.function.LongSupplier countingSupplier = () -> {
            countCalls.incrementAndGet();
            return 250L;
        };

        // PG Page 1 with hasMore: skips countLookupRows completely, returns lowerBound pageFloor
        StandardLookupThread.DetailTotalResolution pgPage1 = StandardLookupThread.resolveDetailTotal(
                true, true, 5L, 0L, false, countingSupplier);
        assertEquals(0, countCalls.get(), "PG detail Page 1 must skip unbounded countLookupRows");
        assertEquals(5L, pgPage1.rows());
        assertTrue(pgPage1.lowerBound());

        // PG Page 2 with hasMore: advances lowerBound without calling countLookupRows
        StandardLookupThread.DetailTotalResolution pgPage2 = StandardLookupThread.resolveDetailTotal(
                true, true, 9L, pgPage1.rows(), pgPage1.lowerBound(), countingSupplier);
        assertEquals(0, countCalls.get());
        assertEquals(9L, pgPage2.rows());
        assertTrue(pgPage2.lowerBound());

        // PG final page (hasMore == false): becomes exact total
        StandardLookupThread.DetailTotalResolution pgFinal = StandardLookupThread.resolveDetailTotal(
                true, false, 11L, pgPage2.rows(), pgPage2.lowerBound(), countingSupplier);
        assertEquals(0, countCalls.get());
        assertEquals(11L, pgFinal.rows());
        assertFalse(pgFinal.lowerBound());

        // PG navigating back to Page 2 after reaching final page: keeps exact total
        StandardLookupThread.DetailTotalResolution pgBack = StandardLookupThread.resolveDetailTotal(
                true, true, 9L, pgFinal.rows(), pgFinal.lowerBound(), countingSupplier);
        assertEquals(0, countCalls.get());
        assertEquals(11L, pgBack.rows());
        assertFalse(pgBack.lowerBound());

        // MySQL Page 1 with hasMore: still runs bounded countLookupRows once
        StandardLookupThread.DetailTotalResolution mysqlPage1 = StandardLookupThread.resolveDetailTotal(
                false, true, 5L, 0L, false, countingSupplier);
        assertEquals(1, countCalls.get());
        assertEquals(250L, mysqlPage1.rows());
        assertFalse(mysqlPage1.lowerBound());
    }

    @Test
    void outOfRangeEmptyDetailPageDoesNotFabricateOffsetTotalAndResolvesAccurately() throws Exception {
        DatabaseType prevType = ConfigHandler.databaseType;
        String prevPrefix = ConfigHandler.prefix;
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        ConfigHandler.prefix = "hp_";
        try {
            // Lookup.detailPage with offset=12 and 0 returned rows must report totalRows=0 (not phantom 12)
            Connection emptyConn = mock(Connection.class);
            Statement emptyStmt = mock(Statement.class);
            when(emptyStmt.getConnection()).thenReturn(emptyConn);
            when(emptyStmt.getQueryTimeout()).thenReturn(20);
            when(emptyConn.createArrayOf(anyString(), any(Object[].class))).thenAnswer(inv -> mock(Array.class));
            when(emptyConn.prepareStatement(anyString())).thenAnswer(inv -> {
                PreparedStatement ps = mock(PreparedStatement.class);
                ResultSet rs = mock(ResultSet.class);
                when(rs.next()).thenReturn(false);
                when(ps.executeQuery()).thenReturn(rs);
                return ps;
            });

            LookupPage emptyOutOfRangePage = Lookup.detailPage(
                    emptyStmt, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                    List.of(LookupActions.BLOCK_PLACE), EntityActionFilter.NONE, List.of(),
                    EntityLookupContext.legacy(Set.of(), Set.of()),
                    null, null, new Long[5], 0L, 0L, 12, 4, false,
                    null, LookupRollbackState.ANY, null, 0, 4);

            assertTrue(emptyOutOfRangePage.getRows().isEmpty());
            assertEquals(0L, emptyOutOfRangePage.getTotalRows(), "Empty out-of-range detailPage must not fabricate totalRows = offset");
            assertEquals(null, emptyOutOfRangePage.getNextCursor());
        }
        finally {
            ConfigHandler.databaseType = prevType;
            ConfigHandler.prefix = prevPrefix;
        }

        // resolveDetailTotal with emptyOutOfRange == true:
        // 1. Preserves cachedTotal / cachedLowerBound on PG without recounting when cachedTotal > 0
        AtomicInteger recountCalls = new AtomicInteger(0);
        StandardLookupThread.DetailTotalResolution pgPreserved = StandardLookupThread.resolveDetailTotal(
                true, false, true, 0L, 5L, true, () -> {
                    recountCalls.incrementAndGet();
                    return 99L;
                });
        assertEquals(0, recountCalls.get());
        assertEquals(5L, pgPreserved.rows());
        assertTrue(pgPreserved.lowerBound());

        // 2. Preserves cachedTotal / lowerBound on MySQL without recounting when cachedTotal > 0
        StandardLookupThread.DetailTotalResolution mysqlPreservedCap = StandardLookupThread.resolveDetailTotal(
                false, false, true, 0L, (long) LookupRaw.COUNT_CAP + 1L, false, () -> {
                    recountCalls.incrementAndGet();
                    return 99L;
                });
        assertEquals(0, recountCalls.get());
        assertEquals(LookupRaw.COUNT_CAP, mysqlPreservedCap.rows());
        assertTrue(mysqlPreservedCap.lowerBound());

        // 3. Direct jump to page > 1 on 0-row query (cachedTotal == 0) recounts and returns 0 (prints NO_RESULTS)
        StandardLookupThread.DetailTotalResolution zeroRows = StandardLookupThread.resolveDetailTotal(
                true, false, true, 0L, 0L, false, () -> {
                    recountCalls.incrementAndGet();
                    return 0L;
                });
        assertEquals(1, recountCalls.get());
        assertEquals(0L, zeroRows.rows());
        assertFalse(zeroRows.lowerBound());

        // 4. Direct jump to page > 1 on 10-row query (cachedTotal == 0) recounts and returns exact 10 (prints NO_RESULTS_PAGE)
        StandardLookupThread.DetailTotalResolution tenRows = StandardLookupThread.resolveDetailTotal(
                true, false, true, 0L, 0L, false, () -> {
                    recountCalls.incrementAndGet();
                    return 10L;
                });
        assertEquals(2, recountCalls.get());
        assertEquals(10L, tenRows.rows());
        assertFalse(tenRows.lowerBound());
    }

    @Test
    void outOfRangeSummaryRequiresPositiveRecordRowsAndPreservesPreviousCount() {
        // Cached summary with recordRows == 0 must NOT skip recount on valid pages
        assertFalse(StandardLookupThread.canSkipSummaryCountCheck(8L, 15L, 0L));
        assertTrue(StandardLookupThread.canSkipSummaryCountCheck(8L, 15L, 420L));
        assertFalse(StandardLookupThread.canSkipSummaryCountCheck(16L, 15L, 420L));

        // Recovering summaryRows > 0 on an out-of-range page preserves previousSession recordRows
        assertEquals(420L, StandardLookupThread.resolveSummaryRecordRows(15L, 0L, 420L));
        assertEquals(0L, StandardLookupThread.resolveSummaryRecordRows(0L, 0L, 420L));
        assertEquals(300L, StandardLookupThread.resolveSummaryRecordRows(15L, 300L, 420L));
    }

    @Test
    void publicSixArgAppendMessageFiltersUsesExplicitDatabaseType() {
        DatabaseType prevType = ConfigHandler.databaseType;
        try {
            ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
            List<String> mysqlBindings = new ArrayList<>();
            String mysqlClause = LookupRaw.appendMessageFilters("", List.of("Hello"), List.of("Bye"), "chat", mysqlBindings, DatabaseType.MYSQL);
            assertTrue(mysqlClause.contains("message LIKE ? ESCAPE '~'"), mysqlClause);
            assertTrue(mysqlClause.contains("message NOT LIKE ? ESCAPE '~'"), mysqlClause);
            assertFalse(mysqlClause.contains("LOWER(LEFT(message"), mysqlClause);
            assertEquals(List.of("Hello%", "Bye%"), mysqlBindings);

            ConfigHandler.databaseType = DatabaseType.MYSQL;
            List<String> pgBindings = new ArrayList<>();
            String pgClause = LookupRaw.appendMessageFilters("", List.of("Hello"), List.of("Bye"), "chat", pgBindings, DatabaseType.POSTGRESQL_TIMESCALEDB);
            assertTrue(pgClause.contains("LOWER(LEFT(message, 64)) LIKE LOWER(?) ESCAPE '~'"), pgClause);
            assertTrue(pgClause.contains("LOWER(LEFT(message, 64)) NOT LIKE LOWER(?) ESCAPE '~'"), pgClause);
            assertEquals(List.of("Hello%", "Bye%"), pgBindings);
        }
        finally {
            ConfigHandler.databaseType = prevType;
        }
    }
}
