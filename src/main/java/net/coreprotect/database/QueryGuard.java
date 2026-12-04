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
