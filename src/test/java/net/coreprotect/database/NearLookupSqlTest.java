package net.coreprotect.database;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.Set;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupRollbackState;
import org.junit.jupiter.api.Test;

class NearLookupSqlTest {
    private static String sql(EntityLookupContext context, DatabaseType type) throws Exception {
        return LookupRaw.buildLookupSql(null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(), List.of(),
                EntityActionFilter.DEFAULT, List.of(), context, null, new Integer[]{1, -2, 0, null, null, -2, 0}, 0, 0,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 11, true, true, null, LookupRollbackState.ANY, null, 1),
                TablePrefix.of("hp_"), type).sql();
    }

    @Test
    void unresolvedFallbackUsesSingleMaterializedCandidateCteWithoutDoubleLockingHypertables() throws Exception {
        var context = EntityLookupContext.legacy(Set.of(), Set.of());
        String tsSql = sql(context, DatabaseType.POSTGRESQL_TIMESCALEDB);
        // Single materialized scan of hp_entity_spawn + EXISTS executor gate on fallback path
        assertEquals(2, tsSql.split("FROM hp_entity_spawn WHERE", -1).length, tsSql);
        assertTrue(tsSql.startsWith("WITH hp_near_candidates AS MATERIALIZED (SELECT rowid,block_rowid,time FROM hp_entity_spawn WHERE ("), tsSql);
        assertTrue(tsSql.contains("EXISTS (SELECT 1 FROM hp_near_candidates"), tsSql);
        assertTrue(tsSql.contains("= ANY(ARRAY(SELECT block_rowid FROM hp_near_candidates"), tsSql);
        assertTrue(tsSql.contains("= ANY(ARRAY(SELECT rowid FROM hp_near_candidates"), tsSql);
        assertTrue(tsSql.contains("AND time >= (SELECT min(time) - 1 FROM hp_near_candidates"), tsSql);
        assertTrue(tsSql.contains("AND time <= (SELECT max(time) + 1 FROM hp_near_candidates"), tsSql);
        assertFalse(tsSql.contains("IN (SELECT rowid FROM hp_near_candidates"), tsSql);
        assertFalse(tsSql.contains("IN (SELECT block_rowid FROM hp_near_candidates"), tsSql);
        assertFalse(tsSql.contains("time + 0"), tsSql);
        // Must NEVER double-inline hypertables via sample/hits NOT MATERIALIZED CTEs (which 2-3x TimescaleDB chunk locks)
        assertFalse(tsSql.contains("sample AS MATERIALIZED"), tsSql);
        assertFalse(tsSql.contains("hits AS NOT MATERIALIZED"), tsSql);
        // Must query base hypertables (never _read views) and defer item_meta_map join to outer page
        assertFalse(tsSql.contains("_read"), tsSql);
        assertTrue(tsSql.contains("LEFT JOIN hp_item_meta_map m ON m.id = q.meta_id"), tsSql);
        assertTrue(tsSql.contains("COALESCE(m.data, q.raw_metadata) AS metadata"), tsSql);

        // Native PG also gets the single materialized fallback CTE
        String pgSql = sql(context, DatabaseType.POSTGRESQL);
        assertTrue(pgSql.startsWith("WITH hp_near_candidates AS MATERIALIZED ("), pgSql);
        assertFalse(pgSql.contains("sample AS MATERIALIZED"), pgSql);
        assertFalse(pgSql.contains("_read"), pgSql);

        // MySQL never emits PG MATERIALIZED CTE syntax
        assertFalse(sql(context, DatabaseType.MYSQL).contains("AS MATERIALIZED"));
    }

    @Test
    void gridIndexedSmallRadiusUsesRangeAndGridBoundsInsteadOfCartesianAny() throws Exception {
        var context = EntityLookupContext.reusable(Set.of(), Set.of(), List.of());
        String tsSql = sql(context, DatabaseType.POSTGRESQL_TIMESCALEDB);
        // Reusable empty context skips hp_near_candidates CTE entirely
        assertFalse(tsSql.contains("hp_near_candidates"), tsSql);
        // All 4 grid-indexed tables (block, container, entity_container, item) emit clean range predicates + grid bounds
        // for covering _grid_idx INCLUDE (x,y,z) instead of Cartesian x = ANY AND z = ANY
        String expectedGridPredicate = "(wid = ? AND x >= ? AND x <= ? AND z >= ? AND z <= ? AND grid_x = ANY(?::int[]) AND grid_z = ANY(?::int[]))";
        assertEquals(5, tsSql.split(java.util.regex.Pattern.quote(expectedGridPredicate), -1).length, tsSql);
        // Non-grid-indexed hp_entity_interaction still uses discrete x = ANY / z = ANY for small radius
        assertTrue(tsSql.contains("FROM hp_entity_interaction WHERE (wid = ? AND x = ANY(?::int[]) AND z = ANY(?::int[]))"), tsSql);
    }

    @Test
    void worldOnlyFallbackCteRestrictsToCrossWorldMovers() throws Exception {
        var context = EntityLookupContext.legacy(Set.of(), Set.of());
        // Block-spawn-only world lookup restricts hp_near_candidates CTE to cross-world movers
        String blockSpawnWorldSql = LookupRaw.buildLookupSql(null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(),
                List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE, LookupActions.ENTITY_SPAWN),
                EntityActionFilter.DEFAULT, List.of(), context, null, null, 0, 0,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 11, true, true, null, LookupRollbackState.ANY, null, 1),
                TablePrefix.of("hp_"), DatabaseType.POSTGRESQL_TIMESCALEDB).sql();
        assertTrue(blockSpawnWorldSql.contains("current_wid = ? AND wid <> current_wid"), blockSpawnWorldSql);

        // All-action world lookup (includes entity_container / entity_interaction) must NOT filter wid <> current_wid
        String allActionsWorldSql = LookupRaw.buildLookupSql(null, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(), List.of(),
                EntityActionFilter.DEFAULT, List.of(), context, null, null, 0, 0,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 11, true, true, null, LookupRollbackState.ANY, null, 1),
                TablePrefix.of("hp_"), DatabaseType.POSTGRESQL_TIMESCALEDB).sql();
        assertFalse(allActionsWorldSql.contains("wid <> current_wid"), allActionsWorldSql);
    }
}
