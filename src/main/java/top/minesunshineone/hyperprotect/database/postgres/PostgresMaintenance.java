package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Logger;

import net.coreprotect.database.DatabaseType;

/**
 * Runtime diagnostics and maintenance helpers for PostgreSQL 17 and TimescaleDB deployments.
 *
 * <p>On startup, inspects {@code max_locks_per_transaction}, {@code max_connections},
 * TimescaleDB chunk count, {@code jit}, {@code shared_buffers}, and {@code timescaledb.enable_chunk_skipping}
 * to log concise, actionable tuning hints derived from {@link PostgresTuningGenerator}.
 */
public final class PostgresMaintenance {

    private static final Logger LOGGER = Logger.getLogger("HyperProtect");

    /** Absolute minimum safe {@code max_locks_per_transaction} on TimescaleDB hypertables. */
    public static final int MIN_SAFE_MAX_LOCKS_PER_TRANSACTION = 512;

    /** Default production recommendation for TimescaleDB deployments (<= 1024 chunks). */
    public static final int DEFAULT_RECOMMENDED_MAX_LOCKS_PER_TRANSACTION = 4096;

    /**
     * Conservative shared memory bytes per lock slot in PostgreSQL 17 (64-bit):
     * {@code LOCK} (~136 B) + 2×{@code PROCLOCK} (~128 B) + hash entries &amp; overhead (~86 B) ≈ 350 B.
     */
    public static final long ESTIMATED_BYTES_PER_LOCK_SLOT = 350L;

    /** Minimum recommended {@code shared_buffers} before logging a startup tuning hint (256 MiB). */
    public static final long MIN_RECOMMENDED_SHARED_BUFFERS_BYTES = 256L * PostgresTuningGenerator.MIB;

    /**
     * Snapshot of live PostgreSQL / TimescaleDB startup settings and actionable tuning hints
     * produced via {@link PostgresTuningGenerator}.
     */
    public record StartupTuningDiagnostics(
            DatabaseType effectiveMode,
            String jitSetting,
            String chunkSkippingSetting,
            Integer maxLocksPerTransaction,
            Long sharedBuffersBytes,
            PostgresTuningGenerator.TuningRecommendation recommendation,
            List<String> hints) {

        public boolean hasHints() {
            return hints != null && !hints.isEmpty();
        }
    }

    /**
     * Diagnostic snapshot of PostgreSQL's shared lock table capacity relative to TimescaleDB chunks.
     */
    public record LockCapacityDiagnostic(
            int maxLocksPerTransaction,
            int maxConnections,
            long chunkCount,
            int requiredMinimum,
            int recommendedMaxLocks,
            long estimatedRecommendedShmemMiB,
            boolean insufficient) {

        public String toWarningMessage() {
            return String.format(
                    "WARNING: PostgreSQL max_locks_per_transaction = %d is too low "
                            + "(TimescaleDB currently has %d chunks; safe minimum is at least %d). "
                            + "Queries spanning many chunks (such as /hp near or /hp l) may fail with "
                            + "'out of shared memory: You might need to increase max_locks_per_transaction'. "
                            + "Set max_locks_per_transaction = %d in postgresql.conf (or conf.d/99-hyperprotect.conf) "
                            + "(~%d MiB estimated shared memory for max_connections = %d) and restart PostgreSQL.",
                    maxLocksPerTransaction,
                    chunkCount,
                    requiredMinimum,
                    recommendedMaxLocks,
                    estimatedRecommendedShmemMiB,
                    maxConnections);
        }

        /**
         * @deprecated Use {@link #toWarningMessage()} instead.
         */
        @Deprecated
        public String toChineseWarning() {
            return toWarningMessage();
        }
    }

    private PostgresMaintenance() {
        throw new IllegalStateException("Maintenance utility class");
    }

    /**
     * Evaluates whether {@code max_locks_per_transaction} is sufficient for the given chunk count.
     *
     * <p>Triggers a warning if {@code maxLocksPerTransaction < 512} or
     * {@code maxLocksPerTransaction < 2 * chunkCount}.
     */
    public static LockCapacityDiagnostic evaluateLockCapacity(
            int maxLocksPerTransaction,
            int maxConnections,
            long chunkCount) {
        long safeChunks = Math.max(0L, chunkCount);
        int safeConnections = Math.max(1, maxConnections);
        int requiredMin = (int) Math.min(
                Integer.MAX_VALUE,
                Math.max(MIN_SAFE_MAX_LOCKS_PER_TRANSACTION, safeChunks * 2L));
        int recommended = recommendedMaxLocksPerTransaction(safeChunks);
        long shmemMiB = estimateLockTableShmemMiB(recommended, safeConnections);
        boolean insufficient = maxLocksPerTransaction < requiredMin;
        return new LockCapacityDiagnostic(
                maxLocksPerTransaction,
                safeConnections,
                safeChunks,
                requiredMin,
                recommended,
                shmemMiB,
                insufficient);
    }

    /**
     * Returns the recommended {@code max_locks_per_transaction} setting for a TimescaleDB server
     * holding {@code chunkCount} hypertable chunks (minimum {@value #DEFAULT_RECOMMENDED_MAX_LOCKS_PER_TRANSACTION};
     * steps up to 8192+ once {@code chunkCount > 2048}).
     */
    public static int recommendedMaxLocksPerTransaction(long chunkCount) {
        long safeChunks = Math.max(0L, chunkCount);
        long target = Math.max(DEFAULT_RECOMMENDED_MAX_LOCKS_PER_TRANSACTION, safeChunks * 2L);
        int tier = DEFAULT_RECOMMENDED_MAX_LOCKS_PER_TRANSACTION;
        while (tier < target && tier < 65_536) {
            tier <<= 1;
        }
        return tier;
    }

    /**
     * Estimates PostgreSQL 17 shared lock table memory footprint in MiB using nominal
     * {@code max_locks_per_transaction * max_connections} slots (plus typical ~38 background worker slots).
     */
    public static long estimateLockTableShmemMiB(int maxLocksPerTransaction, int maxConnections) {
        long effectiveBackends = Math.max(1L, maxConnections) + 38L;
        long totalBytes = (long) Math.max(1, maxLocksPerTransaction) * effectiveBackends * ESTIMATED_BYTES_PER_LOCK_SLOT;
        return Math.max(1L, (totalBytes + (1024L * 1024L - 1L)) / (1024L * 1024L));
    }

    /**
     * Queries the live PostgreSQL/TimescaleDB server for {@code max_locks_per_transaction},
     * {@code max_connections}, and total chunks in {@code current_schema()}, logging a clear
     * warning if lock capacity is insufficient.
     *
     * <p>Never throws on missing permissions or mocked connections; uses a {@code SAVEPOINT}
     * when {@code autoCommit == false} so diagnostic errors never poison an active transaction.
     *
     * @return the diagnostic result, or {@code null} if {@code SHOW max_locks_per_transaction} could not be read
     */
    public static LockCapacityDiagnostic checkTimescaleLockCapacity(Connection connection) {
        return checkTimescaleLockCapacity(connection, LOGGER);
    }

    static LockCapacityDiagnostic checkTimescaleLockCapacity(Connection connection, Logger logger) {
        Objects.requireNonNull(connection, "connection");
        Logger targetLogger = logger != null ? logger : LOGGER;

        Integer maxLocks = queryIntSetting(connection, "SHOW max_locks_per_transaction");
        if (maxLocks == null || maxLocks <= 0) {
            return null;
        }
        Integer maxConnections = queryIntSetting(connection, "SHOW max_connections");
        if (maxConnections == null || maxConnections <= 0) return null;
        Long chunkCount = queryChunkCount(connection);
        if (chunkCount == null) return null; // No reliable capacity estimate; never authorize maintenance.

        LockCapacityDiagnostic diagnostic = evaluateLockCapacity(maxLocks, maxConnections, chunkCount);
        if (diagnostic.insufficient()) {
            targetLogger.warning(diagnostic.toWarningMessage());
        }
        return diagnostic;
    }

    /**
     * Inspects key live PostgreSQL / TimescaleDB settings at startup ({@code jit}, {@code shared_buffers},
     * {@code max_locks_per_transaction}, and {@code timescaledb.enable_chunk_skipping} in TimescaleDB mode)
     * and logs concise actionable tuning hints using {@link PostgresTuningGenerator}.
     *
     * <p>Never throws on missing permissions or mocked connections; uses {@code SAVEPOINT} protection
     * whenever {@code autoCommit == false}.
     */
    public static StartupTuningDiagnostics checkStartupTuningDiagnostics(Connection connection, DatabaseType effectiveMode) {
        return checkStartupTuningDiagnostics(connection, effectiveMode, LOGGER);
    }

    static StartupTuningDiagnostics checkStartupTuningDiagnostics(
            Connection connection,
            DatabaseType effectiveMode,
            Logger logger) {
        return checkStartupTuningDiagnostics(connection, effectiveMode, logger, false);
    }

    static StartupTuningDiagnostics checkStartupTuningDiagnostics(Connection connection, DatabaseType effectiveMode,
            Logger logger, boolean chunkSkippingVerified) {
        Objects.requireNonNull(connection, "connection");
        DatabaseType resolvedMode = (effectiveMode != null && effectiveMode.isPostgreSQL())
                ? effectiveMode
                : DatabaseType.POSTGRESQL;
        Logger targetLogger = logger != null ? logger : LOGGER;

        Map<String, String> settings = querySettingsBatch(connection,
                resolvedMode.isTimescaleDB()
                        ? "'jit','shared_buffers','max_locks_per_transaction','timescaledb.enable_chunk_skipping'"
                        : "'jit','shared_buffers','max_locks_per_transaction'");
        String jit = settings != null ? settings.get("jit") : queryStringSetting(connection, "SHOW jit");
        String rawSharedBuffers = settings != null ? settings.get("shared_buffers") : queryStringSetting(connection, "SHOW shared_buffers");
        Long sharedBuffersBytes = PostgresTuningGenerator.parsePostgresSizeBytes(rawSharedBuffers);
        Integer maxLocks = settings != null
                ? parseOptionalInt(settings.get("max_locks_per_transaction"))
                : queryIntSetting(connection, "SHOW max_locks_per_transaction");
        String chunkSkipping = resolvedMode.isTimescaleDB()
                ? (settings != null ? settings.get("timescaledb.enable_chunk_skipping") : queryStringSetting(connection, "SHOW timescaledb.enable_chunk_skipping"))
                : null;

        long estimatedBudgetBytes = (sharedBuffersBytes != null && sharedBuffersBytes >= 512L * PostgresTuningGenerator.MIB)
                ? Math.max(4L * PostgresTuningGenerator.GIB, sharedBuffersBytes * 3L)
                : 4L * PostgresTuningGenerator.GIB;
        int cores = Math.max(2, Runtime.getRuntime().availableProcessors());
        PostgresTuningGenerator.TuningRecommendation rec =
                PostgresTuningGenerator.compute(estimatedBudgetBytes, cores, resolvedMode);

        List<String> hints = new ArrayList<>(4);
        if (jit != null && "on".equalsIgnoreCase(jit.trim())) {
            hints.add("jit = on for this session (HyperProtect lookup connections already set jit = off)");
        }
        if (resolvedMode.isTimescaleDB() && chunkSkipping != null && "off".equalsIgnoreCase(chunkSkipping.trim())) {
            hints.add("timescaledb.enable_chunk_skipping = off by default (plugin sessions use the startup verification result; check missing statistics before enabling it for other clients)");
        }
        if (sharedBuffersBytes != null && sharedBuffersBytes < MIN_RECOMMENDED_SHARED_BUFFERS_BYTES) {
            hints.add("shared_buffers = " + rawSharedBuffers.trim()
                    + " is low (recommended >= " + PostgresTuningGenerator.formatPostgresSize(rec.sharedBuffersBytes()) + ")");
        }
        if (maxLocks != null && maxLocks > 0 && maxLocks < MIN_SAFE_MAX_LOCKS_PER_TRANSACTION) {
            hints.add("max_locks_per_transaction = " + maxLocks
                    + " (recommended >= " + rec.recommendedMaxLocksPerTransaction() + ")");
        }

        List<String> immutableHints = List.copyOf(hints);
        if (!immutableHints.isEmpty()) {
            targetLogger.warning("PostgreSQL startup tuning hints: " + String.join("; ", immutableHints)
                    + ". " + rec.toConciseStartupHint(chunkSkippingVerified));
        }
        return new StartupTuningDiagnostics(
                resolvedMode,
                jit,
                chunkSkipping,
                maxLocks,
                sharedBuffersBytes,
                rec,
                immutableHints);
    }

    private static Integer parseOptionalInt(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        }
        catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Map<String, String> querySettingsBatch(Connection connection, String quotedNameList) {
        // For timescaledb.enable_chunk_skipping, prefer reset_val from pg_settings so session-level
        // SET timescaledb.enable_chunk_skipping = on during schema init does not mask a server default of off.
        String sql = "SELECT name, "
                + "CASE WHEN name = 'timescaledb.enable_chunk_skipping' "
                + "THEN COALESCE(NULLIF(reset_val, ''), setting) ELSE current_setting(name, true) END "
                + "FROM pg_settings WHERE name = ANY (ARRAY[" + quotedNameList + "])";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            Map<String, String> result = null;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                if (rs != null) {
                    result = new HashMap<>();
                    while (rs.next()) {
                        String name = rs.getString(1);
                        String value = rs.getString(2);
                        if (name != null && value != null && !value.isBlank()) {
                            result.put(name.trim(), value.trim());
                        }
                    }
                }
            }
            releaseQuietly(connection, savepoint);
            return (result != null && !result.isEmpty()) ? result : null;
        }
        catch (SQLException ignored) {
            rollbackAndReleaseQuietly(connection, savepoint);
            return null;
        }
    }

    private static String queryStringSetting(Connection connection, String sql) {
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                String value = null;
                if (rs != null && rs.next()) {
                    String raw = rs.getString(1);
                    if (raw != null && !raw.isBlank()) {
                        value = raw.trim();
                    }
                }
                releaseQuietly(connection, savepoint);
                return value;
            }
        }
        catch (SQLException ignored) {
            rollbackAndReleaseQuietly(connection, savepoint);
        }
        return null;
    }

    private static Integer queryIntSetting(Connection connection, String sql) {
        String raw = queryStringSetting(connection, sql);
        if (raw == null) {
            return null;
        }
        try {
            return Integer.parseInt(raw);
        }
        catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Long queryChunkCount(Connection connection) {
        String sql = "SELECT COUNT(*) FROM timescaledb_information.chunks WHERE hypertable_schema = current_schema()";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                Long count = rs != null && rs.next() ? rs.getLong(1) : null;
                if (count != null && (rs.wasNull() || count < 0)) count = null;
                releaseQuietly(connection, savepoint);
                return count;
            }
        }
        catch (SQLException ignored) {
            rollbackAndReleaseQuietly(connection, savepoint);
        }
        return null;
    }

    private static void releaseQuietly(Connection connection, Savepoint savepoint) {
        if (savepoint != null) {
            try {
                connection.releaseSavepoint(savepoint);
            }
            catch (SQLException ignored) {
            }
        }
    }

    private static void rollbackAndReleaseQuietly(Connection connection, Savepoint savepoint) {
        if (savepoint != null) {
            try {
                connection.rollback(savepoint);
                connection.releaseSavepoint(savepoint);
            }
            catch (SQLException ignored) {
            }
        }
    }
}
