package net.coreprotect.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;

import net.coreprotect.api.result.SessionResult;
import net.coreprotect.config.Config;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.WorldUtils;

/**
 * Provides API methods for looking up player session data in the CoreProtect database.
 * Session data includes login/logout events and their associated timestamps and locations.
 */
public class SessionLookup {

    /**
     * The session type ID used for identifying session-related events.
     */
    public static final int ID = 0;

    private SessionLookup() {
        throw new IllegalStateException("API class");
    }

    /**
     * Performs a lookup of session-related actions for the specified user.
     */
    public static List<String[]> performLookup(String user, int offset) {
        List<String[]> result = new ArrayList<>();

        if (!Config.getGlobal().API_ENABLED) {
            return result;
        }

        if (user == null) {
            return result;
        }

        if (CoreProtectRuntime.isReadGated() && !CoreProtectRuntime.active().canAcquireUnscopedRead()) {
            return result;
        }

        try (Connection connection = CoreProtectRuntime.acquirePostOpenReadConnection(Database.getReadOnlyConnection())) {
            if (connection == null) {
                return result;
            }

            String type = String.valueOf(ID);
            int time = (int) (System.currentTimeMillis() / 1000L);
            int checkTime = calculateCheckTime(time, offset);

            Integer userId = LookupFilter.getUserId(connection, user);
            if (userId == null || userId < 0) {
                return result;
            }

            String query = buildSessionQuery(TablePrefix.current(), LookupFilter.activeType());
            try (QueryGuard.Permit ignored = QueryGuard.acquire();
                    PreparedStatement statement = QueryGuard.prepareRead(connection, query)) {
                statement.setInt(1, userId);
                statement.setInt(2, checkTime);
                statement.setInt(3, QueryGuard.DEFAULT_API_MAX_ROWS);

                try (ResultSet results = statement.executeQuery()) {
                    QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                    while (results.next() && budget.tryConsumeRow(128)) {
                        String[] sessionData = extractSessionData(connection, results, type);
                        result.add(sessionData);
                    }
                }
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }

        return result;
    }

    /**
     * Performs a typed lookup of session-related actions.
     */
    public static List<SessionResult> performLookup(LookupOptions options) {
        return LookupFilter.execute(options, (connection, filter, selected, result) -> {
            DatabaseType type = LookupFilter.activeType();
            TablePrefix prefix = TablePrefix.current();
            LookupRaw.BoundSql bound = buildSessionLookupQuery(filter, selected, prefix, type);

            try (PreparedStatement statement = LookupFilter.prepareAndBind(connection, bound);
                    ResultSet results = statement.executeQuery()) {
                QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                while (results.next() && budget.tryConsumeRow(128)) {
                    result.add(parseSessionResult(connection, results));
                }
            }
        });
    }

    public static LookupRaw.BoundSql buildSessionLookupSql(LookupOptions options, Integer userId, Integer worldId,
            TablePrefix prefix, DatabaseType type) {
        LookupOptions selected = options == null ? LookupOptions.builder().build() : options;
        LookupFilter filter = LookupFilter.fromTestOptions(selected, userId, worldId, java.util.Collections.emptyMap());
        return buildSessionLookupQuery(filter, selected, prefix, type);
    }

    static LookupRaw.BoundSql buildSessionLookupQuery(LookupFilter filter, LookupOptions selected,
            TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append("SELECT time,").append(resolvedType.getUserColumn()).append(",wid,x,y,z,action FROM ")
                .append(filter.baseTable("session", "", prefix)).append(' ')
                .append(filter.widIndexHint("session", resolvedType));
        filter.appendWhere(sb, "session", "", resolvedType);
        LookupFilter.appendActionWhere(sb, "", selected.getSessionActions().stream().mapToInt(SessionAction::id).toArray(), resolvedType);
        sb.append(" ORDER BY ").append(InspectorLookup.descendingEventOrder(resolvedType));
        filter.appendLimit(sb);
        return sb.build();
    }

    private static int calculateCheckTime(int currentTime, int offset) {
        return (offset > 0) ? currentTime - offset : 0;
    }

    public static String buildSessionQuery(TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        String userColumn = resolvedType.getUserColumn();
        return "SELECT time," + userColumn + ",wid,x,y,z,action FROM " + prefix.table("session")
                + " WHERE " + userColumn + " = ? AND time > ? ORDER BY " + InspectorLookup.descendingEventOrder(resolvedType) + " LIMIT ?";
    }

    private static String[] extractSessionData(Connection connection, ResultSet results, String type) throws Exception {
        String resultTime = results.getString("time");
        int resultUserId = results.getInt("user");
        String resultWorldId = results.getString("wid");
        String resultX = results.getString("x");
        String resultY = results.getString("y");
        String resultZ = results.getString("z");
        String resultAction = results.getString("action");

        String resultUser = UserStatement.getName(connection, resultUserId);

        return new String[] { resultTime, resultUser, resultX, resultY, resultZ, resultWorldId, type, resultAction };
    }

    private static SessionResult parseSessionResult(Connection connection, ResultSet results) throws Exception {
        int userId = results.getInt("user");
        String username = UserStatement.getName(connection, userId);

        return new SessionResult(
                results.getLong("time"), username, WorldUtils.getWorldName(results.getInt("wid")),
                results.getInt("x"), results.getInt("y"), results.getInt("z"), results.getInt("action")
        );
    }
}
