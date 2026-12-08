package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Client-side Hi-Lo sequence allocator backed by PostgreSQL {@code SEQUENCE ... INCREMENT BY 1000}.
 *
 * <p>Each {@code nextval(sequenceName)} call reserves a contiguous block of {@link #increment} IDs
 * ({@code [hi - increment + 1, hi]}), reducing sequence round-trips by 1000x and allowing
 * {@code COPY ... FROM STDIN (FORMAT BINARY)} to write explicit {@code rowid} values client-side
 * without server-side per-row default evaluation.
 */
public final class PostgresHiLoSequence {

    public static final int DEFAULT_INCREMENT = 1000;

    @FunctionalInterface
    public interface NextValFetcher {
        long fetchNextVal(String sequenceName) throws SQLException;
    }

    private final int increment;
    private final ConcurrentHashMap<String, RangeAllocator> allocators = new ConcurrentHashMap<>();

    public PostgresHiLoSequence() {
        this(DEFAULT_INCREMENT);
    }

    public PostgresHiLoSequence(int increment) {
        if (increment < 1) {
            throw new IllegalArgumentException("increment must be >= 1");
        }
        this.increment = increment;
    }

    public int increment() {
        return increment;
    }

    public static String sequenceName(String prefix, String tableName) {
        return PostgresSchema.validatePrefix(prefix) + tableName + "_rowid_seq";
    }

    /**
     * Allocates the next unique monotonic ID for {@code sequenceName} using {@code connection} when refilling.
     */
    public long nextId(Connection connection, String sequenceName) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(sequenceName, "sequenceName");
        RangeAllocator allocator = allocators.get(sequenceName);
        if (allocator == null) {
            allocator = allocators.computeIfAbsent(sequenceName, ignored -> new RangeAllocator());
        }
        return allocator.next(sequenceName, increment, connection);
    }

    /**
     * Allocates the next unique monotonic ID for {@code sequenceName} using a custom {@link NextValFetcher}.
     */
    public long nextId(String sequenceName, NextValFetcher fetcher) throws SQLException {
        Objects.requireNonNull(sequenceName, "sequenceName");
        Objects.requireNonNull(fetcher, "fetcher");
        RangeAllocator allocator = allocators.get(sequenceName);
        if (allocator == null) {
            allocator = allocators.computeIfAbsent(sequenceName, ignored -> new RangeAllocator());
        }
        return allocator.next(sequenceName, increment, fetcher);
    }

    /**
     * Pre-allocates {@code count} IDs in bulk, returning an array of allocated IDs.
     */
    public long[] nextBatch(Connection connection, String sequenceName, int count) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        return nextBatch(sequenceName, count, seq -> queryNextVal(connection, seq));
    }

    public long[] nextBatch(String sequenceName, int count, NextValFetcher fetcher) throws SQLException {
        if (count < 0) {
            throw new IllegalArgumentException("count must be >= 0");
        }
        long[] ids = new long[count];
        for (int i = 0; i < count; i++) {
            ids[i] = nextId(sequenceName, fetcher);
        }
        return ids;
    }

    public void reset() {
        allocators.clear();
    }

    private static long queryNextVal(Connection connection, String sequenceName) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT nextval(?)")) {
            ps.setString(1, sequenceName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs != null && rs.next()) {
                    return rs.getLong(1);
                }
            }
        }
        throw new SQLException("PostgreSQL sequence did not return a value: " + sequenceName);
    }

    private static final class RangeAllocator {
        private long nextValue = 0L;
        private long upperBound = -1L;

        synchronized long next(String sequenceName, int increment, Connection connection) throws SQLException {
            if (nextValue > upperBound) {
                long hi = queryNextVal(connection, sequenceName);
                long low = hi - increment + 1L;
                if (low < 1L) {
                    low = 1L;
                }
                nextValue = low;
                upperBound = hi;
            }
            return nextValue++;
        }

        synchronized long next(String sequenceName, int increment, NextValFetcher fetcher) throws SQLException {
            if (nextValue > upperBound) {
                long hi = fetcher.fetchNextVal(sequenceName);
                long low = hi - increment + 1L;
                if (low < 1L) {
                    low = 1L;
                }
                nextValue = low;
                upperBound = hi;
            }
            return nextValue++;
        }
    }
}
