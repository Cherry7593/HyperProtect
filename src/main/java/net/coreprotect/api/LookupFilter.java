package net.coreprotect.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import java.util.stream.Collectors;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LocationQuery;
import net.coreprotect.database.Lookup;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.StringUtils;
import net.coreprotect.utility.Util;
import net.coreprotect.utility.WorldUtils;

final class LookupFilter {
    static final int MAX_GRID_ANY_SPAN = 16;
    static final short MULTI_TABLE_RS_ID = -2;
    static final short NO_ROLLBACK_STATE_JOIN = -1;

    private final Integer userId;
    private final int checkTime;
    private final Integer checkEndTime;
    private final RollbackState rollbackState;
    private final Location location;
    private final Integer worldId;
    private final boolean invalidLocation;
    private final int radius;
    private final int limitOffset;
    private final int limitCount;
    private final List<Material> includeMaterials;
    private final List<Material> excludeMaterials;
    private final Map<Integer, Material> materialTypes;
    private final String includeUserIds;
    private final String excludeUserIds;
    private final boolean hasExcludeUsers;
    private DatabaseType lastDialect;

    private LookupFilter(Integer userId, int checkTime, Integer checkEndTime, RollbackState rollbackState, Location location, Integer worldId, boolean invalidLocation, int radius, int limitOffset, int limitCount, List<Material> includeMaterials, List<Material> excludeMaterials, Map<Integer, Material> materialTypes, String includeUserIds, String excludeUserIds, boolean hasExcludeUsers) {
        this.userId = userId;
        this.checkTime = checkTime;
        this.checkEndTime = checkEndTime;
        this.rollbackState = rollbackState;
        this.location = location;
        this.worldId = worldId;
        this.invalidLocation = invalidLocation;
        this.radius = radius;
        this.limitOffset = limitOffset;
        this.limitCount = limitCount;
        this.includeMaterials = includeMaterials;
        this.excludeMaterials = excludeMaterials;
        this.materialTypes = materialTypes;
        this.includeUserIds = includeUserIds;
        this.excludeUserIds = excludeUserIds;
        this.hasExcludeUsers = hasExcludeUsers;
    }

    LookupFilter withCheckTime(int newCheckTime) {
        LookupFilter copy = new LookupFilter(userId, newCheckTime, checkEndTime, rollbackState, location, worldId,
                invalidLocation, radius, limitOffset, limitCount, includeMaterials, excludeMaterials, materialTypes,
                includeUserIds, excludeUserIds, hasExcludeUsers);
        copy.lastDialect = this.lastDialect;
        return copy;
    }

    int getCheckTime() {
        return checkTime;
    }

    Integer getCheckEndTime() {
        return checkEndTime;
    }

    static LookupFilter fromTestOptions(LookupOptions options, Integer userId, Integer worldId, Map<Integer, Material> materialTypes) {
        LookupOptions selected = options == null ? LookupOptions.builder().build() : options;
        int checkTime = selected.getTimeSeconds() > 0L ? clampToInt(selected.getTimeSeconds()) : 0;
        Integer checkEndTime = selected.getEndTime() > 0L ? Integer.valueOf(clampToInt(selected.getEndTime())) : null;
        return new LookupFilter(userId, checkTime, checkEndTime, selected.getRollbackState(),
                selected.getLocation(), worldId, false, selected.getRadius(),
                selected.getLimitOffset(), selected.getLimitCount(),
                selected.getIncludeMaterials(), selected.getExcludeMaterials(),
                materialTypes == null ? Collections.emptyMap() : materialTypes,
                null, "", false);
    }

    static LookupFilter forTest(Integer userId, int checkTime, Integer checkEndTime, RollbackState rollbackState,
            Location location, Integer worldId, int radius, int limitOffset, int limitCount,
            List<Material> includeMaterials, List<Material> excludeMaterials, Map<Integer, Material> materialTypes,
            String includeUserIds, String excludeUserIds, boolean hasExcludeUsers) {
        return new LookupFilter(userId, checkTime, checkEndTime, rollbackState, location, worldId, false,
                radius, limitOffset, limitCount,
                includeMaterials == null ? Collections.emptyList() : includeMaterials,
                excludeMaterials == null ? Collections.emptyList() : excludeMaterials,
                materialTypes == null ? Collections.emptyMap() : materialTypes,
                includeUserIds,
                excludeUserIds == null ? "" : excludeUserIds,
                hasExcludeUsers);
    }

    static DatabaseType activeType() {
        return ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
    }

    static PreparedStatement prepareAndBind(Connection connection, LookupRaw.BoundSql bound) throws SQLException {
        PreparedStatement statement = QueryGuard.prepareRead(connection, bound.sql());
        try {
            LookupRaw.bindParameters(connection, statement, bound.parameters());
            return statement;
        }
        catch (SQLException | RuntimeException e) {
            statement.close();
            throw e;
        }
    }

    static <R> List<R> execute(LookupOptions options, TypedReader<R> reader) {
        List<R> result = new ArrayList<>();
        if (!Config.getGlobal().API_ENABLED || (options != null && options.hasInvalidLocation())) {
            return result;
        }

        if (CoreProtectRuntime.isReadGated() && !CoreProtectRuntime.active().canAcquireUnscopedRead()) {
            return result;
        }

        LookupOptions selected = options == null ? LookupOptions.builder().build() : options;
        try (QueryGuard.Permit ignored = QueryGuard.acquire();
                Connection connection = CoreProtectRuntime.acquirePostOpenReadConnection(Database.getReadOnlyConnection())) {
            if (connection != null) {
                LookupFilter filter = fromOptions(connection, selected);
                if (!filter.hasInvalidUser() && !filter.hasInvalidLocation()) {
                    executeWithSteppedProbe(connection, filter, selected, activeType(),
                            System.currentTimeMillis() / 1000L, reader, result);
                }
            }
        }
        catch (Exception exception) {
            ErrorReporter.report(exception);
        }
        return result;
    }

    static final int STEPPED_PROBE_MAX_LIMIT = 256;

    static <R> void executeWithSteppedProbe(Connection connection, LookupFilter filter, LookupOptions selected,
            DatabaseType type, long nowSeconds, TypedReader<R> reader, List<R> result) throws Exception {
        int targetCount = filter.effectiveLimitCount();
        if (targetCount <= 0) {
            return;
        }
        // Only apply stepped probing (24h -> 7d -> 30d -> 180d -> full) to explicit small paginated API queries
        // (targetCount <= 256). Unbounded or large-limit queries (e.g. default 10,000 cap) execute ONCE directly
        // so full-history reads never repeat SQL + Java hydration 5x.
        if (type != null && type.isPostgreSQL() && filter.checkTime == 0
                && filter.hasExplicitLimit() && targetCount <= STEPPED_PROBE_MAX_LIMIT) {
            long anchor = filter.checkEndTime != null ? filter.checkEndTime.longValue() : nowSeconds;
            for (long probeStart : Lookup.steppedProbeStarts(anchor, 0L, false)) {
                List<R> probeResult = new ArrayList<>();
                reader.read(connection, filter.withCheckTime(clampToInt(probeStart)), selected, probeResult);
                if (probeResult.size() >= targetCount) {
                    result.addAll(probeResult);
                    return;
                }
            }
        }
        reader.read(connection, filter, selected, result);
    }

    @FunctionalInterface
    interface TypedReader<R> {
        void read(Connection connection, LookupFilter filter, LookupOptions options, List<R> result) throws Exception;
    }

    static LookupFilter fromOptions(Connection connection, LookupOptions options) throws Exception {
        if (options == null) {
            options = LookupOptions.builder().build();
        }

        Integer userId = getUserId(connection, options.getUser());
        long nowSeconds = System.currentTimeMillis() / 1000L;
        int checkTime = 0;
        if (options.getTimeSeconds() > 0L) {
            checkTime = clampToInt(Math.max(0L, nowSeconds - options.getTimeSeconds()));
        }
        Integer checkEndTime = null;
        if (options.getEndTime() > 0L) {
            checkEndTime = Integer.valueOf(clampToInt(Math.max(0L, nowSeconds - options.getEndTime())));
        }

        Location location = options.getLocation();
        World world = location == null ? options.getWorld() : location.getWorld();
        Integer worldId = world == null ? null : WorldUtils.findWorldId(connection, world.getName());
        boolean invalidLocation = options.hasInvalidLocation() || (location != null && world == null) || (worldId != null && worldId < 0);
        Map<Integer, Material> materialTypes = Collections.emptyMap();
        if (!invalidLocation && (!options.getIncludeMaterials().isEmpty() || !options.getExcludeMaterials().isEmpty())) {
            materialTypes = readMaterialTypes(connection);
        }

        return new LookupFilter(userId, checkTime, checkEndTime, options.getRollbackState(), location, worldId, invalidLocation, options.getRadius(), options.getLimitOffset(), options.getLimitCount(),
                options.getIncludeMaterials(), options.getExcludeMaterials(), materialTypes,
                options.getUsers().isEmpty() ? null : userIds(connection, options.getUsers()), userIds(connection, options.getExcludeUsers()), !options.getExcludeUsers().isEmpty());
    }

    private static Map<Integer, Material> readMaterialTypes(Connection connection) throws Exception {
        Map<Integer, String> cached = ConfigHandler.materialsReversed;
        Map<Integer, String> materialNames;
        synchronized (cached) {
            materialNames = new HashMap<>(cached);
        }
        materialNames.keySet().removeIf(id -> id < 0);
        boolean shared = !Config.getGlobal().DATABASE_LOCK;
        if (materialNames.isEmpty() || shared) {
            String uncached = materialNames.isEmpty() ? "" : materialNames.keySet().stream().map(String::valueOf)
                    .collect(Collectors.joining(",", " WHERE id NOT IN (", ")"));
            try (PreparedStatement statement = QueryGuard.prepareRead(connection, "SELECT id, material FROM " + TablePrefix.current().table("material_map") + uncached);
                    ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    materialNames.put(results.getInt("id"), results.getString("material"));
                }
            }
        }
        Map<Integer, Material> materialTypes = new HashMap<>();
        materialNames.forEach((id, material) -> materialTypes.put(id, MaterialUtils.getTypeFromStoredName(material)));
        return materialTypes;
    }

    boolean hasInvalidUser() {
        return userId != null && userId < 0;
    }

    boolean hasInvalidLocation() {
        return invalidLocation;
    }

    boolean hasLocation() {
        return location != null;
    }

    boolean hasWorldFilter() {
        return worldId != null;
    }

    boolean hasExplicitLimit() {
        return limitOffset >= 0 && limitCount >= 0;
    }

    int effectiveLimitCount() {
        if (hasExplicitLimit()) {
            return Math.min(limitCount, QueryGuard.DEFAULT_API_MAX_ROWS);
        }
        return QueryGuard.DEFAULT_API_MAX_ROWS;
    }

    int effectiveLimitOffset() {
        return hasExplicitLimit() ? Math.max(0, limitOffset) : 0;
    }

    long armLimit() {
        return (long) effectiveLimitOffset() + (long) effectiveLimitCount();
    }

    String baseTable(String table, String alias, TablePrefix prefix) {
        return prefix.table(table) + alias(alias);
    }

    String widIndexHint(String table, DatabaseType type) {
        if (!hasLocation() || (type != null && type.isPostgreSQL())) {
            return "";
        }
        return WorldUtils.getWidIndex(table);
    }

    void appendWhere(LookupRaw.SqlBuilder sb, String baseTable, String alias, DatabaseType type) {
        appendTimeAndUserWhere(sb, alias, type);
        appendSpatialAndGrid(sb, baseTable, alias, type);
    }

    void appendTimeAndUserWhere(LookupRaw.SqlBuilder sb, String alias, DatabaseType type) {
        this.lastDialect = type;
        String qualifier = qualifier(alias);
        sb.append("WHERE ").append(qualifier).append("time > ?").addInt(checkTime);
        if (checkEndTime != null) {
            sb.append(" AND ").append(qualifier).append("time <= ?").addInt(checkEndTime.intValue());
        }
        if (userId != null) {
            sb.append(" AND ").append(qualifier).append(type.getUserColumn()).append(" = ?").addInt(userId.intValue());
        }
        appendUserWhere(sb, alias, includeUserIds, excludeUserIds, hasExcludeUsers, type);
    }

    void appendSpatialAndGrid(LookupRaw.SqlBuilder sb, String baseTable, String alias, DatabaseType type) {
        String qualifier = qualifier(alias);
        if (worldId != null) {
            sb.append(" AND ").append(LocationQuery.predicate(qualifier + "wid", " = ?")).addInt(worldId.intValue());
        }
        if (location != null) {
            int x = location.getBlockX();
            int y = location.getBlockY();
            int z = location.getBlockZ();
            if (radius > 0) {
                int minX = clampToInt((long) x - radius);
                int maxX = clampToInt((long) x + radius);
                int minZ = clampToInt((long) z - radius);
                int maxZ = clampToInt((long) z + radius);
                sb.append(" AND ").append(LocationQuery.predicate(qualifier + "x", " >= ?")).addInt(minX)
                        .append(" AND ").append(LocationQuery.predicate(qualifier + "x", " <= ?")).addInt(maxX)
                        .append(" AND ").append(LocationQuery.predicate(qualifier + "z", " >= ?")).addInt(minZ)
                        .append(" AND ").append(LocationQuery.predicate(qualifier + "z", " <= ?")).addInt(maxZ);
                if (LookupRaw.supportsGridPruning(type, baseTable)) {
                    appendGridAxis(sb, qualifier + "grid_x", minX >> 7, maxX >> 7);
                    appendGridAxis(sb, qualifier + "grid_z", minZ >> 7, maxZ >> 7);
                }
            }
            else {
                sb.append(" AND ").append(LocationQuery.predicate(qualifier + "x", " = ?")).addInt(x)
                        .append(" AND ").append(qualifier).append("y = ?").addInt(y)
                        .append(" AND ").append(LocationQuery.predicate(qualifier + "z", " = ?")).addInt(z);
                if (LookupRaw.supportsGridPruning(type, baseTable)) {
                    sb.append(" AND ").append(qualifier).append("grid_x = ?").addInt(x >> 7)
                            .append(" AND ").append(qualifier).append("grid_z = ?").addInt(z >> 7);
                }
            }
        }
    }

    static void appendGridAxis(LookupRaw.SqlBuilder sb, String column, int minGrid, int maxGrid) {
        if (minGrid == maxGrid) {
            sb.append(" AND ").append(column).append(" = ?").addInt(minGrid);
            return;
        }
        long span = (long) maxGrid - (long) minGrid + 1L;
        if (span <= MAX_GRID_ANY_SPAN) {
            int[] values = new int[(int) span];
            for (int i = 0; i < values.length; i++) {
                values[i] = minGrid + i;
            }
            sb.append(" AND ").append(column).append(" = ANY(?::int[])").addIntArray(values);
        }
        else {
            sb.append(" AND ").append(column).append(" BETWEEN ? AND ?").addInt(minGrid).addInt(maxGrid);
        }
    }

    /**
     * Appends the original-location arm WHERE clause for {@code entity_container} lookups
     * (uses {@code entity_rows.wid/x/y/z} + {@code grid_x/grid_z} with no cross-table {@code OR}).
     */
    void appendEntityContainerOriginalWhere(LookupRaw.SqlBuilder sb, String transactionAlias, DatabaseType type) {
        appendWhere(sb, "entity_container", transactionAlias, type);
    }

    /**
     * Appends the moved-entity (current-location) arm WHERE clause for {@code entity_container} lookups,
     * disjoint from the original-location arm so {@code UNION ALL} never produces duplicates.
     */
    void appendEntityContainerCurrentWhere(LookupRaw.SqlBuilder sb, String transactionAlias, String entityAlias, DatabaseType type) {
        appendTimeAndUserWhere(sb, transactionAlias, type);
        if (worldId == null) {
            return;
        }
        String tx = qualifier(transactionAlias);
        String sp = qualifier(entityAlias);
        appendCurrentSpawnSpatial(sb, sp);
        sb.append(" AND (").append(sp).append("time <= 0 OR ").append(tx).append("time >= ").append(sp).append("time - 60)");
        appendNegatedOriginalSpatial(sb, tx);
    }

    void appendCurrentSpawnSpatial(LookupRaw.SqlBuilder sb, String spawnQualifier) {
        sb.append(" AND ").append(spawnQualifier).append("current_wid = ?").addInt(worldId.intValue());
        if (location == null) {
            return;
        }
        int x = location.getBlockX();
        int y = location.getBlockY();
        int z = location.getBlockZ();
        if (radius > 0) {
            int minX = clampToInt((long) x - radius);
            int maxX = clampToInt((long) x + radius);
            int minZ = clampToInt((long) z - radius);
            int maxZ = clampToInt((long) z + radius);
            sb.append(" AND ").append(spawnQualifier).append("x >= ?").addInt(minX)
                    .append(" AND ").append(spawnQualifier).append("x < ?").addLong((long) maxX + 1L)
                    .append(" AND ").append(spawnQualifier).append("z >= ?").addInt(minZ)
                    .append(" AND ").append(spawnQualifier).append("z < ?").addLong((long) maxZ + 1L);
        }
        else {
            sb.append(" AND ").append(spawnQualifier).append("x >= ?").addInt(x)
                    .append(" AND ").append(spawnQualifier).append("x < ?").addLong((long) x + 1L)
                    .append(" AND ").append(spawnQualifier).append("y >= ?").addInt(y)
                    .append(" AND ").append(spawnQualifier).append("y < ?").addLong((long) y + 1L)
                    .append(" AND ").append(spawnQualifier).append("z >= ?").addInt(z)
                    .append(" AND ").append(spawnQualifier).append("z < ?").addLong((long) z + 1L);
        }
    }

    void appendNegatedOriginalSpatial(LookupRaw.SqlBuilder sb, String qualifier) {
        if (worldId == null) {
            return;
        }
        if (location == null) {
            sb.append(" AND ").append(qualifier).append("wid <> ?").addInt(worldId.intValue());
            return;
        }
        int x = location.getBlockX();
        int y = location.getBlockY();
        int z = location.getBlockZ();
        if (radius > 0) {
            int minX = clampToInt((long) x - radius);
            int maxX = clampToInt((long) x + radius);
            int minZ = clampToInt((long) z - radius);
            int maxZ = clampToInt((long) z + radius);
            sb.append(" AND NOT (").append(qualifier).append("wid = ?").addInt(worldId.intValue())
                    .append(" AND ").append(qualifier).append("x >= ?").addInt(minX)
                    .append(" AND ").append(qualifier).append("x <= ?").addInt(maxX)
                    .append(" AND ").append(qualifier).append("z >= ?").addInt(minZ)
                    .append(" AND ").append(qualifier).append("z <= ?").addInt(maxZ)
                    .append(')');
        }
        else {
            sb.append(" AND NOT (").append(qualifier).append("wid = ?").addInt(worldId.intValue())
                    .append(" AND ").append(qualifier).append("x = ?").addInt(x)
                    .append(" AND ").append(qualifier).append("y = ?").addInt(y)
                    .append(" AND ").append(qualifier).append("z = ?").addInt(z)
                    .append(')');
        }
    }

    /**
     * Appends time-bounded and grid-pruned entity spatial filtering against the base {@code block} table.
     */
    void appendEntityWhere(LookupRaw.SqlBuilder sb, String alias, TablePrefix prefix, DatabaseType type) {
        appendTimeAndUserWhere(sb, alias, type);
        if (worldId == null) {
            return;
        }
        String transaction = qualifier(alias);
        String blockTable = prefix.table("block");
        String spawnTable = prefix.table("entity_spawn");

        if (location == null) {
            sb.append(" AND (").append(LocationQuery.predicate(transaction + "wid", " = ?")).addInt(worldId.intValue())
                    .append(" OR ").append(transaction).append("rowid IN (SELECT spawn_rows.block_rowid AS rowid FROM ")
                    .append(spawnTable).append(" spawn_rows INNER JOIN ").append(blockTable)
                    .append(" linked_rows ON linked_rows.rowid = spawn_rows.block_rowid AND linked_rows.data = spawn_rows.rowid AND linked_rows.action = ")
                    .append(String.valueOf(LookupActions.ENTITY_SPAWN))
                    .append(" WHERE spawn_rows.current_wid = ?").addInt(worldId.intValue())
                    .append(" AND spawn_rows.wid <> ?").addInt(worldId.intValue())
                    .append(" AND linked_rows.time > ?").addInt(checkTime);
            if (checkEndTime != null) {
                sb.append(" AND linked_rows.time <= ?").addInt(checkEndTime.intValue());
            }
            sb.append(" AND (spawn_rows.time <= 0 OR (linked_rows.time >= spawn_rows.time - 60 AND linked_rows.time <= spawn_rows.time + 60))))");
            return;
        }

        sb.append(" AND ").append(transaction).append("rowid IN (SELECT rowid FROM (SELECT original_rows.rowid AS rowid FROM ")
                .append(blockTable).append(" AS original_rows WHERE original_rows.time > ?").addInt(checkTime);
        if (checkEndTime != null) {
            sb.append(" AND original_rows.time <= ?").addInt(checkEndTime.intValue());
        }
        appendSpatialAndGrid(sb, "block", "original_rows", type);
        sb.append(" UNION ALL SELECT spawn_rows.block_rowid AS rowid FROM ").append(spawnTable)
                .append(" spawn_rows INNER JOIN ").append(blockTable)
                .append(" linked_rows ON linked_rows.rowid = spawn_rows.block_rowid AND linked_rows.data = spawn_rows.rowid AND linked_rows.action = ")
                .append(String.valueOf(LookupActions.ENTITY_SPAWN))
                .append(" WHERE linked_rows.time > ?").addInt(checkTime);
        if (checkEndTime != null) {
            sb.append(" AND linked_rows.time <= ?").addInt(checkEndTime.intValue());
        }
        sb.append(" AND (spawn_rows.time <= 0 OR (linked_rows.time >= spawn_rows.time - 60 AND linked_rows.time <= spawn_rows.time + 60))");
        appendCurrentSpawnSpatial(sb, "spawn_rows.");
        sb.append(") entity_locations)");
    }

    /**
     * Appends the tracked-entity current-location arm WHERE clause for {@code EntityAPI} {@code UNION ALL} queries.
     * Matches moved {@code ENTITY_SPAWN} rows whose current location is in bounds while excluding rows already
     * matched by the original-location arm.
     */
    void appendEntityCurrentSpawnWhere(LookupRaw.SqlBuilder sb, String blockAlias, String spawnAlias, DatabaseType type) {
        appendTimeAndUserWhere(sb, blockAlias, type);
        String blk = qualifier(blockAlias);
        String sp = qualifier(spawnAlias);
        sb.append(" AND (").append(sp).append("time <= 0 OR (").append(blk).append("time >= ").append(sp)
                .append("time - 60 AND ").append(blk).append("time <= ").append(sp).append("time + 60))");
        if (worldId != null) {
            appendCurrentSpawnSpatial(sb, sp);
            if (location == null) {
                sb.append(" AND ").append(sp).append("wid <> ?").addInt(worldId.intValue());
            }
            appendNegatedOriginalSpatial(sb, blk);
        }
    }

    /**
     * Appends rollback state filter predicate.
     * On PostgreSQL/TimescaleDB with Plan B {@code hp_rollback_state}, emits {@code EXISTS}/{@code NOT EXISTS}
     * with {@code rs.event_time = time} (works uniformly for {@code block}, {@code container}, {@code item},
     * {@code entity_container}, {@code sign}, and {@code entity_interaction} without requiring {@code *_read} views).
     */
    void appendRollbackWhere(LookupRaw.SqlBuilder sb, String baseTable, String alias, boolean inventory, TablePrefix prefix, DatabaseType type) {
        if (rollbackState == null || rollbackState == RollbackState.ANY) {
            return;
        }
        String qualifier = qualifier(alias);
        if (LookupRaw.useRollbackStateTable(type)) {
            short tableId = LookupRaw.rollbackStateTableId(baseTable);
            if (tableId < 0) {
                sb.append(" AND 1 = 0");
                return;
            }
            String rolledValues = inventory ? "(2,3)" : "(1,3)";
            boolean wantRolledBack = rollbackState == RollbackState.ROLLED_BACK;
            sb.append(wantRolledBack ? " AND EXISTS (" : " AND NOT EXISTS (")
                    .append("SELECT 1 FROM ").append(prefix.table("rollback_state"))
                    .append(" rs WHERE rs.table_id = ? AND rs.event_rowid = ").append(qualifier).append("rowid")
                    .append(" AND rs.event_time = ").append(qualifier).append("time")
                    .append(" AND rs.rolled_back IN ").append(rolledValues).append(')')
                    .addShort(tableId);
            return;
        }
        String values;
        if (inventory) {
            values = rollbackState == RollbackState.ROLLED_BACK ? "(2,3)" : "(0,1)";
        }
        else {
            values = rollbackState == RollbackState.ROLLED_BACK ? "(1,3)" : "(0,2)";
        }
        sb.append(" AND ").append(qualifier).append("rolled_back IN ").append(values);
    }

    static void appendActionWhere(LookupRaw.SqlBuilder sb, String alias, int[] actions, DatabaseType type) {
        if (actions != null && actions.length > 0) {
            sb.append(" AND ");
            sb.appendIntList(qualifier(alias) + "action", actions, false, type);
        }
    }

    void appendMaterialWhere(LookupRaw.SqlBuilder sb, String alias) {
        appendMaterialWhere(sb, alias, false, effectiveDialect());
    }

    void appendMaterialWhere(LookupRaw.SqlBuilder sb, String alias, DatabaseType type) {
        appendMaterialWhere(sb, alias, false, type);
    }

    void appendMaterialWhere(LookupRaw.SqlBuilder sb, String alias, boolean inventoryBlock) {
        appendMaterialWhere(sb, alias, inventoryBlock, effectiveDialect());
    }

    void appendMaterialWhere(LookupRaw.SqlBuilder sb, String alias, boolean inventoryBlock, DatabaseType type) {
        String qualifier = qualifier(alias);
        if (!includeMaterials.isEmpty()) {
            appendIdWhere(sb, qualifier + "type", materialIds(includeMaterials, inventoryBlock), true, type);
        }
        if (!excludeMaterials.isEmpty()) {
            String ids = materialIds(excludeMaterials, inventoryBlock);
            if (!ids.isEmpty()) {
                appendIdWhere(sb, qualifier + "type", ids, false, type);
            }
            else {
                sb.append(" AND ").append(qualifier).append("type IS NOT NULL");
            }
        }
    }

    void appendBlockMaterialWhere(LookupRaw.SqlBuilder sb) {
        appendBlockMaterialWhere(sb, effectiveDialect());
    }

    void appendBlockMaterialWhere(LookupRaw.SqlBuilder sb, DatabaseType type) {
        String entityActions = LookupActions.ENTITY_KILL + "," + LookupActions.ENTITY_SPAWN;
        if (!includeMaterials.isEmpty()) {
            LookupRaw.BoundSql predicate = buildBlockMaterialPredicate(includeMaterials, type);
            if (predicate == null) {
                sb.append(" AND 1 = 0");
            }
            else {
                sb.append(" AND action NOT IN (").append(entityActions).append(") AND ").append(predicate);
            }
        }
        if (!excludeMaterials.isEmpty()) {
            LookupRaw.BoundSql predicate = buildBlockMaterialPredicate(excludeMaterials, type);
            if (predicate != null) {
                sb.append(" AND (action IN (").append(entityActions).append(") OR NOT ").append(predicate).append(")");
            }
            else {
                sb.append(" AND (action IN (").append(entityActions).append(") OR type IS NOT NULL)");
            }
        }
    }

    private DatabaseType effectiveDialect() {
        return lastDialect != null ? lastDialect : activeType();
    }

    void appendLimit(LookupRaw.SqlBuilder sb) {
        int safeLimit = effectiveLimitCount();
        if (hasExplicitLimit()) {
            sb.append(" LIMIT ? OFFSET ?").addInt(safeLimit).addInt(effectiveLimitOffset());
        }
        else {
            sb.append(" LIMIT ?").addInt(safeLimit);
        }
    }

    static String descendingOrderForAlias(String alias, DatabaseType type) {
        String base = InspectorLookup.descendingEventOrder(type);
        if (alias == null || alias.isEmpty()) {
            return base;
        }
        String q = alias + ".";
        return base.replace("time", q + "time").replace("rowid", q + "rowid");
    }

    /**
     * Wraps a limited PostgreSQL/TimescaleDB API query with deferred {@code LEFT JOIN hp_item_meta_map}
     * and/or {@code LEFT JOIN hp_rollback_state} so dictionary/override joins execute ONLY on the final
     * returned rows outside {@code LIMIT}.
     */
    static LookupRaw.BoundSql wrapDeferredPgJoins(LookupRaw.BoundSql innerLimitedQuery, short rollbackTableId,
            boolean resolveMeta, String metaAlias, String rawMetaColumn, String outerOrderBy,
            TablePrefix prefix, DatabaseType type) {
        if (type == null || !type.isPostgreSQL()) {
            return innerLimitedQuery;
        }
        boolean joinRollback = LookupRaw.useRollbackStateTable(type)
                && (rollbackTableId >= 0 || rollbackTableId == MULTI_TABLE_RS_ID);
        if (!resolveMeta && !joinRollback) {
            return innerLimitedQuery;
        }

        LookupRaw.SqlBuilder wrapped = new LookupRaw.SqlBuilder();
        wrapped.append("SELECT q.*");
        if (resolveMeta) {
            wrapped.append(", COALESCE(m.data, q.").append(rawMetaColumn).append(") AS ").append(metaAlias);
        }
        if (joinRollback) {
            wrapped.append(", COALESCE(rs.rolled_back, 0) AS effective_rolled_back");
        }
        wrapped.append(" FROM (").append(innerLimitedQuery).append(") AS q");
        if (resolveMeta) {
            wrapped.append(" LEFT JOIN ").append(prefix.table("item_meta_map"))
                    .append(" m ON m.id = q.meta_id");
        }
        if (joinRollback) {
            wrapped.append(" LEFT JOIN ").append(prefix.table("rollback_state")).append(" rs ON ");
            if (rollbackTableId >= 0) {
                wrapped.append("rs.table_id = ? AND rs.event_rowid = q.id").addShort(rollbackTableId);
            }
            else {
                wrapped.append("rs.table_id = q.rs_table_id AND rs.event_rowid = q.id");
            }
        }
        if (outerOrderBy != null && !outerOrderBy.isEmpty()) {
            wrapped.append(" ORDER BY ").append(outerOrderBy);
        }
        return wrapped.build();
    }

    static int readRolledBack(ResultSet results, DatabaseType type) throws SQLException {
        return LookupRaw.useRollbackStateTable(type) ? results.getInt("effective_rolled_back") : results.getInt("rolled_back");
    }

    private LookupRaw.BoundSql buildBlockMaterialPredicate(List<Material> materials, DatabaseType type) {
        boolean isPg = type != null && type.isPostgreSQL();
        List<Material> blockMaterials = materials.stream().filter(material -> material != Material.STONE).collect(Collectors.toList());
        int[] nonStoneIds = materialIdArray(blockMaterials, false);
        LookupRaw.BoundSql stone = buildLegacyStonePredicate(materials, type);
        if (nonStoneIds.length == 0) {
            return stone;
        }
        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append('(');
        if (isPg) {
            sb.appendIntList("type", nonStoneIds, false, type);
        }
        else {
            sb.append("type IN (").append(joinIntIds(nonStoneIds)).append(')');
        }
        if (stone != null) {
            sb.append(" OR ").append(stone);
        }
        sb.append(')');
        return sb.build();
    }

    private LookupRaw.BoundSql buildLegacyStonePredicate(List<Material> materials, DatabaseType type) {
        boolean isPg = type != null && type.isPostgreSQL();
        List<Integer> stoneDataList = new ArrayList<>();
        for (int data = 1; data <= 6; data++) {
            Material material = Material.getMaterial(StringUtils.nameFilter("stone", data).toUpperCase(Locale.ROOT));
            if (material != null && materials.contains(material)) {
                stoneDataList.add(Integer.valueOf(data));
            }
        }
        boolean includeBaseStone = materials.contains(Material.STONE);
        if (!includeBaseStone && stoneDataList.isEmpty()) {
            return null;
        }
        int[] stoneIds = materialIdArray(List.of(Material.STONE), false);
        if (stoneIds.length == 0) {
            return null;
        }

        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append('(');
        if (isPg) {
            sb.appendIntList("type", stoneIds, false, type);
        }
        else {
            sb.append("type IN (").append(joinIntIds(stoneIds)).append(')');
        }
        sb.append(" AND (");
        boolean added = false;
        if (includeBaseStone) {
            // On PG, hp_block.data is INTEGER NOT NULL DEFAULT 0; avoid non-sargable COALESCE(data, 0).
            sb.append(isPg ? "data NOT BETWEEN 1 AND 6" : "COALESCE(data,0) NOT BETWEEN 1 AND 6");
            added = true;
        }
        if (!stoneDataList.isEmpty()) {
            if (added) {
                sb.append(" OR ");
            }
            int[] dataArr = stoneDataList.stream().mapToInt(Integer::intValue).toArray();
            if (isPg) {
                sb.appendIntList("data", dataArr, false, type);
            }
            else {
                sb.append("COALESCE(data,0) IN (").append(joinIntIds(dataArr)).append(')');
            }
        }
        sb.append("))");
        return sb.build();
    }

    static String userIds(Connection connection, List<String> users) throws Exception {
        StringJoiner result = new StringJoiner(",");
        for (String user : users) {
            Integer id = getUserId(connection, user);
            if (id == null) {
                // An empty name or #global matches every user.
                return null;
            }
            if (id >= 0) {
                result.add(String.valueOf(id));
            }
        }
        return result.toString();
    }

    private static void appendUserWhere(LookupRaw.SqlBuilder sb, String alias, String includeUserIds,
            String excludeUserIds, boolean hasExcludeUsers, DatabaseType type) {
        String column = qualifier(alias) + type.getUserColumn();
        if (includeUserIds != null) {
            appendIdWhere(sb, column, includeUserIds, true, type);
        }
        if (excludeUserIds == null) {
            sb.append(" AND 1 = 0");
        }
        else if (!excludeUserIds.isEmpty()) {
            appendIdWhere(sb, column, excludeUserIds, false, type);
        }
        else if (hasExcludeUsers) {
            sb.append(" AND ").append(column).append(" IS NOT NULL");
        }
    }

    private static void appendIdWhere(LookupRaw.SqlBuilder sb, String column, String ids, boolean include, DatabaseType type) {
        if (!ids.isEmpty()) {
            if (type != null && type.isPostgreSQL()) {
                int[] parsed = parseIntIds(ids);
                if (parsed.length > 0) {
                    sb.append(" AND ");
                    sb.appendIntList(column, parsed, !include, type);
                    return;
                }
            }
            sb.append(" AND ").append(column).append(include ? " IN (" : " NOT IN (").append(ids).append(")");
        }
        else if (include) {
            sb.append(" AND 1 = 0");
        }
    }

    private static int[] parseIntIds(String ids) {
        String[] parts = ids.split(",");
        List<Integer> values = new ArrayList<>(parts.length);
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                values.add(Integer.valueOf(trimmed));
            }
        }
        int[] result = new int[values.size()];
        for (int i = 0; i < values.size(); i++) {
            result[i] = values.get(i).intValue();
        }
        return result;
    }

    private static String joinIntIds(int[] ids) {
        StringJoiner joiner = new StringJoiner(",");
        for (int id : ids) {
            joiner.add(Integer.toString(id));
        }
        return joiner.toString();
    }

    private int[] materialIdArray(List<Material> materials, boolean inventoryBlock) {
        List<Integer> result = new ArrayList<>();
        for (Map.Entry<Integer, Material> entry : materialTypes.entrySet()) {
            Material material = inventoryBlock ? ItemUtils.itemFilter(entry.getValue(), true) : entry.getValue();
            if (entry.getKey() >= 0 && material != null && materials.contains(material)) {
                result.add(entry.getKey());
            }
        }
        int[] arr = new int[result.size()];
        for (int i = 0; i < result.size(); i++) {
            arr[i] = result.get(i).intValue();
        }
        return arr;
    }

    private String materialIds(List<Material> materials, boolean inventoryBlock) {
        return joinIntIds(materialIdArray(materials, inventoryBlock));
    }

    private static String qualifier(String alias) {
        return alias == null || alias.isEmpty() ? "" : alias + ".";
    }

    private static String alias(String alias) {
        return alias == null || alias.isEmpty() ? "" : " AS " + alias;
    }

    static Integer getUserId(Connection connection, String user) throws Exception {
        if (user == null || user.isEmpty() || user.equalsIgnoreCase("#global")) {
            return null;
        }

        return UserStatement.findId(connection, user);
    }

    static int clampToInt(long value) {
        return Util.clampCoordinate(value);
    }
}
