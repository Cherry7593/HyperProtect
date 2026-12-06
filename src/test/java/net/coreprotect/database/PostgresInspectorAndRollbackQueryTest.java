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
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.database.lookup.InteractionLookup;
import net.coreprotect.database.lookup.SignMessageLookup;
import net.coreprotect.database.statement.BlockStatement;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.database.statement.EntityStatement;
import net.coreprotect.database.statement.SignStatement;
import net.coreprotect.database.statement.StatementBatches;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.action.SignActions;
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
        assertTrue(pgWhere.sql().contains("action = ANY(?::int[])"));
        assertTrue(pgWhere.sql().contains("type = ANY(?::int[])"));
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
        assertTrue(sql.contains("COALESCE(rs.rolled_back, q.rolled_back) AS effective_rolled_back"), sql);
        assertTrue(sql.endsWith("ORDER BY q.time DESC, q.id DESC"), sql);
        assertTrue(page.wrappedRollbackState);

        // Fetch limit + 1 (5) for page 1, offset 0, table_id = 0
        List<Object> params = page.query.parameters();
        assertEquals(5, params.get(params.size() - 3));
        assertEquals(0L, params.get(params.size() - 2));
        assertEquals((short) LookupRaw.ROLLBACK_TABLE_BLOCK, params.get(params.size() - 1));

        // Capped count query must also hit base hp_block table without view or index hint
        String countSql = page.countQuery.sql();
        assertTrue(countSql.contains("FROM (SELECT 1 FROM hp_block WHERE"));
        assertFalse(countSql.contains("hp_block_read"));
        assertFalse(countSql.contains("USE INDEX"));
        assertEquals(LookupRaw.COUNT_CAP + 1, page.countQuery.parameters().get(page.countQuery.parameters().size() - 1));

        // MySQL keeps legacy IN(...) and USE INDEX(wid) with no grid_x/grid_z
        LookupRaw.BoundSql mysqlWhere = BlockLookup.buildBlockWhere(1, 10, 64, 20, 0L, placedEntityTypes, DatabaseType.MYSQL);
        assertFalse(mysqlWhere.sql().contains("grid_x"));
        assertTrue(mysqlWhere.sql().contains("action IN (?,?,?)"));
        InspectorLookup.PreparedPage mysqlPage = InspectorLookup.buildPage(
                "block", "USE INDEX(wid) ", mysqlWhere, "rowid as id,time,user,action,type,data,rolled_back",
                InspectorLookup.descendingEventOrder(DatabaseType.MYSQL),
                true, false, 1, 4, TablePrefix.of("co_"), DatabaseType.MYSQL);
        assertTrue(mysqlPage.query.sql().contains("FROM co_block USE INDEX(wid) WHERE"));
        assertTrue(mysqlPage.query.sql().contains("ORDER BY rowid DESC LIMIT ? OFFSET ?"));
        assertFalse(mysqlPage.wrappedRollbackState);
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

        // Multi-page (hasMore == true): runs capped count query once!
        assertEquals(250L, InspectorLookup.resolveTotalCount(mockStmt, page1, 7, true));
        assertEquals(1, countQueriesExecuted.get());

        // Out-of-range empty page > 1: runs capped count query once to distinguish NO_RESULTS_PAGE vs NO_DATA!
        assertEquals(250L, InspectorLookup.resolveTotalCount(mockStmt, page3, 0, false));
        assertEquals(2, countQueriesExecuted.get());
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
        assertTrue(pgBefore.endsWith("ORDER BY time DESC, rowid DESC LIMIT 1"), pgBefore);

        String pgAfter = SignStatement.buildLoadBlockStateSql("hp_", DatabaseType.POSTGRESQL, false);
        assertTrue(pgAfter.endsWith("ORDER BY time ASC, rowid ASC LIMIT 1"), pgAfter);

        String mysqlBefore = SignStatement.buildLoadBlockStateSql("co_", DatabaseType.MYSQL, true);
        assertTrue(mysqlBefore.contains("user=?"), mysqlBefore);
        assertTrue(mysqlBefore.endsWith("ORDER BY rowid DESC LIMIT 1"), mysqlBefore);

        String lateralSql = SignStatement.buildPostgresRollbackStatesSql("hp_");
        assertTrue(lateralSql.contains("unnest(?::bigint[], ?::bigint[], ?::smallint[], ?::int[], ?::smallint[], ?::int[], ?::smallint[])"), lateralSql);
        assertTrue(lateralSql.contains("CROSS JOIN LATERAL"), lateralSql);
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
        row[4] = 64;
        row[5] = -200;
        row[10] = 1;
        row[14] = change;
        SignStatement.loadRollbackStates(stmt, Collections.singletonList(row));

        assertEquals(1, capturedSql.size());
        assertEquals(lateralSql, capturedSql.get(0));
        assertEquals(List.of("int8", "int8", "int2", "int4", "int2", "int4", "int2"), createdArrayTypes);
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
