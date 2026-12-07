package net.coreprotect.database;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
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

            // Case 2: Stepped expansion (24h -> 7d -> 30d -> 180d -> full):
            // 2a: Sparse across all recent windows -> steps 24h -> 7d -> 30d -> 180d -> full (5 calls)
            // AND reuses pre-resolved entity spawns (only 1 hp_entity_spawn query, NOT 5)!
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
                    int rowsToReturn = (call == 5) ? 3 : 2;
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
            assertEquals(5, mainSqlsMiss.size(), "Sparse spatial probe must step 24h -> 7d -> 30d -> 180d -> full");
            assertEquals(1, spawnCallCount.get(), "Stepped probes must reuse pre-resolved hp_entity_spawn without re-querying");
            assertTrue(mainSqlsMiss.get(0).contains("AND time > ?"));
            assertTrue(mainSqlsMiss.get(3).contains("AND time > ?"));
            assertFalse(mainSqlsMiss.get(4).contains("AND time > ?"));

            // 2b: Early stop at tier 2 (7d) when 24h is sparse (2 rows) but 7d fills > page size (5 rows)
            Connection connStepHit = mock(Connection.class);
            Statement stmtStepHit = mock(Statement.class);
            when(stmtStepHit.getConnection()).thenReturn(connStepHit);
            when(stmtStepHit.getQueryTimeout()).thenReturn(20);
            when(connStepHit.createArrayOf(anyString(), any(Object[].class))).thenAnswer(inv -> mock(Array.class));
            AtomicInteger stepCall = new AtomicInteger(0);
            when(connStepHit.prepareStatement(anyString())).thenAnswer(inv -> {
                String sql = inv.getArgument(0);
                PreparedStatement ps = mock(PreparedStatement.class);
                ResultSet rs = mock(ResultSet.class);
                if (sql.contains("FROM hp_entity_spawn")) {
                    when(rs.next()).thenReturn(false);
                }
                else {
                    int call = stepCall.incrementAndGet();
                    int rowsToReturn = (call == 2) ? 5 : 2;
                    AtomicInteger rowNum = new AtomicInteger(0);
                    when(rs.next()).thenAnswer(r -> rowNum.incrementAndGet() <= rowsToReturn);
                    when(rs.getInt("tbl")).thenReturn(0);
                    when(rs.getLong("id")).thenAnswer(r -> 700L - rowNum.get());
                    when(rs.getLong("time")).thenAnswer(r -> 1_790_000_000L - rowNum.get());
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

            LookupPage stepHitPage = Lookup.detailPage(
                    stmtStepHit, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                    List.of(), EntityActionFilter.DEFAULT, List.of(),
                    EntityLookupContext.legacy(Set.of(), Set.of()),
                    null, RADIUS_5, new Long[5], 0L, 0L, 0, 4, true,
                    null, LookupRollbackState.ANY, null, 1, 1);
            assertEquals(4, stepHitPage.getRows().size());
            assertNotNull(stepHitPage.getNextCursor());
            assertEquals(2, stepCall.get(), "Must stop immediately at 7d tier (call 2) without scanning 30d/180d/full");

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

    @Test
    void steppedProbeStartsComputeExpectedTiersAndRespectExistingLowerBound() {
        long anchor = 1_800_000_000L;
        long[] globalTiers = Lookup.steppedProbeStarts(anchor, 0L, true);
        assertArrayEquals(new long[] {
                anchor - 300L,
                anchor - 86_400L,
                anchor - 7L * 86_400L,
                anchor - 30L * 86_400L,
                anchor - 180L * 86_400L
        }, globalTiers);

        long[] defaultTiers = Lookup.steppedProbeStarts(anchor, 0L, false);
        assertArrayEquals(new long[] {
                anchor - 86_400L,
                anchor - 7L * 86_400L,
                anchor - 30L * 86_400L,
                anchor - 180L * 86_400L
        }, defaultTiers);

        // When caller already bounded startTime to 10 days ago, only 24h and 7d tiers are strictly newer
        long[] narrowed = Lookup.steppedProbeStarts(anchor, anchor - 10L * 86_400L, false);
        assertArrayEquals(new long[] {
                anchor - 86_400L,
                anchor - 7L * 86_400L
        }, narrowed);
    }

    @Test
    void coveringGridIndexSpatialPredicateUsesRangeForRadiusAndExactEqualityForPoint() {
        // 1. Exact single-block point lookup on grid-indexed table keeps x = ? AND z = ? AND y = ?
        LookupRaw.BoundSql exactPoint = LookupRaw.buildSpatialPredicate(
                "block", 1, 100, 100, 64, 64, -200, -200, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertEquals("wid = ? AND x = ? AND z = ? AND y = ? AND grid_x = ? AND grid_z = ?", exactPoint.sql());
        assertEquals(List.of(1, 100, -200, 64, 0, -2), exactPoint.parameters());

        // 2. Small radius (r:5 -> span 11 <= 21) on grid-indexed tables emits clean range + grid bounds (no Cartesian x = ANY)
        for (String gridTable : List.of("block", "container", "item", "entity_container")) {
            LookupRaw.BoundSql radiusBound = LookupRaw.buildSpatialPredicate(
                    gridTable, 1, 100, 110, 60, 70, 200, 210, DatabaseType.POSTGRESQL_TIMESCALEDB);
            assertEquals("wid = ? AND x >= ? AND x <= ? AND z >= ? AND z <= ? AND y >= ? AND y <= ? AND grid_x = ? AND grid_z = ?",
                    radiusBound.sql(), "Expected covering _grid_idx range SQL for " + gridTable);
            assertFalse(radiusBound.sql().contains("x = ANY"), radiusBound.sql());
            assertFalse(radiusBound.sql().contains("z = ANY"), radiusBound.sql());
        }

        // 3. Non-grid PG table (sign) and MySQL still use discrete small-radius IN/ANY
        LookupRaw.BoundSql pgSignSmall = LookupRaw.buildSpatialPredicate(
                "sign", 1, 10, 12, 64, 64, 20, 22, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgSignSmall.sql().contains("x = ANY(?::int[]) AND z = ANY(?::int[])"), pgSignSmall.sql());
        assertFalse(pgSignSmall.sql().contains("grid_x"), pgSignSmall.sql());
    }

    @Test
    void pgTrgmSubstringWildcardMessageSearchEmitsIlikeAndPreservesPrefixIndex() {
        List<String> pgSubBindings = new ArrayList<>();
        String pgSub = LookupRaw.appendMessageFilters("", List.of("*diamond*"), List.of("*spam*"), "chat",
                pgSubBindings, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgSub.contains("message ILIKE ? ESCAPE '~'"), pgSub);
        assertTrue(pgSub.contains("message NOT ILIKE ? ESCAPE '~'"), pgSub);
        assertFalse(pgSub.contains("LEFT(message"), "Substring search must hit pg_trgm GIN, not LEFT(message,64): " + pgSub);
        assertEquals(List.of("%diamond%", "%spam%"), pgSubBindings);

        // Leading-only wildcard *keyword also becomes %keyword%
        List<String> pgLeadBindings = new ArrayList<>();
        String pgLead = LookupRaw.appendMessageFilters("", List.of("*secret"), List.of(), "command",
                pgLeadBindings, DatabaseType.POSTGRESQL);
        assertTrue(pgLead.contains("message ILIKE ? ESCAPE '~'"), pgLead);
        assertEquals(List.of("%secret%"), pgLeadBindings);

        // MySQL wildcard uses LIKE with %keyword%
        List<String> mysqlBindings = new ArrayList<>();
        String mysqlSub = LookupRaw.appendMessageFilters("", List.of("*diamond*"), List.of(), "chat",
                mysqlBindings, DatabaseType.MYSQL);
        assertTrue(mysqlSub.contains("message LIKE ? ESCAPE '~'"), mysqlSub);
        assertEquals(List.of("%diamond%"), mysqlBindings);
    }

    @Test
    void snapshotBatchQueryPushesTimeBetweenForChunkPruningAndFallsBackCleanly() {
        // 1. Exact paired (time, rowid) multi-row batch uses unnest for O(1) PRIMARY KEY (time, rowid) point lookups
        LookupRaw.BoundSql paired = LookupRaw.buildSnapshotBatchQuery(
                "container", 0, "rowid as id,time,\"user\",wid,x,y,z,type,meta_id,metadata as raw_metadata,data,amount,action,0 as rolled_back,0 as entity_spawn_rowid",
                new long[] { 101L, 102L }, new long[] { 1_700_000_050L, 1_700_000_400L },
                true, 1_699_000_000L, 1_701_000_000L, true, false,
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(paired.sql().contains(
                "FROM hp_container WHERE time BETWEEN ? AND ? AND (time, rowid) IN (SELECT * FROM unnest(?::bigint[], ?::bigint[]))"),
                paired.sql());
        // Tight batch bounds computed from per-row times, not wide snapshot bounds
        assertEquals(1_700_000_050L, paired.parameters().get(0));
        assertEquals(1_700_000_400L, paired.parameters().get(1));
        LookupRaw.ArrayParam timesParam = assertInstanceOf(LookupRaw.ArrayParam.class, paired.parameters().get(2));
        LookupRaw.ArrayParam idsParam = assertInstanceOf(LookupRaw.ArrayParam.class, paired.parameters().get(3));
        assertEquals("int8", timesParam.sqlTypeName());
        assertEquals("int8", idsParam.sqlTypeName());
        assertArrayEquals(new Object[] { 1_700_000_050L, 1_700_000_400L }, timesParam.elements());
        assertArrayEquals(new Object[] { 101L, 102L }, idsParam.elements());

        // 2. Single-row paired (time, rowid) emits direct PK equality
        LookupRaw.BoundSql singlePaired = LookupRaw.buildSnapshotBatchQuery(
                "sign", 0, "rowid as id,time,\"user\",wid,x,y,z,face,line_1,line_2,line_3,line_4,line_5,line_6,line_7,line_8,0 as rolled_back",
                new long[] { 55L }, new long[] { 1_700_000_123L },
                true, 1_700_000_100L, 1_700_000_200L, false, true,
                PREFIX, DatabaseType.POSTGRESQL);
        assertTrue(singlePaired.sql().contains("FROM hp_sign WHERE time = ? AND rowid = ?"), singlePaired.sql());
        assertEquals(1_700_000_123L, singlePaired.parameters().get(0));
        assertEquals(55L, singlePaired.parameters().get(1));

        // 3. RollbackRowSnapshot preserves per-row (time, rowid) pairs sorted by (time, rowid) and separates untimed rows cleanly
        net.coreprotect.model.rollback.RollbackRowSnapshot.Builder snapBuilder =
                net.coreprotect.model.rollback.RollbackRowSnapshot.builder();
        snapBuilder.record(net.coreprotect.model.rollback.RollbackUpdateTargets.BLOCK, 200L, 1_700_000_900L);
        snapBuilder.record(net.coreprotect.model.rollback.RollbackUpdateTargets.BLOCK, 150L, 1_700_000_100L);
        snapBuilder.record(net.coreprotect.model.rollback.RollbackUpdateTargets.BLOCK, 300L, -1L);
        net.coreprotect.model.rollback.RollbackRowSnapshot snap = snapBuilder.build();
        assertArrayEquals(new long[] { 150L, 200L, 300L }, snap.blockRowIds());
        assertArrayEquals(new long[] { 150L, 200L }, snap.blockRows().timedRowIds());
        assertArrayEquals(new long[] { 1_700_000_100L, 1_700_000_900L }, snap.blockRows().timedRowTimes());
        assertArrayEquals(new long[] { 300L }, snap.blockRows().untimedRowIds());

        List<LookupRaw.BoundSql> mixedQueries = LookupRaw.buildSnapshotQueries(
                "block", 0, "rowid as id,time,\"user\",wid,x,y,z,action,type,data,meta_id,meta as raw_metadata,blockdata,0 as rolled_back",
                snap.blockRows(), snap.hasTimeBounds(), snap.minTime(), snap.maxTime(),
                false, false, PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertEquals(2, mixedQueries.size(), "Timed and untimed rows must produce separate queries");
        assertTrue(mixedQueries.get(0).sql().contains(
                "time BETWEEN ? AND ? AND (time, rowid) IN (SELECT * FROM unnest(?::bigint[], ?::bigint[]))"),
                mixedQueries.get(0).sql());
        assertFalse(mixedQueries.get(1).sql().contains("time BETWEEN"),
                "Untimed fallback query must not filter by timed rows' time bounds: " + mixedQueries.get(1).sql());
        assertTrue(mixedQueries.get(1).sql().contains("WHERE rowid = ?"), mixedQueries.get(1).sql());

        // 4. Legacy snapshot without per-row times keeps time BETWEEN + rowid = ANY fallback
        LookupRaw.BoundSql bounded = LookupRaw.buildSnapshotBatchQuery(
                "block", 0, "rowid as id,time,\"user\",wid,x,y,z,action,type,data,meta_id,meta as raw_metadata,blockdata,0 as rolled_back",
                new long[] { 101L, 102L }, true, 1_700_000_000L, 1_700_000_500L, false, false,
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(bounded.sql().contains("FROM hp_block WHERE time BETWEEN ? AND ? AND rowid = ANY(?::bigint[])"), bounded.sql());
        assertEquals(1_700_000_000L, bounded.parameters().get(0));
        assertEquals(1_700_000_500L, bounded.parameters().get(1));

        // 5. Unknown time bounds fallback omits time BETWEEN
        LookupRaw.BoundSql untimed = LookupRaw.buildSnapshotBatchQuery(
                "block", 0, "rowid as id,time,\"user\",wid,x,y,z,action,type,data,meta_id,meta as raw_metadata,blockdata,0 as rolled_back",
                new long[] { 101L, 102L }, false, 0L, 0L, false, false,
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertFalse(untimed.sql().contains("time BETWEEN"), untimed.sql());
        assertTrue(untimed.sql().contains("WHERE rowid = ANY(?::bigint[])"), untimed.sql());
    }

    @Test
    void reusableEntityLookupContextEliminatesDuplicateEntitySpawnSqlQuery() throws Exception {
        Connection mockConn = mock(Connection.class);
        UUID insideUuid = UUID.randomUUID();
        UUID outsideUuid = UUID.randomUUID();
        EntityLookupContext reusable = EntityLookupContext.reusable(
                Set.of(), Set.of(),
                List.of(
                        new EntityLookupContext.Row(101, Long.valueOf(50001L), 1_700_001_000L, insideUuid, 1, 105.0, 64.0, 205.0),
                        new EntityLookupContext.Row(102, Long.valueOf(50002L), 1_700_002_000L, outsideUuid, 1, 999.0, 64.0, 999.0)
                ));

        LookupRaw.BoundSql bound = LookupRaw.buildLookupSql(
                mockConn, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(), EntityActionFilter.DEFAULT, List.of(),
                reusable, null, RADIUS_5, 0L, 0L,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 5, true, true, null, LookupRollbackState.ANY, null, 1),
                PREFIX, DatabaseType.POSTGRESQL_TIMESCALEDB);

        // ZERO queries executed against hp_entity_spawn!
        verify(mockConn, never()).prepareStatement(anyString());
        assertFalse(bound.sql().contains("hp_entity_spawn"), bound.sql());
        assertEquals(2, countOccurrences(bound.sql(), "FROM hp_block "), bound.sql());
        assertTrue(bound.parameters().contains(50001L), "Inside entity block_rowid must be included");
        assertFalse(bound.parameters().contains(50002L), "Outside entity block_rowid must be filtered out");
    }

    @Test
    void keysetHistoryStackServesPreviousAndRevisitedPagesAndInvalidatesOnNewLookup() {
        StandardLookupThread.clearCursorHistoryForTesting();
        try {
            int branch = 42;
            int pageSize = 4;
            long gen = 1L;
            String player = "cursor_stack_tester";

            LookupCursor c1 = new LookupCursor(1, pageSize, 1_700_000_900L, 0, 900L, true, 5L, branch);
            LookupCursor c2 = new LookupCursor(2, pageSize, 1_700_000_800L, 0, 800L, true, 9L, branch);
            LookupCursor c3 = new LookupCursor(3, pageSize, 1_700_000_700L, 0, 700L, true, 13L, branch);

            net.coreprotect.model.lookup.LookupSession s1 = new net.coreprotect.model.lookup.LookupSession(null, new Long[] { 0L, 0L, 0L, 1L, 5L }, c1, 1L, null);
            net.coreprotect.model.lookup.LookupSession s2 = new net.coreprotect.model.lookup.LookupSession(null, new Long[] { 0L, 0L, 0L, 1L, 9L }, c2, 2L, null);
            net.coreprotect.model.lookup.LookupSession s3 = new net.coreprotect.model.lookup.LookupSession(null, new Long[] { 0L, 0L, 0L, 1L, 13L }, c3, 3L, null);
            net.coreprotect.model.lookup.LookupSession s4 = new net.coreprotect.model.lookup.LookupSession(null, new Long[] { 0L, 0L, 0L, 0L, 15L }, null, 4L, null);

            // Visit pages 1 -> 2 -> 3 -> 4
            StandardLookupThread.recordHistoryCursor(player, gen, null, s1, c1, pageSize, branch);
            StandardLookupThread.recordHistoryCursor(player, gen, s1, s2, c2, pageSize, branch);
            StandardLookupThread.recordHistoryCursor(player, gen, s2, s3, c3, pageSize, branch);
            StandardLookupThread.recordHistoryCursor(player, gen, s3, s4, null, pageSize, branch);

            // Clicking Previous Page (4 -> 3) or jumping back to Page 2 resolves cached keyset cursor!
            assertEquals(c2, StandardLookupThread.resolveHistoryCursor(player, gen, s4, 3, pageSize, branch));
            assertEquals(c1, StandardLookupThread.resolveHistoryCursor(player, gen, s4, 2, pageSize, branch));
            assertEquals(c3, StandardLookupThread.resolveHistoryCursor(player, gen, s4, 4, pageSize, branch));

            // Page 1 returns null (uses LIMIT OFFSET 0)
            assertEquals(null, StandardLookupThread.resolveHistoryCursor(player, gen, s4, 1, pageSize, branch));
            // Changing pageSize or branch invalidates hit
            assertEquals(null, StandardLookupThread.resolveHistoryCursor(player, gen, s4, 2, 10, branch));
            assertEquals(null, StandardLookupThread.resolveHistoryCursor(player, gen, s4, 2, pageSize, branch + 1));

            // Starting a brand-new lookup (previousSession == null) resets cursor history
            net.coreprotect.model.lookup.LookupSession newSession = new net.coreprotect.model.lookup.LookupSession(null, new Long[] { 0L, 0L, 0L, 0L, 1L }, null, 5L, null);
            StandardLookupThread.recordHistoryCursor(player, gen, null, newSession, null, pageSize, branch);
            assertEquals(null, StandardLookupThread.resolveHistoryCursor(player, gen, newSession, 2, pageSize, branch));
        }
        finally {
            StandardLookupThread.clearCursorHistoryForTesting();
        }
    }

    @Test
    void rollbackQueryDoesNotCapTimeoutToFifteenSecondsAndStreamsWhenTransactional() throws Exception {
        LookupRaw.BoundSql bound = new LookupRaw.BoundSql("SELECT 1", List.of());

        // 1. Rollback query with callerStatement.getQueryTimeout() == 0 and autoCommit == false:
        //    must NOT call setQueryTimeout(15), and MUST call setFetchSize(DEFAULT_FETCH_SIZE)!
        Connection txConn = mock(Connection.class);
        when(txConn.getAutoCommit()).thenReturn(false);
        PreparedStatement rollbackPs = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(txConn.prepareStatement("SELECT 1")).thenReturn(rollbackPs);
        when(rollbackPs.executeQuery()).thenReturn(rs);
        Statement rollbackCaller = mock(Statement.class);
        when(rollbackCaller.getConnection()).thenReturn(txConn);
        when(rollbackCaller.getQueryTimeout()).thenReturn(0);

        bound.executeClosingStatement(rollbackCaller, true);
        verify(rollbackPs, never()).setQueryTimeout(anyInt());
        verify(rollbackPs).setFetchSize(QueryGuard.DEFAULT_FETCH_SIZE);
        verify(rollbackPs).closeOnCompletion();

        // 2. Rollback query with autoCommit == true: does NOT setFetchSize, still does NOT cap to 15s
        Connection autoConn = mock(Connection.class);
        when(autoConn.getAutoCommit()).thenReturn(true);
        PreparedStatement autoPs = mock(PreparedStatement.class);
        when(autoConn.prepareStatement("SELECT 1")).thenReturn(autoPs);
        when(autoPs.executeQuery()).thenReturn(rs);
        Statement autoCaller = mock(Statement.class);
        when(autoCaller.getConnection()).thenReturn(autoConn);
        when(autoCaller.getQueryTimeout()).thenReturn(0);

        bound.executeClosingStatement(autoCaller, true);
        verify(autoPs, never()).setQueryTimeout(anyInt());
        verify(autoPs, never()).setFetchSize(anyInt());

        // 3. Normal lookup with callerStatement.getQueryTimeout() == 0: STILL enforces 15s default timeout!
        PreparedStatement lookupPs = mock(PreparedStatement.class);
        when(autoConn.prepareStatement("SELECT 1")).thenReturn(lookupPs);
        when(lookupPs.executeQuery()).thenReturn(rs);

        bound.executeClosingStatement(autoCaller, false);
        verify(lookupPs).setQueryTimeout(QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
    }
}
