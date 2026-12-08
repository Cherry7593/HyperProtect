package net.coreprotect.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import org.bukkit.Location;

import net.coreprotect.api.result.SignResult;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.model.action.SignActions;
import net.coreprotect.utility.WorldUtils;

/**
 * Provides API methods for sign text lookups.
 */
public class SignAPI {

    private SignAPI() {
        throw new IllegalStateException("API class");
    }

    public static List<SignResult> performLookup(Location location, int offset) {
        if (location == null) {
            return new ArrayList<>();
        }

        return performLookup(LookupOptions.builder().time(Math.max(0, offset)).location(location).build());
    }

    public static List<SignResult> performLookup(LookupOptions options) {
        return LookupFilter.execute(options, (connection, filter, selected, result) -> {
            DatabaseType type = LookupFilter.activeType();
            TablePrefix prefix = TablePrefix.current();
            LookupRaw.BoundSql bound = buildSignLookupQuery(filter, selected, prefix, type);

            try (PreparedStatement statement = LookupFilter.prepareAndBind(connection, bound);
                    ResultSet results = statement.executeQuery()) {
                QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                while (results.next() && budget.tryConsumeRow(256)) {
                    result.add(parseSignResult(connection, results));
                }
            }
        });
    }

    public static LookupRaw.BoundSql buildSignLookupSql(LookupOptions options, Integer userId, Integer worldId,
            TablePrefix prefix, DatabaseType type) {
        LookupOptions selected = options == null ? LookupOptions.builder().build() : options;
        LookupFilter filter = LookupFilter.fromTestOptions(selected, userId, worldId, java.util.Collections.emptyMap());
        return buildSignLookupQuery(filter, selected, prefix, type);
    }

    static LookupRaw.BoundSql buildSignLookupQuery(LookupFilter filter, LookupOptions selected,
            TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append("SELECT time,").append(resolvedType.getUserColumn())
                .append(",wid,x,y,z,action,color,color_secondary,data,waxed,face,line_1,line_2,line_3,line_4,line_5,line_6,line_7,line_8 FROM ")
                .append(filter.baseTable("sign", "", prefix)).append(' ')
                .append(filter.widIndexHint("sign", resolvedType));
        filter.appendWhere(sb, "sign", "", resolvedType);
        filter.appendRollbackWhere(sb, "sign", "", false, prefix, resolvedType);

        List<String> messageBindings = new ArrayList<>();
        String messageClause = LookupRaw.appendMessageFilters("",
                selected.getTextStartsWithAny(),
                selected.getTextStartsWithNone(), "sign", messageBindings, resolvedType, false);
        sb.append(messageClause);
        for (String binding : messageBindings) {
            sb.addString(binding);
        }

        sb.append(" AND ");
        sb.appendIntList("action", new int[] { SignActions.PLACE, SignActions.EDIT }, false, resolvedType);
        sb.append(" AND (LENGTH(line_1) > 0 OR LENGTH(line_2) > 0 OR LENGTH(line_3) > 0 OR LENGTH(line_4) > 0 OR LENGTH(line_5) > 0 OR LENGTH(line_6) > 0 OR LENGTH(line_7) > 0 OR LENGTH(line_8) > 0)");
        sb.append(" ORDER BY ").append(InspectorLookup.descendingEventOrder(resolvedType));
        filter.appendLimit(sb);
        return sb.build();
    }

    private static SignResult parseSignResult(Connection connection, ResultSet results) throws Exception {
        int userId = results.getInt("user");
        String username = UserStatement.getName(connection, userId);

        String[] lines = new String[] {
                valueOrEmpty(results.getString("line_1")),
                valueOrEmpty(results.getString("line_2")),
                valueOrEmpty(results.getString("line_3")),
                valueOrEmpty(results.getString("line_4")),
                valueOrEmpty(results.getString("line_5")),
                valueOrEmpty(results.getString("line_6")),
                valueOrEmpty(results.getString("line_7")),
                valueOrEmpty(results.getString("line_8"))
        };

        return new SignResult(
                results.getLong("time"), username, WorldUtils.getWorldName(results.getInt("wid")),
                results.getInt("x"), results.getInt("y"), results.getInt("z"),
                results.getInt("action"), results.getInt("color"), results.getInt("color_secondary"),
                results.getInt("data"), results.getInt("waxed") == 1, results.getInt("face") == 0, lines
        );
    }

    private static String valueOrEmpty(String value) {
        return value == null ? "" : value;
    }
}
