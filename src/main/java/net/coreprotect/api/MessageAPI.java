package net.coreprotect.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import net.coreprotect.api.result.MessageResult;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.utility.WorldUtils;

/**
 * Provides API methods for player chat and command lookups.
 */
public class MessageAPI {
    private MessageAPI() {
        throw new IllegalStateException("API class");
    }

    public static List<MessageResult> performChatLookup(String user, int offset) {
        return performChatLookup(LookupOptions.builder().user(user).time(Math.max(0, offset)).build());
    }

    public static List<MessageResult> performChatLookup(LookupOptions options) {
        return performLookup("chat", CoreProtectAction.CHAT, options);
    }

    public static List<MessageResult> performCommandLookup(String user, int offset) {
        return performCommandLookup(LookupOptions.builder().user(user).time(Math.max(0, offset)).build());
    }

    public static List<MessageResult> performCommandLookup(LookupOptions options) {
        return performLookup("command", CoreProtectAction.COMMAND, options);
    }

    private static List<MessageResult> performLookup(String table, CoreProtectAction action, LookupOptions options) {
        return LookupFilter.execute(options, (connection, filter, selected, result) -> {
            DatabaseType type = LookupFilter.activeType();
            TablePrefix prefix = TablePrefix.current();
            LookupRaw.BoundSql bound = buildMessageLookupQuery(table, filter, selected, prefix, type);

            try (PreparedStatement statement = LookupFilter.prepareAndBind(connection, bound);
                    ResultSet results = statement.executeQuery()) {
                QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                while (results.next() && budget.tryConsumeRow(256)) {
                    result.add(parseMessageResult(connection, results, action.id()));
                }
            }
        });
    }

    public static LookupRaw.BoundSql buildMessageLookupSql(String table, LookupOptions options, Integer userId, Integer worldId,
            TablePrefix prefix, DatabaseType type) {
        LookupOptions selected = options == null ? LookupOptions.builder().build() : options;
        LookupFilter filter = LookupFilter.fromTestOptions(selected, userId, worldId, java.util.Collections.emptyMap());
        return buildMessageLookupQuery(table, filter, selected, prefix, type);
    }

    static LookupRaw.BoundSql buildMessageLookupQuery(String table, LookupFilter filter, LookupOptions selected,
            TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append("SELECT time,").append(resolvedType.getUserColumn()).append(",wid,x,y,z,message FROM ")
                .append(filter.baseTable(table, "", prefix)).append(' ')
                .append(filter.widIndexHint(table, resolvedType));
        filter.appendWhere(sb, table, "", resolvedType);

        List<String> messageBindings = new ArrayList<>();
        String messageClause = LookupRaw.appendMessageFilters("",
                selected.getTextStartsWithAny(),
                selected.getTextStartsWithNone(), table, messageBindings, resolvedType, false);
        sb.append(messageClause);
        for (String binding : messageBindings) {
            sb.addString(binding);
        }

        sb.append(" ORDER BY ").append(InspectorLookup.descendingEventOrder(resolvedType));
        filter.appendLimit(sb);
        return sb.build();
    }

    private static MessageResult parseMessageResult(Connection connection, ResultSet results, int actionId) throws Exception {
        int userId = results.getInt("user");
        String username = UserStatement.getName(connection, userId);

        return new MessageResult(
                results.getLong("time"), username, WorldUtils.getWorldName(results.getInt("wid")),
                results.getInt("x"), results.getInt("y"), results.getInt("z"),
                results.getString("message"), actionId
        );
    }
}
