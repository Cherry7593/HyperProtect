package net.coreprotect.api;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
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
            LookupRaw.BoundSql bound = buildEntityLookupQuery(filter, selected, prefix, type);

            List<EntityRow> rows = new ArrayList<>();
            Set<Integer> spawnRowIds = new LinkedHashSet<>();
            Set<Integer> killRowIds = new LinkedHashSet<>();
            try (PreparedStatement statement = LookupFilter.prepareAndBind(connection, bound);
                    ResultSet results = statement.executeQuery()) {
                QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                while (results.next() && budget.tryConsumeRow(256)) {
                    int entityType = results.getInt("type");
                    int action = results.getInt("action");
                    int dataId = results.getInt("data");
                    if (results.wasNull()) {
                        dataId = 0;
                    }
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
                            dataId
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
                        row.type, row.action, row.rolledBack, entityId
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
        String userColumn = resolvedType.getUserColumn();
        String rolledBackExpr = LookupRaw.useRollbackStateTable(resolvedType) ? "0 AS rolled_back" : "entity_rows.rolled_back AS rolled_back";
        int[] actions = selected.getEntityActions().isEmpty()
                ? new int[] { LookupActions.ENTITY_KILL, LookupActions.ENTITY_SPAWN }
                : selected.getEntityActions().stream().mapToInt(EntityAction::id).toArray();
        boolean includesSpawn = containsAction(actions, LookupActions.ENTITY_SPAWN);
        String armOrder = LookupFilter.descendingOrderForAlias("entity_rows", resolvedType);
        String outerOrder = InspectorLookup.descendingEventOrder(resolvedType).replace("rowid", "q.id").replace("time", "q.time");
        String selectCols = "entity_rows.rowid AS id,entity_rows.time AS time,entity_rows." + userColumn + " AS " + userColumn
                + ",entity_rows.wid AS wid,entity_rows.x AS x,entity_rows.y AS y,entity_rows.z AS z,"
                + "entity_rows.type AS type,entity_rows.action AS action," + rolledBackExpr + ",entity_rows.data AS data";

        if (!filter.hasWorldFilter() || !includesSpawn) {
            LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
            sb.append("SELECT ").append(selectCols).append(" FROM ")
                    .append(filter.baseTable("block", "entity_rows", prefix)).append(' ');
            filter.appendWhere(sb, "block", "entity_rows", resolvedType);
            filter.appendRollbackWhere(sb, "block", "entity_rows", false, prefix, resolvedType);
            LookupFilter.appendActionWhere(sb, "entity_rows", actions, resolvedType);
            appendEntityTypeFilters(sb, selected, prefix);
            sb.append(" ORDER BY ").append(armOrder);
            filter.appendLimit(sb);
            return LookupFilter.wrapDeferredPgJoins(sb.build(), LookupRaw.ROLLBACK_TABLE_BLOCK, false, null, null, outerOrder, prefix, resolvedType);
        }

        // Spatial/world lookup with ENTITY_SPAWN enabled: 2 disjoint indexed UNION ALL arms
        // (Arm 1: original-location events with time + grid_x/grid_z; Arm 2: moved spawns via hp_entity_spawn)
        long armLimit = filter.armLimit();
        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append("SELECT * FROM ((");
        sb.append("SELECT ").append(selectCols).append(" FROM ")
                .append(filter.baseTable("block", "entity_rows", prefix)).append(' ');
        filter.appendWhere(sb, "block", "entity_rows", resolvedType);
        filter.appendRollbackWhere(sb, "block", "entity_rows", false, prefix, resolvedType);
        LookupFilter.appendActionWhere(sb, "entity_rows", actions, resolvedType);
        appendEntityTypeFilters(sb, selected, prefix);
        sb.append(" ORDER BY ").append(armOrder).append(" LIMIT ?)").addLong(armLimit);

        sb.append(" UNION ALL (SELECT ").append(selectCols).append(" FROM ")
                .append(prefix.table("entity_spawn")).append(" spawn_rows INNER JOIN ")
                .append(filter.baseTable("block", "entity_rows", prefix))
                .append(" ON entity_rows.rowid = spawn_rows.block_rowid AND entity_rows.data = spawn_rows.rowid AND entity_rows.action = ")
                .append(String.valueOf(LookupActions.ENTITY_SPAWN)).append(' ');
        filter.appendEntityCurrentSpawnWhere(sb, "entity_rows", "spawn_rows", resolvedType);
        filter.appendRollbackWhere(sb, "block", "entity_rows", false, prefix, resolvedType);
        appendEntityTypeFilters(sb, selected, prefix);
        sb.append(" ORDER BY ").append(armOrder).append(" LIMIT ?)").addLong(armLimit);

        sb.append(") AS entity_lookup ORDER BY ")
                .append(InspectorLookup.descendingEventOrder(resolvedType).replace("rowid", "id"));
        filter.appendLimit(sb);

        return LookupFilter.wrapDeferredPgJoins(sb.build(), LookupRaw.ROLLBACK_TABLE_BLOCK, false, null, null, outerOrder, prefix, resolvedType);
    }

    private static boolean containsAction(int[] actions, int target) {
        for (int action : actions) {
            if (action == target) {
                return true;
            }
        }
        return false;
    }

    private static void appendEntityTypeFilters(LookupRaw.SqlBuilder sb, LookupOptions selected, TablePrefix prefix) {
        if (!selected.getIncludeEntities().isEmpty()) {
            List<String> bindings = new ArrayList<>();
            sb.append(" AND ").append(entityPredicate(selected.getIncludeEntities(), bindings, prefix));
            for (String binding : bindings) {
                sb.addString(binding);
            }
        }
        if (!selected.getExcludeEntities().isEmpty()) {
            List<String> bindings = new ArrayList<>();
            sb.append(" AND NOT ").append(entityPredicate(selected.getExcludeEntities(), bindings, prefix));
            for (String binding : bindings) {
                sb.addString(binding);
            }
        }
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

        private EntityRow(long time, String username, String worldName, int x, int y, int z, int type, int action, int rolledBack, int dataId) {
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
        }
    }

    private static String entityPredicate(List<EntityType> entities, List<String> bindings, TablePrefix prefix) {
        StringJoiner placeholders = new StringJoiner(",");
        for (EntityType entity : entities) {
            String name = entity.name().toLowerCase(Locale.ROOT);
            placeholders.add("?");
            bindings.add(name);
            placeholders.add("?");
            bindings.add("minecraft:" + name);
        }
        String predicate = "entity_rows.type IN (SELECT id FROM " + prefix.table("entity_map") + " WHERE LOWER(entity) IN (" + placeholders + "))";
        if (entities.contains(EntityType.PLAYER)) {
            predicate += " OR (entity_rows.action=" + LookupActions.ENTITY_KILL + " AND entity_rows.type=0)";
        }
        return "(" + predicate + ")";
    }
}
