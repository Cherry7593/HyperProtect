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
            short[] rollbackTableIds = resolveRollbackTableIds(selected);
            LookupFilter activeFilter = filter.tightenForRollback(connection, rollbackTableIds, true, prefix, type);
            if (activeFilter == null) {
                return;
            }
            LookupRaw.BoundSql bound = buildInventoryLookupQuery(activeFilter, selected, prefix, type);

            try (PreparedStatement statement = LookupFilter.prepareAndBind(connection, bound);
                    ResultSet results = statement.executeQuery()) {
                QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                while (results.next() && budget.tryConsumeRow(256)) {
                    result.add(parseInventoryResult(connection, results, type));
                }
            }
        });
    }

    private static short[] resolveRollbackTableIds(LookupOptions selected) {
        List<InventoryAction> actions = selected.getInventoryActions();
        if (actions.isEmpty()) {
            return new short[] {
                    LookupRaw.ROLLBACK_TABLE_BLOCK,
                    LookupRaw.ROLLBACK_TABLE_CONTAINER,
                    LookupRaw.ROLLBACK_TABLE_ENTITY_CONTAINER,
                    LookupRaw.ROLLBACK_TABLE_ITEM
            };
        }
        boolean includeBlock = false;
        boolean includeContainer = false;
        boolean includeItem = false;
        for (InventoryAction action : actions) {
            if (action.sourceId() == InventorySources.BLOCK) {
                includeBlock = true;
            }
            else if (action.sourceId() == InventorySources.CONTAINER) {
                includeContainer = true;
            }
            else if (action.sourceId() == InventorySources.ITEM) {
                includeItem = true;
            }
        }
        List<Short> ids = new ArrayList<>(4);
        if (includeBlock) {
            ids.add(Short.valueOf(LookupRaw.ROLLBACK_TABLE_BLOCK));
        }
        if (includeContainer) {
            ids.add(Short.valueOf(LookupRaw.ROLLBACK_TABLE_CONTAINER));
            ids.add(Short.valueOf(LookupRaw.ROLLBACK_TABLE_ENTITY_CONTAINER));
        }
        if (includeItem) {
            ids.add(Short.valueOf(LookupRaw.ROLLBACK_TABLE_ITEM));
        }
        short[] result = new short[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            result[i] = ids.get(i).shortValue();
        }
        return result;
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
        LookupRaw.BoundSql ecArmBCte = null;

        if (includeBlock) {
            String blockCols = inventoryPlainSelectCols(InventorySources.BLOCK, "", userColumn, isPg, useRs,
                    "1 AS amount", "meta", LookupRaw.ROLLBACK_TABLE_BLOCK);
            boolean blockDriven = filter.isDrivenByRollbackState("block", resolvedType);
            boolean blockGridLateral = !blockDriven && filter.isGridLateralEligible("block", resolvedType, false, false);
            LookupFilter.KeyLateralSpec blockKeyLateral = (!blockDriven && !blockGridLateral)
                    ? filter.resolveKeyLateral("block", resolvedType, false, true, null, false)
                    : null;

            sb.append('(');
            if (blockDriven) {
                String drivenCols = inventoryPlainSelectCols(InventorySources.BLOCK, "e", userColumn, isPg, useRs,
                        "1 AS amount", "meta", LookupRaw.ROLLBACK_TABLE_BLOCK);
                filter.appendRollbackStateDriverOpen(sb, drivenCols, "block", "e", null, true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "e", true, resolvedType, false);
                sb.append(" AND e.action = ").append(String.valueOf(LookupActions.BLOCK_PLACE));
                sb.append(" ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?)").addLong(armLimit);
            }
            else if (blockGridLateral) {
                filter.appendGridLateralOpen(sb, blockCols, filter.baseTable("block", "", prefix), "", resolvedType);
                filter.appendRollbackWhere(sb, "block", "", true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "", true, resolvedType, false);
                sb.append(" AND action = ").append(String.valueOf(LookupActions.BLOCK_PLACE));
                filter.appendLateralClose(sb, "", true);
                sb.append(')');
            }
            else if (blockKeyLateral != null) {
                filter.appendKeyLateralOpen(sb, blockKeyLateral, blockCols, filter.baseTable("block", "", prefix), "", resolvedType);
                filter.appendRollbackWhere(sb, "block", "", true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "", true, resolvedType, !blockKeyLateral.isUserKey());
                sb.append(" AND action = ").append(String.valueOf(LookupActions.BLOCK_PLACE));
                filter.appendLateralClose(sb, "", true);
                sb.append(')');
            }
            else {
                sb.append("SELECT ").append(blockCols).append(" FROM ").append(filter.baseTable("block", "", prefix)).append(' ');
                filter.appendWhere(sb, "block", "", resolvedType);
                filter.appendRollbackWhere(sb, "block", "", true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "", true, resolvedType, false);
                sb.append(" AND action = ").append(String.valueOf(LookupActions.BLOCK_PLACE));
                sb.append(" ORDER BY ").append(plainOrder).append(" LIMIT ?)").addLong(armLimit);
            }
            hasArm = true;
        }

        if (includeContainer) {
            if (hasArm) {
                sb.append(" UNION ALL ");
            }
            String containerCols = inventoryPlainSelectCols(InventorySources.CONTAINER, "", userColumn, isPg, useRs,
                    "amount", "metadata", LookupRaw.ROLLBACK_TABLE_CONTAINER);
            boolean containerDriven = filter.isDrivenByRollbackState("container", resolvedType);
            boolean containerGridLateral = !containerDriven && filter.isGridLateralEligible("container", resolvedType, false, false);
            LookupFilter.KeyLateralSpec containerKeyLateral = (!containerDriven && !containerGridLateral)
                    ? filter.resolveKeyLateral("container", resolvedType, false, false, null, false)
                    : null;

            sb.append('(');
            if (containerDriven) {
                String drivenCols = inventoryPlainSelectCols(InventorySources.CONTAINER, "e", userColumn, isPg, useRs,
                        "e.amount", "metadata", LookupRaw.ROLLBACK_TABLE_CONTAINER);
                filter.appendRollbackStateDriverOpen(sb, drivenCols, "container", "e", null, true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "e", false, resolvedType, false);
                if (containerActionArr.length > 0) {
                    LookupFilter.appendActionWhere(sb, "e", containerActionArr, resolvedType);
                }
                sb.append(" ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?)").addLong(armLimit);
            }
            else if (containerGridLateral) {
                filter.appendGridLateralOpen(sb, containerCols, filter.baseTable("container", "", prefix), "", resolvedType);
                filter.appendRollbackWhere(sb, "container", "", true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "", false, resolvedType, false);
                if (containerActionArr.length > 0) {
                    LookupFilter.appendActionWhere(sb, "", containerActionArr, resolvedType);
                }
                filter.appendLateralClose(sb, "", true);
                sb.append(')');
            }
            else if (containerKeyLateral != null) {
                filter.appendKeyLateralOpen(sb, containerKeyLateral, containerCols, filter.baseTable("container", "", prefix), "", resolvedType);
                filter.appendRollbackWhere(sb, "container", "", true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "", false, resolvedType, !containerKeyLateral.isUserKey());
                if (containerActionArr.length > 0) {
                    LookupFilter.appendActionWhere(sb, "", containerActionArr, resolvedType);
                }
                filter.appendLateralClose(sb, "", true);
                sb.append(')');
            }
            else {
                sb.append("SELECT ").append(containerCols).append(" FROM ").append(filter.baseTable("container", "", prefix)).append(' ');
                filter.appendWhere(sb, "container", "", resolvedType);
                filter.appendRollbackWhere(sb, "container", "", true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "", false, resolvedType, false);
                if (containerActionArr.length > 0) {
                    LookupFilter.appendActionWhere(sb, "", containerActionArr, resolvedType);
                }
                sb.append(" ORDER BY ").append(plainOrder).append(" LIMIT ?)").addLong(armLimit);
            }
            hasArm = true;

            // Entity container Arm A: original location (grid-pruned, no cross-table OR)
            String entityCols = inventoryEntityContainerSelectCols(userColumn, isPg, useRs);
            String entitySpawnJoin = "INNER JOIN " + prefix.table("entity_spawn") + " spawn_rows ON spawn_rows.rowid = entity_rows.entity_spawn_rowid";
            boolean ecDriven = filter.isDrivenByRollbackState("entity_container", resolvedType);
            boolean ecGridLateral = !ecDriven && filter.isGridLateralEligible("entity_container", resolvedType, false, false);
            LookupFilter.KeyLateralSpec ecKeyLateral = (!ecDriven && !ecGridLateral)
                    ? filter.resolveKeyLateral("entity_container", resolvedType, false, false, null, false)
                    : null;

            sb.append(" UNION ALL (");
            if (ecDriven) {
                filter.appendRollbackStateDriverOpen(sb, entityCols, "entity_container", "entity_rows", entitySpawnJoin, true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, false);
                if (containerActionArr.length > 0) {
                    LookupFilter.appendActionWhere(sb, "entity_rows", containerActionArr, resolvedType);
                }
                sb.append(" ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?)").addLong(armLimit);
            }
            else if (ecGridLateral) {
                filter.appendGridLateralOpen(sb, entityCols,
                        filter.baseTable("entity_container", "entity_rows", prefix) + " " + entitySpawnJoin,
                        "entity_rows", resolvedType);
                filter.appendRollbackWhere(sb, "entity_container", "entity_rows", true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, false);
                if (containerActionArr.length > 0) {
                    LookupFilter.appendActionWhere(sb, "entity_rows", containerActionArr, resolvedType);
                }
                filter.appendLateralClose(sb, "entity_rows", true);
                sb.append(')');
            }
            else if (ecKeyLateral != null) {
                filter.appendKeyLateralOpen(sb, ecKeyLateral, entityCols,
                        filter.baseTable("entity_container", "entity_rows", prefix) + " " + entitySpawnJoin,
                        "entity_rows", resolvedType);
                filter.appendRollbackWhere(sb, "entity_container", "entity_rows", true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, !ecKeyLateral.isUserKey());
                if (containerActionArr.length > 0) {
                    LookupFilter.appendActionWhere(sb, "entity_rows", containerActionArr, resolvedType);
                }
                filter.appendLateralClose(sb, "entity_rows", true);
                sb.append(')');
            }
            else {
                sb.append("SELECT ").append(entityCols).append(" FROM ")
                        .append(filter.baseTable("entity_container", "entity_rows", prefix))
                        .append(' ').append(entitySpawnJoin).append(' ');
                filter.appendEntityContainerOriginalWhere(sb, "entity_rows", resolvedType);
                filter.appendRollbackWhere(sb, "entity_container", "entity_rows", true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, false);
                if (containerActionArr.length > 0) {
                    LookupFilter.appendActionWhere(sb, "entity_rows", containerActionArr, resolvedType);
                }
                sb.append(" ORDER BY ").append(entityOrder).append(" LIMIT ?)").addLong(armLimit);
            }

            // Entity container Arm B (when world/location filter is present): moved entities at current location.
            // On PostgreSQL, isolate inside a MATERIALIZED CTE (no ORDER BY / LIMIT inside CTE) to prevent LIMIT-biased Nested Loops.
            if (filter.hasWorldFilter()) {
                if (isPg) {
                    LookupRaw.SqlBuilder cte = new LookupRaw.SqlBuilder();
                    cte.append("SELECT ").append(entityCols).append(" FROM ")
                            .append(prefix.table("entity_spawn")).append(" spawn_rows INNER JOIN ")
                            .append(filter.baseTable("entity_container", "entity_rows", prefix))
                            .append(" ON entity_rows.entity_spawn_rowid = spawn_rows.rowid");
                    if (ecDriven) {
                        filter.appendRollbackStateJoinClause(cte, "entity_container", "entity_rows", true, prefix, resolvedType);
                    }
                    cte.append(' ');
                    filter.appendEntityContainerCurrentWhere(cte, "entity_rows", "spawn_rows", resolvedType);
                    if (ecDriven) {
                        filter.appendRollbackStateEventTimeBounds(cte);
                    }
                    else {
                        filter.appendRollbackWhere(cte, "entity_container", "entity_rows", true, prefix, resolvedType);
                    }
                    filter.appendMaterialWhere(cte, "entity_rows", false, resolvedType, false);
                    if (containerActionArr.length > 0) {
                        LookupFilter.appendActionWhere(cte, "entity_rows", containerActionArr, resolvedType);
                    }
                    ecArmBCte = cte.build();

                    sb.append(" UNION ALL (SELECT * FROM hp_inv_ec_arm2_hits ORDER BY time DESC, id DESC LIMIT ?)").addLong(armLimit);
                }
                else {
                    sb.append(" UNION ALL (SELECT ").append(entityCols).append(" FROM ")
                            .append(prefix.table("entity_spawn")).append(" spawn_rows INNER JOIN ")
                            .append(filter.baseTable("entity_container", "entity_rows", prefix))
                            .append(" ON entity_rows.entity_spawn_rowid = spawn_rows.rowid ");
                    filter.appendEntityContainerCurrentWhere(sb, "entity_rows", "spawn_rows", resolvedType);
                    filter.appendRollbackWhere(sb, "entity_container", "entity_rows", true, prefix, resolvedType);
                    filter.appendMaterialWhere(sb, "entity_rows", false, resolvedType, false);
                    if (containerActionArr.length > 0) {
                        LookupFilter.appendActionWhere(sb, "entity_rows", containerActionArr, resolvedType);
                    }
                    sb.append(" ORDER BY ").append(entityOrder).append(" LIMIT ?)").addLong(armLimit);
                }
            }
        }

        if (includeItem) {
            if (hasArm) {
                sb.append(" UNION ALL ");
            }
            String itemCols = inventoryItemSelectCols("", userColumn, isPg, useRs);
            boolean itemDriven = filter.isDrivenByRollbackState("item", resolvedType);
            boolean itemGridLateral = !itemDriven && filter.isGridLateralEligible("item", resolvedType, false, false);
            LookupFilter.KeyLateralSpec itemKeyLateral = (!itemDriven && !itemGridLateral)
                    ? filter.resolveKeyLateral("item", resolvedType, false, false, null, false)
                    : null;

            sb.append('(');
            if (itemDriven) {
                String drivenCols = inventoryItemSelectCols("e", userColumn, isPg, useRs);
                filter.appendRollbackStateDriverOpen(sb, drivenCols, "item", "e", null, true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "e", false, resolvedType, false);
                if (itemActionArr.length > 0) {
                    LookupFilter.appendActionWhere(sb, "e", itemActionArr, resolvedType);
                }
                sb.append(" ORDER BY rs.event_time DESC, rs.event_rowid DESC LIMIT ?)").addLong(armLimit);
            }
            else if (itemGridLateral) {
                filter.appendGridLateralOpen(sb, itemCols, filter.baseTable("item", "", prefix), "", resolvedType);
                filter.appendRollbackWhere(sb, "item", "", true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "", false, resolvedType, false);
                if (itemActionArr.length > 0) {
                    LookupFilter.appendActionWhere(sb, "", itemActionArr, resolvedType);
                }
                filter.appendLateralClose(sb, "", true);
                sb.append(')');
            }
            else if (itemKeyLateral != null) {
                filter.appendKeyLateralOpen(sb, itemKeyLateral, itemCols, filter.baseTable("item", "", prefix), "", resolvedType);
                filter.appendRollbackWhere(sb, "item", "", true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "", false, resolvedType, !itemKeyLateral.isUserKey());
                if (itemActionArr.length > 0) {
                    LookupFilter.appendActionWhere(sb, "", itemActionArr, resolvedType);
                }
                filter.appendLateralClose(sb, "", true);
                sb.append(')');
            }
            else {
                sb.append("SELECT ").append(itemCols).append(" FROM ").append(filter.baseTable("item", "", prefix)).append(' ');
                filter.appendWhere(sb, "item", "", resolvedType);
                filter.appendRollbackWhere(sb, "item", "", true, prefix, resolvedType);
                filter.appendMaterialWhere(sb, "", false, resolvedType, false);
                if (itemActionArr.length > 0) {
                    LookupFilter.appendActionWhere(sb, "", itemActionArr, resolvedType);
                }
                sb.append(" ORDER BY ").append(plainOrder).append(" LIMIT ?)").addLong(armLimit);
            }
        }

        sb.append(") AS inventory_lookup ORDER BY time DESC, source DESC, id DESC");
        filter.appendLimit(sb);

        LookupRaw.BoundSql wrapped = LookupFilter.wrapDeferredPgJoins(sb.build(), LookupFilter.MULTI_TABLE_RS_ID, true,
                "metadata", "raw_metadata", "q.time DESC, q.source DESC, q.id DESC", prefix, resolvedType);
        return ecArmBCte != null ? LookupFilter.prependMaterializedCte(wrapped, "hp_inv_ec_arm2_hits", ecArmBCte) : wrapped;
    }

    private static String inventoryPlainSelectCols(int sourceId, String alias, String userColumn, boolean isPg,
            boolean useRs, String amountExpr, String metaColumn, short rollbackTableId) {
        String q = (alias == null || alias.isEmpty()) ? "" : alias + ".";
        StringBuilder cols = new StringBuilder();
        cols.append(sourceId).append(" AS source,").append(q).append("rowid AS id,").append(q).append("time,")
                .append(q).append(userColumn).append(',').append(q).append("wid,").append(q).append("x,")
                .append(q).append("y,").append(q).append("z,").append(q).append("type,").append(q).append("data,")
                .append(amountExpr).append(',');
        if (isPg) {
            cols.append(q).append("meta_id,").append(q).append(metaColumn).append(" AS raw_metadata,")
                    .append(q).append("action,").append(useRs ? "0 AS rolled_back," : q + "rolled_back,")
                    .append(rollbackTableId).append("::smallint AS rs_table_id");
        }
        else {
            String metaSelect = "metadata".equals(metaColumn) ? q + "metadata" : q + metaColumn + " AS metadata";
            cols.append(metaSelect).append(',').append(q).append("action,").append(q).append("rolled_back");
        }
        return cols.toString();
    }

    private static String inventoryEntityContainerSelectCols(String userColumn, boolean isPg, boolean useRs) {
        StringBuilder cols = new StringBuilder();
        cols.append(InventorySources.ENTITY_CONTAINER)
                .append(" AS source,entity_rows.rowid AS id,entity_rows.time,entity_rows.").append(userColumn)
                .append(",spawn_rows.current_wid AS wid,spawn_rows.x,spawn_rows.y,spawn_rows.z,entity_rows.type,entity_rows.data,entity_rows.amount,");
        if (isPg) {
            cols.append("entity_rows.meta_id,entity_rows.metadata AS raw_metadata,entity_rows.action,")
                    .append(useRs ? "0 AS rolled_back," : "entity_rows.rolled_back,")
                    .append(LookupRaw.ROLLBACK_TABLE_ENTITY_CONTAINER).append("::smallint AS rs_table_id");
        }
        else {
            cols.append("entity_rows.metadata,entity_rows.action,entity_rows.rolled_back");
        }
        return cols.toString();
    }

    private static String inventoryItemSelectCols(String alias, String userColumn, boolean isPg, boolean useRs) {
        String q = (alias == null || alias.isEmpty()) ? "" : alias + ".";
        StringBuilder cols = new StringBuilder();
        cols.append(InventorySources.ITEM).append(" AS source,").append(q).append("rowid AS id,").append(q).append("time,")
                .append(q).append(userColumn).append(',').append(q).append("wid,").append(q).append("x,")
                .append(q).append("y,").append(q).append("z,").append(q).append("type,0 AS data,").append(q).append("amount,");
        if (isPg) {
            cols.append(q).append("meta_id,").append(q).append("data AS raw_metadata,")
                    .append(q).append("action,").append(useRs ? "0 AS rolled_back," : q + "rolled_back,")
                    .append(LookupRaw.ROLLBACK_TABLE_ITEM).append("::smallint AS rs_table_id");
        }
        else {
            cols.append(q).append("data AS metadata,").append(q).append("action,").append(q).append("rolled_back");
        }
        return cols.toString();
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
