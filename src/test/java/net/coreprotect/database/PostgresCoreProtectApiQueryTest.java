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
