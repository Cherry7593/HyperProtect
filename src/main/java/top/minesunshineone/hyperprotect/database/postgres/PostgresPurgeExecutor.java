package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.PurgeFilter;
import net.coreprotect.model.action.LookupActions;

/**
 * Online PostgreSQL 17 and TimescaleDB purge executor.
 *
 * <ul>
 *   <li><b>TimescaleDB mode</b>: Executes {@code SELECT drop_chunks(table, older_than => cutoff)} online without
 *       pausing Consumer writes, and removes expired {@code co_rollback_state} rows in lockstep.</li>
 *   <li><b>Native PG 17 mode</b>: Discovers expired range partitions and executes
 *       {@code ALTER TABLE parent DETACH PARTITION child CONCURRENTLY} followed by {@code DROP TABLE child}.</li>
 *   <li><b>Active live-entity protection</b>: Before dropping a {@code block}, {@code entity_container}, or
 *       {@code entity_interaction} chunk/partition, checks for active {@code co_entity_spawn (removed = 0)}
 *       references in that time slice. If any live reference exists, preserves it safely using targeted batched
 *       {@code DELETE} excluding active rows instead of dropping the referenced slice.</li>
 *   <li><b>Scoped/filtered purges</b>: Executes batched {@code (time,rowid) ... LIMIT 10000} deletes to avoid long locks.</li>
 * </ul>
 */
public final class PostgresPurgeExecutor {

    private static final Logger LOGGER = Logger.getLogger("HyperProtect");
    public static final int DEFAULT_DELETE_BATCH_SIZE = 10_000;

    private static final Pattern RANGE_BOUND_PATTERN = Pattern.compile(
            "FOR\\s+VALUES\\s+FROM\\s+\\(\\s*'?(-?\\d+)'?\\s*\\)\\s+TO\\s+\\(\\s*'?(-?\\d+)'?\\s*\\)",
            Pattern.CASE_INSENSITIVE);

    public record PartitionRange(String partitionName, long fromInclusive, long toExclusive) {
    }

    public record PurgeSummary(
            long chunksOrPartitionsDropped,
            long rowsDeleted,
            long rollbackStateRowsDeleted,
            long protectedSlicesWithTargetedDelete) {
    }

    @FunctionalInterface
    public interface CancellationCheck {
        void check() throws InterruptedException;
    }

    private PostgresPurgeExecutor() {
        throw new IllegalStateException("Utility class");
    }

    /**
     * Returns whether this purge filter qualifies for zero-downtime online chunk/partition dropping
     * (global time-based cutoff with no world/radius/material/entity-kill restriction).
     */
    public static boolean canRunOnline(PurgeFilter filter) {
        return filter != null && filter.purgesEntitiesByTime() && filter.startTime() <= 0L && filter.endTime() > 0L;
    }

    /**
     * Executes an online purge on PostgreSQL 17 or TimescaleDB without pausing Consumer writes.
     */
    public static PurgeSummary executeOnlinePurge(
            Connection connection,
            DatabaseType databaseType,
            String prefix,
            PurgeFilter filter,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(databaseType, "databaseType");
        Objects.requireNonNull(filter, "filter");
        if (!databaseType.isPostgreSQL()) {
            throw new IllegalArgumentException("PostgresPurgeExecutor requires PostgreSQL or TimescaleDB");
        }
        String p = PostgresSchema.validatePrefix(prefix);
        if (!canRunOnline(filter)) {
            throw new IllegalArgumentException("Partition drops require an unrestricted cutoff purge");
        }
        long cutoff = filter.endTime();

        long droppedSlices = 0L;
        long deletedRows = 0L;
        long protectedSlices = 0L;

        for (String table : PostgresSchema.ALL_EVENT_TABLES) {
            checkCancelled(cancellationCheck);
            String fullTable = p + table;
            if (databaseType.isTimescaleDB()) {
                if (requiresActiveEntitySpawnCheck(table) && hasActiveEntityReferencesBefore(connection, p, table, cutoff)) {
                    protectedSlices++;
                }
                else {
                    droppedSlices += dropTimescaleChunks(connection, fullTable, cutoff);
                }
            }
            else {
                List<PartitionRange> expired = findExpiredNativePartitions(connection, fullTable, cutoff);
                for (PartitionRange part : expired) {
                    checkCancelled(cancellationCheck);
                    if (requiresActiveEntitySpawnCheck(table)
                            && hasActiveEntityReferencesInRange(connection, p, table, part.fromInclusive(), part.toExclusive())) {
                        protectedSlices++;
                    }
                    else {
                        detachAndDropPartition(connection, fullTable, part.partitionName());
                        droppedSlices++;
                    }
                }
            }
            // Drop only whole slices; finish the cutoff slice, default partition and retained
            // partitions through the parent. Correlated retention predicates name the parent.
            String condition = filter.deleteCondition(table, p);
            if ("entity_container".equals(table) || "entity_interaction".equals(table)) {
                condition += " AND NOT EXISTS (SELECT 1 FROM " + p + "entity_spawn es WHERE es.removed = 0"
                        + " AND es.rowid = " + fullTable + ".entity_spawn_rowid)";
            }
            deletedRows += deleteBatched(connection, fullTable, condition, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
        }

        // Clean co_entity rows safely (excluding any row referenced by active co_entity_spawn)
        checkCancelled(cancellationCheck);
        String entityCondition = filter.deleteCondition("entity", p);
        if (entityCondition != null) {
            deletedRows += deleteBatched(connection, p + "entity", entityCondition, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
        }

        // Coordinate co_rollback_state cleanup with expired time cutoff
        checkCancelled(cancellationCheck);
        long rollbackStateDeleted = PostgresRollbackState.deleteAllBefore(connection, p, cutoff);

        return new PurgeSummary(droppedSlices, deletedRows, rollbackStateDeleted, protectedSlices);
    }

    /**
     * Executes a scoped/filtered purge on PostgreSQL using batched {@code (time,rowid) ... LIMIT 10000} deletes.
     */
    public static long executeScopedPurge(
            Connection connection,
            String prefix,
            PurgeFilter filter,
            List<String> tables,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(filter, "filter");
        String p = PostgresSchema.validatePrefix(prefix);
        long totalRemoved = 0L;

        for (String table : tables) {
            checkCancelled(cancellationCheck);
            String condition = filter.deleteCondition(table, p);
            if (condition == null) {
                continue;
            }
            if (table.equals("block") && filter.removesKills() && !filter.purgesEntitiesByTime()) {
                String entityKillSql = filter.deleteEntitiesOfPurgedKills(DatabaseType.POSTGRESQL, p);
                try (PreparedStatement ps = connection.prepareStatement(entityKillSql)) {
                    totalRemoved += ps.executeUpdate();
                }
            }
            totalRemoved += deleteBatched(connection, p + table, condition, DEFAULT_DELETE_BATCH_SIZE, cancellationCheck);
        }
        return totalRemoved;
    }

    /**
     * Batched PostgreSQL {@code DELETE} using the logical {@code (time,rowid)} key sub-selection to prevent long locks and WAL spikes.
     */
    public static long deleteBatched(
            Connection connection,
            String fullTable,
            String whereClause,
            int batchSize,
            CancellationCheck cancellationCheck) throws SQLException, InterruptedException {
        int limit = Math.max(1, batchSize);
        String sql = "DELETE FROM " + fullTable + " WHERE (time, rowid) IN (SELECT time, rowid FROM " + fullTable
                + " WHERE " + whereClause + " LIMIT " + limit + ")";
        long total = 0L;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (;;) {
                checkCancelled(cancellationCheck);
                int affected = ps.executeUpdate();
                total += affected;
                if (affected < limit) {
                    break;
                }
            }
        }
        return total;
    }

    static long dropTimescaleChunks(Connection connection, String fullTable, long cutoffEpochSeconds) throws SQLException {
        long dropped = 0L;
        try (PreparedStatement ps = connection.prepareStatement("SELECT drop_chunks(?, older_than => ?)")) {
            ps.setString(1, fullTable);
            ps.setLong(2, cutoffEpochSeconds);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs != null && rs.next()) {
                    dropped++;
                }
            }
        }
        return dropped;
    }

    static List<PartitionRange> findExpiredNativePartitions(Connection connection, String fullTable, long cutoffEpochSeconds) throws SQLException {
        List<PartitionRange> expired = new ArrayList<>();
        String sql = "SELECT child.relname, pg_get_expr(child.relpartbound, child.oid) AS bound_expr "
                + "FROM pg_inherits inh "
                + "JOIN pg_class parent ON inh.inhparent = parent.oid "
                + "JOIN pg_class child ON inh.inhrelid = child.oid "
                + "WHERE parent.oid = to_regclass(?) AND child.relnamespace = parent.relnamespace";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, fullTable);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs != null && rs.next()) {
                    String childName = rs.getString(1);
                    String boundExpr = rs.getString(2);
                    PartitionRange parsed = parsePartitionRangeBounds(childName, boundExpr);
                    if (parsed != null && parsed.toExclusive() <= cutoffEpochSeconds) {
                        expired.add(parsed);
                    }
                }
            }
        }
        return expired;
    }

    /**
     * Parses PostgreSQL {@code pg_get_expr(relpartbound, oid)} output such as
     * {@code FOR VALUES FROM ('1700000000') TO ('1700043200')}. Returns {@code null} for DEFAULT or non-range partitions.
     */
    public static PartitionRange parsePartitionRangeBounds(String partitionName, String boundExpr) {
        if (partitionName == null || boundExpr == null) {
            return null;
        }
        Matcher matcher = RANGE_BOUND_PATTERN.matcher(boundExpr);
        if (!matcher.find()) {
            return null;
        }
        try {
            long from = Long.parseLong(matcher.group(1));
            long to = Long.parseLong(matcher.group(2));
            return new PartitionRange(partitionName, from, to);
        }
        catch (NumberFormatException ignored) {
            return null;
        }
    }

    static void detachAndDropPartition(Connection connection, String parentTable, String childPartition) throws SQLException {
        String safeParent = PostgresSchema.validatePrefix(parentTable);
        String safeChild = PostgresSchema.validatePrefix(childPartition);
        try (Statement stmt = connection.createStatement()) {
            try {
                stmt.execute("ALTER TABLE " + safeParent + " DETACH PARTITION " + safeChild
                        + (connection.getAutoCommit() ? " CONCURRENTLY" : ""));
            }
            catch (SQLException concurrentlyFailure) {
                if (!connection.getAutoCommit()) {
                    throw concurrentlyFailure;
                }
                LOGGER.warning("[HyperProtect] DETACH PARTITION CONCURRENTLY failed on " + safeChild
                        + " (" + concurrentlyFailure.getMessage() + "); retrying standard DETACH PARTITION.");
                stmt.execute("ALTER TABLE " + safeParent + " DETACH PARTITION " + safeChild);
            }
            stmt.execute("DROP TABLE IF EXISTS " + safeChild);
        }
    }

    static boolean requiresActiveEntitySpawnCheck(String table) {
        return "block".equals(table) || "entity_container".equals(table) || "entity_interaction".equals(table);
    }

    static boolean hasActiveEntityReferencesBefore(Connection connection, String prefix, String table, long cutoffExclusive) throws SQLException {
        return hasActiveEntityReferencesInRange(connection, prefix, table, Long.MIN_VALUE, cutoffExclusive);
    }

    static boolean hasActiveEntityReferencesInRange(Connection connection, String prefix, String table, long fromInclusive, long toExclusive) throws SQLException {
        String sql;
        if ("block".equals(table)) {
            sql = "SELECT 1 FROM " + prefix + "block b "
                    + "WHERE b.time >= ? AND b.time < ? "
                    + "AND EXISTS (SELECT 1 FROM " + prefix + "entity_spawn es WHERE es.removed = 0 "
                    + "AND (es.block_rowid = b.rowid OR (b.action = " + LookupActions.ENTITY_KILL
                    + " AND b.type <> 0 AND es.kill_rowid = b.data))) LIMIT 1";
        }
        else if ("entity_container".equals(table) || "entity_interaction".equals(table)) {
            sql = "SELECT 1 FROM " + prefix + table + " t "
                    + "JOIN " + prefix + "entity_spawn es ON es.rowid = t.entity_spawn_rowid "
                    + "WHERE t.time >= ? AND t.time < ? AND es.removed = 0 LIMIT 1";
        }
        else {
            return false;
        }
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, fromInclusive);
            ps.setLong(2, toExclusive);
            try (ResultSet rs = ps.executeQuery()) {
                return rs != null && rs.next();
            }
        }
    }

    private static void checkCancelled(CancellationCheck check) throws InterruptedException {
        if (check != null) {
            check.check();
        }
    }
}
