package net.coreprotect.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.lookup.BlockLookup;
import net.coreprotect.database.lookup.ChestTransactionLookup;
import net.coreprotect.database.lookup.EntityInteractionLookup;
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.database.lookup.InteractionLookup;
import net.coreprotect.database.lookup.SignMessageLookup;
import net.coreprotect.database.rollback.Rollback;
import net.coreprotect.database.statement.BlockStatement;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.database.statement.EntityStatement;
import net.coreprotect.database.statement.SignStatement;
import net.coreprotect.database.statement.StatementBatches;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.action.SignActions;
import net.coreprotect.model.entity.EntitySpawnData;
import net.coreprotect.model.entity.EntitySpawnRecord;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.model.rollback.SignRollbackChange;

class PostgresInspectorAndRollbackQueryTest {

    private final DatabaseType originalType = ConfigHandler.databaseType;
    private final String originalPrefix = ConfigHandler.prefix;

    @AfterEach
    void tearDown() {
        ConfigHandler.databaseType = originalType;
        ConfigHandler.prefix = originalPrefix;
        LookupRaw.setPostgresRollbackStateTableEnabled(true);
        QueryGuard.resetForTesting();
    }

    @Test
    void blockLookupUsesTimeFirstOrderGridPushdownAndBaseTableOnPostgres() {
        TablePrefix prefix = TablePrefix.of("hp_");
        int[] placedEntityTypes = new int[] { 10, 11 };

        LookupRaw.BoundSql pgWhere = BlockLookup.buildBlockWhere(
                1, -129, 64, -1, 0L, placedEntityTypes, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgWhere.sql().contains("wid = ? AND x = ? AND z = ? AND y = ? AND grid_x = ? AND grid_z = ?"));
        assertTrue(pgWhere.sql().contains("AND action = ANY(?::int[]) AND (action <> ? OR type = ANY(?::int[])) AND time >= ?"),
                "BlockLookup must use sargable action = ANY(0,1,3,13) AND (action <> 3 OR type = ANY(?)): " + pgWhere.sql());
        LookupRaw.ArrayParam pgActions = assertInstanceOf(LookupRaw.ArrayParam.class, pgWhere.parameters().get(6));
        assertEquals(List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE, LookupActions.ENTITY_KILL, LookupActions.ENTITY_SPAWN),
                List.of(pgActions.elements()));
        // wid=1, x=-129, z=-1, y=64, grid_x=(-129 >> 7 = -2), grid_z=(-1 >> 7 = -1)
        assertEquals(1, pgWhere.parameters().get(0));
        assertEquals(-129, pgWhere.parameters().get(1));
        assertEquals(-1, pgWhere.parameters().get(2));
        assertEquals(64, pgWhere.parameters().get(3));
        assertEquals(-2, pgWhere.parameters().get(4));
        assertEquals(-1, pgWhere.parameters().get(5));

        String columns = "rowid as id,time,\"user\",action,type,data,rolled_back";
        InspectorLookup.PreparedPage page = InspectorLookup.buildPage(
                "block", "USE INDEX(wid) ", pgWhere, columns,
                InspectorLookup.descendingEventOrder(DatabaseType.POSTGRESQL_TIMESCALEDB),
                true, false, 1, 4, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);

        String sql = page.query.sql();
        assertTrue(sql.contains("FROM hp_block WHERE"), "Inner query must hit base hypertable, not view: " + sql);
        assertFalse(sql.contains("hp_block_read"), "Must not expand hp_block_read view across chunks: " + sql);
        assertFalse(sql.contains("USE INDEX"), "Must strip MySQL index hints on PostgreSQL: " + sql);
        assertTrue(sql.contains("ORDER BY time DESC, rowid DESC LIMIT ? OFFSET ?"),
                "TimescaleDB ChunkAppend requires ORDER BY time DESC, rowid DESC: " + sql);
        assertTrue(sql.contains("LEFT JOIN hp_rollback_state rs ON rs.table_id = ? AND rs.event_rowid = q.id"),
                "Must join hp_rollback_state on final limited page only: " + sql);
        assertTrue(sql.contains("COALESCE(rs.rolled_back, 0) AS effective_rolled_back"), sql);
        assertFalse(sql.contains("q.rolled_back"), "Restored legacy rows must default to 0, not stale q.rolled_back: " + sql);
        assertTrue(sql.endsWith("ORDER BY q.time DESC, q.id DESC"), sql);
        assertTrue(page.wrappedRollbackState);

        // Fetch limit + 1 (5) for page 1, offset 0, table_id = 0
        List<Object> params = page.query.parameters();
        assertEquals(5, params.get(params.size() - 3));
        assertEquals(0L, params.get(params.size() - 2));
        assertEquals((short) LookupRaw.ROLLBACK_TABLE_BLOCK, params.get(params.size() - 1));

        // On PG/TimescaleDB, countQuery is a LIMIT 1 existence check against base hp_block (no LIMIT 10001 scan)
        String countSql = page.countQuery.sql();
        assertTrue(countSql.contains("FROM (SELECT 1 FROM hp_block WHERE"));
        assertFalse(countSql.contains("hp_block_read"));
        assertFalse(countSql.contains("USE INDEX"));
        assertEquals(1, page.countQuery.parameters().get(page.countQuery.parameters().size() - 1));

        // MySQL keeps legacy IN(...) and USE INDEX(wid) with no grid_x/grid_z and legacy COUNT_CAP + 1
        LookupRaw.BoundSql mysqlWhere = BlockLookup.buildBlockWhere(1, 10, 64, 20, 0L, placedEntityTypes, DatabaseType.MYSQL);
        assertFalse(mysqlWhere.sql().contains("grid_x"));
        assertTrue(mysqlWhere.sql().contains("action IN (?,?,?,?) AND (action <> ? OR type IN (?,?))"), mysqlWhere.sql());
        InspectorLookup.PreparedPage mysqlPage = InspectorLookup.buildPage(
                "block", "USE INDEX(wid) ", mysqlWhere, "rowid as id,time,user,action,type,data,rolled_back",
                InspectorLookup.descendingEventOrder(DatabaseType.MYSQL),
                true, false, 1, 4, TablePrefix.of("co_"), DatabaseType.MYSQL);
        assertTrue(mysqlPage.query.sql().contains("FROM co_block USE INDEX(wid) WHERE"));
        assertTrue(mysqlPage.query.sql().contains("ORDER BY rowid DESC LIMIT ? OFFSET ?"));
        assertFalse(mysqlPage.wrappedRollbackState);
        assertEquals(LookupRaw.COUNT_CAP + 1, mysqlPage.countQuery.parameters().get(mysqlPage.countQuery.parameters().size() - 1));
    }

    @Test
    void chestTransactionLookupOptimizesDoubleChestGridBoundsAndDeferredMetaJoin() {
        TablePrefix prefix = TablePrefix.of("hp_");

        // 1. Double chest along X inside the same 128x128 grid cell (x in {10, 11}, z = 20)
        LookupRaw.BoundSql sameGrid = ChestTransactionLookup.buildSpatialWhere(
                "container", 1, 10, 11, 64, 20, 20, false, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(sameGrid.sql().contains("wid = ? AND x IN (?, ?) AND z = ? AND y = ?"), sameGrid.sql());
        assertTrue(sameGrid.sql().contains("AND grid_x = ? AND grid_z = ?"),
                "Double chest in same grid cell must use exact segmentby equality: " + sameGrid.sql());
        assertFalse(sameGrid.sql().contains("BETWEEN"), sameGrid.sql());
        assertEquals(List.of(1, 10, 11, 20, 64, 0, 0), sameGrid.parameters());

        // 2. Double chest straddling 128-block grid boundary (x in {127, 128} -> grid_x 0..1; z in {-1, 0} -> grid_z -1..0)
        LookupRaw.BoundSql crossGrid = ChestTransactionLookup.buildSpatialWhere(
                "container", 2, 127, 128, 70, -1, 0, false, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(crossGrid.sql().contains("AND grid_x BETWEEN ? AND ? AND grid_z BETWEEN ? AND ?"), crossGrid.sql());
        assertEquals(List.of(2, 127, 128, -1, 0, 70, 0, 1, -1, 0), crossGrid.parameters());

        // 3. Exact single container click
        LookupRaw.BoundSql exact = ChestTransactionLookup.buildSpatialWhere(
                "container", 1, -256, -256, 32, 300, 300, true, DatabaseType.POSTGRESQL);
        assertEquals("wid = ? AND x = ? AND z = ? AND y = ? AND grid_x = ? AND grid_z = ?", exact.sql());
        assertEquals(List.of(1, -256, 300, 32, -2, 2), exact.parameters());

        // 4. Container page query defers BOTH item_meta_map AND rollback_state joins outside the LIMIT
        String columns = "rowid as id,time,\"user\",wid,x,y,z,action,type,data,amount,meta_id,metadata as raw_metadata,rolled_back";
        InspectorLookup.PreparedPage page = InspectorLookup.buildPage(
                "container", "", sameGrid, columns,
                InspectorLookup.descendingEventOrder(DatabaseType.POSTGRESQL_TIMESCALEDB),
                true, true, 1, 7, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        String sql = page.query.sql();
        assertTrue(sql.contains("FROM hp_container WHERE"), sql);
        assertFalse(sql.contains("hp_container_read"), sql);
        assertTrue(sql.contains("ORDER BY time DESC, rowid DESC LIMIT ? OFFSET ?"), sql);
        assertTrue(sql.contains("COALESCE(m.data, q.raw_metadata) AS metadata"), sql);
        assertTrue(sql.contains("LEFT JOIN hp_item_meta_map m ON m.id = q.meta_id"), sql);
        assertTrue(sql.contains("LEFT JOIN hp_rollback_state rs ON rs.table_id = ? AND rs.event_rowid = q.id"), sql);
        assertTrue(sql.contains("COALESCE(rs.rolled_back, 0) AS effective_rolled_back"), sql);
        assertFalse(sql.contains("q.rolled_back"), sql);
        assertTrue(sql.endsWith("ORDER BY q.time DESC, q.id DESC"), sql);
        assertEquals((short) LookupRaw.ROLLBACK_TABLE_CONTAINER,
                page.query.parameters().get(page.query.parameters().size() - 1));

        // 5. MySQL double chest omits grid_x/grid_z
        LookupRaw.BoundSql mysqlDouble = ChestTransactionLookup.buildSpatialWhere(
                "container", 1, 10, 11, 64, 20, 20, false, DatabaseType.MYSQL);
        assertFalse(mysqlDouble.sql().contains("grid_x"));
        assertEquals("wid = ? AND x IN (?, ?) AND z = ? AND y = ?", mysqlDouble.sql());
    }

    @Test
    void interactionSignAndOrderNormalizationWorkCorrectlyOnPostgres() {
        TablePrefix prefix = TablePrefix.of("hp_");

        // InteractionLookup: grid_x/grid_z pushdown + defense-in-depth normalization of legacy "rowid DESC"
        LookupRaw.BoundSql interactionWhere = InteractionLookup.buildInteractionWhere(
                1, 256, 64, -128, 0L, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(interactionWhere.sql().contains("AND grid_x = ? AND grid_z = ?"));
        assertEquals(List.of(1, 256, -128, 64, 2, -1, LookupActions.INTERACTION, 0L), interactionWhere.parameters());

        InspectorLookup.PreparedPage normalizedPage = InspectorLookup.buildPage(
                "block", "USE INDEX(wid) ", interactionWhere,
                "rowid as id,time,\"user\",action,type,data,rolled_back",
                "rowid DESC", true, false, 1, 4, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(normalizedPage.query.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ? OFFSET ?"),
                "Legacy rowid DESC must auto-upgrade on PostgreSQL: " + normalizedPage.query.sql());

        // SignMessageLookup: hp_sign segments by wid (no grid_x/grid_z), uses ANY(?::int[]), ORDER BY time DESC, rowid DESC
        LookupRaw.BoundSql signWhere = SignMessageLookup.buildSignWhere(
                1, 50, 70, 60, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertFalse(signWhere.sql().contains("grid_x"), "hp_sign has no grid_x column: " + signWhere.sql());
        assertTrue(signWhere.sql().contains("action = ANY(?::int[])"), signWhere.sql());
        LookupRaw.ArrayParam signActions = assertInstanceOf(LookupRaw.ArrayParam.class, signWhere.parameters().get(4));
        assertEquals("int4", signActions.sqlTypeName());
        assertEquals(List.of(SignActions.PLACE, SignActions.EDIT), List.of(signActions.elements()));
        InspectorLookup.PreparedPage signPage = InspectorLookup.buildPage(
                "sign", "USE INDEX(wid) ", signWhere,
                "rowid as id,time,\"user\",face,line_1,line_2,line_3,line_4,line_5,line_6,line_7,line_8,rolled_back",
                InspectorLookup.descendingEventOrder(DatabaseType.POSTGRESQL_TIMESCALEDB),
                true, false, 1, 7, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(signPage.query.sql().contains("FROM hp_sign WHERE"));
        assertTrue(signPage.query.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ? OFFSET ?"));
        assertEquals((short) LookupRaw.ROLLBACK_TABLE_SIGN,
                signPage.query.parameters().get(signPage.query.parameters().size() - 1));
    }

    @Test
    void resolveTotalCountSkipsSecondQueryWhenPageProvesExactCount() throws Exception {
        TablePrefix prefix = TablePrefix.of("hp_");
        LookupRaw.BoundSql where = InteractionLookup.buildInteractionWhere(
                1, 10, 64, 20, 0L, DatabaseType.POSTGRESQL_TIMESCALEDB);
        InspectorLookup.PreparedPage page1 = InspectorLookup.buildPage(
                "block", "", where, "rowid as id,time,\"user\",action,type,data,rolled_back",
                InspectorLookup.PG_DESCENDING_EVENT_ORDER, true, false, 1, 7, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        InspectorLookup.PreparedPage page3 = InspectorLookup.buildPage(
                "block", "", where, "rowid as id,time,\"user\",action,type,data,rolled_back",
                InspectorLookup.PG_DESCENDING_EVENT_ORDER, true, false, 3, 7, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);

        AtomicInteger countQueriesExecuted = new AtomicInteger();
        Statement mockStmt = mockStatementWithCountResult(countQueriesExecuted, 250L);

        // Single-page hit (3 rows, no more): exact count = 3, ZERO count query!
        assertEquals(3L, InspectorLookup.resolveTotalCount(mockStmt, page1, 3, false));
        assertEquals(0, countQueriesExecuted.get());

        // Empty page 1: exact count = 0, ZERO count query!
        assertEquals(0L, InspectorLookup.resolveTotalCount(mockStmt, page1, 0, false));
        assertEquals(0, countQueriesExecuted.get());

        // Last page (page 3, offset 14, 2 rows, no more): exact count = 16, ZERO count query!
        assertEquals(16L, InspectorLookup.resolveTotalCount(mockStmt, page3, 2, false));
        assertEquals(0, countQueriesExecuted.get());

        // Multi-page on PG/TimescaleDB (hasMore == true): skips unbounded COUNT(*) scan and returns lower-bound count!
        assertEquals(8L, InspectorLookup.resolveTotalCount(mockStmt, page1, 7, true));
        assertEquals(0, countQueriesExecuted.get());
        assertTrue(InspectorLookup.isLowerBoundCount(page1, true));
        assertFalse(InspectorLookup.isLowerBoundCount(page1, false));

        // Out-of-range empty page > 1 on PG: runs LIMIT 1 existence check once to distinguish NO_RESULTS_PAGE vs NO_DATA!
        assertEquals(250L, InspectorLookup.resolveTotalCount(mockStmt, page3, 0, false));
        assertEquals(1, countQueriesExecuted.get());

        // MySQL preserves legacy capped COUNT(*) on hasMore == true
        LookupRaw.BoundSql mysqlWhere = InteractionLookup.buildInteractionWhere(1, 10, 64, 20, 0L, DatabaseType.MYSQL);
        InspectorLookup.PreparedPage mysqlPage1 = InspectorLookup.buildPage(
                "block", "", mysqlWhere, "rowid as id,time,user,action,type,data,rolled_back",
                InspectorLookup.descendingEventOrder(DatabaseType.MYSQL), true, false, 1, 7, TablePrefix.of("co_"), DatabaseType.MYSQL);
        assertEquals(250L, InspectorLookup.resolveTotalCount(mockStmt, mysqlPage1, 7, true));
        assertEquals(2, countQueriesExecuted.get());
        assertFalse(InspectorLookup.isLowerBoundCount(mysqlPage1, true));
    }

    @Test
    void whoPlacedUsesTimeFirstOrderAndGridPushdownOnPostgres() {
        LookupRaw.BoundSql pgSql = net.coreprotect.database.BlockLookup.buildWhoPlacedSql(
                1, -129, 64, 256, TablePrefix.of("hp_"), DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgSql.sql().contains("FROM hp_block WHERE wid = ? AND x = ? AND z = ? AND y = ? AND grid_x = ? AND grid_z = ?"), pgSql.sql());
        assertTrue(pgSql.sql().contains("ORDER BY time DESC, rowid DESC LIMIT 1 OFFSET 0"), pgSql.sql());
        assertFalse(pgSql.sql().contains("USE INDEX"), pgSql.sql());
        assertEquals(1, pgSql.parameters().get(0));
        assertEquals(-129, pgSql.parameters().get(1));
        assertEquals(256, pgSql.parameters().get(2));
        assertEquals(64, pgSql.parameters().get(3));
        assertEquals(-2, pgSql.parameters().get(4));
        assertEquals(2, pgSql.parameters().get(5));

        LookupRaw.BoundSql mysqlSql = net.coreprotect.database.BlockLookup.buildWhoPlacedSql(
                1, 10, 64, 20, TablePrefix.of("co_"), DatabaseType.MYSQL);
        assertTrue(mysqlSql.sql().contains("ORDER BY rowid DESC LIMIT 1 OFFSET 0"), mysqlSql.sql());
        assertFalse(mysqlSql.sql().contains("grid_x"), mysqlSql.sql());
    }

    @Test
    void entityInspectorLookupsPushSpawnTimeLowerBoundAndLoadTimeColumn() throws Exception {
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        ConfigHandler.prefix = "hp_";
        List<String> capturedSql = new ArrayList<>();
        Connection conn = recordingConnection(capturedSql, new ArrayList<>(), new AtomicInteger());
        EntitySpawnStatement.loadLocationRecords(conn, List.of(42));
        assertEquals(1, capturedSql.size());
        assertTrue(capturedSql.get(0).contains("rowid AS id,kill_rowid,time,uuid,"), capturedSql.get(0));

        EntitySpawnRecord record = new EntitySpawnRecord(42, 0, UUID.randomUUID(), 1, 0, 64, 0, 1, 0, 64, 0, 0f, 0f, false, null, 1_700_000_500L);
        assertEquals(1_700_000_500L, record.getSpawnTime());

        LookupRaw.BoundSql ecWhere = ChestTransactionLookup.buildEntityContainerWhere(42, record.getSpawnTime() - 60L);
        assertEquals("entity_spawn_rowid = ? AND time >= ?", ecWhere.sql());
        assertEquals(List.of(42, 1_700_000_440L), ecWhere.parameters());

        LookupRaw.BoundSql eiWhere = EntityInteractionLookup.buildEntityInteractionWhere(42, record.getSpawnTime() - 60L);
        assertEquals("entity_spawn_rowid = ? AND time >= ?", eiWhere.sql());
        assertEquals(List.of(42, 1_700_000_440L), eiWhere.parameters());
    }

    @Test
    void entityBlockLookupBoundsTimeSpatialAndCapsPageOneFetchLimit() {
        TablePrefix prefix = TablePrefix.of("hp_");
        LookupRaw.BoundSql bounded = BlockLookup.buildEntityBlockWhere(
                new long[] { 101L, 202L },
                1_700_000_000L, 1_700_000_200L,
                new int[] { 1 }, new int[] { -2, -1 }, new int[] { 3 },
                DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(bounded.sql().contains("rowid = ANY(?::bigint[])"), bounded.sql());
        assertTrue(bounded.sql().contains("AND wid = ?"), bounded.sql());
        assertTrue(bounded.sql().contains("AND grid_x = ANY(?::int[])"), bounded.sql());
        assertTrue(bounded.sql().contains("AND grid_z = ?"), bounded.sql());
        assertTrue(bounded.sql().contains("AND time BETWEEN ? AND ?"), bounded.sql());

        InspectorLookup.PreparedPage cappedPage = InspectorLookup.buildPage(
                "block", "", bounded,
                "rowid as id,time,\"user\",action,type,data,rolled_back,wid,x,y,z",
                InspectorLookup.PG_DESCENDING_EVENT_ORDER, true, false,
                1, 4, 2, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        // Fetch limit must be capped to min(safeLimit + 1, rowIds.length) = min(5, 2) = 2
        List<Object> params = cappedPage.query.parameters();
        assertEquals(2, params.get(params.size() - 3));
        assertEquals(0L, params.get(params.size() - 2));
    }

    @Test
    void doubleChestLookupUsesTwoArmUnionAllAndRecentWindowProbeGuard() {
        TablePrefix prefix = TablePrefix.of("hp_");
        String columns = "rowid as id,time,\"user\",wid,x,y,z,action,type,data,amount,meta_id,metadata as raw_metadata,rolled_back";
        // Double chest straddling a 128-block grid boundary (x=127 -> grid_x=0; x=128 -> grid_x=1)
        InspectorLookup.PreparedPage doublePage = ChestTransactionLookup.buildDoubleChestPage(
                "container", 1, 127, 128, 64, 20, 20, 1_700_000_000L,
                columns, InspectorLookup.PG_DESCENDING_EVENT_ORDER, 1, 7, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        String sql = doublePage.query.sql();
        assertTrue(sql.contains("UNION ALL"), "Double chest must use 2-arm UNION ALL on PG: " + sql);
        assertFalse(sql.contains("IN (?, ?)"), "Double chest UNION ALL must use exact x = ? per arm: " + sql);
        assertFalse(sql.contains("BETWEEN"), "Double chest UNION ALL must use exact grid_x = ? per arm even on grid boundary: " + sql);
        assertTrue(sql.contains("wid = ? AND x = ? AND z = ? AND y = ? AND grid_x = ? AND grid_z = ? AND time >= ? ORDER BY time DESC, rowid DESC LIMIT ?"), sql);
        assertTrue(sql.contains(") AS u ORDER BY time DESC, id DESC LIMIT ? OFFSET ?"), sql);
        assertTrue(sql.contains("LEFT JOIN hp_item_meta_map m ON m.id = q.meta_id"), sql);
        assertTrue(sql.contains("LEFT JOIN hp_rollback_state rs ON rs.table_id = ? AND rs.event_rowid = q.id"), sql);
        assertTrue(sql.contains("COALESCE(rs.rolled_back, 0) AS effective_rolled_back"), sql);
        assertFalse(sql.contains("q.rolled_back"), sql);

        // Recent-window probe eligibility on /co i
        long now = 1_700_200_000L;
        assertTrue(InspectorLookup.shouldProbeRecentWindow(DatabaseType.POSTGRESQL_TIMESCALEDB, 1, 0L, now));
        assertTrue(InspectorLookup.shouldProbeRecentWindow(DatabaseType.POSTGRESQL, 1, now - 100_000L, now));
        assertFalse(InspectorLookup.shouldProbeRecentWindow(DatabaseType.POSTGRESQL_TIMESCALEDB, 2, 0L, now));
        assertFalse(InspectorLookup.shouldProbeRecentWindow(DatabaseType.POSTGRESQL_TIMESCALEDB, 1, now - 3600L, now));
        assertFalse(InspectorLookup.shouldProbeRecentWindow(DatabaseType.MYSQL, 1, 0L, now));
    }

    @Test
    void restoreRollbackStateWiringPreservesGeneralBlockRestoreSafety() {
        // Rollback (rollbackType == 0) and lookups always keep ANY
        assertEquals(LookupRollbackState.ANY, Rollback.resolveRestoreLookupState(0, false, List.of(LookupActions.CONTAINER), null, false));
        assertEquals(LookupRollbackState.ANY, Rollback.resolveRestoreLookupState(1, true, List.of(LookupActions.CONTAINER), null, false));

        // General block restores MUST keep ANY (verifier refinement #1)
        assertEquals(LookupRollbackState.ANY, Rollback.resolveRestoreLookupState(1, false, List.of(), null, false));
        assertEquals(LookupRollbackState.ANY, Rollback.resolveRestoreLookupState(1, false, List.of(LookupActions.BLOCK_BREAK), null, false));
        assertEquals(LookupRollbackState.ANY, Rollback.resolveRestoreLookupState(1, false, List.of(LookupActions.BLOCK_PLACE), null, false));
        assertEquals(LookupRollbackState.ANY, Rollback.resolveRestoreLookupState(1, false, List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE), null, false));
        assertEquals(LookupRollbackState.ANY, Rollback.resolveRestoreLookupState(1, false, List.of(LookupActions.BLOCK_BREAK, LookupActions.ENTITY_KILL), null, false));

        // Container, entity_container, inventory/item, sign, and entity-only restores safely use ROLLED_BACK
        assertEquals(LookupRollbackState.ROLLED_BACK, Rollback.resolveRestoreLookupState(1, false, List.of(), null, true));
        assertEquals(LookupRollbackState.ROLLED_BACK, Rollback.resolveRestoreLookupState(1, false, List.of(), 77, false));
        assertEquals(LookupRollbackState.ROLLED_BACK, Rollback.resolveRestoreLookupState(1, false, List.of(LookupActions.CONTAINER), null, false));
        assertEquals(LookupRollbackState.ROLLED_BACK, Rollback.resolveRestoreLookupState(1, false, List.of(LookupActions.INSPECT_CONTAINER), null, false));
        assertEquals(LookupRollbackState.ROLLED_BACK, Rollback.resolveRestoreLookupState(1, false, List.of(LookupActions.ITEM), null, false));
        assertEquals(LookupRollbackState.ROLLED_BACK, Rollback.resolveRestoreLookupState(1, false, List.of(LookupActions.SIGN), null, false));
        assertEquals(LookupRollbackState.ROLLED_BACK, Rollback.resolveRestoreLookupState(1, false, List.of(LookupActions.ENTITY_KILL), null, false));
        assertEquals(LookupRollbackState.ROLLED_BACK, Rollback.resolveRestoreLookupState(1, false, List.of(LookupActions.ENTITY_SPAWN), null, false));
        assertEquals(LookupRollbackState.ROLLED_BACK, Rollback.resolveRestoreLookupState(1, false, List.of(LookupActions.ENTITY_KILL, LookupActions.ENTITY_SPAWN), null, false));
    }

    @Test
    void entitySpawnDataCarriesBlockRowTimeAndUpdatesUsesDirectRollbackStateApply() throws Exception {
        EntitySpawnData rb = EntitySpawnData.rollback(500L, 1_700_000_500L, 12, null, new byte[] { 1 });
        assertEquals(500L, rb.getBlockRowId());
        assertEquals(1_700_000_500L, rb.getBlockRowTime());

        EntitySpawnData composite = EntitySpawnData.compositeRestore(500L, 1_700_000_500L, 600L, 1_700_000_600L, 12, 99);
        assertEquals(500L, composite.getBlockRowId());
        assertEquals(1_700_000_500L, composite.getBlockRowTime());
        assertEquals(600L, composite.getPairedBlockRowId());
        assertEquals(1_700_000_600L, composite.getPairedBlockRowTime());

        EntitySpawnData compositeRb = EntitySpawnData.compositeRollback(500L, 1_700_000_500L, 600L, 1_700_000_600L, 12, 99, null, new byte[] { 1 });
        assertEquals(1_700_000_500L, compositeRb.getBlockRowTime());
        assertEquals(1_700_000_600L, compositeRb.getPairedBlockRowTime());

        // Execute compositeRestore (rolledBack=0) and compositeRollback (rolledBack=1) on PG:
        // must use direct DELETE / INSERT on hp_rollback_state via PostgresRollbackState.apply, never scan hp_block via applyByRowIds
        List<String> executedSql = new ArrayList<>();
        Connection pgConn = updateRecordingConnection(executedSql);
        try (EntitySpawnStatement.Updates updates = new EntitySpawnStatement.Updates(
                pgConn, null, DatabaseType.POSTGRESQL_TIMESCALEDB, TablePrefix.of("hp_"))) {
            updates.apply(composite);
            org.bukkit.World world = (org.bukkit.World) Proxy.newProxyInstance(
                    org.bukkit.World.class.getClassLoader(),
                    new Class<?>[] { org.bukkit.World.class },
                    (proxy, method, args) -> "getName".equals(method.getName()) ? "world" : defaultReturn(method.getReturnType()));
            ConfigHandler.worlds.put("world", 1);
            EntitySpawnData rollbackWithLoc = EntitySpawnData.rollback(
                    500L, 1_700_000_500L, 12, new org.bukkit.Location(world, 10, 64, 20), new byte[] { 1 });
            updates.apply(rollbackWithLoc);
        }
        assertTrue(executedSql.stream().anyMatch(sql -> sql.startsWith("DELETE FROM hp_rollback_state WHERE table_id = ? AND event_rowid = ?")),
                "Expected direct PostgresRollbackState.apply DELETE, saw: " + executedSql);
        assertTrue(executedSql.stream().anyMatch(sql -> sql.startsWith("INSERT INTO hp_rollback_state (table_id, event_rowid, event_time, rolled_back) VALUES (?, ?, ?, ?)")),
                "Expected direct PostgresRollbackState.apply UPSERT when blockRowTime > 0, saw: " + executedSql);
        assertFalse(executedSql.stream().anyMatch(sql -> sql.contains("FROM hp_block WHERE rowid=ANY")),
                "Must NOT call applyByRowIds scanning hp_block when blockRowTime is known: " + executedSql);
    }

    @Test
    void entityKillBlockLookupUsesBoundedTimeWindowGridPushdownAndLimitOne() {
        TablePrefix prefix = TablePrefix.of("hp_");
        LookupRaw.BoundSql pgTight = BlockLookup.buildEntityKillBlockLookupSql(
                prefix, DatabaseType.POSTGRESQL_TIMESCALEDB, 42L, 1_700_000_000L, 1_700_000_010L, 100L, 1, 256, -129);
        assertEquals(
                "SELECT rowid AS id FROM hp_block WHERE wid = ? AND grid_x = ? AND grid_z = ? AND action = ? AND data = ? AND time BETWEEN ? AND ? AND rowid > ? ORDER BY time DESC, rowid DESC LIMIT 1",
                pgTight.sql());
        assertEquals(List.of(1, 2, -2, LookupActions.ENTITY_KILL, 42L, 1_700_000_000L, 1_700_000_010L, 100L), pgTight.parameters());

        LookupRaw.BoundSql mysqlWindow = BlockLookup.buildEntityKillBlockLookupSql(
                TablePrefix.of("co_"), DatabaseType.MYSQL, 42L, 1_700_000_000L, 1_700_000_120L, 0L, null, null, null);
        assertEquals(
                "SELECT rowid AS id FROM co_block WHERE action = ? AND data = ? AND time BETWEEN ? AND ? ORDER BY rowid DESC LIMIT 1",
                mysqlWindow.sql());
    }

    @Test
    void signStatementUsesTimeFirstOrderAndLateralUnnestOnPostgres() throws Exception {
        String pgBefore = SignStatement.buildLoadBlockStateSql("hp_", DatabaseType.POSTGRESQL_TIMESCALEDB, true);
        assertTrue(pgBefore.contains("\"user\"=?"), pgBefore);
        assertTrue(pgBefore.contains("AND face=?"), "PG sign state query must not wrap NOT NULL face in COALESCE: " + pgBefore);
        assertFalse(pgBefore.contains("COALESCE(face"), pgBefore);
        assertTrue(pgBefore.endsWith("ORDER BY time DESC, rowid DESC LIMIT 1"), pgBefore);

        String pgAfter = SignStatement.buildLoadBlockStateSql("hp_", DatabaseType.POSTGRESQL, false);
        assertTrue(pgAfter.contains("AND face=?"), pgAfter);
        assertFalse(pgAfter.contains("COALESCE(face"), pgAfter);
        assertTrue(pgAfter.endsWith("ORDER BY time ASC, rowid ASC LIMIT 1"), pgAfter);

        String mysqlBefore = SignStatement.buildLoadBlockStateSql("co_", DatabaseType.MYSQL, true);
        assertTrue(mysqlBefore.contains("user=?"), mysqlBefore);
        assertTrue(mysqlBefore.contains("AND COALESCE(face,0)=?"), mysqlBefore);
        assertTrue(mysqlBefore.endsWith("ORDER BY rowid DESC LIMIT 1"), mysqlBefore);

        String lateralSql = SignStatement.buildPostgresRollbackStatesSql("hp_");
        assertTrue(lateralSql.contains("unnest(?::bigint[], ?::bigint[], ?::smallint[], ?::int[], ?::int[], ?::int[], ?::smallint[])"), lateralSql);
        assertTrue(lateralSql.contains("CROSS JOIN LATERAL"), lateralSql);
        assertTrue(lateralSql.contains("AND s.face = req.face "), "PG lateral sign query must use direct s.face = req.face: " + lateralSql);
        assertFalse(lateralSql.contains("COALESCE(s.face"), lateralSql);
        assertTrue(lateralSql.contains("s.time <= req.after_time AND (s.time, s.rowid) < (req.after_time, req.after_id)"), lateralSql);
        assertTrue(lateralSql.contains("ORDER BY s.time DESC, s.rowid DESC LIMIT 1"), lateralSql);
        assertFalse(lateralSql.contains("UNION ALL"), lateralSql);

        // Execute loadRollbackStates on PG with a recording mock JDBC connection to verify array binds & free()
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        ConfigHandler.prefix = "hp_";
        List<String> capturedSql = new ArrayList<>();
        List<String> createdArrayTypes = new ArrayList<>();
        AtomicInteger freedArrays = new AtomicInteger();
        Connection conn = recordingConnection(capturedSql, createdArrayTypes, freedArrays);
        Statement stmt = statementFor(conn);

        SignRollbackChange change = new SignRollbackChange(null, true);
        Object[] row = new Object[15];
        row[0] = 500L;
        row[1] = 1_700_000_500;
        row[2] = 7;
        row[3] = 100;
        row[4] = 188_946;
        row[5] = -200;
        row[10] = 1;
        row[14] = change;
        SignStatement.loadRollbackStates(stmt, Collections.singletonList(row));

        assertEquals(1, capturedSql.size());
        assertEquals(lateralSql, capturedSql.get(0));
        assertEquals(List.of("int8", "int8", "int2", "int4", "int4", "int4", "int2"), createdArrayTypes);
        assertEquals(7, freedArrays.get(), "Every JDBC Array must be freed after query execution");
    }

    @Test
    void statementBatchesUsePgAnyArraysForBlockEntityAndEntitySpawnLookups() throws Exception {
        assertEquals("SELECT id FROM hp_block WHERE rowid = ANY(?::bigint[])",
                StatementBatches.buildBatchInSql("SELECT id FROM hp_block WHERE rowid", 3, "bigint", DatabaseType.POSTGRESQL_TIMESCALEDB));
        assertEquals("SELECT id FROM co_block WHERE rowid IN(?,?,?)",
                StatementBatches.buildBatchInSql("SELECT id FROM co_block WHERE rowid", 3, "bigint", DatabaseType.MYSQL));

        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        ConfigHandler.prefix = "hp_";
        List<String> capturedSql = new ArrayList<>();
        List<String> createdArrayTypes = new ArrayList<>();
        AtomicInteger freedArrays = new AtomicInteger();
        Connection conn = recordingConnection(capturedSql, createdArrayTypes, freedArrays);

        BlockStatement.loadTypesByRowIds(conn, List.of(10L, 20L, 30L));
        EntityStatement.loadData(conn, List.of(1, 2));
        EntitySpawnStatement.loadIdentities(conn, List.of(UUID.randomUUID(), UUID.randomUUID()));

        assertEquals(3, capturedSql.size());
        assertEquals("SELECT rowid AS id,type FROM hp_block WHERE rowid = ANY(?::bigint[])", capturedSql.get(0));
        assertEquals("SELECT rowid AS id,data FROM hp_entity WHERE rowid = ANY(?::int[])", capturedSql.get(1));
        assertEquals("SELECT rowid AS id,uuid,wid,origin_x,origin_y,origin_z,block_rowid FROM hp_entity_spawn WHERE uuid = ANY(?::uuid[])", capturedSql.get(2));
        assertEquals(List.of("int8", "int4", "uuid"), createdArrayTypes);
        assertEquals(3, freedArrays.get());
    }

    @Test
    void entitySpawnUpdatesNeverPreparesUpdateOnAppendOnlyBlockTableForPostgres() throws Exception {
        List<String> pgPrepared = new ArrayList<>();
        Connection pgConn = recordingConnection(pgPrepared, new ArrayList<>(), new AtomicInteger());
        try (EntitySpawnStatement.Updates ignored = new EntitySpawnStatement.Updates(
                pgConn, null, DatabaseType.POSTGRESQL_TIMESCALEDB, TablePrefix.of("hp_"))) {
            assertFalse(pgPrepared.isEmpty());
            for (String sql : pgPrepared) {
                assertFalse(sql.toUpperCase().contains("UPDATE HP_BLOCK"),
                        "PG must never prepare UPDATE on append-only hp_block: " + sql);
                assertFalse(sql.toUpperCase().contains("FROM HP_BLOCK"),
                        "PG must not prepare dead blockStateMatches query: " + sql);
            }
        }

        List<String> mysqlPrepared = new ArrayList<>();
        Connection mysqlConn = recordingConnection(mysqlPrepared, new ArrayList<>(), new AtomicInteger());
        try (EntitySpawnStatement.Updates ignored = new EntitySpawnStatement.Updates(
                mysqlConn, null, DatabaseType.MYSQL, TablePrefix.of("co_"))) {
            assertTrue(mysqlPrepared.stream().anyMatch(sql -> sql.startsWith("UPDATE co_block SET rolled_back=?")));
        }
    }

    @Test
    void interactionAndSignLookupsEmitLowerBoundPageNavigationOnPostgres() {
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        ConfigHandler.prefix = "hp_";
        ConfigHandler.playerIdCacheReversed.put(77, "inspector_actor");
        ConfigHandler.worlds.put("pg_inspect_world", 99);
        ConfigHandler.worldsReversed.put(99, "pg_inspect_world");
        new net.coreprotect.listener.channel.PluginChannelListener();
        try {
            org.bukkit.command.CommandSender sender = org.mockito.Mockito.mock(org.bukkit.command.CommandSender.class);
            org.mockito.Mockito.when(sender.getName()).thenReturn("inspector_tester");
            org.mockito.Mockito.when(sender.hasPermission(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);

            // InteractionLookup with 3 rows for limit=2 (hasMore=true) -> PG lower-bound page nav shows "1/2+"
            Statement interactionStmt = mockInspectorRowsStatement(3, false);
            String interactionText = InteractionLookup.performCoordinateLookup(
                    "co", interactionStmt, 99, 10, 64, 20, sender, 0, 1, 2, 0L);
            assertTrue(interactionText.contains("1/2+"), "Expected PG lower-bound '+' indicator in InteractionLookup: " + interactionText);

            // SignMessageLookup with 3 rows for limit=2 (hasMore=true) -> PG lower-bound page nav shows "1/2+"
            org.bukkit.World world = org.mockito.Mockito.mock(org.bukkit.World.class);
            org.mockito.Mockito.when(world.getName()).thenReturn("pg_inspect_world");
            org.bukkit.Location signLoc = new org.bukkit.Location(world, 10, 64, 20);
            Statement signStmt = mockInspectorRowsStatement(3, true);
            List<String> signLines = SignMessageLookup.performLookup("co", signStmt, signLoc, sender, 1, 2, 0L);
            assertTrue(signLines.stream().anyMatch(line -> line.contains("1/2+")),
                    "Expected PG lower-bound '+' indicator in SignMessageLookup: " + signLines);
        }
        finally {
            ConfigHandler.playerIdCacheReversed.remove(77);
            ConfigHandler.worlds.remove("pg_inspect_world");
            ConfigHandler.worldsReversed.remove(99);
        }
    }

    @Test
    void craftEngineCustomBlockInteractInspectHandlesNullBlockAndNullWorldSafely() {
        top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineHook hook =
                org.mockito.Mockito.mock(top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineHook.class);
        top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineListener listener =
                new top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineListener(hook);

        org.bukkit.entity.Player player = org.mockito.Mockito.mock(org.bukkit.entity.Player.class);
        UUID playerUuid = UUID.randomUUID();
        org.mockito.Mockito.when(player.getName()).thenReturn("ce_inspect_tester");
        org.mockito.Mockito.when(player.getUniqueId()).thenReturn(playerUuid);
        org.mockito.Mockito.when(player.hasPermission("coreprotect.inspect")).thenReturn(true);
        ConfigHandler.inspecting.put("ce_inspect_tester", true);
        try {
            // Case 1: event.bukkitBlock() == null
            net.momirealms.craftengine.bukkit.api.event.CustomBlockInteractEvent nullBlockEvent =
                    org.mockito.Mockito.mock(net.momirealms.craftengine.bukkit.api.event.CustomBlockInteractEvent.class);
            org.mockito.Mockito.when(nullBlockEvent.player()).thenReturn(player);
            org.mockito.Mockito.when(nullBlockEvent.bukkitBlock()).thenReturn(null);
            org.mockito.Mockito.when(nullBlockEvent.action()).thenReturn(
                    net.momirealms.craftengine.bukkit.api.event.CustomBlockInteractEvent.Action.RIGHT_CLICK);

            listener.onCustomBlockInteractInspect(nullBlockEvent);
            org.mockito.Mockito.verify(nullBlockEvent).setCancelled(true);
            org.mockito.Mockito.verifyNoInteractions(hook);

            // Case 2: event.bukkitBlock().getWorld() == null
            org.bukkit.block.Block worldlessBlock = org.mockito.Mockito.mock(org.bukkit.block.Block.class);
            org.mockito.Mockito.when(worldlessBlock.getWorld()).thenReturn(null);
            net.momirealms.craftengine.bukkit.api.event.CustomBlockInteractEvent nullWorldEvent =
                    org.mockito.Mockito.mock(net.momirealms.craftengine.bukkit.api.event.CustomBlockInteractEvent.class);
            org.mockito.Mockito.when(nullWorldEvent.player()).thenReturn(player);
            org.mockito.Mockito.when(nullWorldEvent.bukkitBlock()).thenReturn(worldlessBlock);
            org.mockito.Mockito.when(nullWorldEvent.action()).thenReturn(
                    net.momirealms.craftengine.bukkit.api.event.CustomBlockInteractEvent.Action.RIGHT_CLICK);

            listener.onCustomBlockInteractInspect(nullWorldEvent);
            org.mockito.Mockito.verify(nullWorldEvent).setCancelled(true);
            org.mockito.Mockito.verify(worldlessBlock, org.mockito.Mockito.never()).getState();
            org.mockito.Mockito.verifyNoInteractions(hook);
        }
        finally {
            ConfigHandler.inspecting.remove("ce_inspect_tester");
            top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge.clearRecentInspect(playerUuid);
        }
    }

    @Test
    void blockStatementLoadTypesByRowIdsUsesTimeBoundsAndLateralUnnestOnPostgres() throws Exception {
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        ConfigHandler.prefix = "hp_";
        List<String> capturedSql = new ArrayList<>();
        List<String> createdArrayTypes = new ArrayList<>();
        AtomicInteger freedArrays = new AtomicInteger();
        Connection conn = recordingConnection(capturedSql, createdArrayTypes, freedArrays);

        java.util.Map<Long, Long> timedIds = new java.util.LinkedHashMap<>();
        timedIds.put(1001L, 1_700_000_100L);
        timedIds.put(1002L, 1_700_000_500L);
        BlockStatement.loadTypesByRowIds(conn, timedIds);

        assertEquals(2, capturedSql.size());
        assertTrue(capturedSql.get(1).contains("WHERE rowid = ANY(?::bigint[])"), capturedSql.get(1));
        String sql = capturedSql.get(0);
        assertTrue(sql.contains("unnest(?::bigint[], ?::bigint[], ?::bigint[]) AS req(target_id, min_time, max_time)"), sql);
        assertTrue(sql.contains("CROSS JOIN LATERAL"), sql);
        assertTrue(sql.contains("WHERE b.time BETWEEN ? AND ? AND b.time BETWEEN req.min_time AND req.max_time AND b.rowid = req.target_id LIMIT 1"), sql);
        assertEquals(List.of("int8", "int8", "int8", "int8"), createdArrayTypes);
        assertEquals(4, freedArrays.get(), "Both the bounded probe and fallback must free their arrays");
    }

    @Test
    void steppedTimeWindowProbesExpandAcrossInteractionSignAndWhoPlacedLookups() throws Exception {
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        ConfigHandler.prefix = "hp_";
        ConfigHandler.playerIdCacheReversed.put(77, "inspector_actor");
        ConfigHandler.worlds.put("pg_step_world", 88);
        ConfigHandler.worldsReversed.put(88, "pg_step_world");
        new net.coreprotect.listener.channel.PluginChannelListener();
        try {
            // 1. SignMessageLookup.buildSignWhere supports minTime > 0
            LookupRaw.BoundSql timedSign = SignMessageLookup.buildSignWhere(88, 10, 64, 20, 1_700_000_000L, DatabaseType.POSTGRESQL_TIMESCALEDB);
            assertTrue(timedSign.sql().contains("AND time >= ?"), timedSign.sql());
            assertEquals(1_700_000_000L, timedSign.parameters().get(timedSign.parameters().size() - 1));

            // 2. BlockLookup.buildWhoPlacedSql supports minTime > 0
            LookupRaw.BoundSql timedWhoPlaced = net.coreprotect.database.BlockLookup.buildWhoPlacedSql(
                    88, 10, 64, 20, 1_700_000_000L, TablePrefix.of("hp_"), DatabaseType.POSTGRESQL_TIMESCALEDB);
            assertTrue(timedWhoPlaced.sql().contains("AND time >= ? ORDER BY time DESC, rowid DESC LIMIT 1 OFFSET 0"), timedWhoPlaced.sql());
            assertEquals(1_700_000_000L, timedWhoPlaced.parameters().get(timedWhoPlaced.parameters().size() - 1));

            // 3. whoPlaced stepped probe stops immediately on tier 2 (7d) when tier 1 (24h) is empty!
            List<String> whoPlacedSqls = new ArrayList<>();
            AtomicInteger whoPlacedCall = new AtomicInteger(0);
            Statement whoStmt = mockSteppedInspectorStatement(whoPlacedSqls, whoPlacedCall, 2, 1, false);
            org.bukkit.World world = org.mockito.Mockito.mock(org.bukkit.World.class);
            org.mockito.Mockito.when(world.getName()).thenReturn("pg_step_world");
            org.bukkit.block.BlockState blockState = org.mockito.Mockito.mock(org.bukkit.block.BlockState.class);
            org.mockito.Mockito.when(blockState.getWorld()).thenReturn(world);
            org.mockito.Mockito.when(blockState.getX()).thenReturn(10);
            org.mockito.Mockito.when(blockState.getY()).thenReturn(64);
            org.mockito.Mockito.when(blockState.getZ()).thenReturn(20);

            String placer = net.coreprotect.database.BlockLookup.whoPlaced(whoStmt, blockState);
            assertEquals("inspector_actor", placer);
            assertEquals(2, whoPlacedSqls.size(), "whoPlaced must stop at 7d tier (call 2) without scanning 30d/180d/full: " + whoPlacedSqls);
            assertTrue(whoPlacedSqls.get(0).contains("AND time >= ?"), whoPlacedSqls.get(0));
            assertTrue(whoPlacedSqls.get(1).contains("AND time >= ?"), whoPlacedSqls.get(1));

            // 4. InteractionLookup stepped probe expands 24h -> 7d -> stops on tier 2 when > limit rows hit!
            org.bukkit.command.CommandSender sender = org.mockito.Mockito.mock(org.bukkit.command.CommandSender.class);
            org.mockito.Mockito.when(sender.getName()).thenReturn("step_tester");
            org.mockito.Mockito.when(sender.hasPermission(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
            List<String> interactionSqls = new ArrayList<>();
            AtomicInteger interactionCall = new AtomicInteger(0);
            Statement interactionStmt = mockSteppedInspectorStatement(interactionSqls, interactionCall, 2, 3, false);
            String interactionText = InteractionLookup.performCoordinateLookup(
                    "co", interactionStmt, 88, 10, 64, 20, sender, 0, 1, 2, 0L);
            assertTrue(interactionText.contains("1/2+"), interactionText);
            assertEquals(2, interactionSqls.size(), "InteractionLookup must stop at 7d tier when hasMore=true: " + interactionSqls);

            // 5. SignMessageLookup stepped probe expands 24h -> 7d -> 30d -> 180d -> full (5 calls when sparse)
            List<String> signSqls = new ArrayList<>();
            AtomicInteger signCall = new AtomicInteger(0);
            Statement signStmt = mockSteppedInspectorStatement(signSqls, signCall, 5, 1, true);
            org.bukkit.Location signLoc = new org.bukkit.Location(world, 10, 64, 20);
            List<String> signLines = SignMessageLookup.performLookup("co", signStmt, signLoc, sender, 1, 2, 0L);
            assertFalse(signLines.isEmpty());
            assertEquals(5, signSqls.size(), "Sparse SignMessageLookup must step 24h->7d->30d->180d->full: " + signSqls);
            assertTrue(signSqls.get(0).contains("AND time >= ?"), signSqls.get(0));
            assertFalse(signSqls.get(4).contains("AND time >= ?"), "Final full fallback must have no time lower bound: " + signSqls.get(4));
        }
        finally {
            ConfigHandler.playerIdCacheReversed.remove(77);
            ConfigHandler.worlds.remove("pg_step_world");
            ConfigHandler.worldsReversed.remove(88);
        }
    }

    private static Statement mockSteppedInspectorStatement(List<String> capturedSqls, AtomicInteger callCounter,
            int hitOnCall, int hitRowCount, boolean signRows) {
        Connection conn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        capturedSqls.add((String) args[0]);
                        return (PreparedStatement) Proxy.newProxyInstance(
                                PreparedStatement.class.getClassLoader(),
                                new Class<?>[] { PreparedStatement.class },
                                (pProxy, pMethod, pArgs) -> {
                                    if ("executeQuery".equals(pMethod.getName())) {
                                        int call = callCounter.incrementAndGet();
                                        return inspectorRowsResultSet(call >= hitOnCall ? hitRowCount : 0, signRows);
                                    }
                                    return defaultReturn(pMethod.getReturnType());
                                });
                    }
                    if ("createArrayOf".equals(method.getName())) {
                        return mockArray(new AtomicInteger());
                    }
                    return defaultReturn(method.getReturnType());
                });
        return statementFor(conn);
    }

    private static Statement mockInspectorRowsStatement(int rowCount, boolean signRows) {
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> {
                    if ("executeQuery".equals(method.getName())) {
                        return inspectorRowsResultSet(rowCount, signRows);
                    }
                    return defaultReturn(method.getReturnType());
                });
        Connection conn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        return ps;
                    }
                    if ("createArrayOf".equals(method.getName())) {
                        return mockArray(new AtomicInteger());
                    }
                    return defaultReturn(method.getReturnType());
                });
        return statementFor(conn);
    }

    private static ResultSet inspectorRowsResultSet(int rowCount, boolean signRows) {
        return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[] { ResultSet.class },
                new java.lang.reflect.InvocationHandler() {
                    private int index = 0;

                    @Override
                    public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                        switch (method.getName()) {
                            case "next":
                                return ++index <= rowCount;
                            case "getInt": {
                                String col = String.valueOf(args[0]);
                                if ("user".equals(col)) {
                                    return 77;
                                }
                                if ("type".equals(col)) {
                                    return 1;
                                }
                                if ("face".equals(col)) {
                                    return 0;
                                }
                                return 0;
                            }
                            case "getLong":
                                return 1_700_000_000L - index;
                            case "getString":
                                return signRows && "line_1".equals(args[0]) ? "Sign line " + index : "";
                            default:
                                return defaultReturn(method.getReturnType());
                        }
                    }
                });
    }

    private static Statement mockStatementWithCountResult(AtomicInteger executedCount, long countValue) {
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> {
                    if ("executeQuery".equals(method.getName())) {
                        executedCount.incrementAndGet();
                        return singleLongResultSet(countValue);
                    }
                    return defaultReturn(method.getReturnType());
                });

        Connection conn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        return ps;
                    }
                    if ("createArrayOf".equals(method.getName())) {
                        return mockArray(new AtomicInteger());
                    }
                    return defaultReturn(method.getReturnType());
                });

        return statementFor(conn);
    }

    private static ResultSet singleLongResultSet(long value) {
        return (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[] { ResultSet.class },
                new java.lang.reflect.InvocationHandler() {
                    private boolean read;

                    @Override
                    public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                        switch (method.getName()) {
                            case "next":
                                if (!read) {
                                    read = true;
                                    return true;
                                }
                                return false;
                            case "getLong":
                                return value;
                            case "close":
                                return null;
                            default:
                                return defaultReturn(method.getReturnType());
                        }
                    }
                });
    }

    private static Connection updateRecordingConnection(List<String> preparedSql) {
        ResultSet emptyRs = (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> defaultReturn(method.getReturnType()));

        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "executeQuery":
                            return emptyRs;
                        case "executeUpdate":
                            return 1;
                        case "executeBatch":
                            return new int[] { 1 };
                        default:
                            return defaultReturn(method.getReturnType());
                    }
                });

        Connection[] connHolder = new Connection[1];
        Statement st = (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[] { Statement.class },
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        return connHolder[0];
                    }
                    return defaultReturn(method.getReturnType());
                });

        connHolder[0] = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "prepareStatement":
                            preparedSql.add((String) args[0]);
                            return ps;
                        case "createStatement":
                            return st;
                        case "getAutoCommit":
                            return true;
                        default:
                            return defaultReturn(method.getReturnType());
                    }
                });
        return connHolder[0];
    }

    private static Connection recordingConnection(List<String> preparedSql, List<String> arrayTypes, AtomicInteger freedArrays) {
        ResultSet emptyRs = (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> defaultReturn(method.getReturnType()));

        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> {
                    if ("executeQuery".equals(method.getName())) {
                        return emptyRs;
                    }
                    return defaultReturn(method.getReturnType());
                });

        Statement st = (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[] { Statement.class },
                (proxy, method, args) -> defaultReturn(method.getReturnType()));

        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "prepareStatement":
                            preparedSql.add((String) args[0]);
                            return ps;
                        case "createStatement":
                            return st;
                        case "createArrayOf":
                            arrayTypes.add((String) args[0]);
                            return mockArray(freedArrays);
                        default:
                            return defaultReturn(method.getReturnType());
                    }
                });
    }

    @Test
    void rollbackLookupOnPostgresMaintenanceConnectionStreamsWithout15sCap() {
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        ConfigHandler.prefix = "hp_";

        java.util.concurrent.atomic.AtomicBoolean autoCommit = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicBoolean sawFalseAutoCommitDuringExecute = new java.util.concurrent.atomic.AtomicBoolean(false);
        AtomicInteger commitCount = new AtomicInteger(0);
        AtomicInteger appliedFetchSize = new AtomicInteger(0);
        AtomicInteger appliedTimeout = new AtomicInteger(-1);
        List<String> events = new ArrayList<>();

        ResultSet emptyRs = (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[] { ResultSet.class },
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) {
                        events.add("rs.close");
                    }
                    return defaultReturn(method.getReturnType());
                });

        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "setFetchSize":
                            appliedFetchSize.set((Integer) args[0]);
                            return null;
                        case "setQueryTimeout":
                            appliedTimeout.set((Integer) args[0]);
                            return null;
                        case "executeQuery":
                            sawFalseAutoCommitDuringExecute.set(!autoCommit.get());
                            events.add("ps.executeQuery");
                            return emptyRs;
                        default:
                            return defaultReturn(method.getReturnType());
                    }
                });

        Connection conn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getAutoCommit":
                            return autoCommit.get();
                        case "setAutoCommit":
                            boolean next = (Boolean) args[0];
                            autoCommit.set(next);
                            events.add("setAutoCommit(" + next + ")");
                            return null;
                        case "commit":
                            commitCount.incrementAndGet();
                            events.add("commit");
                            return null;
                        case "prepareStatement":
                            return ps;
                        case "createArrayOf":
                            return mockArray(new AtomicInteger());
                        default:
                            return defaultReturn(method.getReturnType());
                    }
                });

        Statement callerStatement = statementFor(conn); // getQueryTimeout() == 0 (unbounded maintenance stmt)
        List<Object[]> rows = LookupRaw.performLookupRawInternal(
                callerStatement,
                null,
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyMap(),
                Collections.emptyList(),
                List.of(LookupActions.BLOCK_BREAK),
                net.coreprotect.model.action.EntityActionFilter.DEFAULT,
                Collections.emptyList(),
                net.coreprotect.model.lookup.EntityLookupContext.legacy(Collections.emptySet(), Collections.emptySet()),
                null,
                null,
                null,
                1_700_000_000L,
                1_700_086_400L,
                -1,
                -1,
                false,
                false,
                null,
                LookupRollbackState.NOT_ROLLED_BACK,
                null,
                0,
                null);

        assertEquals(0, rows.size());
        assertTrue(sawFalseAutoCommitDuringExecute.get(), "Rollback SELECT must run with autoCommit=false for pgjdbc streaming");
        assertEquals(QueryGuard.DEFAULT_FETCH_SIZE, appliedFetchSize.get(), "Rollback SELECT must set streaming fetchSize");
        assertEquals(-1, appliedTimeout.get(), "Rollback SELECT on unbounded maintenance statement must NOT be capped to 15s");
        assertEquals(1, commitCount.get(), "StreamingScope must commit the read transaction on exit");
        assertTrue(autoCommit.get(), "StreamingScope must restore autoCommit=true on exit");
        assertTrue(events.indexOf("rs.close") < events.indexOf("commit"),
                "ResultSet must close before StreamingScope commits: " + events);
    }

    private static Statement statementFor(Connection conn) {
        return (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[] { Statement.class },
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        return conn;
                    }
                    return defaultReturn(method.getReturnType());
                });
    }

    private static Array mockArray(AtomicInteger freed) {
        return (Array) Proxy.newProxyInstance(
                Array.class.getClassLoader(),
                new Class<?>[] { Array.class },
                (proxy, method, args) -> {
                    if ("free".equals(method.getName())) {
                        freed.incrementAndGet();
                        return null;
                    }
                    return defaultReturn(method.getReturnType());
                });
    }

    private static Object defaultReturn(Class<?> returnType) {
        if (returnType == boolean.class) {
            return false;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == long.class) {
            return 0L;
        }
        if (returnType == short.class) {
            return (short) 0;
        }
        if (returnType == double.class) {
            return 0.0D;
        }
        if (returnType == float.class) {
            return 0.0F;
        }
        return null;
    }
}
