package net.coreprotect.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import net.coreprotect.api.result.InventoryResult;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.item.InventorySources;
import net.coreprotect.utility.DatabaseUtils;
import net.coreprotect.utility.WorldUtils;

/**
 * Provides API methods for normalized player inventory transaction lookups. Tracked entity-container rows match their original or persisted
 * current/final location and expose the persisted current/final location as container-source results.
 */
public class InventoryAPI {

    private InventoryAPI() {
        throw new IllegalStateException("API class");
    }

    public static List<InventoryResult> performLookup(LookupOptions options) {
        return LookupFilter.execute(options, (connection, filter, selected, result) -> {
            DatabaseType type = LookupFilter.activeType();
            TablePrefix prefix = TablePrefix.current();
            LookupRaw.BoundSql bound = buildInventoryLookupQuery(filter, selected, prefix, type);

            try (PreparedStatement statement = LookupFilter.prepareAndBind(connection, bound);
                    ResultSet results = statement.executeQuery()) {
                QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                while (results.next() && budget.tryConsumeRow(256)) {
                    result.add(parseInventoryResult(connection, results, type));
                }
            }
        });
    }

    public static LookupRaw.BoundSql buildInventoryLookupSql(LookupOptions options, Integer userId, Integer worldId,
            TablePrefix prefix, DatabaseType type) {
        LookupOptions selected = options == null ? LookupOptions.builder().build() : options;
        LookupFilter filter = LookupFilter.fromTestOptions(selected, userId, worldId, java.util.Collections.emptyMap());
        return buildInventoryLookupQuery(filter, selected, prefix, type);
    }

    static LookupRaw.BoundSql buildInventoryLookupQuery(LookupFilter filter, LookupOptions selected,
            TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        boolean isPg = resolvedType.isPostgreSQL();
        boolean useRs = LookupRaw.useRollbackStateTable(resolvedType);
        String userColumn = resolvedType.getUserColumn();
        long armLimit = filter.armLimit();
        // Each source must choose the same top rows as the final (time, source, id) merge.
        String plainOrder = "time DESC, rowid DESC";
        String entityOrder = "entity_rows.time DESC, entity_rows.rowid DESC";

        List<InventoryAction> actions = selected.getInventoryActions();
        boolean allSources = actions.isEmpty();
        boolean includeBlock = allSources;
        Set<Integer> containerActions = new LinkedHashSet<>();
        Set<Integer> itemActions = new LinkedHashSet<>();
        if (!allSources) {
            for (InventoryAction action : actions) {
                if (action.sourceId() == InventorySources.BLOCK) {
                    includeBlock = true;
                }
                else if (action.sourceId() == InventorySources.CONTAINER) {
                    containerActions.add(Integer.valueOf(action.id()));
                }
                else if (action.sourceId() == InventorySources.ITEM) {
                    itemActions.add(Integer.valueOf(action.id()));
                }
            }
        }
        boolean includeContainer = allSources || !containerActions.isEmpty();
        boolean includeItem = allSources || !itemActions.isEmpty();
        int[] containerActionArr = toIntArray(containerActions);
        int[] itemActionArr = toIntArray(itemActions);

        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append("SELECT * FROM (");
        boolean hasArm = false;

        if (includeBlock) {
            sb.append("(SELECT ").append(String.valueOf(InventorySources.BLOCK))
                    .append(" AS source,rowid AS id,time,").append(userColumn).append(",wid,x,y,z,type,data,1 AS amount,");
            if (isPg) {
                sb.append("meta_id,meta AS raw_metadata,action,")
                        .append(useRs ? "0 AS rolled_back," : "rolled_back,")
                        .append(String.valueOf(LookupRaw.ROLLBACK_TABLE_BLOCK)).append(" AS rs_table_id");
            }
            else {
                sb.append("meta AS metadata,action,rolled_back");
            }
            sb.append(" FROM ").append(filter.baseTable("block", "", prefix)).append(' ');
            filter.appendWhere(sb, "block", "", resolvedType);
            filter.appendRollbackWhere(sb, "block", "", true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "", true);
            sb.append(" AND action = ").append(String.valueOf(LookupActions.BLOCK_PLACE));
            sb.append(" ORDER BY ").append(plainOrder).append(" LIMIT ?)").addLong(armLimit);
            hasArm = true;
        }

        if (includeContainer) {
            if (hasArm) {
                sb.append(" UNION ALL ");
            }
            sb.append("(SELECT ").append(String.valueOf(InventorySources.CONTAINER))
                    .append(" AS source,rowid AS id,time,").append(userColumn).append(",wid,x,y,z,type,data,amount,");
            if (isPg) {
                sb.append("meta_id,metadata AS raw_metadata,action,")
                        .append(useRs ? "0 AS rolled_back," : "rolled_back,")
                        .append(String.valueOf(LookupRaw.ROLLBACK_TABLE_CONTAINER)).append(" AS rs_table_id");
            }
            else {
                sb.append("metadata,action,rolled_back");
            }
            sb.append(" FROM ").append(filter.baseTable("container", "", prefix)).append(' ');
            filter.appendWhere(sb, "container", "", resolvedType);
            filter.appendRollbackWhere(sb, "container", "", true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "");
            if (containerActionArr.length > 0) {
                LookupFilter.appendActionWhere(sb, "", containerActionArr, resolvedType);
            }
            sb.append(" ORDER BY ").append(plainOrder).append(" LIMIT ?)").addLong(armLimit);
            hasArm = true;

            // Entity container Arm A: original location (grid-pruned, no cross-table OR)
            sb.append(" UNION ALL (SELECT ").append(String.valueOf(InventorySources.ENTITY_CONTAINER))
                    .append(" AS source,entity_rows.rowid AS id,entity_rows.time,entity_rows.").append(userColumn)
                    .append(",spawn_rows.current_wid AS wid,spawn_rows.x,spawn_rows.y,spawn_rows.z,entity_rows.type,entity_rows.data,entity_rows.amount,");
            if (isPg) {
                sb.append("entity_rows.meta_id,entity_rows.metadata AS raw_metadata,entity_rows.action,")
                        .append(useRs ? "0 AS rolled_back," : "entity_rows.rolled_back,")
                        .append(String.valueOf(LookupRaw.ROLLBACK_TABLE_ENTITY_CONTAINER)).append(" AS rs_table_id");
            }
            else {
                sb.append("entity_rows.metadata,entity_rows.action,entity_rows.rolled_back");
            }
            sb.append(" FROM ").append(filter.baseTable("entity_container", "entity_rows", prefix))
                    .append(" INNER JOIN ").append(prefix.table("entity_spawn"))
                    .append(" spawn_rows ON spawn_rows.rowid = entity_rows.entity_spawn_rowid ");
            filter.appendEntityContainerOriginalWhere(sb, "entity_rows", resolvedType);
            filter.appendRollbackWhere(sb, "entity_container", "entity_rows", true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "entity_rows");
            if (containerActionArr.length > 0) {
                LookupFilter.appendActionWhere(sb, "entity_rows", containerActionArr, resolvedType);
            }
            sb.append(" ORDER BY ").append(entityOrder).append(" LIMIT ?)").addLong(armLimit);

            // Entity container Arm B (when world/location filter is present): moved entities at current location
            if (filter.hasWorldFilter()) {
                sb.append(" UNION ALL (SELECT ").append(String.valueOf(InventorySources.ENTITY_CONTAINER))
                        .append(" AS source,entity_rows.rowid AS id,entity_rows.time,entity_rows.").append(userColumn)
                        .append(",spawn_rows.current_wid AS wid,spawn_rows.x,spawn_rows.y,spawn_rows.z,entity_rows.type,entity_rows.data,entity_rows.amount,");
                if (isPg) {
                    sb.append("entity_rows.meta_id,entity_rows.metadata AS raw_metadata,entity_rows.action,")
                            .append(useRs ? "0 AS rolled_back," : "entity_rows.rolled_back,")
                            .append(String.valueOf(LookupRaw.ROLLBACK_TABLE_ENTITY_CONTAINER)).append(" AS rs_table_id");
                }
                else {
                    sb.append("entity_rows.metadata,entity_rows.action,entity_rows.rolled_back");
                }
                sb.append(" FROM ").append(prefix.table("entity_spawn")).append(" spawn_rows INNER JOIN ")
                        .append(filter.baseTable("entity_container", "entity_rows", prefix))
                        .append(" ON entity_rows.entity_spawn_rowid = spawn_rows.rowid ");
                filter.appendEntityContainerCurrentWhere(sb, "entity_rows", "spawn_rows", resolvedType);
                filter.appendRollbackWhere(sb, "entity_container", "entity_rows", true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "entity_rows");
                if (containerActionArr.length > 0) {
                    LookupFilter.appendActionWhere(sb, "entity_rows", containerActionArr, resolvedType);
                }
                sb.append(" ORDER BY ").append(entityOrder).append(" LIMIT ?)").addLong(armLimit);
            }
        }

        if (includeItem) {
            if (hasArm) {
                sb.append(" UNION ALL ");
            }
            sb.append("(SELECT ").append(String.valueOf(InventorySources.ITEM))
                    .append(" AS source,rowid AS id,time,").append(userColumn).append(",wid,x,y,z,type,0 AS data,amount,");
            if (isPg) {
                sb.append("meta_id,data AS raw_metadata,action,")
                        .append(useRs ? "0 AS rolled_back," : "rolled_back,")
                        .append(String.valueOf(LookupRaw.ROLLBACK_TABLE_ITEM)).append(" AS rs_table_id");
            }
            else {
                sb.append("data AS metadata,action,rolled_back");
            }
            sb.append(" FROM ").append(filter.baseTable("item", "", prefix)).append(' ');
            filter.appendWhere(sb, "item", "", resolvedType);
            filter.appendRollbackWhere(sb, "item", "", true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "");
            if (itemActionArr.length > 0) {
                LookupFilter.appendActionWhere(sb, "", itemActionArr, resolvedType);
            }
            sb.append(" ORDER BY ").append(plainOrder).append(" LIMIT ?)").addLong(armLimit);
        }

        sb.append(") AS inventory_lookup ORDER BY time DESC, source DESC, id DESC");
        filter.appendLimit(sb);

        return LookupFilter.wrapDeferredPgJoins(sb.build(), LookupFilter.MULTI_TABLE_RS_ID, true,
                "metadata", "raw_metadata", "q.time DESC, q.source DESC, q.id DESC", prefix, resolvedType);
    }

    private static int[] toIntArray(Set<Integer> values) {
        if (values.isEmpty()) {
            return new int[0];
        }
        int[] result = new int[values.size()];
        int idx = 0;
        for (Integer value : values) {
            result[idx++] = value.intValue();
        }
        return result;
    }

    private static InventoryResult parseInventoryResult(Connection connection, ResultSet results, DatabaseType type) throws Exception {
        int userId = results.getInt("user");
        String username = UserStatement.getName(connection, userId);

        int source = results.getInt("source");
        if (source == InventorySources.ENTITY_CONTAINER) {
            source = InventorySources.CONTAINER;
        }

        return new InventoryResult(
                results.getLong("time"), username, WorldUtils.getWorldName(results.getInt("wid")),
                (int) Math.floor(results.getDouble("x")), (int) Math.floor(results.getDouble("y")), (int) Math.floor(results.getDouble("z")),
                results.getInt("type"), results.getInt("data"), results.getInt("amount"), DatabaseUtils.getBytes(results, "metadata"),
                results.getInt("action"), LookupFilter.readRolledBack(results, type), source
        );
    }
}
