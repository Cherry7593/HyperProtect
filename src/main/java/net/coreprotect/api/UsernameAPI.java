package net.coreprotect.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import net.coreprotect.api.result.UsernameResult;
import net.coreprotect.config.Config;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.DatabaseUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.StringUtils;

/**
 * Provides API methods for username history lookups.
 */
public class UsernameAPI {

    private UsernameAPI() {
        throw new IllegalStateException("API class");
    }

    public static List<UsernameResult> performLookup(String user, int offset) {
        return performLookup(LookupOptions.builder().user(user).time(Math.max(0, offset)).build());
    }

    public static List<UsernameResult> performLookup(LookupOptions options) {
        List<UsernameResult> result = new ArrayList<>();

        if (!Config.getGlobal().API_ENABLED) {
            return result;
        }

        if (options == null) {
            options = LookupOptions.builder().build();
        }

        if (CoreProtectRuntime.isReadGated() && !CoreProtectRuntime.active().canAcquireUnscopedRead()) {
            return result;
        }

        try (Connection connection = CoreProtectRuntime.acquirePostOpenReadConnection(Database.getReadOnlyConnection());
                QueryGuard.Permit ignored = QueryGuard.acquire()) {
            if (connection == null) {
                return result;
            }

            DatabaseType type = LookupFilter.activeType();
            TablePrefix prefix = TablePrefix.current();

            Set<String> uuids = getUuids(connection, options.getUser(), prefix, type);
            if (uuids == null) {
                return result;
            }

            Set<String> includedUuids = getUuids(connection, options.getUsers(), prefix, type);
            if (includedUuids != null && includedUuids.isEmpty() && !options.getUsers().isEmpty()) {
                return result;
            }

            Set<String> excludedUuids = getUuids(connection, options.getExcludeUsers(), prefix, type);
            if (excludedUuids == null) {
                return result;
            }

            long nowSeconds = System.currentTimeMillis() / 1000L;
            int checkTime = 0;
            if (options.getTimeSeconds() > 0L) {
                checkTime = LookupFilter.clampToInt(Math.max(0L, nowSeconds - options.getTimeSeconds()));
            }
            Integer checkEndTime = null;
            if (options.getEndTime() > 0L) {
                checkEndTime = Integer.valueOf(LookupFilter.clampToInt(Math.max(0L, nowSeconds - options.getEndTime())));
            }

            LookupRaw.BoundSql bound = buildUsernameLookupQuery(checkTime, checkEndTime, uuids, includedUuids, excludedUuids,
                    options.hasLimit(), options.getLimitOffset(), options.getLimitCount(), prefix, type);

            try (PreparedStatement statement = LookupFilter.prepareAndBind(connection, bound);
                    ResultSet results = statement.executeQuery()) {
                QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                while (results.next() && budget.tryConsumeRow(192)) {
                    result.add(parseUsernameResult(connection, results));
                }
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }

        return result;
    }

    public static LookupRaw.BoundSql buildUsernameLookupQuery(int checkTime, Integer checkEndTime,
            Set<String> uuids, Set<String> includedUuids, Set<String> excludedUuids,
            boolean hasLimit, int limitOffset, int limitCount, TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append("SELECT time,uuid,").append(resolvedType.getUserColumn()).append(" FROM ")
                .append(prefix.table("username_log")).append(" WHERE time > ?").addInt(checkTime);
        if (checkEndTime != null) {
            sb.append(" AND time <= ?").addInt(checkEndTime.intValue());
        }
        appendUuidFilter(sb, uuids, false);
        appendUuidFilter(sb, includedUuids, false);
        appendUuidFilter(sb, excludedUuids, true);
        sb.append(" ORDER BY ").append(InspectorLookup.descendingEventOrder(resolvedType));
        if (hasLimit && limitOffset >= 0 && limitCount >= 0) {
            int safeLimit = Math.min(limitCount, QueryGuard.DEFAULT_API_MAX_ROWS);
            sb.append(" LIMIT ? OFFSET ?").addInt(safeLimit).addInt(limitOffset);
        }
        else {
            sb.append(" LIMIT ?").addInt(QueryGuard.DEFAULT_API_MAX_ROWS);
        }
        return sb.build();
    }

    private static void appendUuidFilter(LookupRaw.SqlBuilder sb, Set<String> uuids, boolean excluded) {
        if (uuids == null || uuids.isEmpty()) {
            return;
        }
        sb.append(excluded ? " AND uuid NOT IN (" : " AND uuid IN (");
        int index = 0;
        for (String uuid : uuids) {
            if (index > 0) {
                sb.append(',');
            }
            sb.append('?').addString(uuid);
            index++;
        }
        sb.append(')');
    }

    private static Set<String> getUuids(Connection connection, String user, TablePrefix prefix, DatabaseType type) throws Exception {
        Set<String> result = new LinkedHashSet<>();

        if (user == null || user.isEmpty() || user.equalsIgnoreCase("#global")) {
            return result;
        }

        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        String normalizedUser = StringUtils.normalizeUsername(user);
        String userMatch = DatabaseUtils.caseInsensitiveEquals(resolvedType.getUserColumn(), resolvedType);
        for (String table : List.of("user", "username_log")) {
            try (PreparedStatement statement = QueryGuard.prepareRead(connection, "SELECT uuid FROM " + prefix.table(table) + " WHERE " + userMatch)) {
                statement.setString(1, normalizedUser);
                try (ResultSet results = statement.executeQuery()) {
                    while (results.next()) {
                        String uuid = UserStatement.normalizeUuid(results.getString("uuid"));
                        if (uuid != null) {
                            result.add(uuid);
                        }
                    }
                }
            }
        }

        if (looksLikeUuid(user)) {
            result.add(user);
        }

        return result.isEmpty() ? null : result;
    }

    private static Set<String> getUuids(Connection connection, List<String> users, TablePrefix prefix, DatabaseType type) throws Exception {
        Set<String> result = new LinkedHashSet<>();
        for (String user : users) {
            Set<String> matches = getUuids(connection, user, prefix, type);
            if (matches != null) {
                if (matches.isEmpty()) {
                    // An empty name or #global matches every user.
                    return null;
                }
                result.addAll(matches);
            }
        }
        return result;
    }

    private static boolean looksLikeUuid(String value) {
        return value.length() == 36 && value.charAt(8) == '-' && value.charAt(13) == '-' && value.charAt(18) == '-' && value.charAt(23) == '-';
    }

    private static UsernameResult parseUsernameResult(Connection connection, ResultSet results) throws Exception {
        String uuid = results.getString("uuid");
        String username = results.getString("user");
        String player = UserStatement.getNameByUuid(connection, uuid);
        if (player == null) {
            player = username;
        }

        return new UsernameResult(results.getLong("time"), uuid, username, player);
    }
}
