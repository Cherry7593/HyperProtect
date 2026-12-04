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
        LookupRaw.BoundSql pgSmall = LookupRaw.buildSpatialPredicate(
                "block", 1, -3, 1, 60, 68, -131, -127, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgSmall.sql().contains("wid = ?"));
        assertTrue(pgSmall.sql().contains("x = ANY(?::int[])"));
        assertTrue(pgSmall.sql().contains("z = ANY(?::int[])"));
        assertTrue(pgSmall.sql().contains("y >= ? AND y <= ?"));
        assertTrue(pgSmall.sql().contains("grid_x BETWEEN ? AND ? AND grid_z BETWEEN ? AND ?"));

        List<Object> pgParams = pgSmall.parameters();
        // wid=1, xArray, zArray, ymin=60, ymax=68, gridMinX=(-3>>7=-1), gridMaxX=(1>>7=0), gridMinZ=(-131>>7=-2), gridMaxZ=(-127>>7=-1)
        assertEquals(9, pgParams.size());
        assertEquals(1, pgParams.get(0));
        assertEquals(60, pgParams.get(3));
        assertEquals(68, pgParams.get(4));
        assertEquals(-1, pgParams.get(5));
        assertEquals(0, pgParams.get(6));
        assertEquals(-2, pgParams.get(7));
        assertEquals(-1, pgParams.get(8));

        // MySQL small radius: uses x IN (?,?,?,?,?) AND z IN (?,?,?,?,?), no grid_x/grid_z
        LookupRaw.BoundSql mysqlSmall = LookupRaw.buildSpatialPredicate(
                "block", 1, 10, 12, null, null, 20, 22, DatabaseType.MYSQL);
        assertTrue(mysqlSmall.sql().contains("x IN (?,?,?)"));
        assertTrue(mysqlSmall.sql().contains("z IN (?,?,?)"));
        assertFalse(mysqlSmall.sql().contains("grid_x"));
        assertEquals(List.of(1, 10, 11, 12, 20, 21, 22), mysqlSmall.parameters());

        // Large radius (span 101 > 21): falls back to range predicates + grid_x/grid_z on PG
        LookupRaw.BoundSql pgLarge = LookupRaw.buildSpatialPredicate(
                "block", 1, 0, 100, null, null, 0, 256, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgLarge.sql().contains("x >= ? AND x <= ? AND z >= ? AND z <= ?"));
        assertTrue(pgLarge.sql().contains("grid_x BETWEEN ? AND ? AND grid_z BETWEEN ? AND ?"));
        assertEquals(List.of(1, 0, 100, 0, 256, 0, 0, 0, 2), pgLarge.parameters());
    }

    @Test
    void rollbackStatePlanBSqlForPostgresAndMysql() {
        TablePrefix prefix = TablePrefix.of("co_");

        LookupRaw.BoundSql pgNotRolledBack = LookupRaw.buildRollbackStatePredicate(
                "block", "", LookupRollbackState.NOT_ROLLED_BACK, false, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgNotRolledBack.sql().startsWith("NOT EXISTS (SELECT 1 FROM co_rollback_state rs WHERE rs.table_id = ?"));
        assertTrue(pgNotRolledBack.sql().contains("rs.rolled_back = ANY(?::smallint[])"));

        LookupRaw.BoundSql pgRolledBack = LookupRaw.buildRollbackStatePredicate(
                "block", "", LookupRollbackState.ROLLED_BACK, false, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgRolledBack.sql().startsWith("EXISTS (SELECT 1 FROM co_rollback_state rs WHERE rs.table_id = ?"));

        LookupRaw.BoundSql mysqlNotRolledBack = LookupRaw.buildRollbackStatePredicate(
                "block", "", LookupRollbackState.NOT_ROLLED_BACK, false, prefix, DatabaseType.MYSQL);
        assertEquals("rolled_back IN (?,?)", mysqlNotRolledBack.sql());
        assertEquals(List.of((short) 0, (short) 2), mysqlNotRolledBack.parameters());

        LookupRaw.BoundSql inner = new LookupRaw.SqlBuilder()
                .append("SELECT rowid as id, time FROM co_block LIMIT ?").addInt(10).build();
        LookupRaw.BoundSql wrapped = LookupRaw.wrapWithRollbackStateJoin(
                inner, LookupRaw.ROLLBACK_TABLE_BLOCK, " ORDER BY q.time DESC, q.id DESC", prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(wrapped.sql().contains("LEFT JOIN co_rollback_state rs ON rs.table_id = ? AND rs.event_rowid = q.id"));
        assertTrue(wrapped.sql().contains("COALESCE(rs.rolled_back, 0) AS effective_rolled_back"));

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
        assertEquals("(time, rowid) < (?, ?)", pgSingle.sql());
        assertEquals(List.of(1700000000L, 987654321L), pgSingle.parameters());

        LookupRaw.BoundSql pgMulti = LookupRaw.buildKeysetPredicate("time", "id", "tbl", cursor, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertEquals("(time, tbl, id) < (?, ?, ?)", pgMulti.sql());
        assertEquals(List.of(1700000000L, 1, 987654321L), pgMulti.parameters());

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
