package net.coreprotect.security;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.coreprotect.command.CommandExecutorPool;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.rollback.Rollback;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupRollbackState;

class QuerySqlSecurityTest {

    @AfterEach
    void tearDown() {
        QueryGuard.resetForTesting();
        CommandExecutorPool.resetForTesting();
        LookupRaw.setPostgresRollbackStateTableEnabled(true);
    }

    @Test
    void parameterizedListPredicatesUsePgAnyAndMysqlPlaceholders() {
        LookupRaw.SqlBuilder pgInt = new LookupRaw.SqlBuilder();
        pgInt.appendIntList("\"user\"", new int[] { 7, 42, 99 }, false, DatabaseType.POSTGRESQL_TIMESCALEDB);
        LookupRaw.BoundSql pgIntBound = pgInt.build();
        assertEquals("\"user\" = ANY(?::int[])", pgIntBound.sql());
        assertEquals(1, pgIntBound.parameters().size());
        LookupRaw.ArrayParam intArray = assertInstanceOf(LookupRaw.ArrayParam.class, pgIntBound.parameters().get(0));
        assertEquals("int4", intArray.sqlTypeName());
        assertArrayEquals(new Object[] { 7, 42, 99 }, intArray.elements());

        LookupRaw.SqlBuilder pgLong = new LookupRaw.SqlBuilder();
        pgLong.appendLongList("rowid", new long[] { 100L, 200L }, false, DatabaseType.POSTGRESQL);
        LookupRaw.BoundSql pgLongBound = pgLong.build();
        assertEquals("rowid = ANY(?::bigint[])", pgLongBound.sql());
        LookupRaw.ArrayParam longArray = assertInstanceOf(LookupRaw.ArrayParam.class, pgLongBound.parameters().get(0));
        assertEquals("int8", longArray.sqlTypeName());
        assertArrayEquals(new Object[] { 100L, 200L }, longArray.elements());

        LookupRaw.SqlBuilder mysqlInt = new LookupRaw.SqlBuilder();
        mysqlInt.appendIntList("user", new int[] { 7, 42, 99 }, false, DatabaseType.MYSQL);
        LookupRaw.BoundSql mysqlIntBound = mysqlInt.build();
        assertEquals("user IN (?,?,?)", mysqlIntBound.sql());
        assertEquals(List.of(7, 42, 99), mysqlIntBound.parameters());

        LookupRaw.SqlBuilder pgNegated = new LookupRaw.SqlBuilder();
        pgNegated.appendIntList("type", new int[] { 1, 2 }, true, DatabaseType.POSTGRESQL);
        assertEquals("NOT (type = ANY(?::int[]))", pgNegated.build().sql());
    }

    @Test
    void smallRadiusRewritesToDiscreteInAndPgAddsGridBounds() {
        // Radius 2 around (-1, 64, -129): x in [-3..1] (span 5 <= 21), z in [-131..-127] (span 5 <= 21)
        // On grid-indexed PG/TimescaleDB tables (block, container, item, entity_container),
        // covering _grid_idx (wid, grid_x, grid_z, time DESC, rowid DESC) INCLUDE (x, y, z) serves
        // radius lookups via range x/z + grid_x/grid_z without Cartesian x = ANY(...) AND z = ANY(...).
        // grid_x in [-1, 0] (span 2 <= 16 -> ANY), grid_z in [-2, -1] (span 2 <= 16 -> ANY)
        LookupRaw.BoundSql pgSmall = LookupRaw.buildSpatialPredicate(
                "block", 1, -3, 1, 60, 68, -131, -127, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgSmall.sql().contains("wid = ?"));
        assertTrue(pgSmall.sql().contains("x >= ? AND x <= ? AND z >= ? AND z <= ?"), pgSmall.sql());
        assertFalse(pgSmall.sql().contains(" x = ANY(?::int[])"), pgSmall.sql());
        assertFalse(pgSmall.sql().contains(" z = ANY(?::int[])"), pgSmall.sql());
        assertTrue(pgSmall.sql().contains("y >= ? AND y <= ?"));
        assertTrue(pgSmall.sql().contains("grid_x = ANY(?::int[]) AND grid_z = ANY(?::int[])"), pgSmall.sql());

        List<Object> pgParams = pgSmall.parameters();
        // wid=1, xmin=-3, xmax=1, zmin=-131, zmax=-127, ymin=60, ymax=68, gridXArray=[-1,0], gridZArray=[-2,-1]
        assertEquals(9, pgParams.size());
        assertEquals(1, pgParams.get(0));
        assertEquals(-3, pgParams.get(1));
        assertEquals(1, pgParams.get(2));
        assertEquals(-131, pgParams.get(3));
        assertEquals(-127, pgParams.get(4));
        assertEquals(60, pgParams.get(5));
        assertEquals(68, pgParams.get(6));
        LookupRaw.ArrayParam gridXArr = assertInstanceOf(LookupRaw.ArrayParam.class, pgParams.get(7));
        assertArrayEquals(new Object[] { -1, 0 }, gridXArr.elements());
        LookupRaw.ArrayParam gridZArr = assertInstanceOf(LookupRaw.ArrayParam.class, pgParams.get(8));
        assertArrayEquals(new Object[] { -2, -1 }, gridZArr.elements());

        // Non-grid PG table ("sign") retains discrete x = ANY(?::int[]) AND z = ANY(?::int[]) with no grid_x/grid_z
        LookupRaw.BoundSql pgSignSmall = LookupRaw.buildSpatialPredicate(
                "sign", 1, -3, 1, 60, 68, -131, -127, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgSignSmall.sql().contains("wid = ?"));
        assertTrue(pgSignSmall.sql().contains("x = ANY(?::int[])"), pgSignSmall.sql());
        assertTrue(pgSignSmall.sql().contains("z = ANY(?::int[])"), pgSignSmall.sql());
        assertTrue(pgSignSmall.sql().contains("y >= ? AND y <= ?"), pgSignSmall.sql());
        assertFalse(pgSignSmall.sql().contains("grid_x"), pgSignSmall.sql());
        assertEquals(5, pgSignSmall.parameters().size());
        LookupRaw.ArrayParam signXArr = assertInstanceOf(LookupRaw.ArrayParam.class, pgSignSmall.parameters().get(1));
        assertArrayEquals(new Object[] { -3, -2, -1, 0, 1 }, signXArr.elements());
        LookupRaw.ArrayParam signZArr = assertInstanceOf(LookupRaw.ArrayParam.class, pgSignSmall.parameters().get(2));
        assertArrayEquals(new Object[] { -131, -130, -129, -128, -127 }, signZArr.elements());

        // Single grid cell (min == max): uses exact equality grid_x = ? AND grid_z = ?
        LookupRaw.BoundSql pgSameGrid = LookupRaw.buildSpatialPredicate(
                "block", 1, 100, 110, 60, 70, 200, 210, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgSameGrid.sql().contains("grid_x = ? AND grid_z = ?"), pgSameGrid.sql());
        assertFalse(pgSameGrid.sql().contains("BETWEEN"), pgSameGrid.sql());
        assertEquals(0, pgSameGrid.parameters().get(pgSameGrid.parameters().size() - 2));
        assertEquals(1, pgSameGrid.parameters().get(pgSameGrid.parameters().size() - 1));

        // MySQL small radius: uses x IN (?,?,?,?,?) AND z IN (?,?,?,?,?), no grid_x/grid_z
        LookupRaw.BoundSql mysqlSmall = LookupRaw.buildSpatialPredicate(
                "block", 1, 10, 12, null, null, 20, 22, DatabaseType.MYSQL);
        assertTrue(mysqlSmall.sql().contains("x IN (?,?,?)"));
        assertTrue(mysqlSmall.sql().contains("z IN (?,?,?)"));
        assertFalse(mysqlSmall.sql().contains("grid_x"));
        assertEquals(List.of(1, 10, 11, 12, 20, 21, 22), mysqlSmall.parameters());

        // Medium radius (span 101 > 21, grid span <= 16): range x/z + grid_x = ? AND grid_z = ANY(?::int[])
        LookupRaw.BoundSql pgMedium = LookupRaw.buildSpatialPredicate(
                "block", 1, 0, 100, null, null, 0, 256, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgMedium.sql().contains("x >= ? AND x <= ? AND z >= ? AND z <= ?"));
        assertTrue(pgMedium.sql().contains("grid_x = ? AND grid_z = ANY(?::int[])"), pgMedium.sql());
        assertEquals(0, pgMedium.parameters().get(5));
        LookupRaw.ArrayParam medGridZ = assertInstanceOf(LookupRaw.ArrayParam.class, pgMedium.parameters().get(6));
        assertArrayEquals(new Object[] { 0, 1, 2 }, medGridZ.elements());

        // Huge radius (grid span > 16): falls back to grid_x BETWEEN ? AND ? AND grid_z BETWEEN ? AND ?
        LookupRaw.BoundSql pgHuge = LookupRaw.buildSpatialPredicate(
                "block", 1, 0, 5000, null, null, 0, 5000, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgHuge.sql().contains("grid_x BETWEEN ? AND ? AND grid_z BETWEEN ? AND ?"), pgHuge.sql());
        assertEquals(List.of(1, 0, 5000, 0, 5000, 0, 39, 0, 39), pgHuge.parameters());
    }

    @Test
    void rollbackStatePlanBSqlForPostgresAndMysql() {
        TablePrefix prefix = TablePrefix.of("co_");

        LookupRaw.BoundSql pgNotRolledBack = LookupRaw.buildRollbackStatePredicate(
                "block", "", LookupRollbackState.NOT_ROLLED_BACK, false, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgNotRolledBack.sql().startsWith("NOT EXISTS (SELECT 1 FROM co_rollback_state rs WHERE rs.table_id = ? AND rs.event_time = time AND rs.event_rowid = rowid"));
        assertTrue(pgNotRolledBack.sql().contains("rs.rolled_back = ANY(?::smallint[])"));

        LookupRaw.BoundSql pgRolledBack = LookupRaw.buildRollbackStatePredicate(
                "block", "b", LookupRollbackState.ROLLED_BACK, false, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgRolledBack.sql().startsWith("EXISTS (SELECT 1 FROM co_rollback_state rs WHERE rs.table_id = ? AND rs.event_time = b.time AND rs.event_rowid = b.rowid"));

        LookupRaw.BoundSql mysqlNotRolledBack = LookupRaw.buildRollbackStatePredicate(
                "block", "", LookupRollbackState.NOT_ROLLED_BACK, false, prefix, DatabaseType.MYSQL);
        assertEquals("rolled_back IN (?,?)", mysqlNotRolledBack.sql());
        assertEquals(List.of((short) 0, (short) 2), mysqlNotRolledBack.parameters());

        LookupRaw.BoundSql inner = new LookupRaw.SqlBuilder()
                .append("SELECT rowid as id, time, meta_id, meta as raw_metadata FROM co_block LIMIT ?").addInt(10).build();
        LookupRaw.BoundSql wrapped = LookupRaw.wrapWithRollbackStateJoin(
                inner, LookupRaw.ROLLBACK_TABLE_BLOCK, " ORDER BY q.time DESC, q.id DESC", prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(wrapped.sql().contains("LEFT JOIN co_rollback_state rs ON rs.table_id = ? AND rs.event_rowid = q.id"));
        assertTrue(wrapped.sql().contains("COALESCE(rs.rolled_back, 0) AS effective_rolled_back"));

        LookupRaw.BoundSql wrappedWithMeta = LookupRaw.wrapWithRollbackStateJoin(
                inner, true, LookupRaw.ROLLBACK_TABLE_BLOCK, "meta", " ORDER BY q.time DESC, q.id DESC", prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(wrappedWithMeta.sql().contains("COALESCE(m.data, q.raw_metadata) AS meta"), wrappedWithMeta.sql());
        assertTrue(wrappedWithMeta.sql().contains("LEFT JOIN co_item_meta_map m ON m.id = q.meta_id"), wrappedWithMeta.sql());
        assertTrue(wrappedWithMeta.sql().contains("LEFT JOIN co_rollback_state rs ON rs.table_id = ? AND rs.event_rowid = q.id"), wrappedWithMeta.sql());

        LookupRaw.BoundSql restoreSql = LookupRaw.buildRestoreReverseLookupSql(
                prefix, DatabaseType.POSTGRESQL_TIMESCALEDB, "block", 1000L, 2000L, false, 5000);
        assertTrue(restoreSql.sql().contains("FROM co_rollback_state rs INNER JOIN co_block_read e ON e.time = rs.event_time AND e.rowid = rs.event_rowid"));
        assertTrue(restoreSql.sql().contains("rs.event_time > ?"));
        assertTrue(restoreSql.sql().contains("rs.event_time <= ?"));
    }

    @Test
    void keysetPaginationPredicatesAreParameterized() {
        LookupCursor cursor = new LookupCursor(2, 10, 1700000000L, 1, 987654321L, true, 500L, 42);

        LookupRaw.BoundSql pgSingle = LookupRaw.buildKeysetPredicate("time", "rowid", null, cursor, DatabaseType.POSTGRESQL);
        assertEquals("time <= ? AND (time, rowid) < (?, ?)", pgSingle.sql());
        assertEquals(List.of(1700000000L, 1700000000L, 987654321L), pgSingle.parameters());

        LookupRaw.BoundSql pgMulti = LookupRaw.buildKeysetPredicate("time", "id", "tbl", cursor, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertEquals("time <= ? AND (time, tbl, id) < (?, ?, ?)", pgMulti.sql());
        assertEquals(List.of(1700000000L, 1700000000L, 1, 987654321L), pgMulti.parameters());

        LookupRaw.BoundSql mysqlSingle = LookupRaw.buildKeysetPredicate("time", "rowid", null, cursor, DatabaseType.MYSQL);
        assertEquals("(time < ? OR (time = ? AND rowid < ?))", mysqlSingle.sql());
        assertEquals(List.of(1700000000L, 1700000000L, 987654321L), mysqlSingle.parameters());
    }

    @Test
    void queryGuardEnforcesConcurrencyAndRowBudgetWithoutDynamicProxies() {
        QueryGuard.configureMaxConcurrentQueriesForTesting(2);
        try (QueryGuard.Permit p1 = QueryGuard.acquire(0L);
                QueryGuard.Permit p2 = QueryGuard.acquire(0L)) {
            assertEquals(2, QueryGuard.activeQueries());
            assertThrows(QueryGuard.QueryBusyException.class, () -> QueryGuard.acquire(0L));
            assertEquals(1L, QueryGuard.rejectedQueries());
        }
        assertEquals(0, QueryGuard.activeQueries());

        QueryGuard.RowBudget budget = QueryGuard.newRowBudget(3, 1024L);
        assertTrue(budget.tryConsumeRow(256));
        assertTrue(budget.tryConsumeRow(256));
        assertTrue(budget.tryConsumeRow(256));
        assertFalse(budget.tryConsumeRow(256));
        assertTrue(budget.isTruncated());
        assertEquals(3, budget.rowsConsumed());
    }

    @Test
    void commandExecutorPoolFailsFastWhenSaturated() throws InterruptedException {
        CommandExecutorPool.configureLookupPoolForTesting(1, 1, 1);
        CountDownLatch blocker = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        // 1 active + 1 queued -> 3rd submission must fail fast
        assertTrue(CommandExecutorPool.submitLookup(() -> {
            started.countDown();
            try {
                blocker.await(2, TimeUnit.SECONDS);
            }
            catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }));
        assertTrue(started.await(2, TimeUnit.SECONDS));
        assertTrue(CommandExecutorPool.submitLookup(() -> { }));
        assertFalse(CommandExecutorPool.submitLookup(() -> { }));
        assertEquals(1L, CommandExecutorPool.rejectedLookupTasks());
        blocker.countDown();
        CommandExecutorPool.resetForTesting();
    }

    @Test
    void rollbackBatchBudgetRespectsSixMillisecondFloor() {
        assertEquals(6_000_000L, Rollback.ROLLBACK_BATCH_BUDGET_FLOOR_NANOS);
        assertEquals(6_000_000L, Rollback.batchBudgetNanos(100.0D));
        assertTrue(Rollback.batchBudgetNanos(10.0D) >= 6_000_000L);
    }
}
