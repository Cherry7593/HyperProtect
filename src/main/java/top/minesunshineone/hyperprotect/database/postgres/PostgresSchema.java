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

/**
 * Complete PostgreSQL 17 and PostgreSQL 17 + TimescaleDB 2.18+ DDL schema builder and initializer.
 *
 * <p>Supports two modes:
 * <ul>
 *   <li>{@link DatabaseType#POSTGRESQL}: Native PG 17 declarative {@code PARTITION BY RANGE (time)}
 *       with 12h/24h partitions for high-volume event tables ({@code block}, {@code container}, {@code item},
 *       {@code entity_container}) and 7d partitions for lower-volume event tables ({@code chat}, {@code command},
 *       {@code session}, {@code sign}, {@code entity_interaction}).</li>
 *   <li>{@link DatabaseType#POSTGRESQL_TIMESCALEDB}: Automatically verifies the {@code timescaledb} extension
 *       (gracefully degrading with a clear warning to native PG 17 partitioning if unavailable), configures
 *       hypertables with {@code by_range('time', chunkSeconds)}, 128×128 spatial grid segmentation
 *       ({@code grid_x = x >> 7}, {@code grid_z = z >> 7}), Hypercore columnstore secondary index on {@code ("user")}
 *       (with version-safe compatibility fallback), and automatic compression policies.</li>
 * </ul>
 *
 * <p>All event tables are 100% Append-Only in PostgreSQL/TimescaleDB mode; rollback state mutations are stored in
 * {@code <prefix>rollback_state} ({@link PostgresRollbackState}).
 */
public final class PostgresSchema {

    private static final Logger LOGGER = Logger.getLogger("HyperProtect");

    public static final long DEFAULT_LARGE_CHUNK_SECONDS = 43_200L; // 12 hours (block)
    public static final long DEFAULT_MEDIUM_CHUNK_SECONDS = 259_200L; // 3 days (container, item)
    public static final long DEFAULT_SMALL_CHUNK_SECONDS = 604_800L; // 7 days (entity_container & low-volume tables)
    public static final long DEFAULT_COMPRESS_AFTER_SECONDS = 43_200L; // 12 hours
    public static final int DEFAULT_PARTITION_PRECREATE_DAYS = 7;

    public static final List<String> LARGE_EVENT_TABLES = List.of("block", "container", "item", "entity_container");
    public static final List<String> SMALL_EVENT_TABLES = List.of("chat", "command", "session", "sign", "entity_interaction");
    public static final List<String> ALL_EVENT_TABLES = List.of(
            "block", "container", "item", "entity_container", "chat", "command", "session", "sign", "entity_interaction");
    public static final List<String> DEDUP_TABLES = List.of("blockstate_map", "item_meta_map", "skull_profile_map");

    private static final DateTimeFormatter PARTITION_SUFFIX_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmm").withZone(ZoneOffset.UTC);

    /**
     * Per-table runtime tracker for existing PostgreSQL / TimescaleDB tables whose {@code y} column
     * is still legacy {@code SMALLINT} (for example, compressed TimescaleDB hypertables awaiting offline
     * maintenance). Keyed by lowercase {@code <prefix><table>}; absent or {@code false} means {@code INTEGER}.
     */
    private static final ConcurrentHashMap<String, Boolean> LEGACY_SMALLINT_Y_TABLES = new ConcurrentHashMap<>();

    public static boolean usesLegacySmallIntY(String prefix, String table) {
        if (table == null || table.isEmpty()) {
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

    public record InitializationResult(
            DatabaseType requestedMode,
            DatabaseType effectiveMode,
            boolean timescaleExtensionAvailable,
            boolean hypercoreSecondaryIndexSupported,
            int statementsExecuted) {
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
        DatabaseType effectiveMode = requestedMode;

        if (requestedMode.isTimescaleDB()) {
            timescaleAvailable = detectAndEnsureTimescaleExtension(connection);
            if (!timescaleAvailable) {
                LOGGER.warning("TimescaleDB extension is not installed or unavailable on this PostgreSQL server. "
                        + "Gracefully falling back to native PostgreSQL 17 declarative time partitioning.");
                effectiveMode = DatabaseType.POSTGRESQL;
            }
        }

        int executed = 0;
        boolean hypercoreSupported = false;
        Set<String> compressedHypertables = Set.of();
        if (effectiveMode.isTimescaleDB()) {
            // Check shared lock capacity BEFORE running hypertable DDL so admins always see
            // the Chinese warning even if max_locks_per_transaction is too low.
            PostgresMaintenance.checkTimescaleLockCapacity(connection);
            compressedHypertables = findCompressedHypertables(connection);
        }

        try (Statement statement = connection.createStatement()) {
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
                                + "Rebuild during a maintenance window: " + upgrade);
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

            if (options.createIndexes() && isExtensionInstalled(connection, "pg_trgm")) {
                for (String trgmDdl : buildOptionalTrgmIndexStatements(safePrefix)) {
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
                    hypercoreSupported = applyHypercoreSecondaryIndexes(connection, statement, safePrefix);
                    applyTimescaleChunkSkipping(connection, statement, safePrefix);
                }
                HotWindows windows = configuredHotSeconds == null ? new HotWindows(options.compressAfterSeconds(), options.smallChunkSeconds())
                        : HotWindows.resolve(connection, safePrefix, configuredHotSeconds);
                LOGGER.info("TimescaleDB hot window: large=" + windows.large() + "s, small=" + windows.small() + "s");
                for (String policyDdl : buildTimescaleCompressionPolicyStatements(safePrefix, windows)) {
                    statement.execute(policyDdl);
                    executed++;
                }
            }
            else {
                long nowSeconds = System.currentTimeMillis() / 1000L;
                for (String partDdl : buildNativePartitionStatements(safePrefix, nowSeconds, options)) {
                    statement.execute(partDdl);
                    executed++;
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

        return new InitializationResult(requestedMode, effectiveMode, timescaleAvailable, hypercoreSupported, executed);
    }

    /**
     * Detects whether the {@code timescaledb} extension is installed (or can be enabled via {@code CREATE EXTENSION}).
     */
    public static boolean detectAndEnsureTimescaleExtension(Connection connection) {
        try (Statement statement = connection.createStatement()) {
            try (ResultSet rs = statement.executeQuery("SELECT 1 FROM pg_extension WHERE extname = 'timescaledb' LIMIT 1")) {
                if (rs != null && rs.next()) {
                    return true;
                }
            }
            try (ResultSet rs = statement.executeQuery("SELECT 1 FROM pg_available_extensions WHERE name = 'timescaledb' LIMIT 1")) {
                if (rs == null || !rs.next()) {
                    return false;
                }
            }
            return optionalDdl(connection, statement, "CREATE EXTENSION IF NOT EXISTS timescaledb");
        }
        catch (SQLException exception) {
            LOGGER.warning("Unable to probe TimescaleDB extension availability: " + exception.getMessage());
            return false;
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

        // 2. High-volume spatial event tables (100% Append-Only; 128x128 spatial grid columns)
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "block ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "block_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "grid_x INTEGER GENERATED ALWAYS AS (x >> 7) STORED, "
                + "grid_z INTEGER GENERATED ALWAYS AS (z >> 7) STORED, "
                + "type INTEGER NOT NULL, "
                + "state_id INTEGER NOT NULL DEFAULT 0, "
                + "data INTEGER NOT NULL DEFAULT 0, "
                + "meta_id BIGINT, "
                + "meta BYTEA COMPRESSION lz4, "
                + "blockdata BYTEA COMPRESSION lz4, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "container ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "container_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "grid_x INTEGER GENERATED ALWAYS AS (x >> 7) STORED, "
                + "grid_z INTEGER GENERATED ALWAYS AS (z >> 7) STORED, "
                + "type INTEGER NOT NULL, "
                + "data INTEGER NOT NULL DEFAULT 0, "
                + "amount INTEGER NOT NULL, "
                + "meta_id BIGINT, "
                + "metadata BYTEA COMPRESSION lz4, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "entity_container ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "entity_container_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "entity_spawn_rowid INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "grid_x INTEGER GENERATED ALWAYS AS (x >> 7) STORED, "
                + "grid_z INTEGER GENERATED ALWAYS AS (z >> 7) STORED, "
                + "type INTEGER NOT NULL, "
                + "data INTEGER NOT NULL DEFAULT 0, "
                + "amount INTEGER NOT NULL, "
                + "meta_id BIGINT, "
                + "metadata BYTEA COMPRESSION lz4, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "item ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "item_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "grid_x INTEGER GENERATED ALWAYS AS (x >> 7) STORED, "
                + "grid_z INTEGER GENERATED ALWAYS AS (z >> 7) STORED, "
                + "type INTEGER NOT NULL, "
                + "meta_id BIGINT, "
                + "data BYTEA COMPRESSION lz4, "
                + "amount INTEGER NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        // 3. Medium/small append-only event tables (7d chunk / partition)
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "entity_interaction ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "entity_interaction_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "entity_spawn_rowid INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "type INTEGER NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "metadata BYTEA COMPRESSION lz4, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "chat ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "chat_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "message TEXT NOT NULL, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "command ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "command_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "message TEXT NOT NULL, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "session ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "session_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "PRIMARY KEY (time, rowid)"
                + ")" + partitionClause);

        // co_sign: 8 inefficient line_1..line_8 prefix indexes intentionally omitted
        ddl.add("CREATE TABLE IF NOT EXISTS " + p + "sign ("
                + "rowid BIGINT NOT NULL DEFAULT nextval('" + p + "sign_rowid_seq'), "
                + "time BIGINT NOT NULL, "
                + "\"user\" INTEGER NOT NULL, "
                + "wid SMALLINT NOT NULL, "
                + "x INTEGER NOT NULL, "
                + "y INTEGER NOT NULL, "
                + "z INTEGER NOT NULL, "
                + "action SMALLINT NOT NULL, "
                + "color INTEGER NOT NULL DEFAULT 0, "
                + "color_secondary INTEGER NOT NULL DEFAULT 0, "
                + "data SMALLINT NOT NULL DEFAULT 0, "
                + "waxed SMALLINT NOT NULL DEFAULT 0, "
                + "face SMALLINT NOT NULL DEFAULT 0, "
                + "line_1 TEXT, line_2 TEXT, line_3 TEXT, line_4 TEXT, "
                + "line_5 TEXT, line_6 TEXT, line_7 TEXT, line_8 TEXT, "
                + "rolled_back SMALLINT NOT NULL DEFAULT 0, "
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
                + "rowid INTEGER GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                + "time BIGINT NOT NULL, "
                + "block_rowid BIGINT, "
                + "kill_rowid INTEGER UNIQUE, "
                + "uuid UUID NOT NULL UNIQUE, "
                + "wid SMALLINT NOT NULL, "
                + "current_wid SMALLINT NOT NULL, "
                + "origin_x DOUBLE PRECISION NOT NULL, "
                + "origin_y DOUBLE PRECISION NOT NULL, "
                + "origin_z DOUBLE PRECISION NOT NULL, "
                + "x DOUBLE PRECISION NOT NULL, "
                + "y DOUBLE PRECISION NOT NULL, "
                + "z DOUBLE PRECISION NOT NULL, "
                + "yaw REAL NOT NULL, "
                + "pitch REAL NOT NULL, "
                + "data BYTEA COMPRESSION lz4, "
                + "removed SMALLINT NOT NULL DEFAULT 0"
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
     * Generates unified spatial & secondary indexes across all PG tables.
     * Spatial index column order is strictly {@code (wid, x, z, y, time DESC, rowid DESC)}.
     * No redundant full-table {@code rolled_back} index is created on event tables.
     */
    public static List<String> buildStandardIndexStatements(String prefix) {
        String p = validatePrefix(prefix);
        List<String> idx = new ArrayList<>(48);

        // ID-only restore/override lookup cannot prune on time until it finds the source row.
        for (String table : List.of("block", "container", "entity_container", "item", "sign", "entity_interaction")) {
            idx.add("CREATE INDEX IF NOT EXISTS " + p + table + "_rowid_idx ON " + p + table + " (rowid)");
        }
        // co_block: spatial (wid, x, z, y, time DESC, rowid DESC) for point inspector, grid (wid, grid_x, grid_z, time DESC, rowid DESC)
        // for zero-sort hot-chunk radius scans, plus user, type, and partial rare-action index (a:click=2, a:kill=3, a:spawn=13).
        // Redundant (time DESC) index omitted because PRIMARY KEY (time, rowid) already serves backward time scans.
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "block_spatial_idx ON " + p + "block (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "block_grid_idx ON " + p + "block (wid, grid_x, grid_z, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "block_user_idx ON " + p + "block (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "block_type_idx ON " + p + "block (type, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "block_rare_action_idx ON " + p + "block (action, time DESC, rowid DESC) WHERE action IN (2, 3, 13)");

        // co_container
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "container_spatial_idx ON " + p + "container (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "container_grid_idx ON " + p + "container (wid, grid_x, grid_z, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "container_user_idx ON " + p + "container (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "container_type_idx ON " + p + "container (type, time DESC, rowid DESC)");

        // co_entity_container
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_container_spatial_idx ON " + p + "entity_container (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_container_grid_idx ON " + p + "entity_container (wid, grid_x, grid_z, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_container_spawn_idx ON " + p + "entity_container (entity_spawn_rowid, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_container_user_idx ON " + p + "entity_container (\"user\", time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "entity_container_type_idx ON " + p + "entity_container (type, time DESC, rowid DESC)");

        // co_item
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "item_spatial_idx ON " + p + "item (wid, x, z, y, time DESC, rowid DESC)");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "item_grid_idx ON " + p + "item (wid, grid_x, grid_z, time DESC, rowid DESC)");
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
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "user_lower_idx ON " + p + "user (LOWER(\"user\"))");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "user_uuid_idx ON " + p + "user (uuid) WHERE uuid IS NOT NULL");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "username_log_uuid_user_idx ON " + p + "username_log (uuid, \"user\")");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "username_log_user_lower_idx ON " + p + "username_log (LOWER(\"user\"))");
        idx.add("CREATE INDEX IF NOT EXISTS " + p + "username_log_uuid_time_idx ON " + p + "username_log (uuid, time DESC, rowid DESC)");

        return idx;
    }

    /**
     * Generates optional {@code pg_trgm} GIN indexes on {@code chat.message} and {@code command.message}
     * (applied automatically during initialization only when the {@code pg_trgm} extension is installed).
     */
    public static List<String> buildOptionalTrgmIndexStatements(String prefix) {
        String p = validatePrefix(prefix);
        return List.of(
                "CREATE INDEX IF NOT EXISTS " + p + "chat_msg_trgm_idx ON " + p + "chat USING gin (LOWER(message) gin_trgm_ops)",
                "CREATE INDEX IF NOT EXISTS " + p + "command_msg_trgm_idx ON " + p + "command USING gin (LOWER(message) gin_trgm_ops)"
        );
    }

    /**
     * Returns the optimal chunk / partition time interval (in seconds) for each event table:
     * <ul>
     *   <li>{@code block}: {@code options.largeChunkSeconds()} (default 12h) to keep high-volume hot chunks compact in {@code shared_buffers}.</li>
     *   <li>{@code container}, {@code item}: 3 days (clamped to {@code [largeChunkSeconds, smallChunkSeconds]}) to reduce chunk/lock count 6x and improve Hypercore segment density.</li>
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
     * Generates TimescaleDB 2.18+ Hypercore columnstore sparse index DDL:
     * <ul>
     *   <li>{@code block}: {@code bloom("user"), bloom(type), bloom(action), minmax(y)} for player, type, action (click/kill/spawn), and Y-range pruning.</li>
     *   <li>{@code container}, {@code item}: {@code bloom("user"), bloom(type), minmax(y)}.</li>
     *   <li>{@code entity_container}: {@code bloom("user"), bloom(type), bloom(entity_spawn_rowid), minmax(entity_spawn_rowid), minmax(y)}.</li>
     *   <li>{@code entity_interaction}: {@code bloom("user"), bloom(entity_spawn_rowid), minmax(entity_spawn_rowid), minmax(x), minmax(z), minmax(y)}.</li>
     *   <li>{@code sign}, {@code chat}, {@code command}, {@code session}: {@code bloom("user"), minmax(x), minmax(z), minmax(y)} for spatial and player pruning.</li>
     * </ul>
     */
    public static List<String> buildHypercoreSecondaryIndexStatements(String prefix) {
        String p = validatePrefix(prefix);
        List<String> sql = new ArrayList<>(ALL_EVENT_TABLES.size());
        for (String table : LARGE_EVENT_TABLES) {
            String full = p + table;
            String spec = switch (table) {
                case "block" -> "bloom(\"user\"), bloom(type), bloom(action), minmax(y)";
                case "entity_container" -> "bloom(\"user\"), bloom(type), bloom(entity_spawn_rowid), minmax(entity_spawn_rowid), minmax(y)";
                default -> "bloom(\"user\"), bloom(type), minmax(y)";
            };
            sql.add("ALTER TABLE " + full + " SET (timescaledb.sparse_index = '" + spec + "')");
        }
        for (String table : SMALL_EVENT_TABLES) {
            String full = p + table;
            String spec = "entity_interaction".equals(table)
                    ? "bloom(\"user\"), bloom(entity_spawn_rowid), minmax(entity_spawn_rowid), minmax(x), minmax(z), minmax(y)"
                    : "bloom(\"user\"), minmax(x), minmax(z), minmax(y)";
            sql.add("ALTER TABLE " + full + " SET (timescaledb.sparse_index = '" + spec + "')");
        }
        return sql;
    }

    /**
     * Generates TimescaleDB 2.16+ chunk-skipping DDL on {@code wid}, {@code user}, {@code type},
     * {@code entity_spawn_rowid}, and {@code rowid} so whole compressed chunks outside a query's
     * world, player, material, entity, or ID range are pruned before scan.
     */
    public static List<String> buildTimescaleChunkSkippingStatements(String prefix) {
        String p = validatePrefix(prefix);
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
        HotWindows windows = HotWindows.resolve(connection, prefix, 0);
        try (Statement s = connection.createStatement(); ResultSet updates = s.executeQuery(windows.reconcileSql(prefix))) {
            if (updates.next()) LOGGER.info("TimescaleDB updated hot window: large=" + windows.large() + "s, small=" + windows.small() + "s");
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
        for (String table : LARGE_EVENT_TABLES) {
            sql.add("SELECT add_compression_policy('" + p + table + "', compress_after => BIGINT '"
                    + windows.large() + "', if_not_exists => TRUE)");
        }
        for (String table : SMALL_EVENT_TABLES) {
            sql.add("SELECT add_compression_policy('" + p + table + "', compress_after => BIGINT '"
                    + windows.small() + "', if_not_exists => TRUE)");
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
                    LOGGER.warning("检测到超表 " + target.tableName()
                            + " 已存在压缩数据块，启动阶段已跳过新建索引 " + target.indexName()
                            + " 以避免阻塞启动或触发锁表限制。请在维护窗口确认 max_locks_per_transaction >= 4096 后手动执行：" + ddl);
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

    private static Set<String> findCompressedHypertables(Connection connection) {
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

    private static boolean indexExistsInCurrentSchema(Connection connection, String indexName) {
        String safeName = validatePrefix(indexName).toLowerCase(Locale.ROOT);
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

    static boolean isExtensionInstalled(Connection connection, String extensionName) {
        String safeName = validatePrefix(extensionName).toLowerCase(Locale.ROOT);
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
            LOGGER.warning("Skipped optional TimescaleDB DDL: " + unsupported.getMessage());
            return false;
        }
        if (savepoint != null) {
            connection.releaseSavepoint(savepoint);
        }
        return true;
    }

    private static boolean applyHypercoreSecondaryIndexes(Connection connection, Statement statement, String prefix) throws SQLException {
        boolean any = false;
        for (String ddl : buildHypercoreSecondaryIndexStatements(prefix)) {
            if (optionalDdl(connection, statement, ddl)) {
                any = true;
            }
        }
        return any;
    }

    private static void applyTimescaleChunkSkipping(Connection connection, Statement statement, String prefix) throws SQLException {
        // Attempt enabling chunk skipping at session scope when supported; if server-level GUC is off
        // and restricted, optionalDdl gracefully skips without interrupting initialization.
        optionalDdl(connection, statement, "SET timescaledb.enable_chunk_skipping = on");
        for (String ddl : buildTimescaleChunkSkippingStatements(prefix)) {
            if (!optionalDdl(connection, statement, ddl)) {
                return;
            }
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
                    + " FOR VALUES FROM (" + from + ") TO (" + to + ")");
        }
        out.add("CREATE TABLE IF NOT EXISTS " + fullTable + "_default PARTITION OF " + fullTable + " DEFAULT");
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
                    + " FOR VALUES FROM (" + from + ") TO (" + to + ")");
        }
        return sql;
    }

    public static String partitionName(String fullTable, long rangeStartEpochSeconds) {
        return fullTable + "_p_" + PARTITION_SUFFIX_FMT.format(Instant.ofEpochSecond(rangeStartEpochSeconds));
    }

    /**
     * Ensures upcoming native PG 17 partitions exist (safe to call periodically from maintenance tasks).
     */
    public static int ensureNativePartitions(Connection connection, String prefix, long nowEpochSeconds, SchemaOptions options) throws SQLException {
        List<String> statements = buildNativePartitionStatements(prefix, nowEpochSeconds, options);
        try (Statement stmt = connection.createStatement()) {
            for (String sql : statements) {
                stmt.execute(sql);
            }
        }
        return statements.size();
    }

    static String validatePrefix(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return "";
        }
        for (int i = 0; i < prefix.length(); i++) {
            char c = prefix.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
            if (!valid) {
                throw new IllegalArgumentException("Invalid table prefix for PostgreSQL schema: " + prefix);
            }
        }
        return prefix;
    }
}
