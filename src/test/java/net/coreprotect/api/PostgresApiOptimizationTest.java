package net.coreprotect.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.bukkit.Location;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.statement.BlockStatement;
import net.coreprotect.database.statement.SignStatement;
import net.coreprotect.model.rollback.SignRollbackChange;

class PostgresApiOptimizationTest {

    private static final TablePrefix PREFIX = TablePrefix.of("hp_");
    private static final DatabaseType PG = DatabaseType.POSTGRESQL_TIMESCALEDB;
    private static final Location MULTI_CELL_LOC = new Location(null, -764, 64, 43); // r:100 -> gx in {-7,-6}, gz in {-1,0,1} = 6 cells
    private static final Location SINGLE_CELL_LOC = new Location(null, 50, 64, 50); // r:5 -> gx=0, gz=0 = 1 cell
    private static final Map<Integer, Material> MATERIALS = Map.of(
            10, Material.DIAMOND_ORE,
            20, Material.CHEST,
            30, Material.GOLD_ORE
    );

    @Test
    void safeGridLateralTriggersOnlyForUnfilteredMultiCellWithinCap() {
        LookupOptions baseOpts = LookupOptions.builder().radius(MULTI_CELL_LOC, 100).limit(0, 20).build();
        LookupFilter unfiltered = LookupFilter.forTest(null, 1_750_000_000, null, RollbackState.ANY,
                MULTI_CELL_LOC, 1, 100, 0, 20, List.of(), List.of(), MATERIALS, null, "", false);

        // Unfiltered r:100 (6 cells <= 25) -> ON for block, container/entity_container, inventory, item
        LookupRaw.BoundSql blockSql = BlockAPI.buildBlockLookupQuery(unfiltered, baseOpts, true, PREFIX, PG);
        assertPlaceholderCountMatches(blockSql);
        assertTrue(blockSql.sql().contains("FROM unnest(?::int[]) AS gx(v) CROSS JOIN unnest(?::int[]) AS gz(v) CROSS JOIN LATERAL (SELECT "));
        assertTrue(blockSql.sql().contains("WHERE wid = ? AND grid_x = gx.v AND grid_z = gz.v"));
        assertTrue(blockSql.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ?) AS t"));

        LookupRaw.BoundSql itemSql = ItemAPI.buildItemLookupQuery(unfiltered, baseOpts, PREFIX, PG);
        assertPlaceholderCountMatches(itemSql);
        assertTrue(itemSql.sql().contains("CROSS JOIN LATERAL (SELECT "));

        LookupRaw.BoundSql containerSql = BlockAPI.buildContainerLookupQuery(unfiltered, baseOpts, PREFIX, PG);
        assertPlaceholderCountMatches(containerSql);
        assertTrue(containerSql.sql().contains("container_rows.wid = ? AND container_rows.grid_x = gx.v AND container_rows.grid_z = gz.v"));
        assertTrue(containerSql.sql().contains("entity_rows.wid = ? AND entity_rows.grid_x = gx.v AND entity_rows.grid_z = gz.v"));

        LookupRaw.BoundSql invSql = InventoryAPI.buildInventoryLookupQuery(unfiltered, baseOpts, PREFIX, PG);
        assertPlaceholderCountMatches(invSql);
        assertTrue(invSql.sql().contains("FROM unnest(?::int[]) AS gx(v) CROSS JOIN unnest(?::int[]) AS gz(v) CROSS JOIN LATERAL"));

        // OFF when single user or multi-user filter is present (protects *_user_idx from 6,636x regression)
        LookupFilter withUser = LookupFilter.forTest(42, 1_750_000_000, null, RollbackState.ANY,
                MULTI_CELL_LOC, 1, 100, 0, 20, List.of(), List.of(), MATERIALS, null, "", false);
        LookupRaw.BoundSql userSql = BlockAPI.buildBlockLookupQuery(withUser, baseOpts, true, PREFIX, PG);
        assertPlaceholderCountMatches(userSql);
        assertFalse(userSql.sql().contains("CROSS JOIN LATERAL"));

        LookupFilter withMultiUsers = LookupFilter.forTest(null, 1_750_000_000, null, RollbackState.ANY,
                MULTI_CELL_LOC, 1, 100, 0, 20, List.of(), List.of(), MATERIALS, "1,2,3", "", false);
        LookupRaw.BoundSql multiUserSpatialSql = BlockAPI.buildBlockLookupQuery(withMultiUsers, baseOpts, true, PREFIX, PG);
        assertPlaceholderCountMatches(multiUserSpatialSql);
        assertFalse(multiUserSpatialSql.sql().contains("CROSS JOIN LATERAL"));

        // OFF when material/type filter is present (protects *_type_idx)
        LookupFilter withMaterial = LookupFilter.forTest(null, 1_750_000_000, null, RollbackState.ANY,
                MULTI_CELL_LOC, 1, 100, 0, 20, List.of(Material.DIAMOND_ORE), List.of(), MATERIALS, null, "", false);
        LookupRaw.BoundSql matSql = BlockAPI.buildBlockLookupQuery(withMaterial, baseOpts, true, PREFIX, PG);
        assertPlaceholderCountMatches(matSql);
        assertFalse(matSql.sql().contains("CROSS JOIN LATERAL"));

        // OFF when rare action filter is present (protects hp_block_rare_action_idx)
        LookupOptions rareOpts = LookupOptions.builder().radius(MULTI_CELL_LOC, 100)
                .blockActions(List.of(BlockAction.INTERACTION)).limit(0, 20).build();
        LookupRaw.BoundSql rareSql = BlockAPI.buildBlockLookupQuery(unfiltered, rareOpts, true, PREFIX, PG);
        assertPlaceholderCountMatches(rareSql);
        assertFalse(rareSql.sql().contains("CROSS JOIN LATERAL"));

        // OFF when total cells > 25 (r:500 -> ~8x8 = 64 cells)
        LookupFilter hugeRadius = LookupFilter.forTest(null, 1_750_000_000, null, RollbackState.ANY,
                MULTI_CELL_LOC, 1, 500, 0, 20, List.of(), List.of(), MATERIALS, null, "", false);
        LookupRaw.BoundSql hugeSql = BlockAPI.buildBlockLookupQuery(hugeRadius, baseOpts, true, PREFIX, PG);
        assertPlaceholderCountMatches(hugeSql);
        assertFalse(hugeSql.sql().contains("CROSS JOIN LATERAL"));

        // OFF when single-cell or MySQL
        LookupFilter singleCell = LookupFilter.forTest(null, 1_750_000_000, null, RollbackState.ANY,
                SINGLE_CELL_LOC, 1, 5, 0, 20, List.of(), List.of(), MATERIALS, null, "", false);
        assertFalse(BlockAPI.buildBlockLookupQuery(singleCell, baseOpts, true, PREFIX, PG).sql().contains("CROSS JOIN LATERAL"));
        assertFalse(BlockAPI.buildBlockLookupQuery(unfiltered, baseOpts, true, PREFIX, DatabaseType.MYSQL).sql().contains("CROSS JOIN LATERAL"));
    }

    @Test
    void multiUserAndMultiMaterialLateralAppliesOnlyOnNonSpatialSingleKeyQueries() {
        LookupOptions nonSpatialOpts = LookupOptions.builder().limit(0, 15).build();

        // Multi-user LATERAL (3 users, no material filter, non-spatial)
        LookupFilter multiUser = LookupFilter.forTest(null, 1_750_000_000, null, RollbackState.ANY,
                null, null, -1, 0, 15, List.of(), List.of(), MATERIALS, "11,22,33", "", false);
        LookupRaw.BoundSql userBlockSql = BlockAPI.buildBlockLookupQuery(multiUser, nonSpatialOpts, true, PREFIX, PG);
        assertPlaceholderCountMatches(userBlockSql);
        assertTrue(userBlockSql.sql().contains("FROM unnest(?::int[]) AS k(v) CROSS JOIN LATERAL (SELECT "));
        assertTrue(userBlockSql.sql().contains("WHERE \"user\" = k.v"));
        assertTrue(userBlockSql.sql().contains("ORDER BY time DESC, rowid DESC LIMIT ?) AS t"));

        LookupRaw.BoundSql userItemSql = ItemAPI.buildItemLookupQuery(multiUser, nonSpatialOpts, PREFIX, PG);
        assertPlaceholderCountMatches(userItemSql);
        assertTrue(userItemSql.sql().contains("WHERE \"user\" = k.v"));

        LookupRaw.BoundSql userEntitySql = EntityAPI.buildEntityLookupQuery(multiUser, nonSpatialOpts, null, null, PREFIX, PG);
        assertPlaceholderCountMatches(userEntitySql);
        assertTrue(userEntitySql.sql().contains("WHERE entity_rows.\"user\" = k.v"));

        // Multi-material LATERAL (3 materials, no user filter, non-spatial)
        LookupFilter multiMat = LookupFilter.forTest(null, 1_750_000_000, null, RollbackState.ANY,
                null, null, -1, 0, 15, List.of(Material.DIAMOND_ORE, Material.CHEST, Material.GOLD_ORE),
                List.of(), MATERIALS, null, "", false);
        LookupRaw.BoundSql matBlockSql = BlockAPI.buildBlockLookupQuery(multiMat, nonSpatialOpts, false, PREFIX, PG);
        assertPlaceholderCountMatches(matBlockSql);
        assertTrue(matBlockSql.sql().contains("FROM unnest(?::int[]) AS k(v) CROSS JOIN LATERAL (SELECT "));
        assertTrue(matBlockSql.sql().contains("WHERE type = k.v"));
        assertTrue(matBlockSql.sql().contains("AND action NOT IN (3,13)"));

        LookupRaw.BoundSql matContainerSql = BlockAPI.buildContainerLookupQuery(multiMat, nonSpatialOpts, PREFIX, PG);
        assertPlaceholderCountMatches(matContainerSql);
        assertTrue(matContainerSql.sql().contains("WHERE container_rows.type = k.v"));
        assertTrue(matContainerSql.sql().contains("WHERE entity_rows.type = k.v"));

        // OFF when BOTH user and material filters exist
        LookupFilter both = LookupFilter.forTest(null, 1_750_000_000, null, RollbackState.ANY,
                null, null, -1, 0, 15, List.of(Material.DIAMOND_ORE, Material.CHEST),
                List.of(), MATERIALS, "11,22", "", false);
        LookupRaw.BoundSql bothSql = BlockAPI.buildBlockLookupQuery(both, nonSpatialOpts, true, PREFIX, PG);
        assertPlaceholderCountMatches(bothSql);
        assertFalse(bothSql.sql().contains("CROSS JOIN LATERAL"));

        // OFF when ids.length == 1 or > 32 or MySQL
        LookupFilter singleUser = LookupFilter.forTest(null, 1_750_000_000, null, RollbackState.ANY,
                null, null, -1, 0, 15, List.of(), List.of(), MATERIALS, "11", "", false);
        assertFalse(BlockAPI.buildBlockLookupQuery(singleUser, nonSpatialOpts, true, PREFIX, PG).sql().contains("CROSS JOIN LATERAL"));

        StringBuilder thirtyThree = new StringBuilder();
        for (int i = 1; i <= 33; i++) {
            if (i > 1) {
                thirtyThree.append(',');
            }
            thirtyThree.append(i);
        }
        LookupFilter tooManyUsers = LookupFilter.forTest(null, 1_750_000_000, null, RollbackState.ANY,
                null, null, -1, 0, 15, List.of(), List.of(), MATERIALS, thirtyThree.toString(), "", false);
        assertFalse(BlockAPI.buildBlockLookupQuery(tooManyUsers, nonSpatialOpts, true, PREFIX, PG).sql().contains("CROSS JOIN LATERAL"));
        assertFalse(BlockAPI.buildBlockLookupQuery(multiUser, nonSpatialOpts, true, PREFIX, DatabaseType.MYSQL).sql().contains("CROSS JOIN LATERAL"));
    }

    @Test
    void rolledBackDrivesFromRollbackStateAndSupportsTwoStepTightening() throws Exception {
        LookupOptions opts = LookupOptions.builder().radius(MULTI_CELL_LOC, 100)
                .rollbackState(RollbackState.ROLLED_BACK).limit(0, 10).build();
        LookupFilter unboundedRolledBack = LookupFilter.forTest(null, 0, null, RollbackState.ROLLED_BACK,
                MULTI_CELL_LOC, 1, 100, 0, 10, List.of(), List.of(), MATERIALS, null, "", false);

        // Must drive from hp_rollback_state rs INNER JOIN hp_block e, NEVER EXISTS, NEVER LATERAL
        LookupRaw.BoundSql drivenSql = BlockAPI.buildBlockLookupQuery(unboundedRolledBack, opts, true, PREFIX, PG);
        assertPlaceholderCountMatches(drivenSql);
        assertTrue(drivenSql.sql().contains("FROM hp_rollback_state rs INNER JOIN hp_block e ON e.time = rs.event_time AND e.rowid = rs.event_rowid"));
        assertFalse(drivenSql.sql().contains("AND EXISTS ("));
        assertFalse(drivenSql.sql().contains("CROSS JOIN LATERAL"));

        // Tightening threshold: >1d or unbounded = true, <=1d = false
        long now = 1_796_515_200L;
        assertTrue(unboundedRolledBack.shouldTightenRollbackBounds(PG, now));
        LookupFilter sixtyDay = LookupFilter.forTest(null, (int) (now - 60L * 86_400L), null, RollbackState.ROLLED_BACK,
                null, null, -1, 0, 10, List.of(), List.of(), MATERIALS, null, "", false);
        assertTrue(sixtyDay.shouldTightenRollbackBounds(PG, now));
        LookupFilter twelveHour = LookupFilter.forTest(null, (int) (now - 43_200L), null, RollbackState.ROLLED_BACK,
                null, null, -1, 0, 10, List.of(), List.of(), MATERIALS, null, "", false);
        assertFalse(twelveHour.shouldTightenRollbackBounds(PG, now));

        // Pre-query SQL verification
        LookupRaw.BoundSql boundsSql = unboundedRolledBack.buildRollbackBoundsSql(
                new short[] { LookupRaw.ROLLBACK_TABLE_BLOCK }, false, PREFIX, PG);
        assertPlaceholderCountMatches(boundsSql);
        assertTrue(boundsSql.sql().startsWith("SELECT MIN(event_time) AS min_time, MAX(event_time) AS max_time FROM hp_rollback_state WHERE table_id = ?"));

        // Step 1 returning NULL short-circuits cleanly (returns null)
        Connection nullBoundsConn = mockSingleRowConnection(null, null);
        assertNull(unboundedRolledBack.tightenForRollback(nullBoundsConn,
                new short[] { LookupRaw.ROLLBACK_TABLE_BLOCK }, false, PREFIX, PG, now));

        // Step 1 returning [1791500000, 1791600000] injects literal bounds on both rs.event_time and e.time
        Connection hitBoundsConn = mockSingleRowConnection(1_791_500_000L, 1_791_600_000L);
        LookupFilter tightened = unboundedRolledBack.tightenForRollback(hitBoundsConn,
                new short[] { LookupRaw.ROLLBACK_TABLE_BLOCK }, false, PREFIX, PG, now);
        assertNotNull(tightened);
        LookupRaw.BoundSql tightenedSql = BlockAPI.buildBlockLookupQuery(tightened, opts, true, PREFIX, PG);
        assertPlaceholderCountMatches(tightenedSql);
        assertTrue(tightenedSql.sql().contains("AND rs.event_time >= ? AND rs.event_time <= ?"));
        assertTrue(tightenedSql.sql().contains("AND e.time >= ? AND e.time <= ?"));
        assertFalse(tightenedSql.sql().contains("CROSS JOIN LATERAL"));
    }

    @Test
    void movedEntityArmsUseMaterializedCtesAndOriginPruningOnPostgresOnly() {
        LookupOptions opts = LookupOptions.builder().radius(MULTI_CELL_LOC, 100).limit(0, 20).build();
        LookupFilter spatial = LookupFilter.forTest(null, 1_750_000_000, null, RollbackState.ANY,
                MULTI_CELL_LOC, 1, 100, 0, 20, List.of(), List.of(), MATERIALS, null, "", false);

        // 1. EntityAPI Arm 2: MATERIALIZED CTE, no ORDER BY/LIMIT inside CTE, origin-outside-box filter, Hypercore grid pruning
        LookupRaw.BoundSql entityPg = EntityAPI.buildEntityLookupQuery(spatial, opts, null, null, PREFIX, PG);
        assertPlaceholderCountMatches(entityPg);
        assertTrue(entityPg.sql().startsWith("WITH hp_entity_arm2_hits AS MATERIALIZED ("));
        String entityArm2Cte = extractCteBody(entityPg.sql(), "hp_entity_arm2_hits");
        assertTrue(entityArm2Cte.contains("b.wid = sp.wid AND b.grid_x = (floor(sp.origin_x)::int >> 7) AND b.grid_z = (floor(sp.origin_z)::int >> 7)"));
        assertTrue(entityArm2Cte.contains("AND NOT (sp.wid = ? AND sp.origin_x >= ? AND sp.origin_x < ? AND sp.origin_z >= ? AND sp.origin_z < ?)"));
        assertFalse(entityArm2Cte.contains("ORDER BY"));
        assertFalse(entityArm2Cte.contains("LIMIT"));
        assertFalse(entityPg.sql().contains("CROSS JOIN LATERAL"), "EntityAPI rare actions (3,13) must keep hp_block_rare_action_idx");

        // EntityAPI MySQL stays free of PG-only syntax
        LookupRaw.BoundSql entityMysql = EntityAPI.buildEntityLookupQuery(spatial, opts, null, null, PREFIX, DatabaseType.MYSQL);
        assertPlaceholderCountMatches(entityMysql);
        assertFalse(entityMysql.sql().contains("AS MATERIALIZED"));
        assertFalse(entityMysql.sql().contains("::int >> 7"));

        // 2. BlockAPI Container Arm 3: MATERIALIZED CTE without ORDER BY / LIMIT
        LookupRaw.BoundSql containerPg = BlockAPI.buildContainerLookupQuery(spatial, opts, PREFIX, PG);
        assertPlaceholderCountMatches(containerPg);
        String containerArm3Cte = extractCteBody(containerPg.sql(), "hp_container_ec_arm3_hits");
        assertTrue(containerArm3Cte.contains("INNER JOIN hp_entity_container AS entity_rows ON entity_rows.entity_spawn_rowid = spawn_rows.rowid"));
        assertFalse(containerArm3Cte.contains("ORDER BY"));
        assertFalse(containerArm3Cte.contains("LIMIT"));
        assertFalse(BlockAPI.buildContainerLookupQuery(spatial, opts, PREFIX, DatabaseType.MYSQL).sql().contains("AS MATERIALIZED"));

        // 3. InventoryAPI Arm B: MATERIALIZED CTE without ORDER BY / LIMIT
        LookupRaw.BoundSql invPg = InventoryAPI.buildInventoryLookupQuery(spatial, opts, PREFIX, PG);
        assertPlaceholderCountMatches(invPg);
        String invArmBCte = extractCteBody(invPg.sql(), "hp_inv_ec_arm2_hits");
        assertTrue(invArmBCte.contains("INNER JOIN hp_entity_container AS entity_rows ON entity_rows.entity_spawn_rowid = spawn_rows.rowid"));
        assertFalse(invArmBCte.contains("ORDER BY"));
        assertFalse(invArmBCte.contains("LIMIT"));
        assertFalse(InventoryAPI.buildInventoryLookupQuery(spatial, opts, PREFIX, DatabaseType.MYSQL).sql().contains("AS MATERIALIZED"));
    }

    @Test
    void blockStatementLoadTypesProbesTightWindowFirstAndFallsBackOnlyForMisses() throws Exception {
        String tightSql = BlockStatement.buildLoadTypesByRowIdsTightTimeSql("hp_");
        assertTrue(tightSql.contains("AND b.time BETWEEN req.event_time - 1 AND req.event_time + 1"));
        assertEquals(4L, tightSql.chars().filter(c -> c == '?').count());

        DatabaseType prevType = ConfigHandler.databaseType;
        String prevPrefix = ConfigHandler.prefix;
        try {
            ConfigHandler.databaseType = PG;
            ConfigHandler.prefix = "hp_";

            // Case A: 100% hit on ±1s tight probe -> ONLY 1 query executed (no ±60s, no untimed fallback)
            List<String> executedFast = new ArrayList<>();
            Connection fastConn = mockBlockTypesConnection(executedFast, Map.of(101L, 5), Map.of(), Map.of());
            Map<Long, Integer> fastRes = BlockStatement.loadTypesByRowIds(fastConn, Map.of(101L, 1_750_000_000L));
            assertEquals(Map.of(101L, 5), fastRes);
            assertEquals(1, executedFast.size());
            assertTrue(executedFast.get(0).contains("req.event_time - 1 AND req.event_time + 1"));

            // Case B: ID 101 hits ±1s, ID 102 hits ±60s fallback, ID 103 hits untimed fallback
            List<String> executedFallback = new ArrayList<>();
            Map<Long, Long> request = new LinkedHashMap<>();
            request.put(101L, 1_750_000_000L);
            request.put(102L, 1_750_000_100L);
            request.put(103L, 1_750_000_200L);
            Connection fallbackConn = mockBlockTypesConnection(executedFallback,
                    Map.of(101L, 10),
                    Map.of(102L, 20),
                    Map.of(103L, 30));
            Map<Long, Integer> fallbackRes = BlockStatement.loadTypesByRowIds(fallbackConn, request);
            assertEquals(Map.of(101L, 10, 102L, 20, 103L, 30), fallbackRes);
            assertEquals(3, executedFallback.size());
            assertTrue(executedFallback.get(0).contains("req.event_time - 1 AND req.event_time + 1"));
            assertTrue(executedFallback.get(1).contains("req.min_time AND req.max_time"));
            assertTrue(executedFallback.get(2).contains("WHERE rowid"));
        }
        finally {
            ConfigHandler.databaseType = prevType;
            ConfigHandler.prefix = prevPrefix;
        }
    }

    @Test
    void signStatementRollbackStatesPushesStaticMaxAfterTimeUpperBound() throws Exception {
        String sql = SignStatement.buildPostgresRollbackStatesSql("hp_");
        assertTrue(sql.contains("AND s.time <= ? AND s.time <= req.after_time"));
        assertEquals(8L, sql.chars().filter(c -> c == '?').count());

        DatabaseType prevType = ConfigHandler.databaseType;
        String prevPrefix = ConfigHandler.prefix;
        try {
            ConfigHandler.databaseType = PG;
            ConfigHandler.prefix = "hp_";

            AtomicLong boundMaxTime = new AtomicLong(-1L);
            Connection conn = mockSignRollbackConnection(boundMaxTime);
            Statement stmt = (Statement) Proxy.newProxyInstance(
                    getClass().getClassLoader(),
                    new Class<?>[] { Statement.class },
                    (proxy, method, args) -> "getConnection".equals(method.getName()) ? conn : defaultValue(method.getReturnType()));

            List<Object[]> rows = List.of(
                    new Object[] { 10L, 1_750_001_000L, 1, 10, 64, 20, 0, 0, 0, 0, 1, 0, 0, 0, new SignRollbackChange(null, true) },
                    new Object[] { 11L, 1_750_009_500L, 1, 12, 64, 22, 0, 0, 0, 0, 1, 0, 0, 0, new SignRollbackChange(null, false) },
                    new Object[] { 12L, 1_750_005_000L, 1, 14, 64, 24, 0, 0, 0, 0, 1, 0, 0, 0, new SignRollbackChange(null, true) }
            );
            SignStatement.loadRollbackStates(stmt, rows);
            assertEquals(1_750_009_500L, boundMaxTime.get());
        }
        finally {
            ConfigHandler.databaseType = prevType;
            ConfigHandler.prefix = prevPrefix;
        }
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

    private static Connection mockSingleRowConnection(Long minTime, Long maxTime) {
        return (Connection) Proxy.newProxyInstance(
                PostgresApiOptimizationTest.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "createArrayOf" -> mockSqlArray(args[1]);
                    case "prepareStatement" -> mockPreparedStatementForBounds(minTime, maxTime);
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static PreparedStatement mockPreparedStatementForBounds(Long minTime, Long maxTime) {
        return (PreparedStatement) Proxy.newProxyInstance(
                PostgresApiOptimizationTest.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> {
                    if ("executeQuery".equals(method.getName())) {
                        AtomicInteger rowIdx = new AtomicInteger(-1);
                        boolean[] lastWasNull = new boolean[1];
                        return Proxy.newProxyInstance(
                                PostgresApiOptimizationTest.class.getClassLoader(),
                                new Class<?>[] { ResultSet.class },
                                (rsProxy, rsMethod, rsArgs) -> switch (rsMethod.getName()) {
                                    case "next" -> rowIdx.incrementAndGet() == 0;
                                    case "getLong" -> {
                                        Long val = "min_time".equals(rsArgs[0]) ? minTime : maxTime;
                                        lastWasNull[0] = val == null;
                                        yield val == null ? 0L : val.longValue();
                                    }
                                    case "wasNull" -> lastWasNull[0];
                                    default -> defaultValue(rsMethod.getReturnType());
                                });
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static Connection mockBlockTypesConnection(List<String> executedSqls,
            Map<Long, Integer> tightHits, Map<Long, Integer> slackHits, Map<Long, Integer> untimedHits) {
        return (Connection) Proxy.newProxyInstance(
                PostgresApiOptimizationTest.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "createArrayOf" -> mockSqlArray(args[1]);
                    case "prepareStatement" -> {
                        String sql = (String) args[0];
                        executedSqls.add(sql);
                        Map<Long, Integer> targetMap;
                        if (sql.contains("req.event_time - 1")) {
                            targetMap = tightHits;
                        }
                        else if (sql.contains("req.min_time")) {
                            targetMap = slackHits;
                        }
                        else {
                            targetMap = untimedHits;
                        }
                        yield mockBlockTypeStatement(targetMap);
                    }
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static PreparedStatement mockBlockTypeStatement(Map<Long, Integer> stageHits) {
        Map<Integer, Object> bound = new HashMap<>();
        return (PreparedStatement) Proxy.newProxyInstance(
                PostgresApiOptimizationTest.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class },
                (proxy, method, args) -> {
                    if ("setArray".equals(method.getName()) || "setLong".equals(method.getName())) {
                        bound.put((Integer) args[0], args[1]);
                        return null;
                    }
                    if ("executeQuery".equals(method.getName())) {
                        List<Map.Entry<Long, Integer>> rows = new ArrayList<>();
                        Object first = bound.get(1);
                        if (first instanceof Array arr) {
                            Object raw = arr.getArray();
                            if (raw instanceof Object[] ids) {
                                for (Object idObj : ids) {
                                    Long id = ((Number) idObj).longValue();
                                    Integer type = stageHits.get(id);
                                    if (type != null) {
                                        rows.add(Map.entry(id, type));
                                    }
                                }
                            }
                        }
                        AtomicInteger idx = new AtomicInteger(-1);
                        return Proxy.newProxyInstance(
                                PostgresApiOptimizationTest.class.getClassLoader(),
                                new Class<?>[] { ResultSet.class },
                                (rsProxy, rsMethod, rsArgs) -> switch (rsMethod.getName()) {
                                    case "next" -> idx.incrementAndGet() < rows.size();
                                    case "getLong" -> rows.get(idx.get()).getKey().longValue();
                                    case "getInt" -> rows.get(idx.get()).getValue().intValue();
                                    case "wasNull" -> false;
                                    default -> defaultValue(rsMethod.getReturnType());
                                });
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static Connection mockSignRollbackConnection(AtomicLong boundMaxTime) {
        return (Connection) Proxy.newProxyInstance(
                PostgresApiOptimizationTest.class.getClassLoader(),
                new Class<?>[] { Connection.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "createArrayOf" -> mockSqlArray(args[1]);
                    case "prepareStatement" -> (PreparedStatement) Proxy.newProxyInstance(
                            PostgresApiOptimizationTest.class.getClassLoader(),
                            new Class<?>[] { PreparedStatement.class },
                            (psProxy, psMethod, psArgs) -> {
                                if ("setLong".equals(psMethod.getName()) && Integer.valueOf(8).equals(psArgs[0])) {
                                    boundMaxTime.set(((Long) psArgs[1]).longValue());
                                    return null;
                                }
                                if ("executeQuery".equals(psMethod.getName())) {
                                    return Proxy.newProxyInstance(
                                            PostgresApiOptimizationTest.class.getClassLoader(),
                                            new Class<?>[] { ResultSet.class },
                                            (rsProxy, rsMethod, rsArgs) -> "next".equals(rsMethod.getName())
                                                    ? Boolean.FALSE
                                                    : defaultValue(rsMethod.getReturnType()));
                                }
                                return defaultValue(psMethod.getReturnType());
                            });
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Array mockSqlArray(Object elements) {
        return (Array) Proxy.newProxyInstance(
                PostgresApiOptimizationTest.class.getClassLoader(),
                new Class<?>[] { Array.class },
                (proxy, method, args) -> "getArray".equals(method.getName())
                        ? elements
                        : defaultValue(method.getReturnType()));
    }

    private static Object defaultValue(Class<?> returnType) {
        if (returnType == boolean.class) {
            return Boolean.FALSE;
        }
        if (returnType == int.class) {
            return Integer.valueOf(0);
        }
        if (returnType == long.class) {
            return Long.valueOf(0L);
        }
        if (returnType == short.class) {
            return Short.valueOf((short) 0);
        }
        if (returnType == double.class) {
            return Double.valueOf(0.0);
        }
        return null;
    }
}
