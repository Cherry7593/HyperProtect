package net.coreprotect.api;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;

import org.bukkit.entity.EntityType;

import net.coreprotect.api.result.EntityResult;
import net.coreprotect.config.Config;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.database.statement.EntityStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.entity.EntitySpawnIdentity;
import net.coreprotect.model.entity.EntitySpawnRecord;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.StringUtils;
import net.coreprotect.utility.WorldUtils;

/**
 * Provides API methods for looking up entity spawn and kill events.
 */
public class EntityAPI {

    private EntityAPI() {
        throw new IllegalStateException("API class");
    }

    /**
     * Performs a typed entity lookup, matching original or persisted current/final spawn locations.
     *
     * @param options
     *            Lookup options
     * @return List of entity results at their original event locations
     */
    public static List<EntityResult> performLookup(LookupOptions options) {
        return LookupFilter.execute(options, (connection, filter, selected, result) -> {
            DatabaseType type = LookupFilter.activeType();
            TablePrefix prefix = TablePrefix.current();
            LookupFilter activeFilter = filter.tightenForRollback(connection,
                    new short[] { LookupRaw.ROLLBACK_TABLE_BLOCK }, false, prefix, type);
            if (activeFilter == null) {
                return;
            }
            int[] includeEntityIds = type.isPostgreSQL() && !selected.getIncludeEntities().isEmpty()
                    ? resolveEntityTypeIds(connection, selected.getIncludeEntities(), prefix)
                    : null;
            int[] excludeEntityIds = type.isPostgreSQL() && !selected.getExcludeEntities().isEmpty()
                    ? resolveEntityTypeIds(connection, selected.getExcludeEntities(), prefix)
                    : null;
            LookupRaw.BoundSql bound = buildEntityLookupQuery(activeFilter, selected, includeEntityIds, excludeEntityIds, prefix, type);

            List<EntityRow> rows = new ArrayList<>();
            Set<Integer> spawnRowIds = new LinkedHashSet<>();
            Set<Integer> killRowIds = new LinkedHashSet<>();
            try (PreparedStatement statement = LookupFilter.prepareAndBind(connection, bound);
                    ResultSet results = statement.executeQuery()) {
                QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                while (results.next() && budget.tryConsumeRow(256)) {
                    int entityType = results.getInt("type");
                    boolean playerType = !results.wasNull() && entityType == 0;
                    int action = results.getInt("action");
                    long rawData = results.getLong("data");
                    int dataId = rawData > 0 && rawData <= Integer.MAX_VALUE ? (int) rawData : 0;
                    rows.add(new EntityRow(
                            results.getLong("time"),
                            UserStatement.getName(connection, results.getInt("user")),
                            WorldUtils.getWorldName(results.getInt("wid")),
                            results.getInt("x"),
                            results.getInt("y"),
                            results.getInt("z"),
                            entityType,
                            action,
                            LookupFilter.readRolledBack(results, type),
                            dataId, playerType
                    ));
                    if (dataId > 0) {
                        if (action == LookupActions.ENTITY_SPAWN) {
                            spawnRowIds.add(dataId);
                        }
                        else if (action == LookupActions.ENTITY_KILL && entityType > 0) {
                            killRowIds.add(dataId);
                        }
                    }
                }
            }

            Map<Integer, EntitySpawnIdentity> spawnIdentities = spawnRowIds.isEmpty()
                    ? Collections.emptyMap()
                    : EntitySpawnStatement.loadIdentitiesByRowIds(connection, spawnRowIds);
            Map<Integer, EntitySpawnRecord> killRecords = killRowIds.isEmpty()
                    ? Collections.emptyMap()
                    : EntitySpawnStatement.loadRecordsByKillRowIds(connection, killRowIds);
            Set<Integer> unlinkedKillRowIds = new LinkedHashSet<>();
            for (Integer killRowId : killRowIds) {
                if (!killRecords.containsKey(killRowId)) {
                    unlinkedKillRowIds.add(killRowId);
                }
            }
            Map<Integer, List<Object>> killData = unlinkedKillRowIds.isEmpty()
                    ? Collections.emptyMap()
                    : EntityStatement.loadData(connection, unlinkedKillRowIds);

            for (EntityRow row : rows) {
                UUID entityId = resolveEntityId(row, spawnIdentities, killRecords, killData);
                result.add(new EntityResult(
                        row.time, row.username, row.worldName, row.x, row.y, row.z,
                        row.type, row.action, row.rolledBack, entityId,
                        row.playerType && row.action == LookupActions.ENTITY_KILL && row.dataId > 0
                                ? UserStatement.getName(connection, row.dataId) : null
                ));
            }
        });
    }

    public static LookupRaw.BoundSql buildEntityLookupSql(LookupOptions options, Integer userId, Integer worldId,
            TablePrefix prefix, DatabaseType type) {
        LookupOptions selected = options == null ? LookupOptions.builder().build() : options;
        LookupFilter filter = LookupFilter.fromTestOptions(selected, userId, worldId, Collections.emptyMap());
        return buildEntityLookupQuery(filter, selected, prefix, type);
    }

    static LookupRaw.BoundSql buildEntityLookupQuery(LookupFilter filter, LookupOptions selected,
            TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        int[] includeEntityIds = resolvedType.isPostgreSQL() && !selected.getIncludeEntities().isEmpty()
                ? resolveCachedEntityTypeIds(selected.getIncludeEntities())
                : null;
        int[] excludeEntityIds = resolvedType.isPostgreSQL() && !selected.getExcludeEntities().isEmpty()
                ? resolveCachedEntityTypeIds(selected.getExcludeEntities())
                : null;
        return buildEntityLookupQuery(filter, selected, includeEntityIds, excludeEntityIds, prefix, resolvedType);
    }

    static LookupRaw.BoundSql buildEntityLookupQuery(LookupFilter filter, LookupOptions selected,
            int[] includeEntityIds, int[] excludeEntityIds, TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        boolean isPg = resolvedType.isPostgreSQL();
        String userColumn = resolvedType.getUserColumn();
        boolean useRs = LookupRaw.useRollbackStateTable(resolvedType);
        int[] actions = selected.getEntityActions().isEmpty()
                ? new int[] { LookupActions.ENTITY_KILL, LookupActions.ENTITY_SPAWN }
                : selected.getEntityActions().stream().mapToInt(EntityAction::id).toArray();
        boolean includesSpawn = containsAction(actions, LookupActions.ENTITY_SPAWN);
        String armOrder = LookupFilter.descendingOrderForAlias("entity_rows", resolvedType);
        String outerOrder = InspectorLookup.descendingEventOrder(resolvedType).replace("rowid", "q.id").replace("time", "q.time");
        String selectCols = entitySelectColumns("entity_rows", userColumn, useRs);

        boolean driven = filter.isDrivenByRollbackState("block", resolvedType);
        boolean hasIncludeEntities = !selected.getIncludeEntities().isEmpty();
        boolean includePlayer = selected.getIncludeEntities().contains(EntityType.PLAYER);
        int[] lateralEntityIds = (isPg && hasIncludeEntities && !includePlayer) ? includeEntityIds : null;
        boolean rareAction = LookupFilter.isRareActionFilter("block", actions);
        boolean gridLateral = !driven && filter.isGridLateralEligible("block", resolvedType, hasIncludeEntities, rareAction);
        LookupFilter.KeyLateralSpec keyLateral = (!driven && !gridLateral)
                ? filter.resolveKeyLateral("block", resolvedType, false, false, lateralEntityIds, hasIncludeEntities)
                : null;

        if (!filter.hasWorldFilter() || !includesSpawn) {
            LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
            if (driven) {
                filter.appendRollbackStateDriverOpen(sb, entitySelectColumns("e", userColumn, useRs), "block", "e",
                        null, false, prefix, resolvedType);
                LookupFilter.appendActionWhere(sb, "e", actions, resolvedType);
                appendEntityTypeFilters(sb, "e", selected, includeEntityIds, excludeEntityIds, false, prefix, resolvedType);
                sb.append(" ORDER BY rs.event_time DESC, rs.event_rowid DESC");
                filter.appendLimit(sb);
            }
            else if (gridLateral) {
                filter.appendGridLateralOpen(sb, selectCols, filter.baseTable("block", "entity_rows", prefix), "entity_rows", resolvedType);
                filter.appendRollbackWhere(sb, "block", "entity_rows", false, prefix, resolvedType);
                LookupFilter.appendActionWhere(sb, "entity_rows", actions, resolvedType);
                appendEntityTypeFilters(sb, "entity_rows", selected, includeEntityIds, excludeEntityIds, false, prefix, resolvedType);
                filter.appendLateralClose(sb, "entity_rows", false);
            }
            else if (keyLateral != null) {
                filter.appendKeyLateralOpen(sb, keyLateral, selectCols, filter.baseTable("block", "entity_rows", prefix), "entity_rows", resolvedType);
                filter.appendRollbackWhere(sb, "block", "entity_rows", false, prefix, resolvedType);
                LookupFilter.appendActionWhere(sb, "entity_rows", actions, resolvedType);
                appendEntityTypeFilters(sb, "entity_rows", selected, includeEntityIds, excludeEntityIds, !keyLateral.isUserKey(), prefix, resolvedType);
                filter.appendLateralClose(sb, "entity_rows", false);
            }
            else {
                sb.append("SELECT ").append(selectCols).append(" FROM ")
                        .append(filter.baseTable("block", "entity_rows", prefix)).append(' ');
                filter.appendWhere(sb, "block", "entity_rows", resolvedType);
                filter.appendRollbackWhere(sb, "block", "entity_rows", false, prefix, resolvedType);
                LookupFilter.appendActionWhere(sb, "entity_rows", actions, resolvedType);
                appendEntityTypeFilters(sb, "entity_rows", selected, includeEntityIds, excludeEntityIds, false, prefix, resolvedType);
                sb.append(" ORDER BY ").append(armOrder);
                filter.appendLimit(sb);
            }
            return LookupFilter.wrapDeferredPgJoins(sb.build(), LookupRaw.ROLLBACK_TABLE_BLOCK, false, null, null, outerOrder, prefix, resolvedType);
        }

        // Spatial/world lookup with ENTITY_SPAWN enabled: 2 disjoint indexed UNION ALL arms
        // (Arm 1: original-location events; Arm 2: moved spawns via hp_entity_spawn isolated in MATERIALIZED CTE on PG)
        long armLimit = filter.armLimit();
        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append("SELECT * FROM ((");
        if (driven) {
            filter.appendRollbackStateDriverOpen(sb, entitySelectColumns("e", userColumn, useRs), "block", "e",
                    null, false, prefix, resolvedType);
            LookupFilter.appendActionWhere(sb, "e", actions, resolvedType);
            appendEntityTypeFilters(sb, "e", selected, includeEntityIds, excludeEntityIds, false, prefix, resolvedType);
            sb.append(" ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?)").addLong(armLimit);
        }
        else if (gridLateral) {
            filter.appendGridLateralOpen(sb, selectCols, filter.baseTable("block", "entity_rows", prefix), "entity_rows", resolvedType);
            filter.appendRollbackWhere(sb, "block", "entity_rows", false, prefix, resolvedType);
            LookupFilter.appendActionWhere(sb, "entity_rows", actions, resolvedType);
            appendEntityTypeFilters(sb, "entity_rows", selected, includeEntityIds, excludeEntityIds, false, prefix, resolvedType);
            filter.appendLateralClose(sb, "entity_rows", true);
            sb.append(')');
        }
        else if (keyLateral != null) {
            filter.appendKeyLateralOpen(sb, keyLateral, selectCols, filter.baseTable("block", "entity_rows", prefix), "entity_rows", resolvedType);
            filter.appendRollbackWhere(sb, "block", "entity_rows", false, prefix, resolvedType);
            LookupFilter.appendActionWhere(sb, "entity_rows", actions, resolvedType);
            appendEntityTypeFilters(sb, "entity_rows", selected, includeEntityIds, excludeEntityIds, !keyLateral.isUserKey(), prefix, resolvedType);
            filter.appendLateralClose(sb, "entity_rows", true);
            sb.append(')');
        }
        else {
            sb.append("SELECT ").append(selectCols).append(" FROM ")
                    .append(filter.baseTable("block", "entity_rows", prefix)).append(' ');
            filter.appendWhere(sb, "block", "entity_rows", resolvedType);
            filter.appendRollbackWhere(sb, "block", "entity_rows", false, prefix, resolvedType);
            LookupFilter.appendActionWhere(sb, "entity_rows", actions, resolvedType);
            appendEntityTypeFilters(sb, "entity_rows", selected, includeEntityIds, excludeEntityIds, false, prefix, resolvedType);
            sb.append(" ORDER BY ").append(armOrder).append(" LIMIT ?)").addLong(armLimit);
        }

        LookupRaw.BoundSql arm2Cte = null;
        if (isPg) {
            // Arm 2 on PostgreSQL/TimescaleDB: filter NOT (origin inside search box) on sp,
            // include (wid, grid_x, grid_z) for Hypercore segmentby pruning, and isolate inside
            // a MATERIALIZED CTE without ORDER BY / LIMIT so PG never hijacks hp_block_rare_action_idx.
            LookupRaw.SqlBuilder cte = new LookupRaw.SqlBuilder();
            cte.append("SELECT ").append(entitySelectColumns("b", userColumn, useRs))
                    .append(" FROM ").append(prefix.table("entity_spawn")).append(" sp INNER JOIN ")
                    .append(prefix.table("block")).append(" b")
                    .append(" ON b.rowid = sp.block_rowid AND b.data = sp.rowid AND b.action = ")
                    .append(String.valueOf(LookupActions.ENTITY_SPAWN))
                    .append(" AND b.wid = sp.wid AND b.grid_x = (floor(sp.origin_x)::int >> 7) AND b.grid_z = (floor(sp.origin_z)::int >> 7)");
            if (driven) {
                filter.appendRollbackStateJoinClause(cte, "block", "b", false, prefix, resolvedType);
            }
            cte.append(' ');
            filter.appendEntityCurrentSpawnWhere(cte, "b", "sp", resolvedType);
            if (driven) {
                filter.appendRollbackStateEventTimeBounds(cte);
            }
            else {
                filter.appendRollbackWhere(cte, "block", "b", false, prefix, resolvedType);
            }
            appendEntityTypeFilters(cte, "b", selected, includeEntityIds, excludeEntityIds, false, prefix, resolvedType);
            arm2Cte = cte.build();

            sb.append(" UNION ALL (SELECT * FROM hp_entity_arm2_hits ORDER BY time DESC, id DESC LIMIT ?)").addLong(armLimit);
        }
        else {
            sb.append(" UNION ALL (SELECT ").append(selectCols).append(" FROM ")
                    .append(prefix.table("entity_spawn")).append(" spawn_rows INNER JOIN ")
                    .append(filter.baseTable("block", "entity_rows", prefix))
                    .append(" ON entity_rows.rowid = spawn_rows.block_rowid AND entity_rows.data = spawn_rows.rowid AND entity_rows.action = ")
                    .append(String.valueOf(LookupActions.ENTITY_SPAWN)).append(' ');
            filter.appendEntityCurrentSpawnWhere(sb, "entity_rows", "spawn_rows", resolvedType);
            filter.appendRollbackWhere(sb, "block", "entity_rows", false, prefix, resolvedType);
            appendEntityTypeFilters(sb, "entity_rows", selected, includeEntityIds, excludeEntityIds, false, prefix, resolvedType);
            sb.append(" ORDER BY ").append(armOrder).append(" LIMIT ?)").addLong(armLimit);
        }

        sb.append(") AS entity_lookup ORDER BY ")
                .append(InspectorLookup.descendingEventOrder(resolvedType).replace("rowid", "id"));
        filter.appendLimit(sb);

        LookupRaw.BoundSql wrapped = LookupFilter.wrapDeferredPgJoins(sb.build(), LookupRaw.ROLLBACK_TABLE_BLOCK, false, null, null, outerOrder, prefix, resolvedType);
        return arm2Cte != null ? LookupFilter.prependMaterializedCte(wrapped, "hp_entity_arm2_hits", arm2Cte) : wrapped;
    }

    private static String entitySelectColumns(String alias, String userColumn, boolean useRs) {
        String q = (alias == null || alias.isEmpty()) ? "" : alias + ".";
        String rolledBackExpr = useRs ? "0 AS rolled_back" : q + "rolled_back AS rolled_back";
        return q + "rowid AS id," + q + "time AS time," + q + userColumn + " AS " + userColumn
                + "," + q + "wid AS wid," + q + "x AS x," + q + "y AS y," + q + "z AS z,"
                + q + "type AS type," + q + "action AS action," + rolledBackExpr + "," + q + "data AS data";
    }

    private static boolean containsAction(int[] actions, int target) {
        for (int action : actions) {
            if (action == target) {
                return true;
            }
        }
        return false;
    }

    private static void appendEntityTypeFilters(LookupRaw.SqlBuilder sb, String alias, LookupOptions selected,
            int[] includeEntityIds, int[] excludeEntityIds, boolean skipInclude, TablePrefix prefix, DatabaseType type) {
        appendVictimFilter(sb, alias, selected.getVictims(), false, prefix, type);
        appendVictimFilter(sb, alias, selected.getExcludeVictims(), true, prefix, type);
        if (type != null && type.isPostgreSQL()) {
            if (!skipInclude && !selected.getIncludeEntities().isEmpty()) {
                appendPostgresEntityTypePredicate(sb, alias, includeEntityIds, selected.getIncludeEntities().contains(EntityType.PLAYER), true, type);
            }
            if (!selected.getExcludeEntities().isEmpty()) {
                appendPostgresEntityTypePredicate(sb, alias, excludeEntityIds, selected.getExcludeEntities().contains(EntityType.PLAYER), false, type);
            }
            return;
        }
        if (!skipInclude && !selected.getIncludeEntities().isEmpty()) {
            List<String> bindings = new ArrayList<>();
            sb.append(" AND ").append(entityPredicate(alias, selected.getIncludeEntities(), bindings, prefix));
            for (String binding : bindings) {
                sb.addString(binding);
            }
        }
        if (!selected.getExcludeEntities().isEmpty()) {
            List<String> bindings = new ArrayList<>();
            sb.append(" AND NOT ").append(entityPredicate(alias, selected.getExcludeEntities(), bindings, prefix));
            for (String binding : bindings) {
                sb.addString(binding);
            }
        }
    }

    private static void appendVictimFilter(LookupRaw.SqlBuilder sb, String alias, List<String> names, boolean exclude,
            TablePrefix prefix, DatabaseType type) {
        if (names.isEmpty()) {
            return;
        }
        // Each name is resolved independently of the event scan, using the normal user-identity order.
        // An unknown name maps to 0; only positive victim IDs can match. Explicit NULL handling
        // keeps unrelated or unresolved events when this predicate is negated.
        sb.append(exclude ? " AND NOT (" : " AND (");
        sb.append("COALESCE(").append(alias).append(".action,-1) = ? AND COALESCE(").addInt(LookupActions.ENTITY_KILL)
                .append(alias).append(".type,-1) = 0 AND COALESCE(").append(alias).append(".data,0) > 0 AND ")
                .append(alias).append(".data IN (");
        String id = "COALESCE((" + UserStatement.preferredIdByNameSql(prefix, type) + "),0)";
        StringJoiner ids = new StringJoiner(",");
        for (String name : names) {
            ids.add(id);
            sb.addString(StringUtils.normalizeUsername(name));
        }
        sb.append(ids.toString()).append("))");
    }

    private static void appendPostgresEntityTypePredicate(LookupRaw.SqlBuilder sb, String alias, int[] entityIds,
            boolean includePlayer, boolean include, DatabaseType type) {
        String q = (alias == null || alias.isEmpty()) ? "" : alias + ".";
        boolean hasIds = entityIds != null && entityIds.length > 0;
        if (!hasIds && !includePlayer) {
            if (include) {
                sb.append(" AND 1 = 0");
            }
            return;
        }
        sb.append(include ? " AND (" : " AND NOT (");
        if (hasIds) {
            sb.appendIntList(q + "type", entityIds, false, type);
            if (includePlayer) {
                sb.append(" OR (").append(q).append("action = ? AND ").append(q).append("type = 0)").addInt(LookupActions.ENTITY_KILL);
            }
        }
        else {
            sb.append(q).append("action = ? AND ").append(q).append("type = 0").addInt(LookupActions.ENTITY_KILL);
        }
        sb.append(')');
    }

    static int[] resolveCachedEntityTypeIds(List<EntityType> entities) {
        Set<Integer> ids = new LinkedHashSet<>();
        for (EntityType entity : entities) {
            if (entity == null) {
                continue;
            }
            for (int id : EntityUtils.getEntityIds(entity)) {
                if (id >= 0) {
                    ids.add(Integer.valueOf(id));
                }
            }
        }
        int[] result = new int[ids.size()];
        int i = 0;
        for (Integer id : ids) {
            result[i++] = id.intValue();
        }
        return result;
    }

    private static int[] resolveEntityTypeIds(Connection connection, List<EntityType> entities, TablePrefix prefix) throws SQLException {
        Set<Integer> ids = new LinkedHashSet<>();
        boolean shared = !Config.getGlobal().DATABASE_LOCK;
        List<String> lookupNames = new ArrayList<>();
        for (EntityType entity : entities) {
            if (entity == null) {
                continue;
            }
            List<Integer> cached = EntityUtils.getEntityIds(entity);
            for (int id : cached) {
                if (id >= 0) {
                    ids.add(Integer.valueOf(id));
                }
            }
            if (cached.isEmpty() || shared) {
                String name = entity.name().toLowerCase(Locale.ROOT);
                lookupNames.add(name);
                lookupNames.add("minecraft:" + name);
            }
        }
        if (connection != null && !lookupNames.isEmpty()) {
            String sql = "SELECT id FROM " + prefix.table("entity_map") + " WHERE LOWER(entity) = ANY(?::text[])";
            try (PreparedStatement ps = QueryGuard.prepareRead(connection, sql)) {
                Array arr = connection.createArrayOf("text", lookupNames.toArray(String[]::new));
                try {
                    ps.setArray(1, arr);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            int id = rs.getInt("id");
                            if (!rs.wasNull() && id >= 0) {
                                ids.add(Integer.valueOf(id));
                            }
                        }
                    }
                }
                finally {
                    try {
                        arr.free();
                    }
                    catch (SQLException ignored) {
                        // Ignore driver cleanup errors.
                    }
                }
            }
        }
        int[] result = new int[ids.size()];
        int i = 0;
        for (Integer id : ids) {
            result[i++] = id.intValue();
        }
        return result;
    }

    private static UUID resolveEntityId(EntityRow row, Map<Integer, EntitySpawnIdentity> spawnIdentities,
                                        Map<Integer, EntitySpawnRecord> killRecords, Map<Integer, List<Object>> killData) {
        if (row.dataId <= 0) {
            return null;
        }
        if (row.action == LookupActions.ENTITY_SPAWN) {
            EntitySpawnIdentity identity = spawnIdentities.get(row.dataId);
            return identity == null ? null : identity.getUuid();
        }
        if (row.action == LookupActions.ENTITY_KILL && row.type > 0) {
            EntitySpawnRecord record = killRecords.get(row.dataId);
            if (record != null) {
                return record.getUuid();
            }
            return parseEntityUuid(killData.get(row.dataId));
        }
        return null;
    }

    private static UUID parseEntityUuid(List<Object> data) {
        if (data == null || data.size() <= 7 || !(data.get(7) instanceof String)) {
            return null;
        }
        try {
            return UUID.fromString((String) data.get(7));
        }
        catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static final class EntityRow {
        private final long time;
        private final String username;
        private final String worldName;
        private final int x;
        private final int y;
        private final int z;
        private final int type;
        private final int action;
        private final int rolledBack;
        private final int dataId;
        private final boolean playerType;

        private EntityRow(long time, String username, String worldName, int x, int y, int z, int type, int action, int rolledBack, int dataId, boolean playerType) {
            this.time = time;
            this.username = username;
            this.worldName = worldName;
            this.x = x;
            this.y = y;
            this.z = z;
            this.type = type;
            this.action = action;
            this.rolledBack = rolledBack;
            this.dataId = dataId;
            this.playerType = playerType;
        }
    }

    private static String entityPredicate(String alias, List<EntityType> entities, List<String> bindings, TablePrefix prefix) {
        String q = (alias == null || alias.isEmpty()) ? "" : alias + ".";
        StringJoiner placeholders = new StringJoiner(",");
        for (EntityType entity : entities) {
            String name = entity.name().toLowerCase(Locale.ROOT);
            placeholders.add("?");
            bindings.add(name);
            placeholders.add("?");
            bindings.add("minecraft:" + name);
        }
        String predicate = q + "type IN (SELECT id FROM " + prefix.table("entity_map") + " WHERE LOWER(entity) IN (" + placeholders + "))";
        if (entities.contains(EntityType.PLAYER)) {
            predicate += " OR (" + q + "action=" + LookupActions.ENTITY_KILL + " AND " + q + "type=0)";
        }
        return "(" + predicate + ")";
    }
}
