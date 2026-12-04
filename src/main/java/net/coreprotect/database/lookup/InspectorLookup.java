package net.coreprotect.database.lookup;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.bukkit.command.CommandSender;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;

final class InspectorLookup {

    private static final String DEFAULT_NAMESPACE = "minecraft:";

    private InspectorLookup() {
    }

    static String resolveCommand(String command, CommandSender sender) {
        if (command != null && !command.isEmpty()) {
            return command;
        }
        if (sender.hasPermission("coreprotect.co")) {
            return "hp";
        }
        if (sender.hasPermission("coreprotect.core")) {
            return "core";
        }
        return sender.hasPermission("coreprotect.coreprotect") ? "coreprotect" : "hp";
    }

    static String displayTarget(String target) {
        return target.startsWith(DEFAULT_NAMESPACE) ? target.substring(DEFAULT_NAMESPACE.length()) : target;
    }

    static int totalPages(long count, int limit) {
        return count == 0L ? 0 : (int) Math.min(Integer.MAX_VALUE, 1L + (count - 1L) / Math.max(1, limit));
    }

    static int clampPage(int page) {
        return Math.max(1, Math.min(LookupRaw.MAX_OFFSET_PAGE, page));
    }

    static int clampLimit(int limit) {
        return Math.max(1, Math.min(LookupRaw.MAX_PAGE_SIZE, limit));
    }

    static Page queryPage(Statement statement, String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, int page, int limit) throws SQLException {
        int safePage = clampPage(page);
        int safeLimit = clampLimit(limit);
        long end = (long) safePage * safeLimit;
        long offset = end - safeLimit;
        TablePrefix prefix = TablePrefix.current();
        DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
        String table = prefix.readTable(baseTable, type);

        LookupRaw.SqlBuilder countSql = new LookupRaw.SqlBuilder();
        countSql.append("SELECT COUNT(*) AS count FROM (SELECT 1 FROM ").append(table).append(' ').append(index).append("WHERE ").append(where).append(" LIMIT ?) AS capped").addInt(LookupRaw.COUNT_CAP + 1);
        long count;
        try (QueryGuard.Permit ignored = QueryGuard.acquire();
                PreparedStatement countStmt = countSql.build().prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                ResultSet results = countStmt.executeQuery()) {
            count = results.next() ? results.getLong("count") : 0L;
        }

        LookupRaw.SqlBuilder pageSql = new LookupRaw.SqlBuilder();
        pageSql.append("SELECT ").append(columns).append(" FROM ").append(table).append(' ').append(index)
                .append("WHERE ").append(where)
                .append(" ORDER BY ").append(order)
                .append(" LIMIT ? OFFSET ?").addInt(safeLimit).addLong(offset);

        LookupRaw.BoundSql boundPage = pageSql.build();
        boolean wrappedRollbackState = false;
        if (includeRollbackStateJoin && LookupRaw.useRollbackStateTable(type)) {
            short tableId = LookupRaw.rollbackStateTableId(baseTable);
            if (tableId >= 0) {
                String outerOrder = " ORDER BY " + order.replace("rowid", "q.id").replace("time", "q.time");
                boundPage = LookupRaw.wrapWithRollbackStateJoin(boundPage, tableId, outerOrder, prefix, type);
                wrappedRollbackState = true;
            }
        }
        return new Page(boundPage, count, end, wrappedRollbackState);
    }

    static int readRolledBack(ResultSet results, Page pageQuery) throws SQLException {
        return pageQuery.wrappedRollbackState ? results.getInt("effective_rolled_back") : results.getInt("rolled_back");
    }

    static final class Page {
        final LookupRaw.BoundSql query;
        final long count;
        final long end;
        final boolean wrappedRollbackState;

        private Page(LookupRaw.BoundSql query, long count, long end, boolean wrappedRollbackState) {
            this.query = query;
            this.count = count;
            this.end = end;
            this.wrappedRollbackState = wrappedRollbackState;
        }
    }
}
