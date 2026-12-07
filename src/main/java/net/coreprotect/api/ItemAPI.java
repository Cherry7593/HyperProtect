package net.coreprotect.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;

import net.coreprotect.api.result.ItemResult;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.model.item.ItemTransactionActions;
import net.coreprotect.utility.DatabaseUtils;
import net.coreprotect.utility.WorldUtils;

/**
 * Provides API methods for world item transaction lookups.
 */
public class ItemAPI {

    private static final int[] DEFAULT_EXCLUDED_ITEM_ACTIONS = new int[] {
            ItemTransactionActions.BREAK,
            ItemTransactionActions.DESTROY,
            ItemTransactionActions.CREATE,
            ItemTransactionActions.SELL,
            ItemTransactionActions.BUY
    };

    private ItemAPI() {
        throw new IllegalStateException("API class");
    }

    public static List<ItemResult> performLookup(LookupOptions options) {
        return LookupFilter.execute(options, (connection, filter, selected, result) -> {
            DatabaseType type = LookupFilter.activeType();
            TablePrefix prefix = TablePrefix.current();
            LookupFilter activeFilter = filter.tightenForRollback(connection,
                    new short[] { LookupRaw.ROLLBACK_TABLE_ITEM }, true, prefix, type);
            if (activeFilter == null) {
                return;
            }
            LookupRaw.BoundSql bound = buildItemLookupQuery(activeFilter, selected, prefix, type);

            try (PreparedStatement statement = LookupFilter.prepareAndBind(connection, bound);
                    ResultSet results = statement.executeQuery()) {
                QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                while (results.next() && budget.tryConsumeRow(256)) {
                    result.add(parseItemResult(connection, results, type));
                }
            }
        });
    }

    public static LookupRaw.BoundSql buildItemLookupSql(LookupOptions options, Integer userId, Integer worldId,
            TablePrefix prefix, DatabaseType type) {
        LookupOptions selected = options == null ? LookupOptions.builder().build() : options;
        LookupFilter filter = LookupFilter.fromTestOptions(selected, userId, worldId, java.util.Collections.emptyMap());
        return buildItemLookupQuery(filter, selected, prefix, type);
    }

    static LookupRaw.BoundSql buildItemLookupQuery(LookupFilter filter, LookupOptions selected,
            TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        boolean isPg = resolvedType.isPostgreSQL();
        boolean useRs = LookupRaw.useRollbackStateTable(resolvedType);
        String userColumn = resolvedType.getUserColumn();
        String order = InspectorLookup.descendingEventOrder(resolvedType);
        int[] actions = selected.getItemActions().stream().mapToInt(ItemAction::id).toArray();

        boolean driven = filter.isDrivenByRollbackState("item", resolvedType);
        boolean gridLateral = !driven && filter.isGridLateralEligible("item", resolvedType, false, false);
        LookupFilter.KeyLateralSpec keyLateral = (!driven && !gridLateral)
                ? filter.resolveKeyLateral("item", resolvedType, false, false, null, false)
                : null;

        String pgCols = "rowid AS id,time," + userColumn + ",wid,x,y,z,type,meta_id,data AS raw_data,amount,action,"
                + (useRs ? "0 AS rolled_back" : "rolled_back");

        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        if (driven) {
            String drivenCols = "e.rowid AS id,e.time AS time,e." + userColumn + " AS " + userColumn
                    + ",e.wid AS wid,e.x AS x,e.y AS y,e.z AS z,e.type AS type,e.meta_id AS meta_id,"
                    + "e.data AS raw_data,e.amount AS amount,e.action AS action,0 AS rolled_back";
            filter.appendRollbackStateDriverOpen(sb, drivenCols, "item", "e", null, true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "e", false, resolvedType, false);
            appendItemActions(sb, "e", actions, resolvedType);
            sb.append(" ORDER BY rs.event_time DESC, rs.event_rowid DESC");
            filter.appendLimit(sb);
        }
        else if (gridLateral) {
            filter.appendGridLateralOpen(sb, pgCols, filter.baseTable("item", "", prefix), "", resolvedType);
            filter.appendRollbackWhere(sb, "item", "", true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "", false, resolvedType, false);
            appendItemActions(sb, "", actions, resolvedType);
            filter.appendLateralClose(sb, "", false);
        }
        else if (keyLateral != null) {
            filter.appendKeyLateralOpen(sb, keyLateral, pgCols, filter.baseTable("item", "", prefix), "", resolvedType);
            filter.appendRollbackWhere(sb, "item", "", true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "", false, resolvedType, !keyLateral.isUserKey());
            appendItemActions(sb, "", actions, resolvedType);
            filter.appendLateralClose(sb, "", false);
        }
        else {
            sb.append("SELECT rowid AS id,time,").append(userColumn).append(",wid,x,y,z,type,");
            if (isPg) {
                sb.append("meta_id,data AS raw_data,amount,action,").append(useRs ? "0 AS rolled_back" : "rolled_back");
            }
            else {
                sb.append("data,amount,action,rolled_back");
            }
            sb.append(" FROM ").append(filter.baseTable("item", "", prefix)).append(' ')
                    .append(filter.widIndexHint("item", resolvedType));
            filter.appendWhere(sb, "item", "", resolvedType);
            filter.appendRollbackWhere(sb, "item", "", true, prefix, resolvedType);
            filter.appendMaterialWhere(sb, "", false, resolvedType, false);
            appendItemActions(sb, "", actions, resolvedType);
            sb.append(" ORDER BY ").append(order);
            filter.appendLimit(sb);
        }

        String outerOrder = order.replace("rowid", "q.id").replace("time", "q.time");
        return LookupFilter.wrapDeferredPgJoins(sb.build(), LookupRaw.ROLLBACK_TABLE_ITEM, true,
                "data", "raw_data", outerOrder, prefix, resolvedType);
    }

    private static void appendItemActions(LookupRaw.SqlBuilder sb, String alias, int[] actions, DatabaseType type) {
        String qualifier = (alias == null || alias.isEmpty()) ? "" : alias + ".";
        if (actions.length == 0) {
            sb.append(" AND ");
            sb.appendIntList(qualifier + "action", DEFAULT_EXCLUDED_ITEM_ACTIONS, true, type);
        }
        else {
            LookupFilter.appendActionWhere(sb, alias, actions, type);
        }
    }

    private static ItemResult parseItemResult(Connection connection, ResultSet results, DatabaseType type) throws Exception {
        int userId = results.getInt("user");
        String username = UserStatement.getName(connection, userId);

        return new ItemResult(
                results.getLong("time"), username, WorldUtils.getWorldName(results.getInt("wid")),
                results.getInt("x"), results.getInt("y"), results.getInt("z"),
                results.getInt("type"), results.getInt("amount"), DatabaseUtils.getBytes(results, "data"),
                results.getInt("action"), LookupFilter.readRolledBack(results, type)
        );
    }
}
