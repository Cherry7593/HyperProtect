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
    public static final long RECENT_PROBE_WINDOW_SECONDS = 86_400L;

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
        return Math.max(1, page);
    }

    static int clampLimit(int limit) {
        return Math.max(1, Math.min(LookupRaw.MAX_PAGE_SIZE, limit));
    }

    public static boolean shouldProbeRecentWindow(DatabaseType type, int page, long existingMinTime, long nowSeconds) {
        return type != null && type.isPostgreSQL() && clampPage(page) == 1
                && recentProbeStart(nowSeconds) > Math.max(0L, existingMinTime);
    }

    public static long recentProbeStart(long nowSeconds) {
        return Math.max(0L, nowSeconds - RECENT_PROBE_WINDOW_SECONDS);
    }

    public static boolean isLowerBoundCount(PreparedPage pageQuery, boolean hasMore) {
        return pageQuery != null && pageQuery.postgres && hasMore;
    }

    /**
     * Builds the capped {@code COUNT(*)} pagination query against the base event table (never a {@code *_read} view,
     * never MySQL index hints on PostgreSQL).
     *
     * <p>On PostgreSQL/TimescaleDB, multi-page navigation uses lower-bound {@code hasMore} pagination (zero count scan);
     * the count query is only needed for out-of-range empty pages ({@code page > 1}) to check whether any row exists
     * ({@code LIMIT 1}) instead of scanning up to {@code COUNT_CAP + 1} rows across historical chunks.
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
                .addInt(isPg ? 1 : LookupRaw.COUNT_CAP + 1);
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
        return buildPage(baseTable, index, where, columns, order, includeRollbackStateJoin, resolveItemMeta,
                page, limit, -1, prefix, type);
    }

    public static PreparedPage buildPage(String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, boolean resolveItemMeta,
            int page, int limit, int maxFetchRows, TablePrefix prefix, DatabaseType type) {
        int safePage = clampPage(page);
        int safeLimit = clampLimit(limit);
        long end = (long) safePage * safeLimit;
        long offset = end - safeLimit;
        int fetchLimit = maxFetchRows > 0 ? Math.min(safeLimit + 1, maxFetchRows) : safeLimit + 1;
        boolean isPg = type != null && type.isPostgreSQL();
        String table = prefix.table(baseTable);
        String hint = isPg || index == null ? "" : index;
        String effectiveOrder = normalizeOrder(order, type);

        LookupRaw.SqlBuilder innerSql = new LookupRaw.SqlBuilder();
        innerSql.append("SELECT ").append(columns).append(" FROM ").append(table).append(' ').append(hint)
                .append("WHERE ").append(where)
                .append(" ORDER BY ").append(effectiveOrder)
                .append(" LIMIT ? OFFSET ?")
                .addInt(fetchLimit)
                .addLong(offset);

        LookupRaw.BoundSql boundPage = innerSql.build();
        WrappedQuery wrapped = wrapPgDeferredJoins(boundPage, baseTable, effectiveOrder, includeRollbackStateJoin, resolveItemMeta, prefix, type);
        LookupRaw.BoundSql countQuery = buildCountSql(baseTable, index, where, prefix, type);
        return new PreparedPage(wrapped.query, countQuery, safePage, safeLimit, offset, end, wrapped.wrappedRollbackState, isPg);
    }

    public static PreparedPage buildUnionPage(String baseTable, LookupRaw.BoundSql[] armWheres,
            String columns, String order, boolean includeRollbackStateJoin, boolean resolveItemMeta,
            int page, int limit, TablePrefix prefix, DatabaseType type) {
        int safePage = clampPage(page);
        int safeLimit = clampLimit(limit);
        long end = (long) safePage * safeLimit;
        long offset = end - safeLimit;
        boolean isPg = type != null && type.isPostgreSQL();
        String table = prefix.table(baseTable);
        String effectiveOrder = normalizeOrder(order, type);
        long armLimit = offset + safeLimit + 1L;

        LookupRaw.SqlBuilder unionSql = new LookupRaw.SqlBuilder();
        unionSql.append("SELECT * FROM (");
        for (int i = 0; i < armWheres.length; i++) {
            if (i > 0) {
                unionSql.append(" UNION ALL ");
            }
            unionSql.append("(SELECT ").append(columns).append(" FROM ").append(table)
                    .append(" WHERE ").append(armWheres[i])
                    .append(" ORDER BY ").append(effectiveOrder)
                    .append(" LIMIT ?)").addLong(armLimit);
        }
        unionSql.append(") AS u ORDER BY ").append(effectiveOrder.replace("rowid", "id"))
                .append(" LIMIT ? OFFSET ?")
                .addInt(safeLimit + 1)
                .addLong(offset);

        WrappedQuery wrapped = wrapPgDeferredJoins(unionSql.build(), baseTable, effectiveOrder, includeRollbackStateJoin, resolveItemMeta, prefix, type);

        LookupRaw.SqlBuilder countSql = new LookupRaw.SqlBuilder();
        int countCap = isPg ? 1 : LookupRaw.COUNT_CAP + 1;
        countSql.append("SELECT COUNT(*) AS count FROM (");
        for (int i = 0; i < armWheres.length; i++) {
            if (i > 0) {
                countSql.append(" UNION ALL ");
            }
            countSql.append("(SELECT 1 FROM ").append(table)
                    .append(" WHERE ").append(armWheres[i])
                    .append(" LIMIT ?)").addInt(countCap);
        }
        countSql.append(") AS capped");

        return new PreparedPage(wrapped.query, countSql.build(), safePage, safeLimit, offset, end, wrapped.wrappedRollbackState, isPg);
    }

    private static WrappedQuery wrapPgDeferredJoins(LookupRaw.BoundSql boundPage, String baseTable,
            String effectiveOrder, boolean includeRollbackStateJoin, boolean resolveItemMeta,
            TablePrefix prefix, DatabaseType type) {
        boolean isPg = type != null && type.isPostgreSQL();
        if (!isPg) {
            return new WrappedQuery(boundPage, false);
        }
        short tableId = includeRollbackStateJoin && LookupRaw.useRollbackStateTable(type)
                ? LookupRaw.rollbackStateTableId(baseTable)
                : -1;
        boolean joinMeta = resolveItemMeta;
        boolean joinRollback = tableId >= 0;
        if (!joinMeta && !joinRollback) {
            return new WrappedQuery(boundPage, false);
        }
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
        }
        wrapped.append(" ORDER BY ").append(qualifyOuterOrder(effectiveOrder));
        return new WrappedQuery(wrapped.build(), joinRollback);
    }

    static PreparedPage preparePage(String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, int page, int limit) {
        return preparePage(baseTable, index, where, columns, order, includeRollbackStateJoin, false, -1, page, limit);
    }

    static PreparedPage preparePage(String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, boolean resolveItemMeta, int page, int limit) {
        return preparePage(baseTable, index, where, columns, order, includeRollbackStateJoin, resolveItemMeta, -1, page, limit);
    }

    static PreparedPage preparePage(String baseTable, String index, LookupRaw.BoundSql where,
            String columns, String order, boolean includeRollbackStateJoin, boolean resolveItemMeta, int maxFetchRows, int page, int limit) {
        TablePrefix prefix = TablePrefix.current();
        DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
        return buildPage(baseTable, index, where, columns, order, includeRollbackStateJoin, resolveItemMeta, page, limit, maxFetchRows, prefix, type);
    }

    /**
     * Resolves total row count while avoiding unbounded full-history scans on PostgreSQL/TimescaleDB:
     * <ul>
     *   <li>Single-page / last-page / empty page 1: returns exact {@code offset + rowsRead} with zero count query.</li>
     *   <li>PostgreSQL/TimescaleDB with {@code hasMore == true}: returns lower-bound {@code offset + rowsRead + 1}
     *       (matching {@code Lookup.detailPage}) with zero count query instead of scanning up to 10,001 rows across chunks.</li>
     *   <li>PostgreSQL/TimescaleDB out-of-range empty page ({@code page > 1, rowsRead == 0}): executes {@code LIMIT 1}
     *       existence check so callers distinguish {@code NO_RESULTS_PAGE} vs {@code NO_DATA}.</li>
     *   <li>MySQL: preserves legacy capped {@code COUNT(*)} up to {@code COUNT_CAP + 1}.</li>
     * </ul>
     */
    public static long resolveTotalCount(Statement statement, PreparedPage pageQuery, int rowsRead, boolean hasMore) throws SQLException {
        if (!hasMore && (rowsRead > 0 || pageQuery.page == 1)) {
            return pageQuery.offset + rowsRead;
        }
        if (pageQuery.postgres && hasMore) {
            return pageQuery.offset + rowsRead + 1L;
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

    private static final class WrappedQuery {
        private final LookupRaw.BoundSql query;
        private final boolean wrappedRollbackState;

        private WrappedQuery(LookupRaw.BoundSql query, boolean wrappedRollbackState) {
            this.query = query;
            this.wrappedRollbackState = wrappedRollbackState;
        }
    }

    public static final class PreparedPage {
        public final LookupRaw.BoundSql query;
        public final LookupRaw.BoundSql countQuery;
        public final int page;
        public final int limit;
        public final long offset;
        public final long end;
        public final boolean wrappedRollbackState;
        public final boolean postgres;

        private PreparedPage(LookupRaw.BoundSql query, LookupRaw.BoundSql countQuery, int page, int limit,
                long offset, long end, boolean wrappedRollbackState, boolean postgres) {
            this.query = query;
            this.countQuery = countQuery;
            this.page = page;
            this.limit = limit;
            this.offset = offset;
            this.end = end;
            this.wrappedRollbackState = wrappedRollbackState;
            this.postgres = postgres;
        }
    }
}
