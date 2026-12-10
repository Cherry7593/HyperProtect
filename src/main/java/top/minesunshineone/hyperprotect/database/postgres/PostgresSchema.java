package top.minesunshineone.hyperprotect.database.postgres;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.language.Phrase;

/**
 * Complete PostgreSQL 17 and PostgreSQL 17 + TimescaleDB DDL schema builder, version-gated initializer,
 * and idempotent plugin-upgrade migrator.
 *
 * <p>Supports two modes:
 * <ul>
 *   <li>{@link DatabaseType#POSTGRESQL}: Native PG 17 declarative {@code PARTITION BY RANGE (time)}
 *       with 24h partitions for {@code block}, 3d partitions for {@code container}/{@code item},
 *       and 7d partitions for lower-volume event tables ({@code entity_container}, {@code chat}, {@code command},
 *       {@code session}, {@code sign}, {@code entity_interaction}).</li>
 *   <li>{@link DatabaseType#POSTGRESQL_TIMESCALEDB}: Automatically attempts best-effort enablement of
 *       {@code timescaledb} (parsing SemVer {@code extversion}) and {@code pg_trgm}, gracefully falling back
 *       with localized warnings to native PG 17 partitioning if {@code timescaledb} is unavailable or native
 *       PG 17 partitioned tables already exist, configures hypertables with {@code by_range('time', chunkSeconds)},
 *       128×128 spatial grid segmentation ({@code grid_x = x >> 7}, {@code grid_z = z >> 7}),
 *       version-gated chunk skipping (&ge; 2.17.1), Hypercore columnstore {@code sparse_index} (&ge; 2.22.0,
 *       with composite multi-column bloom on &ge; 2.26.0), and automatic compression policies.</li>
 * </ul>
 *
 * <p>All event tables are 100% Append-Only in PostgreSQL/TimescaleDB mode; rollback state mutations are stored in
 * {@code <prefix>rollback_state} ({@link PostgresRollbackState}).
 */
public final class PostgresSchema {

    private static final Logger LOGGER = Logger.getLogger("HyperProtect");

    public static final long DEFAULT_LARGE_CHUNK_SECONDS = 86_400L; // 24 hours (block)
    public static final long DEFAULT_MEDIUM_CHUNK_SECONDS = 259_200L; // 3 days (container, item)
    public static final long DEFAULT_SMALL_CHUNK_SECONDS = 604_800L; // 7 days (entity_container & low-volume tables)
    public static final long DEFAULT_COMPRESS_AFTER_SECONDS = 43_200L; // 12 hours
    public static final int DEFAULT_PARTITION_PRECREATE_DAYS = 7;

    /** Minimum TimescaleDB SemVer supporting {@code enable_chunk_skipping}. */
    public static final TimescaleVersion CHUNK_SKIPPING_MIN_VERSION = new TimescaleVersion(2, 17, 1);
    /** Minimum TimescaleDB SemVer supporting online index creation on compressed hypertables. */
    public static final TimescaleVersion COMPRESSED_INDEX_MIN_VERSION = new TimescaleVersion(2, 18, 0);
    /** Minimum TimescaleDB SemVer supporting {@code timescaledb.sparse_index}. */
    public static final TimescaleVersion SPARSE_INDEX_MIN_VERSION = new TimescaleVersion(2, 22, 0);
    /** Minimum TimescaleDB SemVer supporting multi-column composite {@code bloom(col1, col2)} sparse indexes. */
    public static final TimescaleVersion COMPOSITE_BLOOM_MIN_VERSION = new TimescaleVersion(2, 26, 0);

    public static final String MIGRATION_BLOCK_CHUNK_24H = "pg_opt_v1_block_chunk_24h";
    public static final String MIGRATION_DROP_ROWID_IDX = "pg_opt_v1_drop_rowid_idx";
    public static final String MIGRATION_RESTORE_BLOCK_ROWID_IDX = "pg_opt_v1_restore_block_rowid_idx";
    public static final String MIGRATION_SKULL_PROFILE_IDX = "pg_opt_v1_skull_profile_idx";
    public static final String MIGRATION_GRID_COVERING_IDX = "pg_opt_v1_grid_covering_idx";
    public static final String MIGRATION_TRGM_MESSAGE_IDX = "pg_opt_v1_trgm_message_idx";
    public static final String MIGRATION_STORAGE_PARAMS_AND_STATS = "pg_opt_v1_storage_params_and_stats";

    public static final String APPEND_ONLY_STORAGE_PARAMS =
            "fillfactor = 100, autovacuum_vacuum_insert_scale_factor = 0.02, autovacuum_vacuum_insert_threshold = 10000";
    public static final String MUTABLE_OLTP_STORAGE_PARAMS =
            "fillfactor = 85, autovacuum_vacuum_scale_factor = 0.05, autovacuum_analyze_scale_factor = 0.02";

    public static final List<String> ROWID_INDEX_DROP_TABLES = List.of(
            "container", "entity_container", "item", "sign", "entity_interaction");

    public static final List<String> LARGE_EVENT_TABLES = List.of("block", "container", "item", "entity_container");
    public static final List<String> SMALL_EVENT_TABLES = List.of("chat", "command", "session", "sign", "entity_interaction");
    public static final List<String> ALL_EVENT_TABLES = List.of(
            "block", "container", "item", "entity_container", "chat", "command", "session", "sign", "entity_interaction");
    public static final List<String> DEDUP_TABLES = List.of("blockstate_map", "item_meta_map", "skull_profile_map");

    /**
     * Parsed TimescaleDB SemVer ({@code major.minor.patch}) read from {@code pg_extension.extversion}.
     */
    public record TimescaleVersion(int major, int minor, int patch) implements Comparable<TimescaleVersion> {

        @Override
        public int compareTo(TimescaleVersion other) {
            Objects.requireNonNull(other, "other");
            int cmp = Integer.compare(this.major, other.major);
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(this.minor, other.minor);
            if (cmp != 0) {
                return cmp;
            }
            return Integer.compare(this.patch, other.patch);
        }

        public boolean isAtLeast(TimescaleVersion minimum) {
            return compareTo(minimum) >= 0;
        }

        public boolean isAtLeast(int minMajor, int minMinor, int minPatch) {
            return isAtLeast(new TimescaleVersion(minMajor, minMinor, minPatch));
        }

        /**
         * Parses a TimescaleDB {@code extversion} string (e.g. {@code "2.17.1"}, {@code "2.22.0"}, {@code "2.26.1-dev"}).
         * Returns {@code null} when null, blank, or unparseable.
         */
        public static TimescaleVersion parse(String raw) {
            if (raw == null) {
                return null;
            }
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            int suffixStart = trimmed.length();
            for (int i = 0; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if (c == '-' || c == '+' || Character.isWhitespace(c)) {
                    suffixStart = i;
                    break;
                }
            }
            String core = trimmed.substring(0, suffixStart);
            String[] parts = core.split("\\.");
            if (parts.length < 1 || parts.length > 4) {
                return null;
            }
            try {
                int major = Integer.parseInt(parts[0]);
                int minor = parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
                int patch = parts.length >= 3 ? Integer.parseInt(parts[2]) : 0;
                if (major < 0 || minor < 0 || patch < 0) {
                    return null;
                }
                return new TimescaleVersion(major, minor, patch);
            }
            catch (NumberFormatException ignored) {
                return null;
            }
        }

        @Override
        public String toString() {
            return major + "." + minor + "." + patch;
        }
    }

    private static final DateTimeFormatter PARTITION_SUFFIX_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmm").withZone(ZoneOffset.UTC);

    /**
     * Per-table runtime tracker for existing PostgreSQL / TimescaleDB tables whose {@code y} column
     * is still legacy {@code SMALLINT} (for example, compressed TimescaleDB hypertables awaiting offline
     * maintenance). Keyed by lowercase {@code <prefix><table>}; absent or {@code false} means {@code INTEGER}.
     */
    private static final ConcurrentHashMap<String, Boolean> LEGACY_SMALLINT_Y_TABLES = new ConcurrentHashMap<>();

    public static boolean usesLegacySmallIntY(String prefix, String table) {
        if (LEGACY_SMALLINT_Y_TABLES.isEmpty() || table == null || table.isEmpty()) {
            return false;
        }
        String key = (validatePrefix(prefix) + table).toLowerCase(Locale.ROOT);
        return Boolean.TRUE.equals(LEGACY_SMALLINT_Y_TABLES.get(key));
    }

    public static short clampSmallInt(int value) {
        if (value < Short.MIN_VALUE) {
            return Short.MIN_VALUE;
        }
        if (value > Short.MAX_VALUE) {
            return Short.MAX_VALUE;
        }
        return (short) value;
    }

    public static int adaptYCoordinate(String prefix, String table, int y) {
        return usesLegacySmallIntY(prefix, table) ? clampSmallInt(y) : y;
    }

    static void setLegacySmallIntYForTesting(String prefix, String table, boolean legacySmallInt) {
        String key = (validatePrefix(prefix) + table).toLowerCase(Locale.ROOT);
        if (legacySmallInt) {
            LEGACY_SMALLINT_Y_TABLES.put(key, Boolean.TRUE);
        }
        else {
            LEGACY_SMALLINT_Y_TABLES.remove(key);
        }
    }

    static void clearLegacySmallIntYCacheForTesting() {
        LEGACY_SMALLINT_Y_TABLES.clear();
    }

    static void refreshLegacySmallIntYTables(Connection connection, String prefix) {
        String safePrefix = validatePrefix(prefix);
        Set<String> legacy = findLegacySmallIntYTables(connection, safePrefix);
        if (legacy != null) {
            recordLegacySmallIntYTables(safePrefix, legacy);
        }
    }

    private static void recordLegacySmallIntYTables(String safePrefix, Set<String> remainingLegacyFullNames) {
        String lowerPrefix = safePrefix.toLowerCase(Locale.ROOT);
        for (String table : ALL_EVENT_TABLES) {
            String full = lowerPrefix + table;
            if (remainingLegacyFullNames.contains(full)) {
                LEGACY_SMALLINT_Y_TABLES.put(full, Boolean.TRUE);
            }
            else {
                LEGACY_SMALLINT_Y_TABLES.put(full, Boolean.FALSE);
            }
        }
    }

    public record SchemaOptions(
            long largeChunkSeconds,
            long smallChunkSeconds,
            long compressAfterSeconds,
            int nativePartitionPrecreateDays,
            boolean createIndexes) {

        public SchemaOptions {
            if (largeChunkSeconds < 3600L) {
                throw new IllegalArgumentException("largeChunkSeconds must be >= 3600 (1h)");
            }
            if (smallChunkSeconds < 86_400L) {
                throw new IllegalArgumentException("smallChunkSeconds must be >= 86400 (1d)");
            }
            if (compressAfterSeconds < 3600L) {
                throw new IllegalArgumentException("compressAfterSeconds must be >= 3600 (1h)");
            }
            if (nativePartitionPrecreateDays < 1 || nativePartitionPrecreateDays > 90) {
                throw new IllegalArgumentException("nativePartitionPrecreateDays must be between 1 and 90");
            }
        }

        public static SchemaOptions defaults(boolean createIndexes) {
            return new SchemaOptions(
                    DEFAULT_LARGE_CHUNK_SECONDS,
                    DEFAULT_SMALL_CHUNK_SECONDS,
                    DEFAULT_COMPRESS_AFTER_SECONDS,
                    DEFAULT_PARTITION_PRECREATE_DAYS,
                    createIndexes);
        }
    }

    public enum FallbackReason {
        NONE,
        EXISTING_NATIVE_PARTITIONS,
        TIMESCALEDB_UNAVAILABLE
    }

    public record InitializationResult(
            DatabaseType requestedMode,
            DatabaseType effectiveMode,
            boolean timescaleExtensionAvailable,
            boolean hypercoreSecondaryIndexSupported,
            int statementsExecuted,
            TimescaleVersion timescaleVersion,
            boolean trgmExtensionAvailable,
            FallbackReason fallbackReason,
            boolean chunkSkippingEnabled) {

        public InitializationResult(DatabaseType requestedMode, DatabaseType effectiveMode,
                boolean timescaleExtensionAvailable, boolean hypercoreSecondaryIndexSupported,
                int statementsExecuted, TimescaleVersion timescaleVersion, boolean trgmExtensionAvailable,
                FallbackReason fallbackReason) {
            this(requestedMode, effectiveMode, timescaleExtensionAvailable, hypercoreSecondaryIndexSupported,
                    statementsExecuted, timescaleVersion, trgmExtensionAvailable, fallbackReason, false);
        }

        public InitializationResult(
                DatabaseType requestedMode,
                DatabaseType effectiveMode,
                boolean timescaleExtensionAvailable,
                boolean hypercoreSecondaryIndexSupported,
                int statementsExecuted) {
            this(requestedMode, effectiveMode, timescaleExtensionAvailable, hypercoreSecondaryIndexSupported,
                    statementsExecuted, null, false,
                    (requestedMode == DatabaseType.POSTGRESQL_TIMESCALEDB && effectiveMode == DatabaseType.POSTGRESQL)
                            ? FallbackReason.TIMESCALEDB_UNAVAILABLE
                            : FallbackReason.NONE);
        }

        public InitializationResult(
                DatabaseType requestedMode,
                DatabaseType effectiveMode,
                boolean timescaleExtensionAvailable,
                boolean hypercoreSecondaryIndexSupported,
                int statementsExecuted,
                TimescaleVersion timescaleVersion,
                boolean trgmExtensionAvailable) {
            this(requestedMode, effectiveMode, timescaleExtensionAvailable, hypercoreSecondaryIndexSupported,
                    statementsExecuted, timescaleVersion, trgmExtensionAvailable,
                    (requestedMode == DatabaseType.POSTGRESQL_TIMESCALEDB && effectiveMode == DatabaseType.POSTGRESQL)
                            ? FallbackReason.EXISTING_NATIVE_PARTITIONS
                            : FallbackReason.NONE);
        }

        public boolean fellBackFromTimescale() {
            return fallbackReason != null && fallbackReason != FallbackReason.NONE;
        }
    }

    private PostgresSchema() {
        throw new IllegalStateException("Schema utility class");
    }

    /**
     * Initializes the complete PostgreSQL / TimescaleDB schema on the given connection.
     */
    public static InitializationResult initialize(Connection connection, String prefix, DatabaseType requestedMode, SchemaOptions options) throws SQLException {
        return initialize(connection, prefix, requestedMode, options, null);
    }

    public static InitializationResult initialize(Connection connection, String prefix, DatabaseType requestedMode,
            SchemaOptions options, Integer configuredHotSeconds) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(requestedMode, "requestedMode");
        Objects.requireNonNull(options, "options");
        if (!requestedMode.isPostgreSQL()) {
            throw new IllegalArgumentException("PostgresSchema only supports PostgreSQL backends, got " + requestedMode);
        }

        String safePrefix = validatePrefix(prefix);
        boolean timescaleAvailable = false;
        TimescaleVersion timescaleVersion = null;
        DatabaseType effectiveMode = requestedMode;
        FallbackReason fallbackReason = FallbackReason.NONE;

        if (requestedMode.isTimescaleDB()) {
            if (hasExistingNativePartitionedEventTables(connection, safePrefix)) {
                fallbackReason = FallbackReason.EXISTING_NATIVE_PARTITIONS;
                LOGGER.warning(Phrase.build(Phrase.STATUS_PG_FALLBACK_WARNING)
                        + " [prefix=" + safePrefix + "; scripts/migrate-pg17-to-timescaledb-step1-prepare.sql & step2-copy.sql; /hp status]");
                effectiveMode = DatabaseType.POSTGRESQL;
            }
            else {
                TimescaleExtensionProbe probe = probeAndEnsureTimescaleExtension(connection);
                timescaleAvailable = probe.available();
                timescaleVersion = probe.version();
                if (!timescaleAvailable) {
                    fallbackReason = FallbackReason.TIMESCALEDB_UNAVAILABLE;
                    LOGGER.warning(Phrase.build(Phrase.STATUS_PG_FALLBACK_MISSING_TS_WARNING)
                            + " Windows: https://docs.timescaledb.cn/self-hosted/latest/install/installation-windows/ | "
                            + "Linux: https://docs.timescaledb.cn/self-hosted/latest/install/installation-linux/ | "
                            + "SQL: CREATE EXTENSION IF NOT EXISTS timescaledb; CREATE EXTENSION IF NOT EXISTS pg_trgm;");
                    effectiveMode = DatabaseType.POSTGRESQL;
                }
                else if (timescaleVersion != null) {
                    LOGGER.info("Detected TimescaleDB extension version " + timescaleVersion);
                }
            }
        }

        int executed = 0;
        boolean hypercoreSupported = false;
        boolean chunkSkippingEnabled = false;
        Set<String> compressedHypertables = Set.of();
        if (effectiveMode.isTimescaleDB()) {
            // Check shared lock capacity BEFORE running hypertable DDL so admins always see
            // the Chinese warning even if max_locks_per_transaction is too low.
            PostgresMaintenance.checkTimescaleLockCapacity(connection);
            compressedHypertables = findCompressedHypertables(connection, safePrefix);
        }

        String trgmOpClass = null;
        boolean lockTimeoutApplied = false;
        // C10: Single catalog snapshot of existing relations/sequences/indexes in current_schema()
        // so warm startups skip no-op CREATE TABLE/SEQUENCE/INDEX IF NOT EXISTS round-trips and
        // avoid acquiring unnecessary ShareLocks across every native partition.
        Set<String> existingRelations = snapshotExistingRelations(connection);
        try (Statement statement = connection.createStatement()) {
            lockTimeoutApplied = optionalDdl(connection, statement, "SET lock_timeout = '5s'");
            Set<IndexTarget> legacyIndexes = options.createIndexes() ? findLegacyTimeIndexes(statement) : Set.of();
            boolean upgradedLegacyY = false;
            for (String ddl : buildCoreDdlStatements(safePrefix, effectiveMode, options)) {
                if (!upgradedLegacyY && ddl.startsWith("CREATE INDEX ")) {
                    executed += upgradeLegacySmallIntYColumns(connection, statement, safePrefix, effectiveMode, compressedHypertables);
                    upgradedLegacyY = true;
                }
                IndexTarget target = parseCreateIndexTarget(ddl);
                if (target != null && ddl.endsWith("time DESC, rowid DESC)") && legacyIndexes.contains(target)) {
                    // One statement: a failed rebuild cannot leave the table without its old index.
                    String upgrade = "DO $upgrade$ BEGIN DROP INDEX " + target.indexName() + "; " + ddl + "; END $upgrade$";
                    if (compressedHypertables.contains(target.tableName())) {
                        LOGGER.warning("Legacy index " + target.indexName() + " retained on compressed hypertable. "
                                + "Enable timescaledb-index-maintenance in a maintenance window or run: " + upgrade + ";");
                    }
                    else if (!effectiveMode.isTimescaleDB()) {
                        statement.execute(upgrade);
                        executed++;
                    }
                    else if (optionalDdl(connection, statement, upgrade)) {
                        executed++;
                    }
                    continue;
                }
                if (existingRelations != null && !existingRelations.isEmpty()) {
                    String existingTarget = parseCreateIfNotExistsTargetName(ddl);
                    if (existingTarget != null && existingRelations.contains(existingTarget)) {
                        continue;
                    }
                }
                if (effectiveMode.isTimescaleDB() && ddl.startsWith("CREATE INDEX ")) {
                    if (executeTimescaleSafeIndexDdl(connection, statement, ddl, compressedHypertables)) {
                        executed++;
                    }
                    continue;
                }
                statement.execute(ddl);
                executed++;
            }
            if (!upgradedLegacyY) {
                executed += upgradeLegacySmallIntYColumns(connection, statement, safePrefix, effectiveMode, compressedHypertables);
            }

            if (options.createIndexes() && trgmOpClass == null && ensureOptionalExtension(connection, statement, "pg_trgm")) {
                trgmOpClass = trgmOperatorClass(connection);
            }
            if (options.createIndexes() && trgmOpClass != null) {
                for (String trgmDdl : buildOptionalTrgmIndexStatements(safePrefix, trgmOpClass)) {
                    if (existingRelations != null && !existingRelations.isEmpty()) {
                        String existingTarget = parseCreateIfNotExistsTargetName(trgmDdl);
                        if (existingTarget != null && existingRelations.contains(existingTarget)) {
                            continue;
                        }
                    }
                    if (effectiveMode.isTimescaleDB()) {
                        if (executeTimescaleSafeIndexDdl(connection, statement, trgmDdl, compressedHypertables)) {
                            executed++;
                        }
                    }
                    else if (optionalDdl(connection, statement, trgmDdl)) {
                        executed++;
                    }
                }
            }

            if (effectiveMode.isTimescaleDB()) {
                for (String tsDdl : buildTimescaleHypertableStatements(safePrefix, options)) {
                    statement.execute(tsDdl);
                    executed++;
                }
                if (options.createIndexes()) {
                    hypercoreSupported = applyHypercoreSecondaryIndexes(connection, statement, safePrefix, timescaleVersion);
                }
                // Existing registrations also affect upgrades that defer index creation.
                chunkSkippingEnabled = applyTimescaleChunkSkipping(connection, statement, safePrefix,
                        timescaleVersion, options.createIndexes());
                HotWindows windows = configuredHotSeconds == null ? new HotWindows(options.compressAfterSeconds(), options.smallChunkSeconds())
                        : HotWindows.resolve(connection, safePrefix, configuredHotSeconds);
                LOGGER.info("TimescaleDB hot window: large=" + windows.large() + "s (managed schedule=" + windows.largeSchedule()
                        + "), small=" + windows.small() + "s (managed schedule=" + windows.smallSchedule() + ")");
                for (String policyDdl : buildTimescaleCompressionPolicyStatements(safePrefix, windows)) {
                    statement.execute(policyDdl);
                    executed++;
                }
            }
            else {
                long nowSeconds = System.currentTimeMillis() / 1000L;
                List<String> nativeStmts = buildNativePartitionStatements(safePrefix, nowSeconds, options);
                if (existingRelations != null && !existingRelations.isEmpty()) {
                    List<String> missing = new ArrayList<>(nativeStmts.size());
                    for (String partDdl : nativeStmts) {
                        String partTarget = parseCreateIfNotExistsTargetName(partDdl);
                        if (partTarget == null || !existingRelations.contains(partTarget)) {
                            missing.add(partDdl);
                        }
                    }
                    nativeStmts = missing;
                }
                executed += executeNativePartitionStatements(connection, statement, nativeStmts);
            }

            executed += runSchemaUpgradeMigrations(
                    connection, statement, safePrefix, effectiveMode, options,
                    timescaleVersion, compressedHypertables, trgmOpClass, false);
        }
        finally {
            if (lockTimeoutApplied) {
                try (Statement resetStmt = connection.createStatement()) {
                    if (resetStmt != null) {
                        optionalDdl(connection, resetStmt, "RESET lock_timeout");
                    }
                }
                catch (SQLException ignored) {
                }
            }
        }

        try (Statement statement = connection.createStatement()) {
            statement.execute(legacyRollbackBackfill(safePrefix));
            executed++;
            for (String ddl : metadataReadViews(safePrefix)) {
                statement.execute(ddl);
                executed++;
            }
        }

        PostgresMaintenance.checkStartupTuningDiagnostics(connection, effectiveMode, LOGGER, chunkSkippingEnabled);

        boolean trgmAvailable = trgmOpClass != null;
        if (options.createIndexes() && requestedMode.isTimescaleDB() && !trgmAvailable) {
            LOGGER.warning(Phrase.build(Phrase.STATUS_PG_TRGM_MISSING_HINT));
        }

        return new InitializationResult(
                requestedMode,
                effectiveMode,
                timescaleAvailable,
                hypercoreSupported,
                executed,
                timescaleVersion,
                trgmAvailable,
                fallbackReason,
                chunkSkippingEnabled);
    }

    private record TimescaleExtensionProbe(boolean available, TimescaleVersion version) {
    }

    /**
     * Detects whether the {@code timescaledb} extension is installed (or can be enabled via {@code CREATE EXTENSION}).
     */
    public static boolean detectAndEnsureTimescaleExtension(Connection connection) {
        return probeAndEnsureTimescaleExtension(connection).available();
    }

    /**
     * Queries {@code pg_extension.extversion} for the installed {@code timescaledb} extension and parses SemVer.
     * Returns {@code null} if the extension is absent or its version string cannot be parsed.
     */
    public static TimescaleVersion detectTimescaleVersion(Connection connection) {
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            TimescaleVersion parsed = null;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT extversion FROM pg_extension WHERE extname = 'timescaledb' LIMIT 1")) {
                if (rs != null && rs.next()) {
                    parsed = TimescaleVersion.parse(rs.getString(1));
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return parsed;
        }
        catch (SQLException ignored) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            return null;
        }
    }

    private static boolean hasExistingNativePartitionedEventTables(Connection connection, String safePrefix) {
        String p = safePrefix.toLowerCase(Locale.ROOT);
        StringBuilder inList = new StringBuilder();
        for (int i = 0; i < ALL_EVENT_TABLES.size(); i++) {
            if (i > 0) {
                inList.append(',');
            }
            inList.append('\'').append(p).append(ALL_EVENT_TABLES.get(i)).append('\'');
        }
        String sql = "SELECT 1 FROM pg_partitioned_table pt "
                + "JOIN pg_class c ON c.oid = pt.partrelid "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = current_schema() AND c.relname IN (" + inList + ") LIMIT 1";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            boolean partitioned = false;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                partitioned = rs != null && rs.next();
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return partitioned;
        }
        catch (SQLException ignored) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            return false;
        }
    }

    private static TimescaleExtensionProbe probeAndEnsureTimescaleExtension(Connection connection) {
        try (Statement statement = connection.createStatement()) {
            try (ResultSet rs = statement.executeQuery("SELECT extversion FROM pg_extension WHERE extname = 'timescaledb' LIMIT 1")) {
                if (rs != null && rs.next()) {
                    return new TimescaleExtensionProbe(true, TimescaleVersion.parse(rs.getString(1)));
                }
            }
            try (ResultSet rs = statement.executeQuery("SELECT 1 FROM pg_available_extensions WHERE name = 'timescaledb' LIMIT 1")) {
                if (rs == null || !rs.next()) {
                    return new TimescaleExtensionProbe(false, null);
                }
            }
            if (!optionalDdl(connection, statement, "CREATE EXTENSION IF NOT EXISTS timescaledb")) {
                return new TimescaleExtensionProbe(false, null);
            }
            LOGGER.info("Automatically enabled PostgreSQL extension 'timescaledb'.");
            return new TimescaleExtensionProbe(true, detectTimescaleVersion(connection));
        }
        catch (SQLException exception) {
            LOGGER.warning("Unable to probe TimescaleDB extension availability: " + exception.getMessage());
            return new TimescaleExtensionProbe(false, null);
        }
    }

    /**
     * Generates all core DDL statements (sequences, event tables, dimension tables, deduplication tables,
     * rollback override table, and standard indexes) for the specified effective PG mode.
     */
    public static List<String> buildCoreDdlStatements(String prefix, DatabaseType effectiveMode, SchemaOptions options) {
        String p = validatePrefix(prefix);
        boolean nativePartitioned = effectiveMode == DatabaseType.POSTGRESQL;
        String partitionClause = nativePartitioned ? " PARTITION BY RANGE (time)" : "";

        List<String> ddl = new ArrayList<>(64);

        // 1. Hi-Lo sequences (INCREMENT BY 1000) for client-side rowid allocation (COPY BINARY friendly)
        for (String table : ALL_EVENT_TABLES) {
            ddl.add("CREATE SEQUENCE IF NOT EXISTS " + p + table + "_rowid_seq AS BIGINT INCREMENT BY "
                    + PostgresHiLoSequence.DEFAULT_INCREMENT + " START WITH "
                    + PostgresHiLoSequence.DEFAULT_INCREMENT + " CACHE 1");
        }

        // 2. High-volume spatial event tables (100% Append-Only; 128x128 spatial grid columns;
        //    8B -> 4B -> 2B -> varlena tuple alignment packing with fixed-width columns before BYTEA/TEXT)
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "block ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "block_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "meta_id BIGINT, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "grid_x INTEGER GENERATED ALWAYS AS (x >> 7) STORED, "
                + "grid_z INTEGER GENERATED ALWAYS AS (z >> 7) STORED, "
                + "type INTEGER NOT NULL, "
                + "state_id INTEGER NOT NULL DEFAULT 0, "
                + "data INTEGER NOT NULL DEFAULT 0, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "meta BYTEA COMPRESSION lz4, "
                + "blockdata BYTEA COMPRESSION lz4, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "container ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "container_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "meta_id BIGINT, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "grid_x INTEGER GENERATED ALWAYS AS (x >> 7) STORED, "
                + "grid_z INTEGER GENERATED ALWAYS AS (z >> 7) STORED, "
                + "type INTEGER NOT NULL, "
                + "data INTEGER NOT NULL DEFAULT 0, "
                + "amount INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "metadata BYTEA COMPRESSION lz4, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "entity_container ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "entity_container_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "meta_id BIGINT, "
                + "\"user\" INTEGER NOT NULL, "
                + "entity_spawn_rowid INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "grid_x INTEGER GENERATED ALWAYS AS (x >> 7) STORED, "
                + "grid_z INTEGER GENERATED ALWAYS AS (z >> 7) STORED, "
                + "type INTEGER NOT NULL, "
                + "data INTEGER NOT NULL DEFAULT 0, "
                + "amount INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "metadata BYTEA COMPRESSION lz4, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "item ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "item_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "meta_id BIGINT, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "grid_x INTEGER GENERATED ALWAYS AS (x >> 7) STORED, "
                + "grid_z INTEGER GENERATED ALWAYS AS (z >> 7) STORED, "
                + "type INTEGER NOT NULL, "
                + "amount INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "data BYTEA COMPRESSION lz4, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        // 3. Medium/small append-only event tables (7d chunk / partition; alignment-packed)
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "entity_interaction ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "entity_interaction_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "entity_spawn_rowid INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "type INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "metadata BYTEA COMPRESSION lz4, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "chat ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "chat_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "message TEXT NOT NULL, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "command ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "command_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "message TEXT NOT NULL, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "session ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "session_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        // co_sign: 8 inefficient line_1..line_8 prefix indexes intentionally omitted
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "sign ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "sign_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "color INTEGER NOT NULL DEFAULT 0, "
                + "color_secondary INTEGER NOT NULL DEFAULT 0, "
                + "wid SMALLINT NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "data SMALLINT NOT NULL DEFAULT 0, "
                + "waxed SMALLINT NOT NULL DEFAULT 0, "
                + "face SMALLINT NOT NULL DEFAULT 0, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "line_1 TEXT, line_2 TEXT, line_3 TEXT, line_4 TEXT, "
                + "line_5 TEXT, line_6 TEXT, line_7 TEXT, line_8 TEXT, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        // 4. Plan B Rollback Override Table (keeps all event tables 100% Append-Only!)
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "rollback_state ("
                + "table_id SMALLINT NOT NULL, "
                + "event_rowid BIGINT NOT NULL, "
                + "event_time BIGINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL CHECK (rolled_back IN (1, 2, 3)), "
                + "PRIMARY KEY (table_id, event_rowid)"
                + ")");

        // 5. Three lossless content-addressed deduplication tables
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "blockstate_map ("
                + "id INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "state_hash BYTEA NOT NULL UNIQUE, "
                + "material_id INTEGER NOT NULL DEFAULT 0, "
                + "state_str TEXT NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "item_meta_map ("
                + "id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "meta_hash BYTEA NOT NULL UNIQUE, "
                + "data BYTEA NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "skull_profile_map ("
                + "id INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "profile_hash BYTEA NOT NULL UNIQUE, "
                + "owner TEXT, "
                + "skin_raw BYTEA"
                + ")");

        // 6. Mutable live-entity tracking & OLTP dimension tables
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "entity ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "time BIGINT NOT NULL, "
                + "data BYTEA COMPRESSION lz4"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "entity_spawn ("
                + "time BIGINT NOT NULL, "
                + "block_rowid BIGINT, "
                + "origin_x DOUBLE PRECISION NOT NULL, "
                + "origin_y DOUBLE PRECISION NOT NULL, "
                + "origin_z DOUBLE PRECISION NOT NULL, "
                + "x DOUBLE PRECISION NOT NULL, "
                + "y DOUBLE PRECISION NOT NULL, "
                + "z DOUBLE PRECISION NOT NULL, "
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "kill_rowid INTEGER UNIQUE, "
                + "yaw REAL NOT NULL, "
                + "pitch REAL NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "current_wid SMALLINT NOT NULL, "
                + "removed SMALLINT NOT NULL DEFAULT 0, "
                + "uuid UUID NOT NULL UNIQUE, "
                + "data BYTEA COMPRESSION lz4"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "skull ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "time BIGINT NOT NULL, "
                + "owner TEXT, "
                + "skin TEXT, "
                + "profile_id INTEGER"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "user ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "time BIGINT NOT NULL, "
                + "\"user\" VARCHAR(100) NOT NULL, "
                + "uuid VARCHAR(64)"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "username_log ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "time BIGINT NOT NULL, "
                + "uuid VARCHAR(64) NOT NULL, "
                + "\"user\" VARCHAR(100) NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "art_map ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "id INTEGER NOT NULL UNIQUE, "
                + "art TEXT NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "entity_map ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "id INTEGER NOT NULL UNIQUE, "
                + "entity VARCHAR(255) NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "material_map ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "id INTEGER NOT NULL UNIQUE, "
                + "material VARCHAR(255) NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "blockdata_map ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "id INTEGER NOT NULL UNIQUE, "
                + "data_hash CHAR(64) NOT NULL UNIQUE, "
                + "data TEXT NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "world ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "id INTEGER NOT NULL UNIQUE, "
                + "world VARCHAR(255) NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "schema_migrations (name TEXT PRIMARY KEY)");
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "version ("
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "time BIGINT NOT NULL, "
                + "version VARCHAR(64) NOT NULL"
                + ")");

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "database_lock ("
                + "rowid INTEGER PRIMARY KEY, "
                + "status SMALLINT NOT NULL DEFAULT 0, "
                + "time BIGINT NOT NULL DEFAULT 0"
                + ")");

        if (options.createIndexes()) {
            ddl.addAll(buildStandardIndexStatements(p));
        }

        return ddl;
    }

    /**
     * Generates unified spatial &amp; secondary indexes across all PG tables.
     * Spatial index column order is strictly {@code (wid, x, z, y, time DESC, rowid DESC)}.
     * Grid indexes include {@code (x, y, z)} for heap-free, sort-free radius scans.
     * Redundant per-event {@code _rowid_idx} and full-table {@code rolled_back} indexes are omitted.
     */
    public static List<String> buildStandardIndexStatements(String prefix) {
        String p = validatePrefix(prefix);
        List<String> idx = new ArrayList<>(48);

        // co_block: spatial (wid, x, z, y, time DESC, rowid DESC) for point inspector, covering grid
        // (wid, grid_x, grid_z, time DESC, rowid DESC) INCLUDE (x, y, z) for heap-free sort-free radius scans,
        // plus user, type, partial rare-action index (a:click=2, a:kill=3, a:spawn=13), and block_rowid_idx
        // for untimed entity_spawn.block_rowid orphan-purge & fallback lookups.
        // Redundant (time DESC) and the other 5 event _rowid_idx are omitted because PRIMARY KEY (time, rowid) covers them.
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "block_spatial_idx ON " + p + "block (wid, x, z, y, time DESC, rowid DESC)");
        idx.add(buildGridCoveringIndexDdl(p, "block"));
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "block_user_idx ON " + p + "block (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "block_type_idx ON " + p + "block (type, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "block_rare_action_idx ON " + p + "block (action, time DESC, rowid DESC) WHERE action IN (2, 3, 13)");
        idx.add(buildBlockRowidIndexDdl(p));

        // co_container
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "container_spatial_idx ON " + p + "container (wid, x, z, y, time DESC, rowid DESC)");
        idx.add(buildGridCoveringIndexDdl(p, "container"));
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "container_user_idx ON " + p + "container (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "container_type_idx ON " + p + "container (type, time DESC, rowid DESC)");

        // co_entity_container
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_container_spatial_idx ON " + p + "entity_container (wid, x, z, y, time DESC, rowid DESC)");
        idx.add(buildGridCoveringIndexDdl(p, "entity_container"));
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_container_spawn_idx ON " + p + "entity_container (entity_spawn_rowid, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_container_user_idx ON " + p + "entity_container (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_container_type_idx ON " + p + "entity_container (type, time DESC, rowid DESC)");

        // co_item
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "item_spatial_idx ON " + p + "item (wid, x, z, y, time DESC, rowid DESC)");
        idx.add(buildGridCoveringIndexDdl(p, "item"));
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "item_user_idx ON " + p + "item (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "item_type_idx ON " + p + "item (type, time DESC, rowid DESC)");

        // co_entity_interaction
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_interaction_spatial_idx ON " + p + "entity_interaction (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_interaction_spawn_idx ON " + p + "entity_interaction (entity_spawn_rowid, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_interaction_user_idx ON " + p + "entity_interaction (\"user\", time DESC, rowid DESC)");

        // co_chat & co_command (prefix index serves LOWER(LEFT(message, 64)) LIKE LOWER(...) queries without extensions)
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "chat_user_idx ON " + p + "chat (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "chat_spatial_idx ON " + p + "chat (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "chat_msg_prefix_idx ON " + p + "chat (LOWER(LEFT(message, 64)) text_pattern_ops, time DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "command_user_idx ON " + p + "command (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "command_spatial_idx ON " + p + "command (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "command_msg_prefix_idx ON " + p + "command (LOWER(LEFT(message, 64)) text_pattern_ops, time DESC)");

        // co_session
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "session_user_idx ON " + p + "session (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "session_spatial_idx ON " + p + "session (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "session_action_idx ON " + p + "session (action, time DESC, rowid DESC)");

        // co_sign (8 prefix indexes removed!)
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "sign_spatial_idx ON " + p + "sign (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "sign_user_idx ON " + p + "sign (\"user\", time DESC, rowid DESC)");

        // co_rollback_state: (table_id, event_time DESC, event_rowid DESC) supports sort-free /co restore reverse lookups
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "rollback_state_time_idx ON " + p + "rollback_state (table_id, event_time DESC, event_rowid DESC)");

        // co_entity_spawn: full spatial index serves /co near & radius lookups (which include removed=1 entities),
        // while partial indexes WHERE removed = 0 accelerate active-entity tracking and purge checks.
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_spawn_spatial_idx ON " + p + "entity_spawn (current_wid, x, z)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_spawn_active_spatial_idx ON " + p + "entity_spawn (current_wid, x, z) WHERE removed = 0");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_spawn_active_block_idx ON " + p + "entity_spawn (block_rowid) WHERE removed = 0 AND block_rowid IS NOT NULL");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_spawn_block_rowid_idx ON " + p + "entity_spawn (block_rowid) WHERE block_rowid IS NOT NULL");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_spawn_active_kill_idx ON " + p + "entity_spawn (kill_rowid) WHERE removed = 0 AND kill_rowid IS NOT NULL");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_spawn_time_idx ON " + p + "entity_spawn (time DESC)");

        // co_entity, co_skull, co_user & co_username_log
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_time_idx ON " + p + "entity (time DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "skull_time_idx ON " + p + "skull (time DESC)");
        idx.add(buildSkullProfileIndexDdl(p));
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "user_lower_idx ON " + p + "user (LOWER(\"user\"))");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "user_uuid_idx ON " + p + "user (uuid) WHERE uuid IS NOT NULL");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "username_log_uuid_user_idx ON " + p + "username_log (uuid, \"user\")");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "username_log_user_lower_idx ON " + p + "username_log (LOWER(\"user\"))");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "username_log_uuid_time_idx ON " + p + "username_log (uuid, time DESC, rowid DESC)");

        return idx;
    }

    public static String buildGridCoveringIndexDdl(String prefix, String table) {
        String p = validatePrefix(prefix);
        return "CREATE INDEX IF NOT EXISTS " + p + table + "_grid_idx ON " + p + table
                + " (wid, grid_x, grid_z, time DESC, rowid DESC) INCLUDE (x, y, z)";
    }

    public static String buildBlockRowidIndexDdl(String prefix) {
        String p = validatePrefix(prefix);
        return "CREATE INDEX IF NOT EXISTS " + p + "block_rowid_idx ON " + p + "block (rowid)";
    }

    public static String buildSkullProfileIndexDdl(String prefix) {
        String p = validatePrefix(prefix);
        return "CREATE INDEX IF NOT EXISTS " + p + "skull_profile_id_idx ON " + p + "skull (profile_id) WHERE profile_id IS NOT NULL";
    }

    public static String buildTrgmMessageIndexDdl(String prefix, String table) {
        return buildTrgmMessageIndexDdl(prefix, table, "gin_trgm_ops");
    }

    private static String buildTrgmMessageIndexDdl(String prefix, String table, String opClass) {
        String p = validatePrefix(prefix);
        return "CREATE INDEX IF NOT EXISTS " + p + table + "_msg_trgm_idx ON " + p + table + " USING gin (message " + opClass + ")";
    }

    /**
     * Generates optional {@code pg_trgm} GIN indexes on {@code chat.message} and {@code command.message}
     * using {@code USING gin (message gin_trgm_ops)} so {@code message ILIKE '%kw%'} matches the GIN index directly
     * (applied automatically during initialization only when the {@code pg_trgm} extension is installed).
     */
    public static List<String> buildOptionalTrgmIndexStatements(String prefix) {
        return buildOptionalTrgmIndexStatements(prefix, "gin_trgm_ops");
    }

    private static List<String> buildOptionalTrgmIndexStatements(String prefix, String opClass) {
        return List.of(buildTrgmMessageIndexDdl(prefix, "chat", opClass), buildTrgmMessageIndexDdl(prefix, "command", opClass));
    }

    /**
     * Generates storage parameter tuning DDL (append-only {@code fillfactor = 100} and insert-driven autovacuum
     * on event tables, HOT-friendly {@code fillfactor = 85} on hot mutable OLTP tables) plus extended multivariate
     * statistics on {@code entity_spawn}.
     */
    public static List<String> buildStorageParamsAndStatsStatements(String prefix) {
        String p = validatePrefix(prefix);
        List<String> sql = new ArrayList<>(ALL_EVENT_TABLES.size() + 3);
        for (String table : ALL_EVENT_TABLES) {
            sql.add("ALTER TABLE " + p + table + " SET (" + APPEND_ONLY_STORAGE_PARAMS + ")");
        }
        sql.add("ALTER TABLE " + p + "rollback_state SET (" + MUTABLE_OLTP_STORAGE_PARAMS + ")");
        sql.add("ALTER TABLE " + p + "entity_spawn SET (" + MUTABLE_OLTP_STORAGE_PARAMS + ")");
        sql.add("CREATE STATISTICS IF NOT EXISTS " + p + "entity_spawn_spatial_stats "
                + "(dependencies, ndistinct, mcv) ON current_wid, x, z, removed FROM " + p + "entity_spawn");
        return sql;
    }

    /**
     * Returns the optimal chunk / partition time interval (in seconds) for each event table:
     * <ul>
     *   <li>{@code block}: {@code options.largeChunkSeconds()} (default 24h) to halve chunk &amp; lock-table pressure while keeping hot chunks compact.</li>
     *   <li>{@code container}, {@code item}: 3 days (clamped to {@code [largeChunkSeconds, smallChunkSeconds]}) to reduce chunk/lock count and improve Hypercore segment density.</li>
     *   <li>{@code entity_container} and all low-volume tables: {@code options.smallChunkSeconds()} (default 7d).</li>
     * </ul>
     */
    public static long chunkIntervalSecondsForTable(String table, SchemaOptions options) {
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(options, "options");
        if ("block".equals(table)) {
            return options.largeChunkSeconds();
        }
        if ("container".equals(table) || "item".equals(table)) {
            long target = Math.max(options.largeChunkSeconds(), DEFAULT_MEDIUM_CHUNK_SECONDS);
            return Math.min(options.smallChunkSeconds(), target);
        }
        return options.smallChunkSeconds();
    }

    /**
     * Generates TimescaleDB hypertable creation and Hypercore columnstore compression configuration statements.
     */
    public static List<String> buildTimescaleHypertableStatements(String prefix, SchemaOptions options) {
        String p = validatePrefix(prefix);
        List<String> sql = new ArrayList<>(18);

        for (String table : LARGE_EVENT_TABLES) {
            String full = p + table;
            long chunkInterval = chunkIntervalSecondsForTable(table, options);
            sql.add("SELECT create_hypertable('" + full + "', by_range('time', " + chunkInterval + "), if_not_exists => TRUE)");
            sql.add("ALTER TABLE " + full + " SET ("
                    + "timescaledb.compress, "
                    + "timescaledb.compress_segmentby = 'wid, grid_x, grid_z', "
                    + "timescaledb.compress_orderby = 'time DESC, rowid DESC, x, z'"
                    + ")");
        }

        for (String table : SMALL_EVENT_TABLES) {
            String full = p + table;
            long chunkInterval = chunkIntervalSecondsForTable(table, options);
            sql.add("SELECT create_hypertable('" + full + "', by_range('time', " + chunkInterval + "), if_not_exists => TRUE)");
            sql.add("ALTER TABLE " + full + " SET ("
                    + "timescaledb.compress, "
                    + "timescaledb.compress_segmentby = 'wid', "
                    + "timescaledb.compress_orderby = 'time DESC, rowid DESC'"
                    + ")");
        }

        return sql;
    }

    /**
     * Generates TimescaleDB 2.22+ Hypercore columnstore {@code timescaledb.sparse_index} DDL
     * (and composite multi-column {@code bloom(col1, col2)} on TimescaleDB 2.26+):
     * <ul>
     *   <li>{@code block}, {@code container}, {@code item}: {@code bloom("user"), bloom(type), bloom(action), minmax(y)}
     *       (plus {@code bloom("user", type), bloom("user", action)} on &ge; 2.26.0).</li>
     *   <li>{@code entity_container}: {@code bloom("user"), bloom(type), bloom(action), bloom(entity_spawn_rowid), minmax(y)}
     *       (plus {@code bloom("user", type), bloom("user", action)} on &ge; 2.26.0).</li>
     *   <li>{@code entity_interaction}: {@code bloom("user"), bloom(action), bloom(entity_spawn_rowid), minmax(x), minmax(z), minmax(y)}
     *       (plus {@code bloom("user", action)} on &ge; 2.26.0).</li>
     *   <li>{@code sign}, {@code session}: {@code bloom("user"), bloom(action), minmax(x), minmax(z), minmax(y)}
     *       (plus {@code bloom("user", action)} on &ge; 2.26.0).</li>
     *   <li>{@code chat}, {@code command}: {@code bloom("user"), minmax(x), minmax(z), minmax(y)}.</li>
     * </ul>
     */
    public static List<String> buildHypercoreSecondaryIndexStatements(String prefix) {
        return buildHypercoreSecondaryIndexStatements(prefix, SPARSE_INDEX_MIN_VERSION);
    }

    /**
     * Version-gated overload of {@link #buildHypercoreSecondaryIndexStatements(String)}:
     * returns an empty list when {@code version} is known to be {@code < 2.22.0}, emits single-column bloom/minmax
     * specs for {@code 2.22.0 <= version < 2.26.0} (or unknown {@code null} version), and adds composite
     * {@code bloom("user", type)} and {@code bloom("user", action)} specs for {@code >= 2.26.0}.
     */
    public static List<String> buildHypercoreSecondaryIndexStatements(String prefix, TimescaleVersion version) {
        String p = validatePrefix(prefix);
        if (version == null || !version.isAtLeast(SPARSE_INDEX_MIN_VERSION)) {
            return List.of();
        }
        boolean compositeBloom = version.isAtLeast(COMPOSITE_BLOOM_MIN_VERSION);
        List<String> sql = new ArrayList<>(ALL_EVENT_TABLES.size());
        for (String table : ALL_EVENT_TABLES) {
            sql.add(buildHypercoreSparseIndexDdl(p, table, compositeBloom));
        }
        return sql;
    }

    private static String buildHypercoreSparseIndexDdl(String safePrefix, String table, boolean compositeBloom) {
        String full = safePrefix + table;
        String spec = switch (table) {
            case "block", "container", "item" -> compositeBloom
                    ? "bloom(\"user\"), bloom(type), bloom(action), bloom(\"user\", type), bloom(\"user\", action), minmax(y)"
                    : "bloom(\"user\"), bloom(type), bloom(action), minmax(y)";
            case "entity_container" -> compositeBloom
                    ? "bloom(\"user\"), bloom(type), bloom(action), bloom(\"user\", type), bloom(\"user\", action), bloom(entity_spawn_rowid), minmax(y)"
                    : "bloom(\"user\"), bloom(type), bloom(action), bloom(entity_spawn_rowid), minmax(y)";
            case "entity_interaction" -> compositeBloom
                    ? "bloom(\"user\"), bloom(action), bloom(\"user\", action), bloom(entity_spawn_rowid), minmax(x), minmax(z), minmax(y)"
                    : "bloom(\"user\"), bloom(action), bloom(entity_spawn_rowid), minmax(x), minmax(z), minmax(y)";
            case "sign", "session" -> compositeBloom
                    ? "bloom(\"user\"), bloom(action), bloom(\"user\", action), minmax(x), minmax(z), minmax(y)"
                    : "bloom(\"user\"), bloom(action), minmax(x), minmax(z), minmax(y)";
            default -> "bloom(\"user\"), minmax(x), minmax(z), minmax(y)";
        };
        return "ALTER TABLE " + full + " SET (timescaledb.sparse_index = '" + spec + "')";
    }

    /**
     * Generates TimescaleDB 2.17.1+ chunk-skipping DDL on {@code wid}, {@code user}, {@code type},
     * {@code entity_spawn_rowid}, and {@code rowid} so whole compressed chunks outside a query's
     * world, player, material, entity, or ID range are pruned before scan.
     */
    public static List<String> buildTimescaleChunkSkippingStatements(String prefix) {
        return buildTimescaleChunkSkippingStatements(prefix, CHUNK_SKIPPING_MIN_VERSION);
    }

    /**
     * Version-gated overload of {@link #buildTimescaleChunkSkippingStatements(String)}:
     * returns an empty list when {@code version} is known to be {@code < 2.17.1}.
     */
    public static List<String> buildTimescaleChunkSkippingStatements(String prefix, TimescaleVersion version) {
        String p = validatePrefix(prefix);
        if (version == null || !version.isAtLeast(CHUNK_SKIPPING_MIN_VERSION)) {
            return List.of();
        }
        List<String> sql = new ArrayList<>(32);
        for (String table : LARGE_EVENT_TABLES) {
            String full = p + table;
            sql.add("SELECT enable_chunk_skipping('" + full + "', 'wid', if_not_exists => TRUE)");
            sql.add("SELECT enable_chunk_skipping('" + full + "', 'user', if_not_exists => TRUE)");
            sql.add("SELECT enable_chunk_skipping('" + full + "', 'type', if_not_exists => TRUE)");
            if ("entity_container".equals(table)) {
                sql.add("SELECT enable_chunk_skipping('" + full + "', 'entity_spawn_rowid', if_not_exists => TRUE)");
            }
            sql.add("SELECT enable_chunk_skipping('" + full + "', 'rowid', if_not_exists => TRUE)");
        }
        for (String table : SMALL_EVENT_TABLES) {
            String full = p + table;
            sql.add("SELECT enable_chunk_skipping('" + full + "', 'wid', if_not_exists => TRUE)");
            sql.add("SELECT enable_chunk_skipping('" + full + "', 'user', if_not_exists => TRUE)");
            if ("entity_interaction".equals(table)) {
                sql.add("SELECT enable_chunk_skipping('" + full + "', 'entity_spawn_rowid', if_not_exists => TRUE)");
                sql.add("SELECT enable_chunk_skipping('" + full + "', 'rowid', if_not_exists => TRUE)");
            }
            else if ("sign".equals(table)) {
                sql.add("SELECT enable_chunk_skipping('" + full + "', 'rowid', if_not_exists => TRUE)");
            }
        }
        return sql;
    }

    /**
     * Generates TimescaleDB automatic background compression policy statements.
     */
    public static List<String> buildTimescaleCompressionPolicyStatements(String prefix, SchemaOptions options) {
        return buildTimescaleCompressionPolicyStatements(prefix, new HotWindows(options.compressAfterSeconds(), options.smallChunkSeconds()));
    }

    public static void refreshAutoHotWindow(Connection connection, String prefix) throws SQLException {
        refreshHotWindow(connection, prefix, 0);
    }

    public static void refreshHotWindow(Connection connection, String prefix, int configuredSeconds) throws SQLException {
        HotWindows windows = HotWindows.resolve(connection, prefix, configuredSeconds);
        try (Statement s = connection.createStatement(); ResultSet updates = s.executeQuery(windows.reconcileSql(prefix))) {
            if (updates.next()) {
                LOGGER.info("TimescaleDB updated hot window: large=" + windows.large() + "s (managed schedule=" + windows.largeSchedule()
                        + "), small=" + windows.small() + "s (managed schedule=" + windows.smallSchedule() + ")");
            }
        }
    }

    private static List<String> buildTimescaleCompressionPolicyStatements(String prefix, HotWindows windows) {
        String p = validatePrefix(prefix);
        List<String> sql = new ArrayList<>(1 + 2 * ALL_EVENT_TABLES.size());
        // Event time is BIGINT epoch seconds; policy creation can succeed without a clock,
        // but the background worker cannot determine which chunks are old enough.
        String clock = p + "epoch_seconds_now";
        sql.add("CREATE OR REPLACE FUNCTION " + clock + "() RETURNS BIGINT LANGUAGE SQL STABLE AS "
                + "$$ SELECT floor(extract(epoch FROM CURRENT_TIMESTAMP))::bigint $$");
        for (String table : ALL_EVENT_TABLES) {
            sql.add("SELECT set_integer_now_func('" + p + table + "', '" + clock + "', replace_if_exists => TRUE)");
        }
        // Only a positive return value identifies a policy we just created. Never claim
        // ownership of an existing job merely because its interval looks familiar.
        sql.add("CREATE TABLE IF NOT EXISTS " + p + "compression_schedule ("
                + "table_name name PRIMARY KEY, job_id integer NOT NULL, last_interval interval NOT NULL)");
        for (String table : ALL_EVENT_TABLES) {
            long seconds = LARGE_EVENT_TABLES.contains(table) ? windows.large() : windows.small();
            String interval = HotWindows.scheduleInterval(seconds);
            sql.add("WITH added AS (SELECT add_compression_policy('" + p + table + "', compress_after => BIGINT '"
                    + seconds + "', schedule_interval => INTERVAL '" + interval + "', if_not_exists => TRUE) AS id) "
                    + "INSERT INTO " + p + "compression_schedule (table_name,job_id,last_interval) "
                    + "SELECT '" + p + table + "',id,INTERVAL '" + interval + "' FROM added WHERE id > 0 "
                    + "ON CONFLICT (table_name) DO UPDATE SET job_id=excluded.job_id,last_interval=excluded.last_interval");
        }
        sql.add(windows.reconcileSql(p));
        return sql;
    }

    /** Legacy inline rows and dictionary-backed rows have the same read contract. PostgreSQL
     * can inline these views, push event predicates down, and eliminate unused unique joins. */
    static List<String> metadataReadViews(String prefix) {
        String p = validatePrefix(prefix);
        List<String> ddl = new ArrayList<>();
        for (String table : LARGE_EVENT_TABLES) {
            ddl.add(eventReadView(p, table));
        }
        ddl.add(signReadView(p));
        ddl.add("CREATE OR REPLACE VIEW " + p + "skull_read AS SELECT e.rowid,e.time,e.profile_id,COALESCE(m.owner,e.owner) AS owner,"
                + "COALESCE(convert_from(m.skin_raw,'UTF8'),e.skin) AS skin FROM " + p + "skull e LEFT JOIN " + p
                + "skull_profile_map m ON m.id=e.profile_id");
        return ddl;
    }

    static String eventReadView(String p, String table) {
        String payload = switch (table) { case "block" -> "meta"; case "item" -> "data"; default -> "metadata"; };
        String extras = switch (table) {
            case "block" -> "e.state_id,e.data,e.blockdata,";
            case "entity_container" -> "e.entity_spawn_rowid,e.data,e.amount,";
            case "container" -> "e.data,e.amount,";
            default -> "e.amount,";
        };
        return "CREATE OR REPLACE VIEW " + p + table + "_read AS SELECT e.rowid,e.time,e.\"user\",e.wid,e.x,e.y,e.z,e.grid_x,e.grid_z,e.type,"
                + extras + "e.action,e.meta_id,COALESCE(m.data,e." + payload + ") AS " + payload
                + ",COALESCE(rs.rolled_back,0::smallint) AS rolled_back FROM " + p + table + " e LEFT JOIN " + p
                + "item_meta_map m ON m.id=e.meta_id LEFT JOIN " + p + "rollback_state rs ON rs.table_id="
                + PostgresRollbackState.tableIdForTableName(table) + " AND rs.event_rowid=e.rowid";
    }

    static String signReadView(String p) {
        return "CREATE OR REPLACE VIEW " + p + "sign_read AS SELECT e.rowid,e.time,e.\"user\",e.wid,e.x,e.y,e.z,e.action,"
                + "e.color,e.color_secondary,e.data,e.waxed,e.face,"
                + "e.line_1,e.line_2,e.line_3,e.line_4,e.line_5,e.line_6,e.line_7,e.line_8,"
                + "COALESCE(rs.rolled_back,0::smallint) AS rolled_back FROM " + p + "sign e LEFT JOIN " + p
                + "rollback_state rs ON rs.table_id=" + PostgresRollbackState.TABLE_SIGN
                + " AND rs.event_rowid=e.rowid";
    }

    static String readViewDdlForEventTable(String prefix, String table) {
        String p = validatePrefix(prefix);
        if (LARGE_EVENT_TABLES.contains(table)) {
            return eventReadView(p, table);
        }
        if ("sign".equals(table)) {
            return signReadView(p);
        }
        return null;
    }

    /**
     * Builds the atomic SQL statement to widen an existing table's {@code y} column from {@code SMALLINT} to
     * {@code INTEGER}, dropping and immediately recreating any dependent {@code *_read} view inside a single
     * {@code DO $upgrade$} block so a failed {@code ALTER TABLE} never leaves a view missing.
     */
    public static String buildLegacyYUpgradeSql(String prefix, String table) {
        String p = validatePrefix(prefix);
        String full = p + table;
        String viewDdl = readViewDdlForEventTable(p, table);
        if (viewDdl != null) {
            return "DO $upgrade$ BEGIN DROP VIEW IF EXISTS " + full + "_read; "
                    + "ALTER TABLE " + full + " ALTER COLUMN y TYPE INTEGER; "
                    + viewDdl + "; END $upgrade$";
        }
        return "ALTER TABLE " + full + " ALTER COLUMN y TYPE INTEGER";
    }

    private static int upgradeLegacySmallIntYColumns(
            Connection connection,
            Statement statement,
            String safePrefix,
            DatabaseType effectiveMode,
            Set<String> compressedHypertables) throws SQLException {
        Set<String> legacyTables = findLegacySmallIntYTables(connection, safePrefix);
        if (legacyTables == null) {
            return 0;
        }
        if (legacyTables.isEmpty()) {
            recordLegacySmallIntYTables(safePrefix, Set.of());
            return 0;
        }
        int executed = 0;
        Set<String> remainingLegacy = new HashSet<>(legacyTables);
        String lowerPrefix = safePrefix.toLowerCase(Locale.ROOT);
        for (String table : ALL_EVENT_TABLES) {
            String fullLower = lowerPrefix + table;
            if (!legacyTables.contains(fullLower)) {
                continue;
            }
            String full = safePrefix + table;
            String upgradeSql = buildLegacyYUpgradeSql(safePrefix, table);
            if (effectiveMode.isTimescaleDB() && compressedHypertables.contains(fullLower)) {
                logManualYUpgradeWarning(full, upgradeSql, true);
                continue;
            }
            if (optionalDdl(connection, statement, upgradeSql)) {
                remainingLegacy.remove(fullLower);
                executed++;
            }
            else {
                logManualYUpgradeWarning(full, upgradeSql, effectiveMode.isTimescaleDB());
            }
        }
        recordLegacySmallIntYTables(safePrefix, remainingLegacy);
        return executed;
    }

    private static void logManualYUpgradeWarning(String fullTable, String upgradeSql, boolean isTimescale) {
        if (isTimescale) {
            LOGGER.warning("Table " + fullTable + " still has legacy y SMALLINT (compressed hypertable or compression enabled); "
                    + "startup skipped online widening and will clamp y to [-32768, 32767] using SMALLINT binary format until upgraded. "
                    + "To widen y to INTEGER during a maintenance window, run: "
                    + "SELECT decompress_chunk(c, if_compressed => true) FROM show_chunks('" + fullTable + "') c; "
                    + "ALTER TABLE " + fullTable + " SET (timescaledb.compress = false); "
                    + upgradeSql + "; "
                    + "then restart HyperProtect (or re-enable compression and recompress chunks).");
        }
        else {
            LOGGER.warning("Table " + fullTable + " still has legacy y SMALLINT; startup could not alter column online "
                    + "and will clamp y to [-32768, 32767] using SMALLINT binary format until upgraded. "
                    + "Run during a maintenance window: " + upgradeSql);
        }
    }

    static Set<String> findLegacySmallIntYTables(Connection connection, String prefix) {
        String p = validatePrefix(prefix).toLowerCase(Locale.ROOT);
        StringBuilder inList = new StringBuilder();
        for (int i = 0; i < ALL_EVENT_TABLES.size(); i++) {
            if (i > 0) {
                inList.append(',');
            }
            inList.append('\'').append(p).append(ALL_EVENT_TABLES.get(i)).append('\'');
        }
        String sql = "SELECT c.relname FROM pg_attribute a "
                + "JOIN pg_class c ON c.oid = a.attrelid "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "JOIN pg_type t ON t.oid = a.atttypid "
                + "WHERE n.nspname = current_schema() AND a.attname = 'y' AND a.attnum > 0 "
                + "AND NOT a.attisdropped AND t.typname = 'int2' AND c.relname IN (" + inList + ")";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            Set<String> legacy = null;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                if (rs != null) {
                    legacy = new HashSet<>();
                    while (rs.next()) {
                        String relname = rs.getString(1);
                        if (relname != null && !relname.isBlank()) {
                            legacy.add(relname.trim().toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return legacy;
        }
        catch (SQLException ignored) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            return null;
        }
    }

    // Claim the migration in the SAME transaction as all six inserts. Rollbacks of an event
    // are later cleared by deleting its override; replaying this backfill would resurrect it.
    private static String legacyRollbackBackfill(String p) {
        StringBuilder sql = new StringBuilder("DO $upgrade$ BEGIN INSERT INTO ").append(p)
                .append("schema_migrations (name) VALUES ('legacy_event_rollback_v1') ON CONFLICT DO NOTHING; IF FOUND THEN ");
        for (String table : PostgresRollbackState.ROLLBACK_TABLES) {
            sql.append("INSERT INTO ").append(p).append("rollback_state (table_id,event_rowid,event_time,rolled_back) SELECT ")
                    .append(PostgresRollbackState.tableIdForTableName(table)).append(",rowid,time,rolled_back FROM ")
                    .append(p).append(table).append(" WHERE rolled_back IN (1,2,3) ON CONFLICT (table_id,event_rowid) DO NOTHING; ");
        }
        return sql.append("END IF; END $upgrade$").toString();
    }

    // Discover old parent indexes once, not once per partition. Match generated DDL by
    // BOTH index and table name before rebuilding a non-unique index whose last key is time.
    private static Set<IndexTarget> findLegacyTimeIndexes(Statement statement) throws SQLException {
        Set<IndexTarget> indexes = new HashSet<>();
        String sql = "SELECT idx.relname,t.relname FROM pg_index i JOIN pg_class idx ON idx.oid=i.indexrelid "
                + "JOIN pg_class t ON t.oid=i.indrelid JOIN pg_namespace n ON n.oid=t.relnamespace "
                + "JOIN pg_attribute a ON a.attrelid=t.oid AND a.attnum=i.indkey[i.indnkeyatts-1] "
                + "WHERE n.nspname=current_schema() AND NOT idx.relispartition AND NOT i.indisunique "
                + "AND i.indpred IS NULL AND i.indexprs IS NULL AND a.attname='time'";
        try (ResultSet rs = statement.executeQuery(sql)) {
            while (rs != null && rs.next()) {
                indexes.add(new IndexTarget(rs.getString(1), rs.getString(2)));
            }
        }
        return indexes;
    }

    private static boolean executeTimescaleSafeIndexDdl(
            Connection connection,
            Statement statement,
            String ddl,
            Set<String> compressedHypertables) throws SQLException {
        if (!compressedHypertables.isEmpty()) {
            IndexTarget target = parseCreateIndexTarget(ddl);
            if (target != null && compressedHypertables.contains(target.tableName().toLowerCase(Locale.ROOT))) {
                if (!indexExistsInCurrentSchema(connection, target.indexName())) {
                    LOGGER.warning("Hypertable " + target.tableName()
                            + " already has compressed chunks; deferring creation of index " + target.indexName()
                            + " to an opt-in maintenance window (normal plugin functionality and data integrity are unaffected). "
                            + "Manual fallback SQL: " + ddl);
                }
                return false;
            }
        }
        return optionalDdl(connection, statement, ddl);
    }

    private record IndexTarget(String indexName, String tableName) {
    }

    static IndexTarget parseCreateIndexTarget(String ddl) {
        if (ddl == null || !ddl.startsWith("CREATE INDEX ")) {
            return null;
        }
        String rest = ddl.startsWith("CREATE INDEX IF NOT EXISTS ")
                ? ddl.substring("CREATE INDEX IF NOT EXISTS ".length())
                : ddl.substring("CREATE INDEX ".length());
        int onPos = rest.indexOf(" ON ");
        if (onPos <= 0) {
            return null;
        }
        String indexName = rest.substring(0, onPos).trim();
        String afterOn = rest.substring(onPos + 4).trim();
        int parenPos = afterOn.indexOf('(');
        int spacePos = afterOn.indexOf(' ');
        int end = parenPos >= 0 && spacePos >= 0 ? Math.min(parenPos, spacePos) : Math.max(parenPos, spacePos);
        if (end <= 0) {
            return null;
        }
        String tableName = afterOn.substring(0, end).trim();
        return new IndexTarget(indexName.toLowerCase(Locale.ROOT), tableName.toLowerCase(Locale.ROOT));
    }

    private static Set<String> snapshotExistingRelations(Connection connection) {
        String sql = "SELECT c.relname FROM pg_class c "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = current_schema() AND c.relkind IN ('r', 'p', 'S', 'i', 'I')";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            Set<String> names = null;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                if (rs != null) {
                    names = new HashSet<>();
                    while (rs.next()) {
                        String name = rs.getString(1);
                        if (name != null && !name.isBlank()) {
                            names.add(name.trim().toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return names;
        }
        catch (SQLException ignored) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            return null;
        }
    }

    static String parseCreateIfNotExistsTargetName(String ddl) {
        if (ddl == null) {
            return null;
        }
        String rest = null;
        if (ddl.startsWith("CREATE TABLE IF NOT EXISTS ")) {
            rest = ddl.substring("CREATE TABLE IF NOT EXISTS ".length());
        }
        else if (ddl.startsWith("CREATE SEQUENCE IF NOT EXISTS ")) {
            rest = ddl.substring("CREATE SEQUENCE IF NOT EXISTS ".length());
        }
        else if (ddl.startsWith("CREATE INDEX IF NOT EXISTS ")) {
            rest = ddl.substring("CREATE INDEX IF NOT EXISTS ".length());
        }
        if (rest == null) {
            return null;
        }
        rest = rest.trim();
        int end = 0;
        while (end < rest.length()) {
            char ch = rest.charAt(end);
            if (ch == ' ' || ch == '(' || ch == '\t' || ch == '\n') {
                break;
            }
            end++;
        }
        if (end <= 0) {
            return null;
        }
        return rest.substring(0, end).trim().toLowerCase(Locale.ROOT);
    }

    private static Set<String> allEventTableNamesLower(String safePrefix) {
        String lowerPrefix = safePrefix.toLowerCase(Locale.ROOT);
        Set<String> all = new HashSet<>(ALL_EVENT_TABLES.size());
        for (String table : ALL_EVENT_TABLES) {
            all.add(lowerPrefix + table);
        }
        return all;
    }

    private static Set<String> findCompressedHypertables(Connection connection, String safePrefix) {
        try {
            return readCompressedHypertables(connection);
        }
        catch (SQLException failure) {
            LOGGER.warning("Unable to inspect compressed TimescaleDB hypertables (" + failure.getMessage()
                    + "); treating all event tables as compressed during startup.");
            return allEventTableNamesLower(safePrefix);
        }
    }

    private static Set<String> readCompressedHypertables(Connection connection) throws SQLException {
        String sql = "SELECT DISTINCT hypertable_name FROM timescaledb_information.chunks "
                + "WHERE hypertable_schema = current_schema() AND is_compressed";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            Set<String> compressed = new HashSet<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                while (rs != null && rs.next()) {
                    String name = rs.getString(1);
                    if (name != null && !name.isBlank()) {
                        compressed.add(name.trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return compressed;
        }
        catch (SQLException failure) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            throw failure;
        }
    }

    private static boolean indexExistsInCurrentSchema(Connection connection, String indexName) {
        String safeName = catalogName(indexName).toLowerCase(Locale.ROOT);
        String sql = "SELECT 1 FROM pg_indexes WHERE schemaname = current_schema() AND indexname = '" + safeName + "' LIMIT 1";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            boolean exists;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                exists = rs != null && rs.next();
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return exists;
        }
        catch (SQLException ignored) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            return false;
        }
    }

    static boolean ensureOptionalExtension(Connection connection, Statement statement, String extensionName) throws SQLException {
        if (isExtensionInstalled(connection, extensionName)) {
            return true;
        }
        String safeName = catalogName(extensionName).toLowerCase(Locale.ROOT);
        Savepoint savepoint = null;
        boolean available = false;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            try (Statement checkStmt = connection.createStatement();
                 ResultSet rs = checkStmt.executeQuery(
                         "SELECT 1 FROM pg_available_extensions WHERE name = '" + safeName + "' LIMIT 1")) {
                available = rs != null && rs.next();
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
        }
        catch (SQLException ignored) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            return false;
        }
        if (!available) {
            return false;
        }
        if (!optionalDdl(connection, statement, "CREATE EXTENSION IF NOT EXISTS " + safeName)) {
            return false;
        }
        LOGGER.info("Automatically enabled PostgreSQL extension '" + safeName + "'.");
        return true;
    }

    static boolean isExtensionInstalled(Connection connection, String extensionName) {
        String safeName = catalogName(extensionName).toLowerCase(Locale.ROOT);
        String sql = "SELECT 1 FROM pg_extension WHERE extname = '" + safeName + "' LIMIT 1";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            boolean installed;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                installed = rs != null && rs.next();
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return installed;
        }
        catch (SQLException ignored) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            return false;
        }
    }

    // Extensions belong to a database, not a plugin schema. Resolve exactly the extension's
    // namespace even when it is not on the active target's search_path, without changing that path.
    private static String trgmOperatorClass(Connection connection) throws SQLException {
        Savepoint sp = connection.getAutoCommit() ? null : connection.setSavepoint();
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT pg_catalog.quote_ident(n.nspname) FROM pg_catalog.pg_extension e "
                + "JOIN pg_catalog.pg_namespace n ON n.oid=e.extnamespace WHERE e.extname='pg_trgm'")) {
            String schema = rs != null && rs.next() ? rs.getString(1) : null;
            return schema == null ? null : schema + ".gin_trgm_ops";
        }
        catch (SQLException e) {
            if (sp != null) connection.rollback(sp);
            LOGGER.warning("Skipping optional text index: cannot resolve pg_trgm namespace: " + e.getMessage());
            return null;
        }
        finally {
            if (sp != null) connection.releaseSavepoint(sp);
        }
    }

    private static boolean optionalDdl(Connection connection, Statement statement, String ddl) throws SQLException {
        Savepoint savepoint = connection.getAutoCommit() ? null : connection.setSavepoint();
        try {
            statement.execute(ddl);
        }
        catch (SQLException unsupported) {
            if (savepoint != null) {
                connection.rollback(savepoint);
                connection.releaseSavepoint(savepoint);
            }
            LOGGER.warning("Skipped optional PostgreSQL/TimescaleDB DDL: " + unsupported.getMessage());
            return false;
        }
        if (savepoint != null) {
            connection.releaseSavepoint(savepoint);
        }
        return true;
    }

    static boolean applyHypercoreSecondaryIndexes(
            Connection connection,
            Statement statement,
            String prefix,
            TimescaleVersion timescaleVersion) throws SQLException {
        if (timescaleVersion == null || !timescaleVersion.isAtLeast(SPARSE_INDEX_MIN_VERSION)) {
            LOGGER.info("Skipping timescaledb.sparse_index: detected TimescaleDB "
                    + (timescaleVersion == null ? "unknown version" : timescaleVersion)
                    + " (requires >= " + SPARSE_INDEX_MIN_VERSION + ").");
            return false;
        }
        String p = validatePrefix(prefix);
        boolean compositeBloom = timescaleVersion.isAtLeast(COMPOSITE_BLOOM_MIN_VERSION);
        boolean any = false;
        for (String table : ALL_EVENT_TABLES) {
            String ddl = buildHypercoreSparseIndexDdl(p, table, compositeBloom);
            if (optionalDdl(connection, statement, ddl)) {
                any = true;
            }
            else if (compositeBloom) {
                // Defensive fallback to 2.22 single-column sparse_index if composite bloom is rejected.
                String fallback = buildHypercoreSparseIndexDdl(p, table, false);
                if (!fallback.equals(ddl) && optionalDdl(connection, statement, fallback)) {
                    any = true;
                }
            }
        }
        return any;
    }

    static boolean applyTimescaleChunkSkipping(Connection connection, Statement statement, String prefix,
            TimescaleVersion version, boolean registerColumns) throws SQLException {
        if (version == null || !version.isAtLeast(CHUNK_SKIPPING_MIN_VERSION)) {
            return false;
        }
        if (optionalDdl(connection, statement, "SET timescaledb.enable_chunk_skipping = on")) {
            if (registerColumns) {
                for (String ddl : buildTimescaleChunkSkippingStatements(prefix, version)) {
                    optionalDdl(connection, statement, ddl);
                }
            }
            if (PostgresChunkSkipping.verifyOrRepair(connection, prefix)) {
                return true;
            }
        }
        // Never let the backfill, migration or later pools inherit an unsafe server default.
        if (!optionalDdl(connection, statement, "SET timescaledb.enable_chunk_skipping = off")) {
            throw new SQLException("Cannot safely disable TimescaleDB chunk skipping after an unsuccessful catalog check");
        }
        LOGGER.warning("TimescaleDB chunk skipping disabled for HyperProtect until the next successful startup check.");
        return false;
    }

    /** Opt-in maintenance on a dedicated disposable session; never use a pooled gameplay connection. */
    public static int runDeferredCompressedUpgrades(
            Connection connection,
            String prefix,
            DatabaseType effectiveMode,
            SchemaOptions options) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(options, "options");
        if (effectiveMode == null || !effectiveMode.isTimescaleDB() || !options.createIndexes()) {
            return 0;
        }
        String safePrefix = validatePrefix(prefix);
        TimescaleVersion timescaleVersion = detectTimescaleVersion(connection);
        if (timescaleVersion == null || !timescaleVersion.isAtLeast(COMPRESSED_INDEX_MIN_VERSION)) {
            LOGGER.info("Skipping automatic background compressed-hypertable index upgrades: detected TimescaleDB "
                    + (timescaleVersion == null ? "unknown version" : timescaleVersion)
                    + " (requires >= " + COMPRESSED_INDEX_MIN_VERSION + ").");
            return 0;
        }
        PostgresMaintenance.LockCapacityDiagnostic lockDiag = PostgresMaintenance.checkTimescaleLockCapacity(connection);
        if (lockDiag == null || lockDiag.insufficient()) {
            LOGGER.warning("Skipping automatic background compressed-hypertable index upgrades because "
                    + "lock capacity is unknown or insufficient for the current chunk count; "
                    + "check catalog access and lock capacity, then retry during a maintenance window.");
            return 0;
        }

        Set<String> compressedHypertables = readCompressedHypertables(connection);
        compressedHypertables.retainAll(allEventTableNamesLower(safePrefix));
        if (compressedHypertables.isEmpty()) return 0;
        int executed = 0;
        // This worker owns a dedicated, short-lived session. Fail closed if either guard cannot be set.
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET lock_timeout = '5s'");
            statement.execute("SET statement_timeout = '60s'");
            String trgmOpClass = trgmOperatorClass(connection);
            Set<IndexTarget> legacy = findLegacyTimeIndexes(statement);
            List<String> ddlList = new ArrayList<>(buildCoreDdlStatements(safePrefix, effectiveMode, options));
            if (trgmOpClass != null) ddlList.addAll(buildOptionalTrgmIndexStatements(safePrefix, trgmOpClass));
            boolean allTimeIndexesAligned = true;
            for (String ddl : ddlList) {
                IndexTarget target = parseCreateIndexTarget(ddl);
                if (target == null || !compressedHypertables.contains(target.tableName())) continue;
                boolean timeRowId = ddl.endsWith("time DESC, rowid DESC)");
                IndexDefinitionLookup actual = queryIndexDefinition(connection, target.indexName());
                if (actual.status() == CatalogLookupStatus.FOUND && timeRowId && legacy.contains(target)) {
                    if (rebuildIndexSafely(connection, statement, target.tableName(), target.indexName(), ddl,
                            effectiveMode, timescaleVersion, compressedHypertables, true)) {
                        executed++;
                        actual = queryIndexDefinition(connection, target.indexName());
                    }
                }
                else if (actual.status() == CatalogLookupStatus.NOT_FOUND && optionalDdl(connection, statement, ddl)) {
                    executed++;
                    if (timeRowId) actual = queryIndexDefinition(connection, target.indexName());
                }
                if (timeRowId && (actual.status() != CatalogLookupStatus.FOUND || !actual.definition().replace("\"", "")
                        .toLowerCase(Locale.ROOT).endsWith("time desc, rowid desc)"))) {
                    allTimeIndexesAligned = false;
                    LOGGER.warning("Index " + target.indexName() + " not verified; maintenance remains pending.");
                }
            }
            // The ledger is a receipt, not a substitute for checking the active target's catalog.
            String timeIndexMigration = "pg_compressed_time_rowid_v1";
            if (allTimeIndexesAligned && !loadAppliedMigrations(connection, safePrefix).contains(timeIndexMigration)
                    && recordMigrationApplied(connection, statement, safePrefix, timeIndexMigration)) {
                executed++;
            }
            executed += runSchemaUpgradeMigrations(connection, statement, safePrefix, effectiveMode, options,
                    timescaleVersion, compressedHypertables, trgmOpClass, true);
        }
        if (executed > 0) {
            LOGGER.info("Completed " + executed + " automatic background PostgreSQL/TimescaleDB schema upgrade statement(s).");
        }
        return executed;
    }

    static int runSchemaUpgradeMigrations(
            Connection connection,
            Statement statement,
            String safePrefix,
            DatabaseType effectiveMode,
            SchemaOptions options,
            TimescaleVersion timescaleVersion,
            Set<String> compressedHypertables,
            boolean pgTrgmInstalled) throws SQLException {
        return runSchemaUpgradeMigrations(connection, statement, safePrefix, effectiveMode, options,
                timescaleVersion, compressedHypertables, pgTrgmInstalled ? trgmOperatorClass(connection) : null, false);
    }

    static int runSchemaUpgradeMigrations(
            Connection connection,
            Statement statement,
            String safePrefix,
            DatabaseType effectiveMode,
            SchemaOptions options,
            TimescaleVersion timescaleVersion,
            Set<String> compressedHypertables,
            String trgmOpClass,
            boolean allowCompressedOnlineDdl) throws SQLException {
        Set<String> applied = loadAppliedMigrations(connection, safePrefix);
        int executed = 0;

        // 1. TimescaleDB 24h block chunk interval migration (online; applies to future chunks without rewriting old chunks)
        if (effectiveMode.isTimescaleDB() && !applied.contains(MIGRATION_BLOCK_CHUNK_24H)) {
            String sql = "SELECT set_chunk_time_interval('" + safePrefix + "block', " + options.largeChunkSeconds() + ")";
            if (optionalDdl(connection, statement, sql)) {
                executed++;
                if (recordMigrationApplied(connection, statement, safePrefix, MIGRATION_BLOCK_CHUNK_24H)) {
                    executed++;
                }
            }
        }

        // 2. Drop obsolete per-event _rowid_idx on the 5 non-block event tables (block_rowid_idx is retained for
        //    untimed entity_spawn.block_rowid orphan-purge & fallback lookups; snapshots use (time, rowid) pairs).
        //    Defer drops on compressed TimescaleDB hypertables to async background upgrade so startup stays fast.
        if (options.createIndexes() && !applied.contains(MIGRATION_DROP_ROWID_IDX)) {
            boolean allDropped = true;
            String lowerPrefix = safePrefix.toLowerCase(Locale.ROOT);
            for (String table : ROWID_INDEX_DROP_TABLES) {
                String indexName = safePrefix + table + "_rowid_idx";
                String dropSql = "DROP INDEX IF EXISTS " + indexName;
                boolean tableCompressed = effectiveMode.isTimescaleDB()
                        && compressedHypertables.contains(lowerPrefix + table);
                if (tableCompressed && !allowCompressedOnlineDdl) {
                    IndexDefinitionLookup existing = queryIndexDefinition(connection, indexName);
                    if (existing.status() == CatalogLookupStatus.ERROR) {
                        allDropped = false;
                    }
                    else if (existing.status() == CatalogLookupStatus.FOUND) {
                        LOGGER.info("Deferred dropping obsolete index " + indexName + " on compressed hypertable "
                                + safePrefix + table + " to an opt-in maintenance window. Manual fallback SQL: " + dropSql + ";");
                        allDropped = false;
                    }
                    // NOT_FOUND: already absent on this compressed hypertable; nothing to drop.
                }
                else if (optionalDdl(connection, statement, dropSql)) {
                    executed++;
                }
                else {
                    allDropped = false;
                }
            }
            if (allDropped && recordMigrationApplied(connection, statement, safePrefix, MIGRATION_DROP_ROWID_IDX)) {
                executed++;
            }
        }

        // 2b. Ensure block_rowid_idx exists (restores it automatically on DBs that ran an earlier build where it was dropped).
        //     Never build block_rowid_idx on an already-compressed TimescaleDB hypertable during synchronous startup;
        //     execute in the async background upgrade worker when TimescaleDB >= 2.18.
        if (options.createIndexes() && !applied.contains(MIGRATION_RESTORE_BLOCK_ROWID_IDX)) {
            String blockTableLower = safePrefix.toLowerCase(Locale.ROOT) + "block";
            String blockRowidIdxName = safePrefix + "block_rowid_idx";
            String restoreDdl = buildBlockRowidIndexDdl(safePrefix);
            boolean blockCompressed = effectiveMode.isTimescaleDB() && compressedHypertables.contains(blockTableLower);
            if (blockCompressed) {
                IndexDefinitionLookup existing = queryIndexDefinition(connection, blockRowidIdxName);
                if (existing.status() == CatalogLookupStatus.FOUND) {
                    if (recordMigrationApplied(connection, statement, safePrefix, MIGRATION_RESTORE_BLOCK_ROWID_IDX)) {
                        executed++;
                    }
                }
                else if (existing.status() == CatalogLookupStatus.NOT_FOUND) {
                    if (allowCompressedOnlineDdl && timescaleVersion != null && timescaleVersion.isAtLeast(COMPRESSED_INDEX_MIN_VERSION)) {
                        if (optionalDdl(connection, statement, restoreDdl)) {
                            executed++;
                            if (recordMigrationApplied(connection, statement, safePrefix, MIGRATION_RESTORE_BLOCK_ROWID_IDX)) {
                                executed++;
                            }
                        }
                    }
                    else {
                        LOGGER.warning("Deferred restoring " + blockRowidIdxName + " on compressed hypertable "
                                + safePrefix + "block during startup (eligible for opt-in maintenance on TimescaleDB >= 2.18, "
                                + "or run manually: " + restoreDdl + ";)");
                    }
                }
            }
            else if (optionalDdl(connection, statement, restoreDdl)) {
                executed++;
                if (recordMigrationApplied(connection, statement, safePrefix, MIGRATION_RESTORE_BLOCK_ROWID_IDX)) {
                    executed++;
                }
            }
        }

        // 3. Partial skull(profile_id) index accelerating #optimize orphan GC
        if (options.createIndexes() && !applied.contains(MIGRATION_SKULL_PROFILE_IDX)) {
            if (optionalDdl(connection, statement, buildSkullProfileIndexDdl(safePrefix))) {
                executed++;
                if (recordMigrationApplied(connection, statement, safePrefix, MIGRATION_SKULL_PROFILE_IDX)) {
                    executed++;
                }
            }
        }

        // 4. Upgrade existing non-covering _grid_idx -> covering (wid, grid_x, grid_z, time DESC, rowid DESC) INCLUDE (x, y, z)
        if (options.createIndexes() && !applied.contains(MIGRATION_GRID_COVERING_IDX)) {
            boolean allGridAligned = true;
            for (String table : LARGE_EVENT_TABLES) {
                String fullTable = safePrefix + table;
                String indexName = safePrefix + table + "_grid_idx";
                String createDdl = buildGridCoveringIndexDdl(safePrefix, table);
                IndexDefinitionLookup lookup = queryIndexDefinition(connection, indexName);
                if (lookup.status() == CatalogLookupStatus.ERROR) {
                    allGridAligned = false;
                }
                else if (lookup.status() == CatalogLookupStatus.FOUND) {
                    if (!isGridCoveringIndexUpToDate(lookup.definition())) {
                        if (rebuildIndexSafely(connection, statement, fullTable, indexName, createDdl,
                                effectiveMode, timescaleVersion, compressedHypertables, allowCompressedOnlineDdl)) {
                            executed++;
                        }
                        else {
                            allGridAligned = false;
                        }
                    }
                }
                else {
                    allGridAligned = false;
                }
            }
            if (allGridAligned && recordMigrationApplied(connection, statement, safePrefix, MIGRATION_GRID_COVERING_IDX)) {
                executed++;
            }
        }

        // 5. Fix dead pg_trgm GIN index on LOWER(message) -> USING gin (message gin_trgm_ops)
        if (options.createIndexes() && trgmOpClass != null && !applied.contains(MIGRATION_TRGM_MESSAGE_IDX)) {
            boolean allTrgmAligned = true;
            for (String table : List.of("chat", "command")) {
                String fullTable = safePrefix + table;
                String indexName = safePrefix + table + "_msg_trgm_idx";
                String createDdl = buildTrgmMessageIndexDdl(safePrefix, table, trgmOpClass);
                IndexDefinitionLookup lookup = queryIndexDefinition(connection, indexName);
                if (lookup.status() == CatalogLookupStatus.ERROR) {
                    allTrgmAligned = false;
                }
                else if (lookup.status() == CatalogLookupStatus.FOUND) {
                    if (isLegacyLowerTrgmIndex(lookup.definition())) {
                        if (rebuildIndexSafely(connection, statement, fullTable, indexName, createDdl,
                                effectiveMode, timescaleVersion, compressedHypertables, allowCompressedOnlineDdl)) {
                            executed++;
                        }
                        else {
                            allTrgmAligned = false;
                        }
                    }
                }
                else {
                    allTrgmAligned = false;
                }
            }
            if (allTrgmAligned && recordMigrationApplied(connection, statement, safePrefix, MIGRATION_TRGM_MESSAGE_IDX)) {
                executed++;
            }
        }

        // 6. Append-only storage params, hot OLTP table storage params, and entity_spawn extended statistics
        if (!applied.contains(MIGRATION_STORAGE_PARAMS_AND_STATS)) {
            boolean coreParamsSucceeded = true;
            List<String> paramStatements = buildStorageParamsAndStatsStatements(safePrefix);
            int eventTableCount = ALL_EVENT_TABLES.size();
            for (int i = 0; i < paramStatements.size(); i++) {
                String ddl = paramStatements.get(i);
                boolean isEventTableAlter = i < eventTableCount;
                // Native PG17 partitioned parents reject storage parameters (SQLSTATE 42809);
                // skip parent ALTER TABLE on PG17 and apply directly to existing child partitions below.
                if (isEventTableAlter && effectiveMode == DatabaseType.POSTGRESQL) {
                    continue;
                }
                if (optionalDdl(connection, statement, ddl)) {
                    executed++;
                }
                else {
                    coreParamsSucceeded = false;
                }
            }
            if (effectiveMode == DatabaseType.POSTGRESQL) {
                List<String> childPartitions = findExistingNativeChildPartitions(connection, safePrefix);
                if (childPartitions == null) {
                    coreParamsSucceeded = false;
                }
                else {
                    for (String childPartition : childPartitions) {
                        String childAlter = "ALTER TABLE " + childPartition + " SET (" + APPEND_ONLY_STORAGE_PARAMS + ")";
                        if (optionalDdl(connection, statement, childAlter)) {
                            executed++;
                        }
                        else {
                            coreParamsSucceeded = false;
                        }
                    }
                }
            }
            if (coreParamsSucceeded && recordMigrationApplied(connection, statement, safePrefix, MIGRATION_STORAGE_PARAMS_AND_STATS)) {
                executed++;
            }
        }

        return executed;
    }

    static boolean isGridCoveringIndexUpToDate(String indexDef) {
        if (indexDef == null || indexDef.isBlank()) {
            return false;
        }
        String normalized = indexDef.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        int includePos = normalized.indexOf("include (");
        if (includePos < 0) {
            return false;
        }
        int closePos = normalized.indexOf(')', includePos);
        if (closePos < 0) {
            return false;
        }
        String keyPart = normalized.substring(0, includePos);
        if (!keyPart.contains("rowid desc")) {
            return false;
        }
        String includeCols = normalized.substring(includePos + "include (".length(), closePos);
        boolean hasX = false;
        boolean hasY = false;
        boolean hasZ = false;
        for (String col : includeCols.split(",")) {
            String trimmed = col.trim().replace("\"", "");
            if ("x".equals(trimmed)) {
                hasX = true;
            }
            else if ("y".equals(trimmed)) {
                hasY = true;
            }
            else if ("z".equals(trimmed)) {
                hasZ = true;
            }
        }
        return hasX && hasY && hasZ;
    }

    static boolean isLegacyLowerTrgmIndex(String indexDef) {
        if (indexDef == null || indexDef.isBlank()) {
            return false;
        }
        String lower = indexDef.toLowerCase(Locale.ROOT);
        return lower.contains("lower(") && lower.contains("gin_trgm_ops");
    }

    private static boolean rebuildIndexSafely(
            Connection connection,
            Statement statement,
            String fullTable,
            String indexName,
            String createDdl,
            DatabaseType effectiveMode,
            TimescaleVersion timescaleVersion,
            Set<String> compressedHypertables,
            boolean allowCompressedOnlineDdl) throws SQLException {
        // Atomic DO block: if CREATE INDEX fails (e.g. lock exhaustion), PostgreSQL rolls back the DROP INDEX
        // too so the old index stays 100% intact. Never run heavy index rebuilds on compressed hypertables
        // synchronously during startup; defer to the async background upgrade worker instead.
        String delimiter = "$upgrade$";
        while (createDdl.contains(delimiter)) delimiter = "$x" + delimiter.substring(1);
        String atomicRebuild = "DO " + delimiter + " BEGIN DROP INDEX IF EXISTS " + indexName + "; " + createDdl + "; END " + delimiter;
        if (!allowCompressedOnlineDdl && effectiveMode.isTimescaleDB()
                && compressedHypertables.contains(fullTable.toLowerCase(Locale.ROOT))) {
            String versionNote = timescaleVersion != null ? " (TimescaleDB " + timescaleVersion + ")" : "";
            LOGGER.warning("Deferred rebuilding index " + indexName + " on compressed hypertable "
                    + fullTable + versionNote + " to an opt-in maintenance window (normal plugin functionality "
                    + "and data integrity are unaffected). Manual fallback SQL: " + atomicRebuild + ";");
            return false;
        }
        Savepoint savepoint = connection.getAutoCommit() ? null : connection.setSavepoint();
        try {
            statement.execute(atomicRebuild);
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            LOGGER.info("Automatically upgraded index " + indexName + " on " + fullTable + ".");
            return true;
        }
        catch (SQLException failure) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored) {
                }
            }
            boolean compressed = effectiveMode.isTimescaleDB()
                    && (compressedHypertables.contains(fullTable.toLowerCase(Locale.ROOT))
                        || isCompressedChunkIndexError(failure));
            if (compressed) {
                String versionNote = timescaleVersion != null ? " (TimescaleDB " + timescaleVersion + ")" : "";
                LOGGER.warning("Skipped online rebuild of index " + indexName + " on compressed hypertable "
                        + fullTable + versionNote + "; existing index preserved and migration remains pending: "
                        + failure.getMessage() + ". Upgrade to TimescaleDB >= 2.18 or run in a maintenance window: "
                        + "SELECT decompress_chunk(c, if_compressed => true) FROM show_chunks('" + fullTable + "') c; "
                        + atomicRebuild + "; "
                        + "SELECT compress_chunk(c, if_not_compressed => true) FROM show_chunks('" + fullTable + "') c;");
            }
            else {
                LOGGER.warning("Failed to rebuild index " + indexName + " on " + fullTable
                        + "; existing index preserved and migration remains pending: " + failure.getMessage());
            }
            return false;
        }
    }

    private static boolean isCompressedChunkIndexError(SQLException e) {
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        return lower.contains("compressed") || lower.contains("columnstore");
    }

    private static Set<String> loadAppliedMigrations(Connection connection, String safePrefix) {
        String sql = "SELECT name FROM " + safePrefix + "schema_migrations";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            Set<String> applied = new HashSet<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                while (rs != null && rs.next()) {
                    String name = rs.getString(1);
                    if (name != null && !name.isBlank()) {
                        applied.add(name.trim());
                    }
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return applied;
        }
        catch (SQLException ignored) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            return Set.of();
        }
    }

    private static boolean recordMigrationApplied(
            Connection connection,
            Statement statement,
            String safePrefix,
            String migrationName) throws SQLException {
        String safeMigration = catalogName(migrationName);
        String sql = "INSERT INTO " + safePrefix + "schema_migrations (name) VALUES ('" + safeMigration + "') ON CONFLICT DO NOTHING";
        return optionalDdl(connection, statement, sql);
    }

    private enum CatalogLookupStatus {
        FOUND,
        NOT_FOUND,
        ERROR
    }

    private record IndexDefinitionLookup(CatalogLookupStatus status, String definition) {
        static IndexDefinitionLookup found(String definition) {
            return new IndexDefinitionLookup(CatalogLookupStatus.FOUND, definition);
        }

        static IndexDefinitionLookup notFound() {
            return new IndexDefinitionLookup(CatalogLookupStatus.NOT_FOUND, null);
        }

        static IndexDefinitionLookup error() {
            return new IndexDefinitionLookup(CatalogLookupStatus.ERROR, null);
        }
    }

    private static IndexDefinitionLookup queryIndexDefinition(Connection connection, String indexName) {
        String safeName = catalogName(indexName).toLowerCase(Locale.ROOT);
        String sql = "SELECT pg_get_indexdef(idx.oid) FROM pg_class idx "
                + "JOIN pg_namespace n ON n.oid = idx.relnamespace "
                + "WHERE n.nspname = current_schema() AND idx.relkind IN ('i', 'I') AND idx.relname = '" + safeName + "' LIMIT 1";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            String def = null;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                if (rs != null && rs.next()) {
                    def = rs.getString(1);
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return def != null ? IndexDefinitionLookup.found(def) : IndexDefinitionLookup.notFound();
        }
        catch (SQLException failure) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            LOGGER.warning("Failed to inspect index " + safeName + "; migration will retry on next startup: "
                    + failure.getMessage());
            return IndexDefinitionLookup.error();
        }
    }

    /**
     * Lists existing native PostgreSQL child partitions for all event tables in {@code current_schema()}.
     * Returns an empty list when truly zero child partitions exist, or {@code null} on {@link SQLException}
     * so callers can defer recording migration completion until a subsequent startup succeeds.
     */
    private static List<String> findExistingNativeChildPartitions(Connection connection, String safePrefix) {
        String p = safePrefix.toLowerCase(Locale.ROOT);
        StringBuilder inList = new StringBuilder();
        for (int i = 0; i < ALL_EVENT_TABLES.size(); i++) {
            if (i > 0) {
                inList.append(',');
            }
            inList.append('\'').append(p).append(ALL_EVENT_TABLES.get(i)).append('\'');
        }
        String sql = "SELECT c.relname FROM pg_inherits i "
                + "JOIN pg_class c ON c.oid = i.inhrelid "
                + "JOIN pg_class parent ON parent.oid = i.inhparent "
                + "JOIN pg_namespace n ON n.oid = parent.relnamespace "
                + "WHERE n.nspname = current_schema() AND c.relkind = 'r' AND parent.relname IN (" + inList + ")";
        Savepoint savepoint = null;
        try {
            if (!connection.getAutoCommit()) {
                savepoint = connection.setSavepoint();
            }
            List<String> children = new ArrayList<>();
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                while (rs != null && rs.next()) {
                    String name = rs.getString(1);
                    if (name != null && !name.isBlank()) {
                        children.add(catalogName(name.trim()));
                    }
                }
            }
            if (savepoint != null) {
                connection.releaseSavepoint(savepoint);
            }
            return children;
        }
        catch (SQLException failure) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                    connection.releaseSavepoint(savepoint);
                }
                catch (SQLException ignored2) {
                }
            }
            LOGGER.warning("Failed to list native child partitions; storage parameter migration will retry on next startup: "
                    + failure.getMessage());
            return null;
        }
    }

    /**
     * Generates native PostgreSQL 17 declarative range partition DDL covering {@code [now - 1 chunk, now + precreateDays]}
     * plus a {@code _default} catch-all partition per event table so writes never fail on partition boundaries.
     */
    public static List<String> buildNativePartitionStatements(String prefix, long nowEpochSeconds, SchemaOptions options) {
        String p = validatePrefix(prefix);
        List<String> sql = new ArrayList<>();
        long horizonSeconds = options.nativePartitionPrecreateDays() * 86_400L;

        for (String table : ALL_EVENT_TABLES) {
            long step = chunkIntervalSecondsForTable(table, options);
            appendPartitionsForTable(sql, p + table, nowEpochSeconds, step, Math.max(horizonSeconds, step * 2L));
        }
        return sql;
    }

    private static void appendPartitionsForTable(List<String> out, String fullTable, long nowSeconds, long stepSeconds, long horizonSeconds) {
        long start = Math.floorDiv(nowSeconds, stepSeconds) * stepSeconds - stepSeconds;
        long end = nowSeconds + horizonSeconds;
        for (long from = start; from < end; from += stepSeconds) {
            long to = from + stepSeconds;
            String partName = partitionName(fullTable, from);
            out.add("CREATE TABLE IF NOT EXISTS " + partName + " PARTITION OF " + fullTable
                    + " FOR VALUES FROM (" + from + ") TO (" + to + ") WITH (" + APPEND_ONLY_STORAGE_PARAMS + ")");
        }
        out.add("CREATE TABLE IF NOT EXISTS " + fullTable + "_default PARTITION OF " + fullTable
                + " DEFAULT WITH (" + APPEND_ONLY_STORAGE_PARAMS + ")");
    }

    /**
     * Generates native PostgreSQL 17 declarative range partition DDL covering {@code [minEpochSeconds, maxEpochSeconds]}
     * for a single event table using the same step interval and naming scheme as {@link #buildNativePartitionStatements}.
     */
    public static List<String> buildNativePartitionStatementsForRange(
            String prefix, String table, long minEpochSeconds, long maxEpochSeconds, SchemaOptions options) {
        String p = validatePrefix(prefix);
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(options, "options");
        if (maxEpochSeconds < minEpochSeconds) {
            return List.of();
        }
        long stepSeconds = chunkIntervalSecondsForTable(table, options);
        long start = Math.floorDiv(minEpochSeconds, stepSeconds) * stepSeconds;
        long end = Math.floorDiv(maxEpochSeconds, stepSeconds) * stepSeconds;
        String fullTable = p + table;
        List<String> sql = new ArrayList<>();
        for (long from = start; from <= end; from += stepSeconds) {
            long to = from + stepSeconds;
            String partName = partitionName(fullTable, from);
            sql.add("CREATE TABLE IF NOT EXISTS " + partName + " PARTITION OF " + fullTable
                    + " FOR VALUES FROM (" + from + ") TO (" + to + ") WITH (" + APPEND_ONLY_STORAGE_PARAMS + ")");
        }
        return sql;
    }

    public static String partitionName(String fullTable, long rangeStartEpochSeconds) {
        return fullTable + "_p_" + PARTITION_SUFFIX_FMT.format(Instant.ofEpochSecond(rangeStartEpochSeconds));
    }

    /**
     * Ensures upcoming native PG 17 partitions exist (safe to call periodically from maintenance tasks).
     * Gracefully guards against {@code _default} partition data conflicts ({@code SQLSTATE 23514}) and
     * legacy range-overlap errors ({@code SQLSTATE 42P17}, e.g. during 12h &rarr; 24h interval upgrades)
     * so remaining partitions still get created without aborting maintenance or startup.
     */
    public static int ensureNativePartitions(Connection connection, String prefix, long nowEpochSeconds, SchemaOptions options) throws SQLException {
        List<String> statements = buildNativePartitionStatements(prefix, nowEpochSeconds, options);
        try (Statement stmt = connection.createStatement()) {
            return executeNativePartitionStatements(connection, stmt, statements);
        }
    }

    private static int executeNativePartitionStatements(Connection connection, Statement stmt, List<String> statements) throws SQLException {
        int executed = 0;
        for (String sql : statements) {
            Savepoint savepoint = connection.getAutoCommit() ? null : connection.setSavepoint();
            try {
                stmt.execute(sql);
                if (savepoint != null) {
                    connection.releaseSavepoint(savepoint);
                }
                executed++;
            }
            catch (SQLException e) {
                if (savepoint != null) {
                    try {
                        connection.rollback(savepoint);
                        connection.releaseSavepoint(savepoint);
                    }
                    catch (SQLException ignored) {
                    }
                }
                if (isDefaultPartitionConflict(e)) {
                    LOGGER.warning("Skipped native partition creation because existing rows in a _default partition "
                            + "overlap the requested range (remaining partitions will still be created): "
                            + e.getMessage() + " | DDL: " + sql);
                }
                else if (isPartitionRangeOverlap(e)) {
                    LOGGER.info("Skipped native partition whose range overlaps an existing partition "
                            + "(expected during 12h -> 24h partition interval transition): " + e.getMessage());
                }
                else {
                    throw e;
                }
            }
        }
        return executed;
    }

    private static boolean isDefaultPartitionConflict(SQLException e) {
        if ("23514".equals(e.getSQLState())) {
            return true;
        }
        String msg = e.getMessage();
        return msg != null && msg.toLowerCase(Locale.ROOT).contains("default partition");
    }

    private static boolean isPartitionRangeOverlap(SQLException e) {
        if ("42P17".equals(e.getSQLState())) {
            return true;
        }
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        return lower.contains("would overlap partition") || lower.contains("overlap");
    }

    private static String catalogName(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_]+")) throw new IllegalArgumentException("Invalid catalog identifier");
        return value;
    }

    static String validatePrefix(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return "";
        }
        return net.coreprotect.database.TablePrefix.of(prefix).raw();
    }
}
