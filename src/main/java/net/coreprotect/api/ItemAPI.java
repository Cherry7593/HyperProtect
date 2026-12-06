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
            LookupRaw.BoundSql bound = buildItemLookupQuery(filter, selected, prefix, type);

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
        String order = InspectorLookup.descendingEventOrder(resolvedType);

        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append("SELECT rowid AS id,time,").append(resolvedType.getUserColumn()).append(",wid,x,y,z,type,");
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
        filter.appendMaterialWhere(sb, "");
        if (selected.getItemActions().isEmpty()) {
            sb.append(" AND ");
            sb.appendIntList("action", DEFAULT_EXCLUDED_ITEM_ACTIONS, true, resolvedType);
        }
        else {
            LookupFilter.appendActionWhere(sb, "", selected.getItemActions().stream().mapToInt(ItemAction::id).toArray(), resolvedType);
        }
        sb.append(" ORDER BY ").append(order);
        filter.appendLimit(sb);

        String outerOrder = order.replace("rowid", "q.id").replace("time", "q.time");
        return LookupFilter.wrapDeferredPgJoins(sb.build(), LookupRaw.ROLLBACK_TABLE_ITEM, true,
                "data", "raw_data", outerOrder, prefix, resolvedType);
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
