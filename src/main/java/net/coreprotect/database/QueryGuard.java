package net.coreprotect.database;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight, allocation-free static streaming guard for database read queries.
 * Avoids JDK dynamic proxies while enforcing:
 * <ul>
 *   <li>Bounded concurrent read query permits with fast-fail saturation rejection</li>
 *   <li>Per-statement JDBC query timeouts (default 15 seconds)</li>
 *   <li>Per-query row count and estimated byte ceilings</li>
 * </ul>
 */
public final class QueryGuard {

    public static final int DEFAULT_QUERY_TIMEOUT_SECONDS = 15;
    public static final int DEFAULT_SUMMARY_TIMEOUT_SECONDS = 30;
    public static final int PAGINATION_COUNT_TIMEOUT_SECONDS = 2;
    public static final long PAGINATION_COUNT_DEADLINE_MILLIS = 2_000L;
    public static final int DEFAULT_API_MAX_ROWS = 10_000;
    public static final int DEFAULT_LOOKUP_MAX_ROWS = 50_000;
    public static final long DEFAULT_MAX_BYTES = 16L * 1024L * 1024L;
    public static final int DEFAULT_FETCH_SIZE = 256;
    public static final long DEFAULT_ACQUIRE_TIMEOUT_MILLIS = 150L;

    private static volatile int maxConcurrentQueries = computeDefaultMaxConcurrentQueries();
    private static volatile Semaphore readPermits = new Semaphore(maxConcurrentQueries, true);
    private static final AtomicInteger ACTIVE_QUERIES = new AtomicInteger(0);
    private static final AtomicLong REJECTED_QUERIES = new AtomicLong(0);
    private static final AtomicLong TRUNCATED_QUERIES = new AtomicLong(0);

    private QueryGuard() {
    }

    private static int computeDefaultMaxConcurrentQueries() {
        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        return Math.max(8, Math.min(32, cores * 2));
    }

    /**
     * Aligns the concurrent read permit budget with the configured read-only Hikari pool size
     * so excess concurrent queries fail fast instead of stalling behind Hikari's connection queue.
     */
    public static void alignWithReadPoolSize(int readPoolSize) {
        int clamped = Math.max(1, Math.min(32, readPoolSize));
        if (clamped == maxConcurrentQueries) {
            return;
        }
        maxConcurrentQueries = clamped;
        readPermits = new Semaphore(clamped, true);
    }

    /**
     * Acquires a concurrent read permit, waiting up to {@code timeoutMillis} before rejecting.
     *
     * @throws QueryBusyException if the read concurrency budget is exhausted
     */
    public static Permit acquire(long timeoutMillis) {
        Semaphore semaphore = readPermits;
        boolean acquired;
        try {
            if (timeoutMillis <= 0L) {
                acquired = semaphore.tryAcquire();
            }
            else {
                acquired = semaphore.tryAcquire(timeoutMillis, TimeUnit.MILLISECONDS);
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            REJECTED_QUERIES.incrementAndGet();
            throw new QueryBusyException("Read query interrupted while waiting for permit");
        }
        if (!acquired) {
            REJECTED_QUERIES.incrementAndGet();
            throw new QueryBusyException("Read query concurrency limit reached (" + maxConcurrentQueries + ")");
        }
        ACTIVE_QUERIES.incrementAndGet();
        return new Permit(semaphore);
    }

    public static Permit acquire() {
        return acquire(DEFAULT_ACQUIRE_TIMEOUT_MILLIS);
    }

    /**
     * Tries to acquire a read permit immediately without blocking.
     *
     * @return a {@link Permit}, or {@code null} if saturated
     */
    public static Permit tryAcquire() {
        Semaphore semaphore = readPermits;
        if (!semaphore.tryAcquire()) {
            REJECTED_QUERIES.incrementAndGet();
            return null;
        }
        ACTIVE_QUERIES.incrementAndGet();
        return new Permit(semaphore);
    }

    /**
     * Applies the default 15s query timeout to any JDBC statement, ignoring drivers that
     * do not support statement timeouts.
     */
    public static void applyDefaultTimeout(Statement statement) {
        applyTimeout(statement, DEFAULT_QUERY_TIMEOUT_SECONDS);
    }

    public static void applyTimeout(Statement statement, int timeoutSeconds) {
        if (statement == null || timeoutSeconds <= 0) {
            return;
        }
        try {
            statement.setQueryTimeout(timeoutSeconds);
        }
        catch (SQLFeatureNotSupportedException ignored) {
            // Driver does not support query timeouts.
        }
        catch (SQLException ignored) {
            // Keep query running with server-side statement_timeout fallback.
        }
    }

    /**
     * Returns {@code true} if {@code throwable} (or any cause / chained {@link SQLException}) represents
     * a JDBC query timeout or PostgreSQL statement cancellation ({@code SQLState 57014}).
     */
    public static boolean isTimeoutException(Throwable throwable) {
        int depth = 0;
        for (Throwable current = throwable; current != null && depth < 16; current = current.getCause(), depth++) {
            if (current instanceof java.sql.SQLTimeoutException) {
                return true;
            }
            if (current instanceof SQLException sqlEx) {
                if (isTimeoutSqlException(sqlEx)) {
                    return true;
                }
                SQLException next = sqlEx.getNextException();
                for (int nextDepth = 0; next != null && next != sqlEx && nextDepth < 8; next = next.getNextException(), nextDepth++) {
                    if (isTimeoutSqlException(next)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isTimeoutSqlException(SQLException sqlEx) {
        if (sqlEx instanceof java.sql.SQLTimeoutException) {
            return true;
        }
        String state = sqlEx.getSQLState();
        if ("57014".equals(state) || "HYT00".equals(state) || "HYT01".equals(state)) {
            return true;
        }
        String message = sqlEx.getMessage();
        if (message != null) {
            String lower = message.toLowerCase(java.util.Locale.ROOT);
            return lower.contains("canceling statement due to")
                    || lower.contains("statement timeout")
                    || lower.contains("query timeout")
                    || lower.contains("timed out");
        }
        return false;
    }

    /**
     * Prepares a guarded read-only PreparedStatement with timeout and streaming fetch hint.
     */
    public static PreparedStatement prepareRead(Connection connection, String sql, int timeoutSeconds) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        applyTimeout(statement, timeoutSeconds > 0 ? timeoutSeconds : DEFAULT_QUERY_TIMEOUT_SECONDS);
        try {
            statement.setFetchSize(DEFAULT_FETCH_SIZE);
        }
        catch (SQLException ignored) {
            // Some drivers reject positive fetch sizes when autocommit=true; safe to ignore.
        }
        return statement;
    }

    public static PreparedStatement prepareRead(Connection connection, String sql) throws SQLException {
        return prepareRead(connection, sql, DEFAULT_QUERY_TIMEOUT_SECONDS);
    }

    /**
     * Prepares a forward-only, read-only statement with an explicit fetch size for server-side cursor
     * streaming. On PostgreSQL (pgjdbc), callers should wrap execution in {@link #beginStreamingRead(Connection)}
     * or {@link #withStreamingRead(Connection, SqlFunction)} so {@code autoCommit} is {@code false} while the
     * cursor is open; otherwise pgjdbc silently buffers the entire result set in memory.
     */
    public static PreparedStatement prepareStreamingRead(Connection connection, String sql, int timeoutSeconds, int fetchSize) throws SQLException {
        PreparedStatement statement;
        try {
            statement = connection.prepareStatement(sql, java.sql.ResultSet.TYPE_FORWARD_ONLY, java.sql.ResultSet.CONCUR_READ_ONLY);
        }
        catch (SQLFeatureNotSupportedException unsupported) {
            statement = connection.prepareStatement(sql);
        }
        if (timeoutSeconds > 0) {
            applyTimeout(statement, timeoutSeconds);
        }
        int resolvedFetch = fetchSize > 0 ? fetchSize : DEFAULT_FETCH_SIZE;
        try {
            statement.setFetchSize(resolvedFetch);
        }
        catch (SQLException ignored) {
            // Driver rejected fetch size hint; continue safely.
        }
        return statement;
    }

    public static PreparedStatement prepareStreamingRead(Connection connection, String sql, int timeoutSeconds) throws SQLException {
        return prepareStreamingRead(connection, sql, timeoutSeconds, DEFAULT_FETCH_SIZE);
    }

    /**
     * Enters a pgjdbc-compatible streaming cursor scope by disabling {@code autoCommit} when it was enabled.
     * Closing the returned {@link StreamingScope} ends the read transaction cleanly and restores the previous
     * {@code autoCommit} setting so the connection never leaks an open transaction back to HikariCP.
     */
    public static StreamingScope beginStreamingRead(Connection connection) throws SQLException {
        if (connection == null) {
            return new StreamingScope(null, false);
        }
        boolean previousAutoCommit = connection.getAutoCommit();
        if (previousAutoCommit) {
            connection.setAutoCommit(false);
        }
        return new StreamingScope(connection, previousAutoCommit);
    }

    /**
     * Runs {@code work} inside a {@link #beginStreamingRead(Connection)} scope so pgjdbc honours
     * {@link Statement#setFetchSize(int)} via server-side portal cursors and restores {@code autoCommit} on exit.
     */
    public static <T> T withStreamingRead(Connection connection, SqlFunction<T> work) throws SQLException {
        try (StreamingScope ignored = beginStreamingRead(connection)) {
            return work.execute(connection);
        }
    }

    @FunctionalInterface
    public interface SqlFunction<T> {
        T execute(Connection connection) throws SQLException;
    }

    public static final class StreamingScope implements AutoCloseable {
        private final Connection connection;
        private final boolean restoreAutoCommit;
        private boolean closed;

        private StreamingScope(Connection connection, boolean restoreAutoCommit) {
            this.connection = connection;
            this.restoreAutoCommit = restoreAutoCommit;
        }

        @Override
        public void close() throws SQLException {
            if (closed || connection == null || !restoreAutoCommit) {
                closed = true;
                return;
            }
            closed = true;
            if (connection.isClosed()) {
                return;
            }
            SQLException failure = null;
            try {
                connection.commit();
            }
            catch (SQLException commitError) {
                failure = commitError;
                try {
                    connection.rollback();
                }
                catch (SQLException rollbackError) {
                    failure.addSuppressed(rollbackError);
                }
            }
            finally {
                try {
                    connection.setAutoCommit(true);
                }
                catch (SQLException restoreError) {
                    if (failure == null) {
                        failure = restoreError;
                    }
                    else {
                        failure.addSuppressed(restoreError);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    public static RowBudget newRowBudget(int maxRows, long maxEstimatedBytes) {
        return new RowBudget(maxRows, maxEstimatedBytes);
    }

    public static RowBudget newApiRowBudget() {
        return new RowBudget(DEFAULT_API_MAX_ROWS, DEFAULT_MAX_BYTES);
    }

    public static RowBudget newLookupRowBudget() {
        return new RowBudget(DEFAULT_LOOKUP_MAX_ROWS, DEFAULT_MAX_BYTES);
    }

    public static int activeQueries() {
        return ACTIVE_QUERIES.get();
    }

    public static long rejectedQueries() {
        return REJECTED_QUERIES.get();
    }

    public static long truncatedQueries() {
        return TRUNCATED_QUERIES.get();
    }

    public static int maxConcurrentQueries() {
        return maxConcurrentQueries;
    }

    public static void configureMaxConcurrentQueriesForTesting(int limit) {
        int clamped = Math.max(1, limit);
        maxConcurrentQueries = clamped;
        readPermits = new Semaphore(clamped, true);
        ACTIVE_QUERIES.set(0);
    }

    public static void resetForTesting() {
        maxConcurrentQueries = computeDefaultMaxConcurrentQueries();
        readPermits = new Semaphore(maxConcurrentQueries, true);
        ACTIVE_QUERIES.set(0);
        REJECTED_QUERIES.set(0);
        TRUNCATED_QUERIES.set(0);
    }

    public static final class Permit implements AutoCloseable {
        private final Semaphore semaphore;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private Permit(Semaphore semaphore) {
            this.semaphore = semaphore;
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                ACTIVE_QUERIES.decrementAndGet();
                semaphore.release();
            }
        }
    }

    public static final class RowBudget {
        private final int maxRows;
        private final long maxEstimatedBytes;
        private int rowsConsumed;
        private long bytesConsumed;
        private boolean truncated;

        private RowBudget(int maxRows, long maxEstimatedBytes) {
            this.maxRows = Math.max(1, maxRows);
            this.maxEstimatedBytes = Math.max(1024L, maxEstimatedBytes);
        }

        /**
         * Attempts to consume one row with the given estimated heap byte footprint.
         *
         * @return {@code true} if within budget; {@code false} if the query should stop streaming
         */
        public boolean tryConsumeRow(int estimatedRowBytes) {
            int safeBytes = Math.max(64, estimatedRowBytes);
            if (rowsConsumed >= maxRows || (bytesConsumed + safeBytes) > maxEstimatedBytes) {
                if (!truncated) {
                    truncated = true;
                    TRUNCATED_QUERIES.incrementAndGet();
                }
                return false;
            }
            rowsConsumed++;
            bytesConsumed += safeBytes;
            return true;
        }

        public int rowsConsumed() {
            return rowsConsumed;
        }

        public long bytesConsumed() {
            return bytesConsumed;
        }

        public boolean isTruncated() {
            return truncated;
        }

        public int maxRows() {
            return maxRows;
        }

        public long maxEstimatedBytes() {
            return maxEstimatedBytes;
        }
    }

    public static final class QueryBusyException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public QueryBusyException(String message) {
            super(message);
        }
    }
}
