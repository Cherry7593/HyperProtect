package net.coreprotect.database;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.coreprotect.command.lookup.StandardLookupThread;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.lookup.SignLookupText;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupRollbackState;

class PostgresLateralAndArm2LookupTest {

    private static final TablePrefix PREFIX = TablePrefix.of("hp_");
    private static final DatabaseType PG = DatabaseType.POSTGRESQL_TIMESCALEDB;

    // Multi-cell r:100 box spanning 6 grid cells (gx in {-7,-6}, gz in {-1,0,1})
    private static final Integer[] MULTI_CELL_RADIUS = new Integer[] { 100, -864, -664, 0, 255, -57, 143 };
    // Single-cell r:5 box inside one 128x128 cell (gx=0, gz=0)
    private static final Integer[] SINGLE_CELL_RADIUS = new Integer[] { 5, 10, 20, 60, 70, 10, 20 };
    // Huge r:1000 box spanning 16x16 = 256 grid cells (> 25 cap)
    private static final Integer[] HUGE_256_CELL_RADIUS = new Integer[] { 1000, 0, 2000, 0, 255, 0, 2000 };
    // Exact 5x5 = 25 grid cells (at cap -> allowed)
    private static final Integer[] EXACT_25_CELL_RADIUS = new Integer[] { 256, 0, 600, 0, 255, 0, 600 };
    // 6x5 = 30 grid cells (just above 25 cap -> disallowed)
    private static final Integer[] OVER_CAP_30_CELL_RADIUS = new Integer[] { 320, 0, 700, 0, 255, 0, 600 };

    @AfterEach
    void tearDown() {
        StandardLookupThread.clearEntityContextCacheForTesting();
        StandardLookupThread.clearSummaryCacheForTesting();
        ConfigHandler.playerIdCache.remove("alice");
        ConfigHandler.playerIdCache.remove("bob");
        ConfigHandler.playerIdCache.remove("charlie");
        ConfigHandler.materials.remove("minecraft:diamond_ore");
        ConfigHandler.materials.remove("minecraft:emerald_ore");
        ConfigHandler.materials.remove("minecraft:chest");
    }

    @Test
    void multiCellUnfilteredNearUsesUnifiedE2LateralIndexOnlyAndSegmentbySafeHydration() throws SQLException {
        EntityLookupContext emptyCtx = EntityLookupContext.reusable(Set.of(), Set.of(), List.of());

        // Page 1000 (OFFSET 7992, LIMIT 9) with 24h lower time bound
        LookupRaw.BoundSql page1000 = buildSql(PG, List.of(), MULTI_CELL_RADIUS, emptyCtx,
                1_750_000_000L, 0L, 7992, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        String sql = page1000.sql();
        assertPlaceholderCountMatches(page1000);

        assertTrue(sql.contains("hp_winners AS MATERIALIZED (SELECT tbl AS w_tbl,time AS w_time,id AS w_id,wid AS w_wid,grid_x AS w_grid_x,grid_z AS w_grid_z FROM ("));
        assertTrue(sql.contains("CROSS JOIN LATERAL (SELECT time,rowid as id,wid,grid_x,grid_z FROM hp_block WHERE wid = ? AND grid_x = gx.v AND grid_z = gz.v"));
        assertTrue(sql.contains("CROSS JOIN LATERAL (SELECT time,rowid as id,wid,grid_x,grid_z FROM hp_container WHERE wid = ? AND grid_x = gx.v AND grid_z = gz.v"));
        assertTrue(sql.contains("CROSS JOIN LATERAL (SELECT time,rowid as id,wid,grid_x,grid_z FROM hp_entity_container WHERE wid = ? AND grid_x = gx.v AND grid_z = gz.v"));
        assertTrue(sql.contains("CROSS JOIN LATERAL (SELECT time,rowid as id,wid,grid_x,grid_z FROM hp_item WHERE wid = ? AND grid_x = gx.v AND grid_z = gz.v"));
        assertFalse(sql.contains("action IS NOT NULL"));
        assertTrue(sql.contains("ON e.wid = w.w_wid AND e.grid_x = w.w_grid_x AND e.grid_z = w.w_grid_z AND e.time = w.w_time AND e.rowid = w.w_id WHERE w.w_tbl = ? AND e.time > ?"));
        assertTrue(sql.contains("ORDER BY time DESC, tbl DESC, id DESC LIMIT ? OFFSET ?"));

        // Keyset Page 1000 -> 1001 binds cursor upper time bound on hydration for chunk exclusion
        LookupCursor cursor = new LookupCursor(1000, 8, 1_750_050_000L, 0, 999_999L, true);
        LookupRaw.BoundSql keyset = buildSql(PG, List.of(), MULTI_CELL_RADIUS, emptyCtx,
                1_750_000_000L, 0L, 8000, 9, true, LookupRaw.QueryMode.ROWS, cursor, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(keyset);
        assertTrue(keyset.sql().contains("WHERE w.w_tbl = ? AND e.time > ? AND e.time <= ?"));
        assertTrue(keyset.sql().contains("(time, rowid) < (?, ?)"));
    }

    @Test
    void multiCellWithHeapFilterFallsBackToDirectE1LateralWithoutWinnersCte() throws SQLException {
        EntityLookupContext emptyCtx = EntityLookupContext.reusable(Set.of(), Set.of(), List.of());

        LookupRaw.BoundSql filtered = buildSql(PG, List.of(LookupActions.BLOCK_PLACE), MULTI_CELL_RADIUS, emptyCtx,
                1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        String sql = filtered.sql();
        assertPlaceholderCountMatches(filtered);

        assertFalse(sql.contains("hp_winners AS MATERIALIZED"));
        assertTrue(sql.contains("FROM unnest(?::int[]) AS gx(v) CROSS JOIN unnest(?::int[]) AS gz(v) CROSS JOIN LATERAL (SELECT rowid as id,time,\"user\",wid,x,y,z,action,type,data,meta_id,meta as raw_metadata,blockdata,0 as rolled_back FROM hp_block WHERE wid = ? AND grid_x = gx.v AND grid_z = gz.v"));
        assertTrue(sql.contains("ORDER BY time DESC, rowid DESC LIMIT ?) AS t"));
    }

    @Test
    void singleCellAndInventoryUseUnifiedE2WhileCountRollbackAndMysqlStayUnaffected() throws SQLException {
        EntityLookupContext emptyCtx = EntityLookupContext.reusable(Set.of(), Set.of(), List.of());

        // 1x1 single-cell grid lookup gets E2-UNIFIED (hp_winners + segmentby hydration) WITHOUT CROSS JOIN LATERAL
        LookupRaw.BoundSql singleCell = buildSql(PG, List.of(), SINGLE_CELL_RADIUS, emptyCtx,
                1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(singleCell);
        assertFalse(singleCell.sql().contains("CROSS JOIN LATERAL"));
        assertTrue(singleCell.sql().contains("hp_winners AS MATERIALIZED ("));
        assertTrue(singleCell.sql().contains("grid_x = ? AND grid_z = ?"));
        assertTrue(singleCell.sql().contains("ON e.wid = w.w_wid AND e.grid_x = w.w_grid_x AND e.grid_z = w.w_grid_z AND e.time = w.w_time AND e.rowid = w.w_id"));

        // Unbounded E2-UNIFIED hydration adds runtime min/max ChunkAppend pruning when startTime==0 && endTime==0 && cursor==null
        LookupRaw.BoundSql unboundedSingleCell = buildSql(PG, List.of(), SINGLE_CELL_RADIUS, emptyCtx,
                0L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(unboundedSingleCell);
        assertTrue(unboundedSingleCell.sql().contains("AND e.time >= (SELECT min(w_time) FROM hp_winners) AND e.time <= (SELECT max(w_time) FROM hp_winners)"));

        // a:inv (validAction == false) gets E2-UNIFIED on both multi-cell and 1x1!
        LookupRaw.BoundSql invMulti = buildSql(PG, List.of(LookupActions.CONTAINER, LookupActions.ITEM), MULTI_CELL_RADIUS, emptyCtx,
                1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(invMulti);
        assertTrue(invMulti.sql().contains("hp_winners AS MATERIALIZED ("));
        assertTrue(invMulti.sql().contains("CROSS JOIN LATERAL (SELECT time,rowid as id,wid,grid_x,grid_z FROM hp_container"));

        // a:+inv (validAction == true) does NOT use E2-UNIFIED because action filter requires heap
        LookupRaw.BoundSql invAdd = buildSql(PG, List.of(LookupActions.CONTAINER, LookupActions.ITEM, LookupActions.BLOCK_PLACE), MULTI_CELL_RADIUS, emptyCtx,
                1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(invAdd);
        assertFalse(invAdd.sql().contains("hp_winners AS MATERIALIZED"));

        LookupRaw.BoundSql countSql = buildSql(PG, List.of(), MULTI_CELL_RADIUS, emptyCtx,
                1_750_000_000L, 0L, -1, -1, true, LookupRaw.QueryMode.COUNT, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(countSql);
        assertFalse(countSql.sql().contains("CROSS JOIN LATERAL"));
        assertFalse(countSql.sql().contains("hp_winners"));

        LookupRaw.BoundSql rollbackSql = buildSql(PG, List.of(LookupActions.BLOCK_PLACE, LookupActions.ENTITY_SPAWN),
                MULTI_CELL_RADIUS, EntityLookupContext.overflowed(Set.of(), Set.of()),
                1_750_000_000L, 0L, -1, -1, false, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(rollbackSql);
        assertFalse(rollbackSql.sql().contains("CROSS JOIN LATERAL"));
        assertFalse(rollbackSql.sql().contains("hp_winners"));
        String rollbackArm2Cte = extractCteBody(rollbackSql.sql(), "hp_block_arm2_hits");
        assertTrue(rollbackArm2Cte.contains("b.wid = c.nc_wid AND b.grid_x = (floor(c.nc_origin_x)::int >> 7) AND b.grid_z = (floor(c.nc_origin_z)::int >> 7)"),
                "Rollback Arm 2 overflow must include segmentby join");
        assertFalse(rollbackArm2Cte.contains("nc_origin_y"),
                "Rollback Arm 2 must NOT exclude entities spawned inside the search box");

        LookupRaw.BoundSql mysqlSql = buildSql(DatabaseType.MYSQL, List.of(), MULTI_CELL_RADIUS, emptyCtx,
                1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(mysqlSql);
        assertFalse(mysqlSql.sql().contains("CROSS JOIN LATERAL"));
        assertFalse(mysqlSql.sql().contains("AS MATERIALIZED"));
    }

    @Test
    void e1LateralDisabledForSelectiveFiltersAndCappedAt25Cells() throws SQLException {
        ConfigHandler.playerIdCache.put("alice", 101);
        ConfigHandler.materials.put("minecraft:diamond_ore", 56);
        EntityLookupContext emptyCtx = EntityLookupContext.reusable(Set.of(), Set.of(), List.of());

        // Regression guard #77: u:Alice r:100 must NOT emit E1 LATERAL
        LookupRaw.BoundSql userRadius = buildSqlWithFilters(PG, List.of("Alice"), List.of(), List.of(),
                EntityActionFilter.DEFAULT, MULTI_CELL_RADIUS, emptyCtx, 1_750_000_000L, 0L, 0, 9,
                true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY, null);
        assertPlaceholderCountMatches(userRadius);
        assertFalse(userRadius.sql().contains("CROSS JOIN LATERAL"), "u:Alice r:100 must disable E1 LATERAL");
        assertFalse(userRadius.sql().contains("hp_winners"));

        // Regression guard #77: b:diamond_ore r:100 must NOT emit E1 LATERAL
        LookupRaw.BoundSql materialRadius = buildSqlWithFilters(PG, List.of(), List.of("minecraft:diamond_ore"), List.of(),
                EntityActionFilter.DEFAULT, MULTI_CELL_RADIUS, emptyCtx, 1_750_000_000L, 0L, 0, 9,
                true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY, null);
        assertPlaceholderCountMatches(materialRadius);
        assertFalse(materialRadius.sql().contains("CROSS JOIN LATERAL"), "b:diamond_ore r:100 must disable E1 LATERAL");

        // Rare actions (a:click / a:kill / a:spawn) r:100 must NOT emit E1 LATERAL
        for (int rareAction : new int[] { LookupActions.INTERACTION, LookupActions.ENTITY_KILL, LookupActions.ENTITY_SPAWN }) {
            LookupRaw.BoundSql rareRadius = buildSql(PG, List.of(rareAction), MULTI_CELL_RADIUS, emptyCtx,
                    1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
            assertPlaceholderCountMatches(rareRadius);
            assertFalse(rareRadius.sql().contains("CROSS JOIN LATERAL"), "Rare action " + rareAction + " must disable E1 LATERAL");
        }

        // Cell cap: 5x5 = 25 cells ON, 6x5 = 30 cells OFF, 16x16 = 256 cells OFF
        LookupRaw.BoundSql cap25 = buildSql(PG, List.of(), EXACT_25_CELL_RADIUS, emptyCtx,
                1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(cap25);
        assertTrue(cap25.sql().contains("CROSS JOIN LATERAL"), "25 cells should be eligible for LATERAL");
        assertTrue(cap25.sql().contains("hp_winners AS MATERIALIZED"));

        LookupRaw.BoundSql cap30 = buildSql(PG, List.of(), OVER_CAP_30_CELL_RADIUS, emptyCtx,
                1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(cap30);
        assertFalse(cap30.sql().contains("CROSS JOIN LATERAL"), "30 cells (>25) must disable LATERAL");
        assertFalse(cap30.sql().contains("hp_winners"));

        LookupRaw.BoundSql cap256 = buildSql(PG, List.of(), HUGE_256_CELL_RADIUS, emptyCtx,
                1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(cap256);
        assertFalse(cap256.sql().contains("CROSS JOIN LATERAL"), "r:1000 (256 cells) must disable LATERAL");
    }

    @Test
    void multiUserMultiMaterialLateralAndMultiRareActionUnionAll() throws SQLException {
        ConfigHandler.playerIdCache.put("alice", 101);
        ConfigHandler.playerIdCache.put("bob", 102);
        ConfigHandler.playerIdCache.put("charlie", 103);
        ConfigHandler.materials.put("minecraft:diamond_ore", 56);
        ConfigHandler.materials.put("minecraft:emerald_ore", 129);
        ConfigHandler.materials.put("minecraft:chest", 54);
        EntityLookupContext emptyCtx = EntityLookupContext.legacy(Set.of(), Set.of());

        // 1. Multi-user LATERAL (u:Alice,Bob,Charlie, radius == null) -> deduplicated unnest(?::int[]) AS k(v)
        LookupRaw.BoundSql multiUser = buildSqlWithFilters(PG, List.of("Alice", "Bob", "Alice", "Charlie"), List.of(),
                List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE), EntityActionFilter.DEFAULT,
                null, emptyCtx, 1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY, null);
        assertPlaceholderCountMatches(multiUser);
        assertTrue(multiUser.sql().contains("FROM unnest(?::int[]) AS k(v) CROSS JOIN LATERAL (SELECT "));
        assertTrue(multiUser.sql().contains("WHERE \"user\" = k.v"));
        assertTrue(multiUser.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ?) AS t"));
        LookupRaw.ArrayParam userArr = assertInstanceOf(LookupRaw.ArrayParam.class, multiUser.parameters().get(0));
        assertArrayEquals(new Object[] { 101, 102, 103 }, userArr.elements());

        // Multi-user on MySQL must stay standard IN (?,?,?) without LATERAL
        LookupRaw.BoundSql multiUserMysql = buildSqlWithFilters(DatabaseType.MYSQL, List.of("Alice", "Bob"), List.of(),
                List.of(LookupActions.BLOCK_BREAK), EntityActionFilter.DEFAULT,
                null, emptyCtx, 1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY, null);
        assertPlaceholderCountMatches(multiUserMysql);
        assertFalse(multiUserMysql.sql().contains("CROSS JOIN LATERAL"));

        // 2. Multi-material LATERAL (b:diamond_ore,emerald_ore,chest, radius == null, no user filter)
        LookupRaw.BoundSql multiMat = buildSqlWithFilters(PG, List.of(),
                List.of("minecraft:diamond_ore", "minecraft:emerald_ore", "minecraft:chest"),
                List.of(), EntityActionFilter.DEFAULT,
                null, emptyCtx, 1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY, null);
        assertPlaceholderCountMatches(multiMat);
        assertTrue(multiMat.sql().contains("FROM unnest(?::int[]) AS k(v) CROSS JOIN LATERAL (SELECT "));
        assertTrue(multiMat.sql().contains("WHERE type = k.v"));
        // entity_interaction has NO type index -> must NOT use type LATERAL
        assertFalse(multiMat.sql().contains("FROM hp_entity_interaction WHERE type = k.v"));

        // 3. Multi rare-action UNION ALL (a:click,kill -> separate action=2 and action=3 ordered arms)
        LookupRaw.BoundSql rareClickKill = buildSqlWithFilters(PG, List.of(), List.of(),
                List.of(LookupActions.INTERACTION, LookupActions.ENTITY_KILL), EntityActionFilter.DEFAULT,
                null, emptyCtx, 1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY, null);
        assertPlaceholderCountMatches(rareClickKill);
        assertTrue(rareClickKill.sql().contains("FROM hp_block WHERE action = ?"));
        assertTrue(rareClickKill.sql().contains("UNION ALL (SELECT 0 as tbl,"));
        assertTrue(rareClickKill.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ?)"));
        assertFalse(rareClickKill.sql().contains("action = ANY(?::int[])"));

        // Multi rare-action with EntityActionFilter.SPAWNED (a:kill,spawn)
        LookupRaw.BoundSql rareKillSpawn = buildSqlWithFilters(PG, List.of(), List.of(),
                List.of(LookupActions.ENTITY_KILL, LookupActions.ENTITY_SPAWN), EntityActionFilter.SPAWNED,
                null, emptyCtx, 1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY, null);
        assertPlaceholderCountMatches(rareKillSpawn);
        assertTrue(rareKillSpawn.sql().contains("UNION ALL (SELECT 0 as tbl,"));
        assertTrue(rareKillSpawn.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ?)"));
    }

    @Test
    void preResolvedArm2UsesLateralFor2To16HashJoinForOver16AndPairedSegmentbyForBlock() throws SQLException {
        // 1. 4 pre-resolved entities (2..16) -> LATERAL on *_spawn_idx + paired segmentby unnest on hp_block Arm 2
        List<EntityLookupContext.Row> fourRows = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            fourRows.add(new EntityLookupContext.Row(
                    200 + i, 6000L + i, 1_750_000_500L + i * 10L, UUID.randomUUID(),
                    1, -764.0, 64.0, 43.0,
                    1, 5000.0 + i * 256.0, 64.0, 5000.0));
        }
        EntityLookupContext fourCtx = EntityLookupContext.reusable(Set.of(), Set.of(), fourRows);
        LookupRaw.BoundSql fourSql = buildSql(PG, List.of(), MULTI_CELL_RADIUS, fourCtx,
                1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(fourSql);
        assertTrue(fourSql.sql().contains("FROM unnest(?::int[]) AS s(id) CROSS JOIN LATERAL (SELECT "));
        assertTrue(fourSql.sql().contains("WHERE entity_spawn_rowid = s.id"));
        String fourBlockCte = extractCteBody(fourSql.sql(), "hp_block_arm2_hits");
        assertTrue(fourBlockCte.contains("FROM unnest(?::bigint[], ?::bigint[], ?::int[], ?::int[], ?::int[]) AS p(t, rid, p_wid, gx, gz) INNER JOIN hp_block b ON b.wid = p.p_wid AND b.grid_x = p.gx AND b.grid_z = p.gz AND b.rowid = p.rid AND b.time BETWEEN p.t - 1 AND p.t + 1"),
                fourBlockCte);

        // Rollback (!lookup) pre-resolved hp_block Arm 2 also uses paired segmentby unnest
        LookupRaw.BoundSql fourRollback = buildSql(PG, List.of(LookupActions.BLOCK_PLACE, LookupActions.ENTITY_SPAWN),
                MULTI_CELL_RADIUS, fourCtx, 1_750_000_000L, 0L, -1, -1, false, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(fourRollback);
        String fourRollbackCte = extractCteBody(fourRollback.sql(), "hp_block_arm2_hits");
        assertTrue(fourRollbackCte.contains("INNER JOIN hp_block b ON b.wid = p.p_wid AND b.grid_x = p.gx AND b.grid_z = p.gz AND b.rowid = p.rid AND b.time BETWEEN p.t - 1 AND p.t + 1"));

        // 2. 20 pre-resolved entities (>16) -> MATERIALIZED Hash Join via unnest(?::int[]) AS s(id)
        List<EntityLookupContext.Row> twentyRows = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            twentyRows.add(new EntityLookupContext.Row(
                    300 + i, 7000L + i, 1_750_000_500L + i, UUID.randomUUID(),
                    1, -764.0, 64.0, 43.0,
                    1, 5000.0, 64.0, 5000.0));
        }
        EntityLookupContext twentyCtx = EntityLookupContext.reusable(Set.of(), Set.of(), twentyRows);
        LookupRaw.BoundSql twentySql = buildSql(PG, List.of(), MULTI_CELL_RADIUS, twentyCtx,
                1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(twentySql);
        String ecCte20 = extractCteBody(twentySql.sql(), "hp_ec_arm2_hits");
        assertTrue(ecCte20.contains("INNER JOIN unnest(?::int[]) AS s(id) ON e.entity_spawn_rowid = s.id"), ecCte20);
        String eiCte20 = extractCteBody(twentySql.sql(), "hp_ei_arm2_hits");
        assertTrue(eiCte20.contains("INNER JOIN unnest(?::int[]) AS s(id) ON e.entity_spawn_rowid = s.id"), eiCte20);

        // 3. Untimed (t <= 0) pre-resolved block spawn row handled cleanly without invalid BETWEEN
        EntityLookupContext.Row untimedRow = new EntityLookupContext.Row(
                401, 8001L, 0L, UUID.randomUUID(),
                1, -764.0, 64.0, 43.0,
                1, 5000.0, 64.0, 5000.0);
        EntityLookupContext untimedCtx = EntityLookupContext.reusable(Set.of(), Set.of(), List.of(untimedRow));
        LookupRaw.BoundSql untimedSql = buildSql(PG, List.of(), MULTI_CELL_RADIUS, untimedCtx,
                0L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(untimedSql);
        String untimedCte = extractCteBody(untimedSql.sql(), "hp_block_arm2_hits");
        assertTrue(untimedCte.contains("b.rowid = ?"), untimedCte);

        // 4. driven == true (ROLLED_BACK restore) overflow uses INNER JOIN hp_near_candidates (never = ANY(ARRAY(...)))
        LookupRaw.BoundSql drivenOverflow = buildSqlWithFilters(PG, List.of(), List.of(), List.of(),
                EntityActionFilter.DEFAULT, MULTI_CELL_RADIUS, EntityLookupContext.overflowed(Set.of(), Set.of()),
                1_750_000_000L, 1_750_010_000L, 0, 9, true, LookupRaw.QueryMode.ROWS, null,
                LookupRollbackState.ROLLED_BACK, null);
        assertPlaceholderCountMatches(drivenOverflow);
        assertFalse(drivenOverflow.sql().contains("= ANY(ARRAY(SELECT"), drivenOverflow.sql());
        assertTrue(drivenOverflow.sql().contains("INNER JOIN hp_near_candidates c ON e.wid = c.nc_wid AND e.grid_x = (floor(c.nc_origin_x)::int >> 7) AND e.grid_z = (floor(c.nc_origin_z)::int >> 7) AND e.rowid = c.nc_block_rowid"));
        assertTrue(drivenOverflow.sql().contains("INNER JOIN hp_near_candidates c ON e.entity_spawn_rowid = c.nc_rowid"));
    }

    @Test
    void postgresSummaryPreAggregatesPerArmAndRolledBackTightensLiteralTimeBounds() throws SQLException {
        EntityLookupContext emptyCtx = EntityLookupContext.reusable(Set.of(), Set.of(), List.of());

        // 1. PG #summary pre-aggregates per table arm before UNION ALL + final SUM(...) GROUP BY
        LookupRaw.BoundSql pgSummary = buildSql(PG, List.of(), MULTI_CELL_RADIUS, emptyCtx,
                1_750_000_000L, 0L, 0, 7, true, LookupRaw.QueryMode.SUMMARY_PAGE, null, LookupRollbackState.ANY);
        String sumSql = pgSummary.sql();
        assertPlaceholderCountMatches(pgSummary);
        assertTrue(sumSql.contains("COUNT(*) FILTER (WHERE action = 0)::bigint AS removed_amount"), sumSql);
        assertTrue(sumSql.contains("COUNT(*) FILTER (WHERE action = 1)::bigint AS placed_amount"), sumSql);
        assertTrue(sumSql.contains("AND amount <> -1 AND action BETWEEN ? AND ? GROUP BY \"user\",type)"), sumSql);
        assertTrue(sumSql.contains("SUM(removed_amount)::bigint AS removed_amount,SUM(placed_amount)::bigint AS placed_amount,SUM(net_amount)::bigint AS net_amount,SUM(group_rows)::bigint AS group_rows FROM ("), sumSql);
        assertTrue(sumSql.contains(") summary_arms GROUP BY \"user\",type) summary_groups ORDER BY ABS(net_amount) DESC,\"user\" ASC,type ASC LIMIT ? OFFSET ?"), sumSql);
        assertFalse(sumSql.contains("summary_contributions"));

        // MySQL #summary stays on legacy path
        LookupRaw.BoundSql mysqlSummary = buildSql(DatabaseType.MYSQL, List.of(), MULTI_CELL_RADIUS, emptyCtx,
                1_750_000_000L, 0L, 0, 7, true, LookupRaw.QueryMode.SUMMARY, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(mysqlSummary);
        assertTrue(mysqlSummary.sql().contains("summary_contributions"));

        // 2. ROLLED_BACK 2-step literal time-bound tightening
        assertTrue(LookupRaw.shouldTightenRolledBackTimeBounds(0L, 0L, null));
        assertTrue(LookupRaw.shouldTightenRolledBackTimeBounds(1_750_000_000L, 1_755_000_000L, null));
        assertFalse(LookupRaw.shouldTightenRolledBackTimeBounds(1_750_000_000L, 1_750_086_400L, null));

        LookupRaw.BoundSql step1 = LookupRaw.buildRollbackStateTimeBoundsSql(PREFIX, PG,
                new short[] { LookupRaw.ROLLBACK_TABLE_BLOCK }, new short[] { 1, 3 }, 1_750_000_000L, 1_755_000_000L);
        assertPlaceholderCountMatches(step1);
        assertEquals("SELECT MIN(event_time) AS min_time, MAX(event_time) AS max_time FROM hp_rollback_state WHERE table_id = ANY(?::smallint[]) AND rolled_back = ANY(?::smallint[]) AND event_time > ? AND event_time <= ?", step1.sql());

        // Step 1 returned NULL -> short-circuit empty immediately
        LookupRaw.BoundSql shortCircuit = buildSqlWithFilters(PG, List.of(), List.of(), List.of(LookupActions.BLOCK_PLACE),
                EntityActionFilter.DEFAULT, MULTI_CELL_RADIUS, emptyCtx, 0L, 0L, 0, 9, true,
                LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ROLLED_BACK, LookupRaw.RolledBackTimeBounds.EMPTY);
        assertTrue(shortCircuit.isEmptyShortCircuit());
        assertEquals("SELECT 1 WHERE 1=0", shortCircuit.sql());

        // Step 1 returned tightened [min, max] -> literal rs.event_time & e.time bounds, NO LATERAL
        LookupRaw.BoundSql tightened = buildSqlWithFilters(PG, List.of(), List.of(), List.of(LookupActions.BLOCK_PLACE),
                EntityActionFilter.DEFAULT, MULTI_CELL_RADIUS, emptyCtx, 1_750_000_000L, 1_755_000_000L, 0, 9, true,
                LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ROLLED_BACK,
                LookupRaw.RolledBackTimeBounds.of(1_752_000_100L, 1_752_000_900L));
        assertPlaceholderCountMatches(tightened);
        assertFalse(tightened.isEmptyShortCircuit());
        assertFalse(tightened.sql().contains("CROSS JOIN LATERAL"));
        assertTrue(tightened.sql().contains("AND rs.event_time >= ? AND rs.event_time <= ? AND e.time >= ? AND e.time <= ?"), tightened.sql());
        assertTrue(tightened.parameters().contains(1_752_000_100L));
        assertTrue(tightened.parameters().contains(1_752_000_900L));

        // 3. SignLookupText uses line_i <> '' instead of LENGTH(line_i) > 0, and EntitySpawnStatement supports LIMIT 10001 + active-only fallback
        assertFalse(SignLookupText.HAS_VISIBLE_TEXT.contains("LENGTH("));
        assertTrue(SignLookupText.HAS_VISIBLE_TEXT.contains("line_1 <> ''"));
        assertTrue(SignLookupText.HAS_VISIBLE_TEXT.contains("line_8 <> ''"));

        String boundedSpawnSql = EntitySpawnStatement.buildChunkRowsQuery("hp_", "rowid AS id,uuid", false, 0L, 0L, EntityLookupContext.MAXIMUM_REUSABLE_ROWS + 1);
        assertTrue(boundedSpawnSql.endsWith(" LIMIT ?"), boundedSpawnSql);
        assertFalse(boundedSpawnSql.contains("removed=0"));
        String activeSpawnSql = EntitySpawnStatement.buildChunkRowsQuery("hp_", "uuid", true, 0L, 0L, -1);
        assertTrue(activeSpawnSql.contains("AND removed=0"), activeSpawnSql);
        assertFalse(activeSpawnSql.contains("LIMIT ?"));
    }

    @Test
    void arm2FiltersOriginInsideBoxAndIsolatesMaterializedBlockAndHashJoinCtes() throws SQLException {
        // 1. Pre-resolved entity spawned INSIDE the search box -> block Arm 2 eliminated completely!
        EntityLookupContext.Row insideOriginRow = new EntityLookupContext.Row(
                101, 5001L, 1_750_000_500L, UUID.randomUUID(),
                1, -764.0, 64.0, 43.0,
                1, -760.0, 64.0, 40.0);
        EntityLookupContext insideCtx = EntityLookupContext.reusable(Set.of(), Set.of(), List.of(insideOriginRow));
        LookupRaw.BoundSql insideSql = buildSql(PG, List.of(), MULTI_CELL_RADIUS, insideCtx,
                1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(insideSql);
        assertFalse(insideSql.sql().contains("hp_block_arm2_hits"), "Origin-inside-box spawn should not trigger block Arm 2");
        assertTrue(insideSql.sql().contains("entity_spawn_rowid = ?"), "Entity container/interaction Arm 2 must still track entity_spawn_rowid");

        // 2. Pre-resolved entity spawned OUTSIDE the search box -> hp_block_arm2_hits AS MATERIALIZED (no ORDER BY / LIMIT inside CTE)
        EntityLookupContext.Row outsideOriginRow = new EntityLookupContext.Row(
                102, 5002L, 1_750_000_600L, UUID.randomUUID(),
                1, -764.0, 64.0, 43.0,
                1, 5000.0, 64.0, 5000.0);
        EntityLookupContext outsideCtx = EntityLookupContext.reusable(Set.of(), Set.of(), List.of(outsideOriginRow));
        LookupRaw.BoundSql outsideSql = buildSql(PG, List.of(), MULTI_CELL_RADIUS, outsideCtx,
                1_750_000_000L, 0L, 0, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        assertPlaceholderCountMatches(outsideSql);
        assertTrue(outsideSql.sql().contains("hp_block_arm2_hits AS MATERIALIZED ("));
        String blockArm2Cte = extractCteBody(outsideSql.sql(), "hp_block_arm2_hits");
        assertFalse(blockArm2Cte.contains("ORDER BY"), "Block Arm 2 CTE must not contain ORDER BY to avoid hp_block_rare_action_idx hijack");
        assertFalse(blockArm2Cte.contains("LIMIT"), "Block Arm 2 CTE must not contain LIMIT");

        // 3. Overflowed (>10,000 spawns, like CoordA_Mine) -> hp_near_candidates + MATERIALIZED PK/Hash-Join Arm 2 CTEs
        EntityLookupContext overflowCtx = EntityLookupContext.overflowed(Set.of(), Set.of());
        LookupRaw.BoundSql overflowSql = buildSql(PG, List.of(), MULTI_CELL_RADIUS, overflowCtx,
                1_750_000_000L, 0L, 7992, 9, true, LookupRaw.QueryMode.ROWS, null, LookupRollbackState.ANY);
        String sql = overflowSql.sql();
        assertPlaceholderCountMatches(overflowSql);

        assertTrue(sql.contains("WITH hp_near_candidates AS MATERIALIZED (SELECT rowid AS nc_rowid,block_rowid AS nc_block_rowid,time AS nc_time,wid AS nc_wid,origin_x AS nc_origin_x,origin_y AS nc_origin_y,origin_z AS nc_origin_z FROM hp_entity_spawn"));
        assertTrue(sql.contains("hp_block_arm2_hits AS MATERIALIZED ("));
        assertTrue(sql.contains("hp_ec_arm2_hits AS MATERIALIZED ("));
        assertTrue(sql.contains("hp_ei_arm2_hits AS MATERIALIZED ("));
        assertFalse(sql.contains("= ANY(ARRAY(SELECT"), "Overflow Arm 2 must use MATERIALIZED Hash Join instead of O(N*M) linear = ANY(ARRAY(...))");

        String overflowBlockCte = extractCteBody(sql, "hp_block_arm2_hits");
        assertTrue(overflowBlockCte.contains("INNER JOIN hp_block b ON b.wid = c.nc_wid AND b.grid_x = (floor(c.nc_origin_x)::int >> 7) AND b.grid_z = (floor(c.nc_origin_z)::int >> 7) AND b.rowid = c.nc_block_rowid AND b.time >= c.nc_time - 1 AND b.time <= c.nc_time + 1"));
        assertTrue(overflowBlockCte.contains("AND NOT ((c.nc_wid = ? AND c.nc_origin_x >= ?"));
        assertFalse(overflowBlockCte.contains("ORDER BY"));
        assertFalse(overflowBlockCte.contains("LIMIT"));

        String ecCte = extractCteBody(sql, "hp_ec_arm2_hits");
        assertTrue(ecCte.contains("INNER JOIN hp_near_candidates c ON e.entity_spawn_rowid = c.nc_rowid"));
        assertFalse(ecCte.contains("ORDER BY"));
        assertFalse(ecCte.contains("LIMIT"));

        String eiCte = extractCteBody(sql, "hp_ei_arm2_hits");
        assertTrue(eiCte.contains("INNER JOIN hp_near_candidates c ON e.entity_spawn_rowid = c.nc_rowid"));
        assertFalse(eiCte.contains("ORDER BY"));
        assertFalse(eiCte.contains("LIMIT"));
    }

    @Test
    void standardLookupCachesEntityLookupContextAcrossPageFlipsAndInvalidatesOnNewCommandOrScope() throws Exception {
        AtomicInteger loads = new AtomicInteger();
        String scopeA = StandardLookupThread.buildEntityContextScopeKey(1, MULTI_CELL_RADIUS, true, 0L, 0L);
        String scopeB = StandardLookupThread.buildEntityContextScopeKey(1, SINGLE_CELL_RADIUS, true, 0L, 0L);

        EntityLookupContext page1 = StandardLookupThread.resolveCachedEntityLookupContext(
                "player-1", 10L, false, scopeA, () -> {
                    loads.incrementAndGet();
                    return EntityLookupContext.overflowed(Set.of(), Set.of());
                });
        assertEquals(1, loads.get());
        assertTrue(page1.isOverflowed());

        // Page 2 / Page 1000 / Page 1001 reuse cached context with ZERO loader calls
        EntityLookupContext page1000 = StandardLookupThread.resolveCachedEntityLookupContext(
                "player-1", 10L, true, scopeA, () -> {
                    loads.incrementAndGet();
                    return EntityLookupContext.legacy(Set.of(), Set.of());
                });
        assertSame(page1, page1000);
        assertEquals(1, loads.get());

        // Different scope reloads
        StandardLookupThread.resolveCachedEntityLookupContext(
                "player-1", 10L, true, scopeB, () -> {
                    loads.incrementAndGet();
                    return EntityLookupContext.reusable(Set.of(), Set.of(), List.of());
                });
        assertEquals(2, loads.get());

        // New command (allowCacheHit = false) reloads even for same scope
        StandardLookupThread.resolveCachedEntityLookupContext(
                "player-1", 10L, false, scopeB, () -> {
                    loads.incrementAndGet();
                    return EntityLookupContext.reusable(Set.of(), Set.of(), List.of());
                });
        assertEquals(3, loads.get());

        // Bumped session generation reloads
        StandardLookupThread.resolveCachedEntityLookupContext(
                "player-1", 11L, true, scopeB, () -> {
                    loads.incrementAndGet();
                    return EntityLookupContext.reusable(Set.of(), Set.of(), List.of());
                });
        assertEquals(4, loads.get());
    }

    private static LookupRaw.BoundSql buildSql(DatabaseType type, List<Integer> actions, Integer[] radius,
            EntityLookupContext entityContext, long startTime, long endTime, int offset, int limit,
            boolean lookup, LookupRaw.QueryMode mode, LookupCursor cursor, LookupRollbackState rollbackState) throws SQLException {
        return buildSqlWithFilters(type, List.of(), List.of(), actions, EntityActionFilter.DEFAULT,
                radius, entityContext, startTime, endTime, offset, limit, lookup, mode, cursor, rollbackState, null);
    }

    private static LookupRaw.BoundSql buildSqlWithFilters(DatabaseType type, List<String> checkUsers,
            List<Object> restrictList, List<Integer> actions, EntityActionFilter entityActionFilter, Integer[] radius,
            EntityLookupContext entityContext, long startTime, long endTime, int offset, int limit,
            boolean lookup, LookupRaw.QueryMode mode, LookupCursor cursor, LookupRollbackState rollbackState,
            LookupRaw.RolledBackTimeBounds rolledBackBounds) throws SQLException {
        boolean restrictWorld = radius != null;
        int explicitWorldId = restrictWorld ? 1 : 0;
        LookupRaw.QueryOptions options = LookupRaw.QueryOptions.rows(
                mode, offset, limit, restrictWorld, lookup, null, rollbackState, cursor, explicitWorldId, null, rolledBackBounds);
        return LookupRaw.buildLookupSql(
                null, null, List.of(), checkUsers, restrictList, Collections.emptyMap(), List.of(),
                actions, entityActionFilter, List.of(), entityContext, null, radius,
                startTime, endTime, options, PREFIX, type);
    }

    private static void assertPlaceholderCountMatches(LookupRaw.BoundSql bound) {
        long placeholders = bound.sql().chars().filter(c -> c == '?').count();
        assertEquals(placeholders, bound.parameters().size(),
                "Placeholder count mismatch in SQL: " + bound.sql());
    }

    private static String extractCteBody(String sql, String cteName) {
        String marker = cteName + " AS MATERIALIZED (";
        int start = sql.indexOf(marker);
        assertTrue(start >= 0, "Expected CTE " + cteName + " in SQL: " + sql);
        int depth = 0;
        int bodyStart = start + marker.length();
        for (int i = bodyStart; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (ch == '(') {
                depth++;
            }
            else if (ch == ')') {
                if (depth == 0) {
                    return sql.substring(bodyStart, i);
                }
                depth--;
            }
        }
        throw new AssertionError("Unclosed CTE " + cteName);
    }
}
