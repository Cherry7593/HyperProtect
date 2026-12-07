package net.coreprotect.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.coreprotect.api.BlockAPI;
import net.coreprotect.api.EntityAPI;
import net.coreprotect.api.EntityAction;
import net.coreprotect.api.InventoryAPI;
import net.coreprotect.api.InventoryAction;
import net.coreprotect.api.ItemAPI;
import net.coreprotect.api.LookupOptions;
import net.coreprotect.api.MessageAPI;
import net.coreprotect.api.RollbackState;
import net.coreprotect.api.SessionLookup;
import net.coreprotect.api.SignAPI;
import net.coreprotect.api.UsernameAPI;
import net.coreprotect.config.ConfigHandler;

class PostgresCoreProtectApiQueryTest {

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
    void mysqlInventoryLimitsEverySourceInFinalEventTimeOrder() {
        var options = LookupOptions.builder().limit(0, 1).build();
        String sql = InventoryAPI.buildInventoryLookupSql(options, null, 1, TablePrefix.of("hp_"), DatabaseType.MYSQL).sql();
        assertEquals(3, sql.split("ORDER BY time DESC, rowid DESC LIMIT", -1).length - 1, sql);
        assertEquals(2, sql.split("ORDER BY entity_rows.time DESC, entity_rows.rowid DESC LIMIT", -1).length - 1, sql);
        assertTrue(sql.contains("ORDER BY time DESC, source DESC, id DESC LIMIT"), sql);
    }

    @Test
    void mysqlContainerLookupLimitsEverySourceInFinalEventTimeOrder() {
        var options = LookupOptions.builder().limit(0, 1).build();
        String sql = BlockAPI.buildContainerLookupSql(options, null, 1, TablePrefix.of("hp_"), DatabaseType.MYSQL).sql();
        assertEquals(1, sql.split("ORDER BY container_rows.time DESC, container_rows.rowid DESC LIMIT", -1).length - 1, sql);
        assertEquals(2, sql.split("ORDER BY entity_rows.time DESC, entity_rows.rowid DESC LIMIT", -1).length - 1, sql);
        assertFalse(sql.contains("ORDER BY container_rows.rowid DESC"), sql);
        assertFalse(sql.contains("ORDER BY entity_rows.rowid DESC"), sql);
        assertTrue(sql.contains("ORDER BY time DESC, source DESC, id DESC LIMIT"), sql);
    }

    @Test
    void messageAndSignApisRespectExplicitDialectRegardlessOfStaticDatabaseType() {
        TablePrefix prefix = TablePrefix.of("hp_");
        LookupOptions filtered = LookupOptions.builder()
                .time(3600)
                .textStartsWithAny(List.of("Shop"))
                .textStartsWithNone(List.of("Spam"))
                .build();

        // Static PG must not leak ILIKE or PG prefix-index syntax into explicit MySQL queries
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        String mysqlChatSql = MessageAPI.buildMessageLookupSql("chat", filtered, null, 1, prefix, DatabaseType.MYSQL).sql();
        assertTrue(mysqlChatSql.contains("message LIKE ? ESCAPE '~'"), mysqlChatSql);
        assertTrue(mysqlChatSql.contains("message NOT LIKE ? ESCAPE '~'"), mysqlChatSql);
        assertFalse(mysqlChatSql.contains("ILIKE"), mysqlChatSql);
        assertFalse(mysqlChatSql.contains("LEFT(message"), mysqlChatSql);

        String mysqlSignSql = SignAPI.buildSignLookupSql(filtered, null, 1, prefix, DatabaseType.MYSQL).sql();
        assertTrue(mysqlSignSql.contains("line_1 LIKE ? ESCAPE '~'"), mysqlSignSql);
        assertTrue(mysqlSignSql.contains("line_1 NOT LIKE ? ESCAPE '~'"), mysqlSignSql);
        assertFalse(mysqlSignSql.contains("ILIKE"), mysqlSignSql);

        // Static MySQL must not strip PG case-insensitive message filters on explicit PG queries
        ConfigHandler.databaseType = DatabaseType.MYSQL;
        String pgChatSql = MessageAPI.buildMessageLookupSql("chat", filtered, null, 1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB).sql();
        assertTrue(pgChatSql.contains("LOWER(LEFT(message, 64)) LIKE LOWER(?) ESCAPE '~'"), pgChatSql);
        assertTrue(pgChatSql.contains("LOWER(LEFT(message, 64)) NOT LIKE LOWER(?) ESCAPE '~'"), pgChatSql);

        String pgSignSql = SignAPI.buildSignLookupSql(filtered, null, 1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB).sql();
        assertTrue(pgSignSql.contains("line_1 ILIKE ? ESCAPE '~'"), pgSignSql);
        assertTrue(pgSignSql.contains("line_1 NOT ILIKE ? ESCAPE '~'"), pgSignSql);
    }

    @Test
    void usernameApiGetUuidsUsesExplicitDatabaseType() throws Exception {
        java.lang.reflect.Method getUuids = UsernameAPI.class.getDeclaredMethod(
                "getUuids", Connection.class, String.class, TablePrefix.class, DatabaseType.class);
        getUuids.setAccessible(true);

        java.util.List<String> pgSqls = new java.util.ArrayList<>();
        Connection pgConn = recordingEmptyQueryConnection(pgSqls);
        ConfigHandler.databaseType = DatabaseType.MYSQL;
        getUuids.invoke(null, pgConn, "Alice", TablePrefix.of("hp_"), DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertEquals(2, pgSqls.size());
        assertEquals("SELECT uuid FROM hp_user WHERE LOWER(\"user\") = LOWER(?)", pgSqls.get(0));
        assertEquals("SELECT uuid FROM hp_username_log WHERE LOWER(\"user\") = LOWER(?)", pgSqls.get(1));

        java.util.List<String> mysqlSqls = new java.util.ArrayList<>();
        Connection mysqlConn = recordingEmptyQueryConnection(mysqlSqls);
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        getUuids.invoke(null, mysqlConn, "Alice", TablePrefix.of("co_"), DatabaseType.MYSQL);
        assertEquals(2, mysqlSqls.size());
        assertEquals("SELECT uuid FROM co_user WHERE user = ?", mysqlSqls.get(0));
        assertEquals("SELECT uuid FROM co_username_log WHERE user = ?", mysqlSqls.get(1));
    }

    @Test
    void signApiUsesRollbackStateExistsWithEventTimeAndTimeFirstOrderOnPostgres() {
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        TablePrefix prefix = TablePrefix.of("hp_");

        LookupOptions rolledBackOpts = LookupOptions.builder()
                .time(3600)
                .location(mockLocation(100, 64, -200))
                .rollbackState(RollbackState.ROLLED_BACK)
                .build();
        LookupRaw.BoundSql pgRolled = SignAPI.buildSignLookupSql(
                rolledBackOpts, null, 1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        String sql = pgRolled.sql();
        assertTrue(sql.contains("FROM hp_sign WHERE"), sql);
        assertFalse(sql.contains("hp_sign_read"), sql);
        assertFalse(sql.contains("grid_x"), "hp_sign has no grid_x column: " + sql);
        assertTrue(sql.contains("AND EXISTS (SELECT 1 FROM hp_rollback_state rs WHERE rs.table_id = ? AND rs.event_rowid = rowid AND rs.event_time = time AND rs.rolled_back IN (1,3))"),
                "SignAPI ROLLED_BACK must filter via hp_rollback_state with rs.event_time = time: " + sql);
        assertTrue(sql.contains("ORDER BY time DESC, rowid DESC LIMIT ?"), sql);
        assertTrue(pgRolled.parameters().contains((short) LookupRaw.ROLLBACK_TABLE_SIGN));
        assertEquals(QueryGuard.DEFAULT_API_MAX_ROWS, pgRolled.parameters().get(pgRolled.parameters().size() - 1));

        LookupOptions notRolledOpts = LookupOptions.builder()
                .time(3600)
                .rollbackState(RollbackState.NOT_ROLLED_BACK)
                .build();
        LookupRaw.BoundSql pgNotRolled = SignAPI.buildSignLookupSql(
                notRolledOpts, null, 1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgNotRolled.sql().contains("AND NOT EXISTS (SELECT 1 FROM hp_rollback_state rs WHERE rs.table_id = ? AND rs.event_rowid = rowid AND rs.event_time = time AND rs.rolled_back IN (1,3))"),
                pgNotRolled.sql());

        // MySQL keeps direct rolled_back column predicate and rowid DESC
        ConfigHandler.databaseType = DatabaseType.MYSQL;
        LookupRaw.BoundSql mysqlRolled = SignAPI.buildSignLookupSql(
                rolledBackOpts, null, 1, TablePrefix.of("co_"), DatabaseType.MYSQL);
        assertTrue(mysqlRolled.sql().contains("AND rolled_back IN (1,3)"), mysqlRolled.sql());
        assertTrue(mysqlRolled.sql().contains("ORDER BY rowid DESC LIMIT ?"), mysqlRolled.sql());
    }

    @Test
    void gridBoundsEmitEqualityAnyAndBetweenAcrossSpatialApis() {
        TablePrefix prefix = TablePrefix.of("hp_");

        // 1. Exact point -> grid_x = ? AND grid_z = ?
        LookupOptions pointOpts = LookupOptions.builder()
                .location(mockLocation(-129, 64, 256))
                .build();
        LookupRaw.BoundSql pointSql = BlockAPI.buildBlockLookupSql(
                pointOpts, null, 1, true, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pointSql.sql().contains("AND grid_x = ? AND grid_z = ?"), pointSql.sql());
        assertFalse(pointSql.sql().contains("hp_block_read"), pointSql.sql());
        assertTrue(pointSql.sql().contains("FROM hp_block WHERE"), pointSql.sql());
        assertTrue(pointSql.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ?"), pointSql.sql());
        assertTrue(pointSql.sql().contains("LEFT JOIN hp_rollback_state rs ON rs.table_id = ? AND rs.event_rowid = q.id"), pointSql.sql());

        // 2. Medium radius (span 2..16 grids) -> grid_x = ANY(?::int[]) AND grid_z = ANY(?::int[])
        LookupOptions mediumOpts = LookupOptions.builder()
                .radius(mockLocation(0, 64, 0), 200) // [-200..200] -> grid [-2..1] (span 4 <= 16)
                .build();
        LookupRaw.BoundSql mediumSql = ItemAPI.buildItemLookupSql(
                mediumOpts, null, 1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(mediumSql.sql().contains("AND grid_x = ANY(?::int[]) AND grid_z = ANY(?::int[])"), mediumSql.sql());
        assertFalse(mediumSql.sql().contains("hp_item_read"), mediumSql.sql());
        assertTrue(mediumSql.sql().contains("FROM hp_item WHERE"), mediumSql.sql());
        assertTrue(mediumSql.sql().contains("COALESCE(m.data, q.raw_data) AS data"), mediumSql.sql());
        assertTrue(mediumSql.sql().contains("LEFT JOIN hp_item_meta_map m ON m.id = q.meta_id"), mediumSql.sql());
        assertTrue(mediumSql.sql().contains("LEFT JOIN hp_rollback_state rs ON rs.table_id = ? AND rs.event_rowid = q.id"), mediumSql.sql());
        boolean foundGridArray = mediumSql.parameters().stream()
                .anyMatch(p -> p instanceof LookupRaw.ArrayParam ap && "int4".equals(ap.sqlTypeName()) && ap.elements().length == 4);
        assertTrue(foundGridArray, "Expected 4-element int4 ArrayParam for grid span [-2..1]");

        // 3. Wide radius (span > 16 grids) -> grid_x BETWEEN ? AND ? AND grid_z BETWEEN ? AND ?
        LookupOptions wideOpts = LookupOptions.builder()
                .radius(mockLocation(0, 64, 0), 2000) // [-2000..2000] -> grid [-16..15] (span 32 > 16)
                .build();
        LookupRaw.BoundSql wideSql = BlockAPI.buildBlockLookupSql(
                wideOpts, null, 1, true, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(wideSql.sql().contains("AND grid_x BETWEEN ? AND ? AND grid_z BETWEEN ? AND ?"), wideSql.sql());
    }

    @Test
    void blockCoordinateMessageSessionAndUsernameApisUseTimeFirstOrderAndRowCeilings() {
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        TablePrefix prefix = TablePrefix.of("hp_");

        // BlockAPI.performLookup(Block, offset)
        LookupRaw.BoundSql coordSql = BlockAPI.buildBlockCoordinateQuery(
                1, -129, 64, 256, 1000, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(coordSql.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ?"), coordSql.sql());
        assertTrue(coordSql.sql().endsWith("ORDER BY q.time DESC, q.id DESC"), coordSql.sql());
        assertFalse(coordSql.sql().contains("ORDER BY rowid DESC"), coordSql.sql());

        // MessageAPI (chat & command)
        LookupOptions msgOpts = LookupOptions.builder().time(3600).build();
        LookupRaw.BoundSql chatSql = MessageAPI.buildMessageLookupSql(
                "chat", msgOpts, 7, 1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(chatSql.sql().contains("FROM hp_chat WHERE"), chatSql.sql());
        assertTrue(chatSql.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ?"), chatSql.sql());
        assertEquals(QueryGuard.DEFAULT_API_MAX_ROWS, chatSql.parameters().get(chatSql.parameters().size() - 1));

        // SessionLookup (legacy & typed)
        String legacySession = SessionLookup.buildSessionQuery(prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(legacySession.endsWith("ORDER BY time DESC, rowid DESC LIMIT ?"), legacySession);
        LookupRaw.BoundSql typedSession = SessionLookup.buildSessionLookupSql(
                msgOpts, 7, 1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(typedSession.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ?"), typedSession.sql());

        // UsernameAPI: unbounded request still gets LIMIT DEFAULT_API_MAX_ROWS; excessive limit gets clamped
        LookupRaw.BoundSql unboundedUsers = UsernameAPI.buildUsernameLookupQuery(
                0, null, Set.of("00000000-0000-0000-0000-000000000001"), null, Set.of(),
                false, -1, -1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(unboundedUsers.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ?"), unboundedUsers.sql());
        assertEquals(QueryGuard.DEFAULT_API_MAX_ROWS, unboundedUsers.parameters().get(unboundedUsers.parameters().size() - 1));

        LookupRaw.BoundSql clampedUsers = UsernameAPI.buildUsernameLookupQuery(
                0, null, Set.of(), null, Set.of(),
                true, 20, 500_000, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(clampedUsers.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ? OFFSET ?"), clampedUsers.sql());
        assertEquals(QueryGuard.DEFAULT_API_MAX_ROWS, clampedUsers.parameters().get(clampedUsers.parameters().size() - 2));
        assertEquals(20, clampedUsers.parameters().get(clampedUsers.parameters().size() - 1));
    }

    @Test
    void containerAndInventoryApisSplitOrIntoUnionAllPushPerArmLimitsAndDeferJoins() {
        TablePrefix prefix = TablePrefix.of("hp_");
        LookupOptions opts = LookupOptions.builder()
                .time(3600)
                .radius(mockLocation(10, 64, 20), 10)
                .limit(5, 25)
                .rollbackState(RollbackState.NOT_ROLLED_BACK)
                .build();

        // 1. BlockAPI.performContainerLookup
        LookupRaw.BoundSql containerSql = BlockAPI.buildContainerLookupSql(
                opts, null, 1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        String cSql = containerSql.sql();
        assertFalse(cSql.contains("hp_container_read"), cSql);
        assertFalse(cSql.contains("hp_entity_container_read"), cSql);
        assertTrue(cSql.contains("FROM hp_container AS container_rows"), cSql);
        assertTrue(cSql.contains("FROM hp_entity_container AS entity_rows INNER JOIN hp_entity_spawn spawn_rows"), cSql);
        assertTrue(cSql.contains("FROM hp_entity_spawn spawn_rows INNER JOIN hp_entity_container AS entity_rows"), cSql);
        assertFalse(cSql.contains(") OR ("), "Cross-table OR must be split into disjoint UNION ALL arms: " + cSql);
        assertTrue(cSql.contains("ORDER BY container_rows.time DESC, container_rows.rowid DESC LIMIT ?"), cSql);
        assertTrue(cSql.contains("ORDER BY entity_rows.time DESC, entity_rows.rowid DESC LIMIT ?"), cSql);
        assertTrue(cSql.contains("AND container_rows.grid_x = ? AND container_rows.grid_z = ?"), cSql);
        assertTrue(cSql.contains("AND entity_rows.grid_x = ? AND entity_rows.grid_z = ?"), cSql);
        assertTrue(cSql.contains("COALESCE(m.data, q.raw_metadata) AS metadata"), cSql);
        assertTrue(cSql.contains("LEFT JOIN hp_item_meta_map m ON m.id = q.meta_id"), cSql);
        assertTrue(cSql.contains("LEFT JOIN hp_rollback_state rs ON rs.table_id = q.rs_table_id AND rs.event_rowid = q.id"), cSql);

        // 2. InventoryAPI without explicit limit: must still enforce DEFAULT_API_MAX_ROWS and per-arm LIMIT
        LookupOptions unboundedInv = LookupOptions.builder()
                .time(3600)
                .location(mockLocation(10, 64, 20))
                .build();
        LookupRaw.BoundSql invSql = InventoryAPI.buildInventoryLookupSql(
                unboundedInv, null, 1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        String iSql = invSql.sql();
        assertFalse(iSql.contains("_read"), "InventoryAPI must query base tables, not *_read views: " + iSql);
        assertFalse(iSql.contains(") OR ("), "InventoryAPI must split entity_container OR into UNION ALL: " + iSql);
        assertTrue(iSql.contains("ORDER BY time DESC, rowid DESC LIMIT ?"), iSql);
        assertTrue(iSql.contains("ORDER BY entity_rows.time DESC, entity_rows.rowid DESC LIMIT ?"), iSql);
        assertTrue(iSql.contains(") AS inventory_lookup ORDER BY time DESC, source DESC, id DESC LIMIT ?"), iSql);
        assertTrue(iSql.contains("LEFT JOIN hp_item_meta_map m ON m.id = q.meta_id"), iSql);
        assertTrue(iSql.contains("LEFT JOIN hp_rollback_state rs ON rs.table_id = q.rs_table_id AND rs.event_rowid = q.id"), iSql);
        assertEquals(QueryGuard.DEFAULT_API_MAX_ROWS, invSql.parameters().get(invSql.parameters().size() - 1));

        // 3. InventoryAPI with item-only action filter skips block/container/entity_container arms entirely
        LookupOptions itemOnlyInv = LookupOptions.builder()
                .inventoryActions(List.of(InventoryAction.ITEM_PICKUP))
                .limit(0, 999_999)
                .build();
        LookupRaw.BoundSql itemOnlySql = InventoryAPI.buildInventoryLookupSql(
                itemOnlyInv, null, null, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(itemOnlySql.sql().contains("FROM hp_item "), itemOnlySql.sql());
        assertFalse(itemOnlySql.sql().contains("FROM hp_block "), itemOnlySql.sql());
        assertFalse(itemOnlySql.sql().contains("FROM hp_container "), itemOnlySql.sql());
        assertFalse(itemOnlySql.sql().contains("FROM hp_entity_container "), itemOnlySql.sql());
        // Excessive limitCount 999_999 must be clamped to DEFAULT_API_MAX_ROWS
        assertEquals(QueryGuard.DEFAULT_API_MAX_ROWS, itemOnlySql.parameters().get(itemOnlySql.parameters().size() - 2));
    }

    @Test
    void entityApiPushesTimeAndGridBoundsAndAvoidsReadViewAndRowidDesc() {
        TablePrefix prefix = TablePrefix.of("hp_");
        LookupOptions spatialOpts = LookupOptions.builder()
                .time(7200)
                .radius(mockLocation(256, 64, -128), 32)
                .limit(0, 50)
                .build();
        LookupRaw.BoundSql entitySql = EntityAPI.buildEntityLookupSql(
                spatialOpts, null, 1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        String sql = entitySql.sql();
        assertFalse(sql.contains("hp_block_read"), sql);
        assertTrue(sql.contains("FROM hp_block AS entity_rows WHERE entity_rows.time > ?"), sql);
        assertTrue(sql.contains("AND entity_rows.grid_x = ANY(?::int[]) AND entity_rows.grid_z = ANY(?::int[])"), sql);
        assertTrue(sql.contains("FROM hp_entity_spawn spawn_rows INNER JOIN hp_block AS entity_rows"), sql);
        assertTrue(sql.contains("entity_rows.time >= spawn_rows.time - 60 AND entity_rows.time <= spawn_rows.time + 60"), sql);
        assertTrue(sql.contains("ORDER BY entity_rows.time DESC, entity_rows.rowid DESC LIMIT ?"), sql);
        assertTrue(sql.contains("LEFT JOIN hp_rollback_state rs ON rs.table_id = ? AND rs.event_rowid = q.id"), sql);

        // World-only entity lookup restricts Arm 2 to cross-world movers (spawn_rows.wid <> ?)
        LookupOptions worldOnly = LookupOptions.builder().time(3600).build();
        LookupRaw.BoundSql worldSql = EntityAPI.buildEntityLookupSql(
                worldOnly, null, 1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(worldSql.sql().contains("AND spawn_rows.wid <> ?"), worldSql.sql());

        // Kill-only lookup skips hp_entity_spawn arm completely
        LookupOptions killOnly = LookupOptions.builder()
                .entityActions(List.of(EntityAction.KILL))
                .location(mockLocation(0, 64, 0))
                .build();
        LookupRaw.BoundSql killSql = EntityAPI.buildEntityLookupSql(
                killOnly, null, 1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertFalse(killSql.sql().contains("entity_spawn"), killSql.sql());
        assertTrue(killSql.sql().contains("AND entity_rows.grid_x = ? AND entity_rows.grid_z = ?"), killSql.sql());
    }

    @Test
    void queryGuardPrepareReadAppliesTimeoutAndFetchSize() throws Exception {
        AtomicInteger timeoutSet = new AtomicInteger(-1);
        AtomicInteger fetchSizeSet = new AtomicInteger(-1);

        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> {
                    if ("setQueryTimeout".equals(method.getName())) {
                        timeoutSet.set((Integer) args[0]);
                    }
                    else if ("setFetchSize".equals(method.getName())) {
                        fetchSizeSet.set((Integer) args[0]);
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
                    return defaultReturn(method.getReturnType());
                });

        try (PreparedStatement prepared = QueryGuard.prepareRead(conn, "SELECT 1")) {
            assertInstanceOf(PreparedStatement.class, prepared);
        }
        assertEquals(QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS, timeoutSet.get());
        assertEquals(QueryGuard.DEFAULT_FETCH_SIZE, fetchSizeSet.get());
    }

    @Test
    void lookupFilterUsesParameterizedPgAnyAndEliminatesCoalesceDataOnPostgres() throws Exception {
        TablePrefix prefix = TablePrefix.of("hp_");
        Class<?> filterClass = Class.forName("net.coreprotect.api.LookupFilter");
        java.lang.reflect.Method forTest = filterClass.getDeclaredMethod("forTest",
                Integer.class, int.class, Integer.class, RollbackState.class,
                Location.class, Integer.class, int.class, int.class, int.class,
                List.class, List.class, java.util.Map.class, String.class, String.class, boolean.class);
        forTest.setAccessible(true);

        java.util.Map<Integer, org.bukkit.Material> matTypes = java.util.Map.of(
                1, org.bukkit.Material.STONE,
                2, org.bukkit.Material.DIAMOND_ORE,
                3, org.bukkit.Material.GOLD_ORE);
        Object filter = forTest.invoke(null,
                null, 0, null, RollbackState.ANY,
                null, 1, 0, 0, 20,
                List.of(org.bukkit.Material.STONE, org.bukkit.Material.DIAMOND_ORE, org.bukkit.Material.GOLD_ORE),
                List.of(),
                matTypes,
                "10,20,30",
                "40,50",
                true);

        java.lang.reflect.Method buildBlock = BlockAPI.class.getDeclaredMethod(
                "buildBlockLookupQuery", filterClass, LookupOptions.class, boolean.class, TablePrefix.class, DatabaseType.class);
        buildBlock.setAccessible(true);
        LookupOptions opts = LookupOptions.builder().limit(0, 20).build();

        LookupRaw.BoundSql pgBound = (LookupRaw.BoundSql) buildBlock.invoke(
                null, filter, opts, true, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        String pgSql = pgBound.sql();
        assertTrue(pgSql.contains("\"user\" = ANY(?::int[])"), "PG user include must use = ANY(?::int[]): " + pgSql);
        assertTrue(pgSql.contains("NOT (\"user\" = ANY(?::int[]))"), "PG user exclude must use NOT (= ANY(?::int[])): " + pgSql);
        assertTrue(pgSql.contains("type = ANY(?::int[])"), "PG material include must use = ANY(?::int[]): " + pgSql);
        assertTrue(pgSql.contains("data NOT BETWEEN 1 AND 6"), "PG stone filter must avoid COALESCE(data, 0): " + pgSql);
        assertFalse(pgSql.contains("COALESCE(data"), pgSql);
        assertFalse(pgSql.contains("IN (10,20,30)"), pgSql);
        assertFalse(pgSql.contains("IN (2,3)"), pgSql);

        // MySQL keeps COALESCE(data,0) for legacy nullable columns
        LookupRaw.BoundSql mysqlBound = (LookupRaw.BoundSql) buildBlock.invoke(
                null, filter, opts, true, TablePrefix.of("co_"), DatabaseType.MYSQL);
        assertTrue(mysqlBound.sql().contains("COALESCE(data,0) NOT BETWEEN 1 AND 6"), mysqlBound.sql());
    }

    @Test
    void entityApiAvoidsEntityMapSubqueryOnPostgresAndUsesParameterizedAny() {
        ConfigHandler.entities.put("creeper", 101);
        ConfigHandler.entities.put("zombie", 102);
        try {
            TablePrefix prefix = TablePrefix.of("hp_");
            LookupOptions opts = LookupOptions.builder()
                    .time(3600)
                    .includeEntities(List.of(org.bukkit.entity.EntityType.CREEPER, org.bukkit.entity.EntityType.ZOMBIE))
                    .excludeEntities(List.of(org.bukkit.entity.EntityType.PLAYER))
                    .limit(0, 25)
                    .build();

            LookupRaw.BoundSql pgSql = EntityAPI.buildEntityLookupSql(
                    opts, null, null, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
            assertFalse(pgSql.sql().contains("hp_entity_map"), "PG EntityAPI must resolve entity IDs in Java instead of subquery: " + pgSql.sql());
            assertTrue(pgSql.sql().contains("entity_rows.type = ANY(?::int[])"), pgSql.sql());
            assertTrue(pgSql.sql().contains("AND NOT (entity_rows.action = ? AND entity_rows.type = 0)"), pgSql.sql());

            // MySQL retains entity_map subquery
            LookupRaw.BoundSql mysqlSql = EntityAPI.buildEntityLookupSql(
                    opts, null, null, TablePrefix.of("co_"), DatabaseType.MYSQL);
            assertTrue(mysqlSql.sql().contains("co_entity_map"), mysqlSql.sql());
        }
        finally {
            ConfigHandler.entities.remove("creeper");
            ConfigHandler.entities.remove("zombie");
        }
    }

    @Test
    void containerLookupProjectsBlockTimeAndLookupFilterSteppedProbesExpandCleanly() throws Exception {
        TablePrefix prefix = TablePrefix.of("hp_");
        LookupOptions opts = LookupOptions.builder()
                .radius(mockLocation(10, 64, 20), 10)
                .limit(0, 10)
                .build();
        LookupRaw.BoundSql containerSql = BlockAPI.buildContainerLookupSql(
                opts, null, 1, prefix, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(containerSql.sql().contains(",0 AS block_rowid,0 AS block_time FROM "), containerSql.sql());
        assertTrue(containerSql.sql().contains(",COALESCE(spawn_rows.block_rowid,0) AS block_rowid,COALESCE(spawn_rows.time,0) AS block_time FROM "), containerSql.sql());

        // Verify LookupFilter.executeWithSteppedProbe expands 24h -> 7d -> stops on tier 2 when targetCount met
        Class<?> filterClass = Class.forName("net.coreprotect.api.LookupFilter");
        Class<?> readerClass = Class.forName("net.coreprotect.api.LookupFilter$TypedReader");
        java.lang.reflect.Method fromTestOptions = filterClass.getDeclaredMethod(
                "fromTestOptions", LookupOptions.class, Integer.class, Integer.class, java.util.Map.class);
        fromTestOptions.setAccessible(true);
        java.lang.reflect.Method getCheckTime = filterClass.getDeclaredMethod("getCheckTime");
        getCheckTime.setAccessible(true);
        java.lang.reflect.Method executeWithSteppedProbe = filterClass.getDeclaredMethod(
                "executeWithSteppedProbe", Connection.class, filterClass, LookupOptions.class,
                DatabaseType.class, long.class, readerClass, List.class);
        executeWithSteppedProbe.setAccessible(true);

        Object unboundedFilter = fromTestOptions.invoke(null, opts, null, 1, java.util.Collections.emptyMap());
        List<Integer> observedCheckTimes = new java.util.ArrayList<>();
        Object reader = Proxy.newProxyInstance(
                readerClass.getClassLoader(),
                new Class<?>[] { readerClass },
                (proxy, method, args) -> {
                    if ("read".equals(method.getName())) {
                        int ct = (Integer) getCheckTime.invoke(args[1]);
                        observedCheckTimes.add(ct);
                        @SuppressWarnings("unchecked")
                        List<String> out = (List<String>) args[3];
                        int rowsToEmit = observedCheckTimes.size() == 2 ? 10 : 3;
                        for (int i = 0; i < rowsToEmit; i++) {
                            out.add("row-" + i);
                        }
                    }
                    return null;
                });

        List<String> out = new java.util.ArrayList<>();
        long now = 1_800_000_000L;
        executeWithSteppedProbe.invoke(null, null, unboundedFilter, opts, DatabaseType.POSTGRESQL_TIMESCALEDB, now, reader, out);
        assertEquals(10, out.size());
        assertEquals(2, observedCheckTimes.size(), "Must stop at 7d tier when limit=10 rows found: " + observedCheckTimes);
        assertEquals((int) (now - 86_400L), observedCheckTimes.get(0));
        assertEquals((int) (now - 7L * 86_400L), observedCheckTimes.get(1));
    }

    @Test
    void blockApiPerformLookupExecutesSingleQueryWithoutSteppedProbing() throws Exception {
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        ConfigHandler.prefix = "hp_";
        boolean prevApiEnabled = net.coreprotect.config.Config.getGlobal().API_ENABLED;
        var prevReadOnlyDs = ConfigHandler.readOnlyHikariDataSource;
        Integer prevWorldId = ConfigHandler.worlds.put("world", 1);
        try {
            net.coreprotect.config.Config.getGlobal().API_ENABLED = true;
            List<String> executedSqls = new java.util.ArrayList<>();
            Connection recordingConn = recordingEmptyQueryConnection(executedSqls);
            com.zaxxer.hikari.HikariDataSource mockDs = org.mockito.Mockito.mock(com.zaxxer.hikari.HikariDataSource.class);
            org.mockito.Mockito.when(mockDs.isClosed()).thenReturn(false);
            org.mockito.Mockito.when(mockDs.getConnection()).thenReturn(recordingConn);
            ConfigHandler.readOnlyHikariDataSource = mockDs;

            World world = (World) Proxy.newProxyInstance(
                    World.class.getClassLoader(),
                    new Class<?>[] { World.class },
                    (proxy, method, args) -> "getName".equals(method.getName()) ? "world" : defaultReturn(method.getReturnType()));
            org.bukkit.block.Block block = (org.bukkit.block.Block) Proxy.newProxyInstance(
                    org.bukkit.block.Block.class.getClassLoader(),
                    new Class<?>[] { org.bukkit.block.Block.class },
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getWorld" -> world;
                        case "getX" -> 10;
                        case "getY" -> 64;
                        case "getZ" -> 20;
                        default -> defaultReturn(method.getReturnType());
                    });

            List<String[]> rows = BlockAPI.performLookup(block, 0);
            assertTrue(rows.isEmpty());
            assertEquals(1, executedSqls.size(),
                    "BlockAPI.performLookup(Block, 0) must execute SQL exactly ONCE (no 5x stepped probe): " + executedSqls);
            assertTrue(executedSqls.get(0).contains("FROM hp_block WHERE"), executedSqls.get(0));
        }
        finally {
            net.coreprotect.config.Config.getGlobal().API_ENABLED = prevApiEnabled;
            ConfigHandler.readOnlyHikariDataSource = prevReadOnlyDs;
            if (prevWorldId == null) {
                ConfigHandler.worlds.remove("world");
            }
            else {
                ConfigHandler.worlds.put("world", prevWorldId);
            }
        }
    }

    @Test
    void lookupFilterSkipsSteppedProbingForUnboundedOrLargeLimitQueriesAndRetainsItForSmallLimits() throws Exception {
        Class<?> filterClass = Class.forName("net.coreprotect.api.LookupFilter");
        Class<?> readerClass = Class.forName("net.coreprotect.api.LookupFilter$TypedReader");
        java.lang.reflect.Method fromTestOptions = filterClass.getDeclaredMethod(
                "fromTestOptions", LookupOptions.class, Integer.class, Integer.class, java.util.Map.class);
        fromTestOptions.setAccessible(true);
        java.lang.reflect.Method getCheckTime = filterClass.getDeclaredMethod("getCheckTime");
        getCheckTime.setAccessible(true);
        java.lang.reflect.Method executeWithSteppedProbe = filterClass.getDeclaredMethod(
                "executeWithSteppedProbe", Connection.class, filterClass, LookupOptions.class,
                DatabaseType.class, long.class, readerClass, List.class);
        executeWithSteppedProbe.setAccessible(true);

        long now = 1_800_000_000L;

        // 1. Default 10,000-cap query without explicit limit -> must execute ONCE directly with checkTime=0
        LookupOptions noLimitOpts = LookupOptions.builder().location(mockLocation(10, 64, 20)).build();
        Object noLimitFilter = fromTestOptions.invoke(null, noLimitOpts, null, 1, java.util.Collections.emptyMap());
        List<Integer> noLimitCheckTimes = new java.util.ArrayList<>();
        Object emptyReader = Proxy.newProxyInstance(
                readerClass.getClassLoader(),
                new Class<?>[] { readerClass },
                (proxy, method, args) -> {
                    if ("read".equals(method.getName())) {
                        noLimitCheckTimes.add((Integer) getCheckTime.invoke(args[1]));
                    }
                    return null;
                });
        executeWithSteppedProbe.invoke(null, null, noLimitFilter, noLimitOpts,
                DatabaseType.POSTGRESQL_TIMESCALEDB, now, emptyReader, new java.util.ArrayList<>());
        assertEquals(List.of(0), noLimitCheckTimes,
                "Unbounded LookupFilter without explicit small limit must run ONCE directly: " + noLimitCheckTimes);

        // 2. Explicit large limit (> 256) -> must execute ONCE directly with checkTime=0
        LookupOptions largeLimitOpts = LookupOptions.builder().location(mockLocation(10, 64, 20)).limit(0, 500).build();
        Object largeLimitFilter = fromTestOptions.invoke(null, largeLimitOpts, null, 1, java.util.Collections.emptyMap());
        List<Integer> largeCheckTimes = new java.util.ArrayList<>();
        Object largeReader = Proxy.newProxyInstance(
                readerClass.getClassLoader(),
                new Class<?>[] { readerClass },
                (proxy, method, args) -> {
                    if ("read".equals(method.getName())) {
                        largeCheckTimes.add((Integer) getCheckTime.invoke(args[1]));
                    }
                    return null;
                });
        executeWithSteppedProbe.invoke(null, null, largeLimitFilter, largeLimitOpts,
                DatabaseType.POSTGRESQL_TIMESCALEDB, now, largeReader, new java.util.ArrayList<>());
        assertEquals(List.of(0), largeCheckTimes,
                "Explicit large limit (>256) must run ONCE directly: " + largeCheckTimes);

        // 3. Explicit small limit (<= 256, boundary 256) -> still uses stepped probing
        LookupOptions smallLimitOpts = LookupOptions.builder().location(mockLocation(10, 64, 20)).limit(0, 256).build();
        Object smallLimitFilter = fromTestOptions.invoke(null, smallLimitOpts, null, 1, java.util.Collections.emptyMap());
        List<Integer> smallCheckTimes = new java.util.ArrayList<>();
        Object smallReader = Proxy.newProxyInstance(
                readerClass.getClassLoader(),
                new Class<?>[] { readerClass },
                (proxy, method, args) -> {
                    if ("read".equals(method.getName())) {
                        smallCheckTimes.add((Integer) getCheckTime.invoke(args[1]));
                        @SuppressWarnings("unchecked")
                        List<String> out = (List<String>) args[3];
                        for (int i = 0; i < 256; i++) {
                            out.add("row-" + i);
                        }
                    }
                    return null;
                });
        List<String> smallOut = new java.util.ArrayList<>();
        executeWithSteppedProbe.invoke(null, null, smallLimitFilter, smallLimitOpts,
                DatabaseType.POSTGRESQL_TIMESCALEDB, now, smallReader, smallOut);
        assertEquals(256, smallOut.size());
        assertEquals(List.of((int) (now - 86_400L)), smallCheckTimes,
                "Explicit small limit (<=256) must still use stepped probing: " + smallCheckTimes);
    }

    private static Connection recordingEmptyQueryConnection(List<String> preparedSqls) {
        java.sql.ResultSet emptyRs = (java.sql.ResultSet) Proxy.newProxyInstance(
                java.sql.ResultSet.class.getClassLoader(),
                new Class<?>[] { java.sql.ResultSet.class },
                (proxy, method, args) -> defaultReturn(method.getReturnType()));
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> "executeQuery".equals(method.getName()) ? emptyRs : defaultReturn(method.getReturnType()));
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName())) {
                        preparedSqls.add((String) args[0]);
                        return ps;
                    }
                    return defaultReturn(method.getReturnType());
                });
    }

    private static Location mockLocation(int x, int y, int z) {
        World world = (World) Proxy.newProxyInstance(
                World.class.getClassLoader(),
                new Class<?>[] { World.class },
                (proxy, method, args) -> "world".equals(method.getName()) ? "world" : defaultReturn(method.getReturnType()));
        return new Location(world, x, y, z);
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
