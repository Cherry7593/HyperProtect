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

public final class InspectorLookup {

    private static final String DEFAULT_NAMESPACE = "minecraft:";
    public static final String PG_DESCENDING_EVENT_ORDER = "time DESC, rowid DESC";
    public static final String PG_ASCENDING_EVENT_ORDER = "time ASC, rowid ASC";

    private InspectorLookup() {
    }

    public static String descendingEventOrder(DatabaseType type) {
        if (type != null && type.isPostgreSQL()) {
            return PG_DESCENDING_EVENT_ORDER;
        }
        return ConfigHandler.getDescendingEventOrder();
    }

    public static String normalizeOrder(String order, DatabaseType type) {
        if (type != null && type.isPostgreSQL()) {
            if (order == null || order.isBlank()) {
                return PG_DESCENDING_EVENT_ORDER;
            }
            String trimmed = order.trim();
            if ("rowid DESC".equalsIgnoreCase(trimmed)) {
                return PG_DESCENDING_EVENT_ORDER;
            }
            if ("rowid ASC".equalsIgnoreCase(trimmed)) {
                return PG_ASCENDING_EVENT_ORDER;
            }
            return trimmed;
        }
        return (order == null || order.isBlank()) ? ConfigHandler.getDescendingEventOrder() : order.trim();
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

    /**
     * Builds the capped {@code COUNT(*)} pagination query against the base event table (never a {@code *_read} view,
     * never MySQL index hints on PostgreSQL).
     */
    public static LookupRaw.BoundSql buildCountSql(String baseTable, String index, LookupRaw.BoundSql where,
            TablePrefix prefix, DatabaseType type) {
        boolean isPg = type != null && type.isPostgreSQL();
        String table = prefix.table(baseTable);
        String hint = isPg || index == null ? "" : index;
        LookupRaw.SqlBuilder countSql = new LookupRaw.SqlBuilder();
        countSql.append("SELECT COUNT(*) AS count FROM (SELECT 1 FROM ").append(table).append(' ').append(hint)
                .append("WHERE ").append(where)
                .append(" LIMIT ?) AS capped")
                .addInt(LookupRaw.COUNT_CAP + 1);
        return countSql.build();
    }

    /**
     * Builds the PostgreSQL/TimescaleDB-optimal (and MySQL-compatible) inspector page query.
     *
     * <p>On PostgreSQL/TimescaleDB:
     * <ul>
     *   <li>Inner query always targets the base hypertable directly (no {@code *_read} view expansion across chunks)
     *       with {@code ORDER BY time DESC, rowid DESC LIMIT (limit + 1) OFFSET offset} so TimescaleDB
     *       {@code ChunkAppend} stops as soon as the page is satisfied.</li>
     *   <li>{@code item_meta_map} (when {@code resolveItemMeta == true}) and {@code rollback_state} joins are deferred
     *       to the outer query over only the {@code limit + 1} returned rows.</li>
     *   <li>Fetching {@code limit + 1} rows lets callers detect single-page / last-page / empty results without
     *       executing a redundant second {@code COUNT(*)} scan across all chunks.</li>
     * </ul>
     */
    public static PreparedPage buildPage(String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, boolean resolveItemMeta,
            int page, int limit, TablePrefix prefix, DatabaseType type) {
        int safePage = clampPage(page);
        int safeLimit = clampLimit(limit);
        long end = (long) safePage * safeLimit;
        long offset = end - safeLimit;
        boolean isPg = type != null && type.isPostgreSQL();
        String table = prefix.table(baseTable);
        String hint = isPg || index == null ? "" : index;
        String effectiveOrder = normalizeOrder(order, type);

        LookupRaw.SqlBuilder innerSql = new LookupRaw.SqlBuilder();
        innerSql.append("SELECT ").append(columns).append(" FROM ").append(table).append(' ').append(hint)
                .append("WHERE ").append(where)
                .append(" ORDER BY ").append(effectiveOrder)
                .append(" LIMIT ? OFFSET ?")
                .addInt(safeLimit + 1)
                .addLong(offset);

        LookupRaw.BoundSql boundPage = innerSql.build();
        boolean wrappedRollbackState = false;
        if (isPg) {
            short tableId = includeRollbackStateJoin && LookupRaw.useRollbackStateTable(type)
                    ? LookupRaw.rollbackStateTableId(baseTable)
                    : -1;
            boolean joinMeta = resolveItemMeta;
            boolean joinRollback = tableId >= 0;
            if (joinMeta || joinRollback) {
                LookupRaw.SqlBuilder wrapped = new LookupRaw.SqlBuilder();
                wrapped.append("SELECT q.*");
                if (joinMeta) {
                    wrapped.append(", COALESCE(m.data, q.raw_metadata) AS metadata");
                }
                if (joinRollback) {
                    wrapped.append(", COALESCE(rs.rolled_back, q.rolled_back) AS effective_rolled_back");
                }
                wrapped.append(" FROM (").append(boundPage).append(") AS q");
                if (joinMeta) {
                    wrapped.append(" LEFT JOIN ").append(prefix.table("item_meta_map"))
                            .append(" m ON m.id = q.meta_id");
                }
                if (joinRollback) {
                    wrapped.append(" LEFT JOIN ").append(prefix.table("rollback_state"))
                            .append(" rs ON rs.table_id = ? AND rs.event_rowid = q.id")
                            .addShort(tableId);
                    wrappedRollbackState = true;
                }
                wrapped.append(" ORDER BY ").append(qualifyOuterOrder(effectiveOrder));
                boundPage = wrapped.build();
            }
        }

        LookupRaw.BoundSql countQuery = buildCountSql(baseTable, index, where, prefix, type);
        return new PreparedPage(boundPage, countQuery, safePage, safeLimit, offset, end, wrappedRollbackState);
    }

    static PreparedPage preparePage(String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, int page, int limit) {
        return preparePage(baseTable, index, where, columns, order, includeRollbackStateJoin, false, page, limit);
    }

    static PreparedPage preparePage(String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, boolean resolveItemMeta, int page, int limit) {
        TablePrefix prefix = TablePrefix.current();
        DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
        return buildPage(baseTable, index, where, columns, order, includeRollbackStateJoin, resolveItemMeta, page, limit, prefix, type);
    }

    /**
     * Resolves exact total row count (up to {@code COUNT_CAP + 1}) while skipping the {@code COUNT(*)} query
     * whenever the fetched page already proves the exact total (single-page results, last page, or empty page 1).
     */
    public static long resolveTotalCount(Statement statement, PreparedPage pageQuery, int rowsRead, boolean hasMore) throws SQLException {
        if (!hasMore && (rowsRead > 0 || pageQuery.page == 1)) {
            return pageQuery.offset + rowsRead;
        }
        try (QueryGuard.Permit ignored = QueryGuard.acquire();
                PreparedStatement countStmt = pageQuery.countQuery.prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                ResultSet results = countStmt.executeQuery()) {
            return results.next() ? results.getLong("count") : 0L;
        }
    }

    private static String qualifyOuterOrder(String order) {
        return order.replace("rowid", "q.id").replace("time", "q.time");
    }

    static int readRolledBack(ResultSet results, PreparedPage pageQuery) throws SQLException {
        return pageQuery.wrappedRollbackState ? results.getInt("effective_rolled_back") : results.getInt("rolled_back");
    }

    public static final class PreparedPage {
        public final LookupRaw.BoundSql query;
        public final LookupRaw.BoundSql countQuery;
        public final int page;
        public final int limit;
        public final long offset;
        public final long end;
        public final boolean wrappedRollbackState;

        private PreparedPage(LookupRaw.BoundSql query, LookupRaw.BoundSql countQuery, int page, int limit,
                long offset, long end, boolean wrappedRollbackState) {
            this.query = query;
            this.countQuery = countQuery;
            this.page = page;
            this.limit = limit;
            this.offset = offset;
            this.end = end;
            this.wrappedRollbackState = wrappedRollbackState;
        }
    }
}
