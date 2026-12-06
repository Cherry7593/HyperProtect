package top.minesunshineone.hyperprotect.database.postgres;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Logger;

import org.postgresql.copy.CopyManager;
import org.postgresql.core.BaseConnection;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.ConsumerEntitySpawnUpdates;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.RelationalConsumerWriteBatch;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.utility.serialize.BinaryCodecSupport;

/**
 * High-throughput PostgreSQL 17 / TimescaleDB {@link ConsumerWriteBatch} implementation.
 *
 * <ul>
 *   <li>High-volume tables ({@code block}, {@code container}, {@code entity_container}, {@code item}) buffer typed
 *       rows with client-allocated Hi-Lo {@code rowid}s ({@link PostgresHiLoSequence}) and flush via
 *       pgjdbc {@code COPY ... FROM STDIN (FORMAT BINARY)} ({@link PostgresBinaryCopyEncoder}) for large batches
 *       (&ge; {@link #COPY_BINARY_MIN_ROWS}), or single-RTT {@code INSERT INTO ... SELECT * FROM UNNEST(...)} for
 *       small/medium batches.</li>
 *   <li>Failed batches automatically isolate poison rows via {@code SAVEPOINT} binary-split bisection so one bad row
 *       never aborts an entire 1,000-row batch.</li>
 *   <li>Rollback status updates are routed exclusively to {@link PostgresRollbackState} ({@code co_rollback_state}),
 *       keeping all event tables 100% Append-Only.</li>
 *   <li>Lower-volume tables and mapping-cache staging share the same transaction via {@link RelationalConsumerWriteBatch}.</li>
 * </ul>
 */
public final class PostgresCopyWriteBatch implements ConsumerWriteBatch {

    private static final Logger LOGGER = Logger.getLogger("HyperProtect");

    public static final int DEFAULT_FLUSH_THRESHOLD = 1000;
    public static final int COPY_BINARY_MIN_ROWS = 64;
    /** Maximum high-volume flushes amortized under a single cycle-level SAVEPOINT (~16k rows). */
    public static final int MAX_REPLAY_CHUNKS_PER_SAVEPOINT = 16;

    private static final PostgresHiLoSequence SHARED_HI_LO = new PostgresHiLoSequence();

    public record BlockRow(
            long rowId, long time, int userId, short worldId, int x, int y, int z,
            int type, int data, byte[] meta, byte[] blockData, short action, short rolledBack) {
    }

    public record ContainerRow(
            long rowId, long time, int userId, short worldId, int x, int y, int z,
            int type, int data, int amount, byte[] metadata, short action, short rolledBack) {
    }

    public record EntityContainerRow(
            long rowId, long time, int userId, int entitySpawnRowId, short worldId, int x, int y, int z,
            int type, int data, int amount, byte[] metadata, short action, short rolledBack) {
    }

    public record ItemRow(
            long rowId, long time, int userId, short worldId, int x, int y, int z,
            int type, byte[] data, int amount, short action, short rolledBack) {
    }

    private final Connection connection;
    private final DatabaseType databaseType;
    private final String prefix;
    private final PostgresHiLoSequence hiLo;
    private final RelationalConsumerWriteBatch delegate;
    private final int flushThreshold;
    private final int copyMinRows;

    private final List<BlockRow> blockBuffer = new ArrayList<>(256);
    private final List<ContainerRow> containerBuffer = new ArrayList<>(256);
    private final List<EntityContainerRow> entityContainerBuffer = new ArrayList<>(128);
    private final List<ItemRow> itemBuffer = new ArrayList<>(128);

    private final DeduplicationStore.WriteDictionary dictionary;
    private record SkullRow(int rowId, long time, DeduplicationStore.SkullProfile profile) {}
    private record ReplayChunk<T>(String tableName, List<T> rows, ChunkWriter<T> writer) {
        void replay() throws SQLException {
            writer.write(rows);
        }
    }
    private final java.util.ArrayDeque<Integer> skullIds = new java.util.ArrayDeque<>();
    private final List<SkullRow> skullBuffer = new ArrayList<>();
    private final List<ReplayChunk<?>> cycleReplayLog = new ArrayList<>();
    private boolean inTransaction = false;
    private String cycleSavepointName = null;
    private int savepointCounter = 0;

    public PostgresCopyWriteBatch(Connection connection, DatabaseType databaseType) throws SQLException {
        this(connection, databaseType, ConfigHandler.prefix, SHARED_HI_LO, DEFAULT_FLUSH_THRESHOLD, COPY_BINARY_MIN_ROWS);
    }

    public PostgresCopyWriteBatch(
            Connection connection,
            DatabaseType databaseType,
            String prefix,
            PostgresHiLoSequence hiLo,
            int flushThreshold,
            int copyMinRows) throws SQLException {
        this.connection = Objects.requireNonNull(connection, "connection");
        TablePrefix tables = TablePrefix.of(prefix);
        this.prefix = tables.raw();
        this.dictionary = Database.deduplicationStore().new WriteDictionary(connection, this.prefix);
        this.databaseType = Objects.requireNonNull(databaseType, "databaseType");
        this.hiLo = Objects.requireNonNull(hiLo, "hiLo");
        this.flushThreshold = Math.max(1, flushThreshold);
        this.copyMinRows = Math.max(1, copyMinRows);
        this.delegate = new RelationalConsumerWriteBatch(connection, databaseType, tables);
    }

    public static PostgresHiLoSequence sharedHiLo() {
        return SHARED_HI_LO;
    }

    @Override
    public void begin() throws Exception {
        clearBuffers();
        cycleSavepointName = null;
        cycleReplayLog.clear();
        delegate.begin();
        inTransaction = true;
    }

    @Override
    public boolean commit() throws Exception {
        try {
            flushAllHighVolumeBuffers();
            releaseCycleSavepoint();
        }
        catch (SQLException exception) {
            clearBuffers();
            cycleSavepointName = null;
            cycleReplayLog.clear();
            inTransaction = false;
            delegate.rollback();
            throw exception;
        }
        boolean committed = delegate.commit();
        inTransaction = false;
        dictionary.finished(committed && delegate.writesCommitted());
        return committed;
    }

    @Override
    public boolean wasCommitAttempted() {
        return delegate.wasCommitAttempted();
    }

    @Override
    public boolean wasCommitDefinitelyRejected() {
        return delegate.wasCommitDefinitelyRejected();
    }

    @Override
    public Throwable getCommitFailure() {
        return delegate.getCommitFailure();
    }

    @Override
    public Throwable getDeferredFlushFailure() {
        return delegate.getDeferredFlushFailure();
    }

    @Override
    public void rollback() {
        clearBuffers();
        cycleSavepointName = null;
        cycleReplayLog.clear();
        inTransaction = false;
        delegate.rollback();
    }

    @Override
    public void executeAtomically(String name, Database.SavepointOperation operation) throws Exception {
        flushAllHighVolumeBuffers();
        releaseCycleSavepoint();
        try {
            delegate.executeAtomically(name, () -> {
                operation.execute();
                flushAllHighVolumeBuffers();
                releaseCycleSavepoint();
            });
        }
        catch (Exception exception) {
            clearBuffers();
            cycleSavepointName = null;
            cycleReplayLog.clear();
            throw exception;
        }
    }

    @Override
    public int resolveUserId(String user, String uuid) throws Exception {
        return delegate.resolveUserId(BinaryCodecSupport.sanitizePostgresText(user), BinaryCodecSupport.sanitizePostgresText(uuid));
    }

    @Override
    public void recordUsername(String user, String uuid, int retainHistory, int time) throws Exception {
        delegate.recordUsername(BinaryCodecSupport.sanitizePostgresText(user), BinaryCodecSupport.sanitizePostgresText(uuid), retainHistory, time);
    }

    @Override
    public void updateDatabaseLock(int status, int time) throws Exception {
        // PostgreSQL uses session-level PostgresAdvisoryLock; keep no-op or delegate only if table lock requested.
    }

    @Override
    public void addReference(ReferenceKind kind, int batchCount, int id, String value) throws Exception {
        delegate.addReference(kind, batchCount, id, BinaryCodecSupport.sanitizePostgresText(value));
    }

    static short smallint(int value) throws SQLException {
        if (value < Short.MIN_VALUE || value > Short.MAX_VALUE) {
            throw new SQLException("Audit value outside the PostgreSQL SMALLINT range: " + value, "22003");
        }
        return (short) value;
    }

    @Override
    public void addBlock(int batchCount, int time, int userId, int worldId, int x, int y, int z, int type, int data, byte[] meta, byte[] blockData, int action, int rolledBack) throws Exception {
        long rowId = hiLo.nextId(connection, PostgresHiLoSequence.sequenceName(prefix, "block"));
        blockBuffer.add(new BlockRow(
                rowId, Integer.toUnsignedLong(time), userId, smallint(worldId), x, y, z,
                type, data, meta, blockData, smallint(action), smallint(rolledBack)));
        if (blockBuffer.size() >= flushThreshold) {
            flushBlocks();
        }
    }

    @Override
    public long addBlockReturningId(int time, int userId, int worldId, int x, int y, int z, int type, int data, byte[] meta, byte[] blockData, int action, int rolledBack) throws Exception {
        long rowId = hiLo.nextId(connection, PostgresHiLoSequence.sequenceName(prefix, "block"));
        blockBuffer.add(new BlockRow(
                rowId, Integer.toUnsignedLong(time), userId, smallint(worldId), x, y, z,
                type, data, meta, blockData, smallint(action), smallint(rolledBack)));
        // rowId is allocated client-side via Hi-Lo and no FK or same-tx SELECT requires premature
        // visibility before executeAtomically/commit; preserve full binary COPY batches.
        if (blockBuffer.size() >= flushThreshold) {
            flushBlocks();
        }
        return rowId;
    }

    @Override
    public int addSkull(int time, String owner, String skin) throws Exception {
        String cleanSkin = BinaryCodecSupport.sanitizePostgresText(skin);
        if (skullIds.isEmpty()) {
            try (var reserve = connection.prepareStatement("SELECT nextval(pg_get_serial_sequence(?, 'rowid')) FROM generate_series(1,32)")) {
                reserve.setString(1, prefix + "skull");
                try (var rs = reserve.executeQuery()) {
                    while (rs.next()) skullIds.add(Math.toIntExact(rs.getLong(1)));
                }
            }
        }
        int id = skullIds.removeFirst();
        skullBuffer.add(new SkullRow(id, Integer.toUnsignedLong(time), new DeduplicationStore.SkullProfile(
                BinaryCodecSupport.sanitizePostgresText(owner), cleanSkin == null ? null : cleanSkin.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        if (skullBuffer.size() >= flushThreshold) flushSkulls();
        return id;
    }

    @Override
    public void addContainer(int batchCount, int time, int userId, int worldId, int x, int y, int z, int type, int data, int amount, byte[] metadata, int action, int rolledBack) throws Exception {
        long rowId = hiLo.nextId(connection, PostgresHiLoSequence.sequenceName(prefix, "container"));
        containerBuffer.add(new ContainerRow(
                rowId, Integer.toUnsignedLong(time), userId, smallint(worldId), x, y, z,
                type, data, amount, metadata, smallint(action), smallint(rolledBack)));
        if (containerBuffer.size() >= flushThreshold) {
            flushContainers();
        }
    }

    @Override
    public void addEntityContainer(int batchCount, int time, int userId, int entitySpawnRowId, int worldId, int x, int y, int z, int type, int data, int amount, byte[] metadata, int action, int rolledBack) throws Exception {
        long rowId = hiLo.nextId(connection, PostgresHiLoSequence.sequenceName(prefix, "entity_container"));
        entityContainerBuffer.add(new EntityContainerRow(
                rowId, Integer.toUnsignedLong(time), userId, entitySpawnRowId, smallint(worldId), x, y, z,
                type, data, amount, metadata, smallint(action), smallint(rolledBack)));
        if (entityContainerBuffer.size() >= flushThreshold) {
            flushEntityContainers();
        }
    }

    @Override
    public void addItem(int batchCount, int time, int userId, int worldId, int x, int y, int z, int type, byte[] data, int amount, int action, int rolledBack) throws Exception {
        long rowId = hiLo.nextId(connection, PostgresHiLoSequence.sequenceName(prefix, "item"));
        itemBuffer.add(new ItemRow(
                rowId, Integer.toUnsignedLong(time), userId, smallint(worldId), x, y, z,
                type, data, amount, smallint(action), smallint(rolledBack)));
        if (itemBuffer.size() >= flushThreshold) {
            flushItems();
        }
    }

    @Override
    public void addChat(int batchCount, long time, int userId, int worldId, int x, int y, int z, String message) throws Exception {
        delegate.addChat(batchCount, time, userId, worldId, x, PostgresSchema.adaptYCoordinate(prefix, "chat", y), z, BinaryCodecSupport.sanitizePostgresText(message));
    }

    @Override
    public void addCommand(int batchCount, long time, int userId, int worldId, int x, int y, int z, String message) throws Exception {
        delegate.addCommand(batchCount, time, userId, worldId, x, PostgresSchema.adaptYCoordinate(prefix, "command", y), z, BinaryCodecSupport.sanitizePostgresText(message));
    }

    @Override
    public void addSession(int batchCount, int time, int userId, int worldId, int x, int y, int z, int action) throws Exception {
        delegate.addSession(batchCount, time, userId, worldId, x, PostgresSchema.adaptYCoordinate(prefix, "session", y), z, action);
    }

    @Override
    public void addSign(int batchCount, int time, int userId, int worldId, int x, int y, int z, int action, int color, int colorSecondary, int data, int waxed, int face, String[] lines) throws Exception {
        String[] clean = new String[lines.length];
        for (int i = 0; i < lines.length; i++) {
            clean[i] = BinaryCodecSupport.sanitizePostgresText(lines[i]);
        }
        delegate.addSign(batchCount, time, userId, worldId, x, PostgresSchema.adaptYCoordinate(prefix, "sign", y), z, action, color, colorSecondary, data, waxed, face, clean);
    }

    @Override
    public int addEntity(int time, byte[] data) throws Exception {
        return delegate.addEntity(time, data);
    }

    @Override
    public int addEntitySpawn(int time, Long blockRowId, Integer killRowId, UUID uuid, int originWorldId, int currentWorldId, double originX, double originY, double originZ, double currentX, double currentY, double currentZ, float yaw, float pitch, byte[] data, int removed) throws Exception {
        return delegate.addEntitySpawn(time, blockRowId, killRowId, uuid, originWorldId, currentWorldId, originX, originY, originZ, currentX, currentY, currentZ, yaw, pitch, data, removed);
    }

    @Override
    public void linkEntitySpawnBlock(int trackingRowId, long blockRowId) throws Exception {
        delegate.linkEntitySpawnBlock(trackingRowId, blockRowId);
    }

    @Override
    public void linkEntitySpawnKill(UUID uuid, int killRowId) throws Exception {
        delegate.linkEntitySpawnKill(uuid, killRowId);
    }

    @Override
    public boolean checkpointEntitySpawn(int trackingRowId, int worldId, double x, double y, double z, float yaw, float pitch) throws Exception {
        return delegate.checkpointEntitySpawn(trackingRowId, worldId, x, y, z, yaw, pitch);
    }

    @Override
    public void addEntityInteraction(int time, int userId, int entitySpawnRowId, int worldId, int x, int y, int z, int type, int action, byte[] metadata, int rolledBack) throws Exception {
        delegate.addEntityInteraction(time, userId, entitySpawnRowId, worldId, x, PostgresSchema.adaptYCoordinate(prefix, "entity_interaction", y), z, type, action, metadata, rolledBack);
    }

    @Override
    public void updateRolledBack(int target, int rolledBack, List<Long> rowIds) throws Exception {
        short tableId = PostgresRollbackState.tableIdForTarget(target);
        PostgresRollbackState.applyByRowIds(connection, prefix, tableId, rolledBack, rowIds, System.currentTimeMillis() / 1000L);
    }

    @Override
    public void updateRolledBackRows(int target, int rolledBack, List<Object[]> rows) throws Exception {
        short tableId = PostgresRollbackState.tableIdForTarget(target);
        PostgresRollbackState.applyForRows(connection, prefix, tableId, rolledBack, rows, System.currentTimeMillis() / 1000L);
    }

    @Override
    public ConsumerEntitySpawnUpdates entitySpawnUpdates() throws Exception {
        return delegate.entitySpawnUpdates();
    }

    @Override
    public void close() throws Exception {
        clearBuffers();
        cycleSavepointName = null;
        cycleReplayLog.clear();
        inTransaction = false;
        delegate.close();
    }

    public void flushAllHighVolumeBuffers() throws SQLException {
        flushSkulls();
        flushBlocks();
        flushContainers();
        flushEntityContainers();
        flushItems();
    }

    private void clearBuffers() {
        dictionary.finished(false);
        skullBuffer.clear();
        blockBuffer.clear();
        containerBuffer.clear();
        entityContainerBuffer.clear();
        itemBuffer.clear();
    }

    private void flushSkulls() throws SQLException {
        if (skullBuffer.isEmpty()) return;
        Integer[] profiles = dictionary.profileIds(skullBuffer.stream().map(SkullRow::profile).toArray(DeduplicationStore.SkullProfile[]::new));
        try (var insert = connection.prepareStatement("INSERT INTO " + prefix + "skull(rowid,time,profile_id) SELECT * FROM unnest(?::int[],?::bigint[],?::int[])")) {
            bindArray(insert, 1, "int4", skullBuffer.stream().map(SkullRow::rowId).toArray(Integer[]::new));
            bindArray(insert, 2, "bigint", skullBuffer.stream().map(SkullRow::time).toArray(Long[]::new));
            bindArray(insert, 3, "int4", profiles);
            insert.executeUpdate();
        }
        skullBuffer.clear();
    }

    private void flushBlocks() throws SQLException {
        if (blockBuffer.isEmpty()) {
            return;
        }
        List<BlockRow> rows = new ArrayList<>(blockBuffer);
        blockBuffer.clear();
        flushWithBisect("block", rows, this::writeBlocksChunk);
    }

    private void flushContainers() throws SQLException {
        if (containerBuffer.isEmpty()) {
            return;
        }
        List<ContainerRow> rows = new ArrayList<>(containerBuffer);
        containerBuffer.clear();
        flushWithBisect("container", rows, this::writeContainersChunk);
    }

    private void flushEntityContainers() throws SQLException {
        if (entityContainerBuffer.isEmpty()) {
            return;
        }
        List<EntityContainerRow> rows = new ArrayList<>(entityContainerBuffer);
        entityContainerBuffer.clear();
        flushWithBisect("entity_container", rows, this::writeEntityContainersChunk);
    }

    private void flushItems() throws SQLException {
        if (itemBuffer.isEmpty()) {
            return;
        }
        List<ItemRow> rows = new ArrayList<>(itemBuffer);
        itemBuffer.clear();
        flushWithBisect("item", rows, this::writeItemsChunk);
    }

    @FunctionalInterface
    interface ChunkWriter<T> {
        void write(List<T> rows) throws SQLException;
    }

    /**
     * Executes a high-volume batch flush without happy-path per-flush {@code SAVEPOINT} overhead while
     * preserving 100% {@code 22*} poison-row isolation.
     *
     * <p><b>Subtransaction &amp; Recovery Invariant:</b>
     * <ul>
     *   <li>Outside an explicit transaction ({@code inTransaction == false}), executes {@code COPY}/{@code UNNEST}
     *       directly with <b>0 savepoints</b> on the happy path; only on a {@code 22*} data exception does it bisect
     *       recursively to isolate the bad row.</li>
     *   <li>Inside a multi-table Consumer transaction ({@code inTransaction == true}), lazily establishes at most
     *       <b>1 outer cycle savepoint</b> per window of {@value #MAX_REPLAY_CHUNKS_PER_SAVEPOINT} flushes
     *       (~16,000 rows), reducing a 16k-row cycle from 16+ savepoints (32+ RTTs &amp; 16 subtx XIDs) to 1.</li>
     *   <li>If any flush fails inside a transaction, rolls back to the cycle savepoint (keeping earlier
     *       {@code delegate} writes intact) and clears uncommitted dictionary entries:
     *       non-{@code 22*} systemic failures (e.g. {@code 40001}) propagate immediately; {@code 22*} data
     *       exceptions replay prior good chunks in the window and bisect only the failing chunk via
     *       {@link #bisectWithSavepoint}.</li>
     * </ul>
     */
    <T> void flushWithBisect(String tableName, List<T> rows, ChunkWriter<T> writer) throws SQLException {
        if (rows.isEmpty()) {
            return;
        }
        if (!inTransaction) {
            flushDirectWithAutoCommitBisect(tableName, rows, writer);
            return;
        }
        ensureCycleSavepoint();
        try {
            writer.write(rows);
            cycleReplayLog.add(new ReplayChunk<>(tableName, rows, writer));
            if (cycleReplayLog.size() >= MAX_REPLAY_CHUNKS_PER_SAVEPOINT) {
                releaseCycleSavepoint();
            }
            return;
        }
        catch (SQLException failure) {
            rollbackAndReleaseCycleSavepoint(failure);
            String state = failure.getSQLState();
            if (state == null || !state.startsWith("22")) {
                cycleReplayLog.clear();
                throw failure;
            }
            List<ReplayChunk<?>> priorGoodChunks = new ArrayList<>(cycleReplayLog);
            cycleReplayLog.clear();
            for (ReplayChunk<?> prior : priorGoodChunks) {
                prior.replay();
            }
            if (rows.size() == 1) {
                LOGGER.warning("Isolated and skipped poison row in " + prefix + tableName + ": " + failure.getMessage());
                return;
            }
            int mid = rows.size() / 2;
            bisectWithSavepoint(tableName, rows.subList(0, mid), writer);
            bisectWithSavepoint(tableName, rows.subList(mid, rows.size()), writer);
        }
    }

    private void ensureCycleSavepoint() throws SQLException {
        if (cycleSavepointName != null) {
            return;
        }
        String spName = "hp_hv_cycle_" + (++savepointCounter);
        try (Statement sp = connection.createStatement()) {
            sp.execute("SAVEPOINT " + spName);
        }
        cycleSavepointName = spName;
    }

    private void releaseCycleSavepoint() throws SQLException {
        String spName = cycleSavepointName;
        cycleSavepointName = null;
        cycleReplayLog.clear();
        if (spName == null) {
            return;
        }
        try (Statement sp = connection.createStatement()) {
            sp.execute("RELEASE SAVEPOINT " + spName);
        }
    }

    private void rollbackAndReleaseCycleSavepoint(SQLException failure) throws SQLException {
        String spName = cycleSavepointName;
        cycleSavepointName = null;
        if (spName == null) {
            dictionary.finished(false);
            return;
        }
        try (Statement sp = connection.createStatement()) {
            sp.execute("ROLLBACK TO SAVEPOINT " + spName);
            dictionary.finished(false);
            sp.execute("RELEASE SAVEPOINT " + spName);
        }
        catch (SQLException rollbackError) {
            failure.addSuppressed(rollbackError);
            throw failure;
        }
    }

    private <T> void flushDirectWithAutoCommitBisect(String tableName, List<T> rows, ChunkWriter<T> writer) throws SQLException {
        try {
            writer.write(rows);
            return;
        }
        catch (SQLException failure) {
            dictionary.finished(false);
            String state = failure.getSQLState();
            if (state == null || !state.startsWith("22")) {
                throw failure;
            }
            if (rows.size() == 1) {
                LOGGER.warning("Isolated and skipped poison row in " + prefix + tableName + ": " + failure.getMessage());
                return;
            }
        }
        int mid = rows.size() / 2;
        flushDirectWithAutoCommitBisect(tableName, rows.subList(0, mid), writer);
        flushDirectWithAutoCommitBisect(tableName, rows.subList(mid, rows.size()), writer);
    }

    private <T> void bisectWithSavepoint(String tableName, List<T> rows, ChunkWriter<T> writer) throws SQLException {
        if (rows.isEmpty()) {
            return;
        }
        String spName = "hp_batch_" + (++savepointCounter);
        try (Statement sp = connection.createStatement()) {
            sp.execute("SAVEPOINT " + spName);
            try {
                writer.write(rows);
                sp.execute("RELEASE SAVEPOINT " + spName);
                return;
            }
            catch (SQLException failure) {
                try {
                    sp.execute("ROLLBACK TO SAVEPOINT " + spName);
                    dictionary.finished(false);
                    sp.execute("RELEASE SAVEPOINT " + spName);
                }
                catch (SQLException rollbackError) {
                    failure.addSuppressed(rollbackError);
                    throw failure;
                }
                String state = failure.getSQLState();
                if (state == null || !state.startsWith("22")) {
                    throw failure;
                }
                if (rows.size() == 1) {
                    LOGGER.warning("Isolated and skipped poison row in " + prefix + tableName + ": " + failure.getMessage());
                    return;
                }
            }
        }
        int mid = rows.size() / 2;
        bisectWithSavepoint(tableName, rows.subList(0, mid), writer);
        bisectWithSavepoint(tableName, rows.subList(mid, rows.size()), writer);
    }

    private void writeBlocksChunk(List<BlockRow> rows) throws SQLException {
        Long[] ids = dictionary.itemIds(rows.stream().map(BlockRow::meta).toArray(byte[][]::new));
        boolean legacySmallIntY = PostgresSchema.usesLegacySmallIntY(prefix, "block");
        if (rows.size() >= copyMinRows && canUseBinaryCopy()) {
            byte[] payload = encodeBlocksBinaryCopy(rows, ids, legacySmallIntY);
            executeCopyIn("COPY " + prefix + "block (rowid, time, \"user\", wid, x, y, z, type, data, meta_id, blockdata, action, rolled_back) FROM STDIN (FORMAT BINARY)", payload);
            return;
        }
        insertBlocksUnnest(rows, ids, legacySmallIntY);
    }

    private void writeContainersChunk(List<ContainerRow> rows) throws SQLException {
        Long[] ids = dictionary.itemIds(rows.stream().map(ContainerRow::metadata).toArray(byte[][]::new));
        boolean legacySmallIntY = PostgresSchema.usesLegacySmallIntY(prefix, "container");
        if (rows.size() >= copyMinRows && canUseBinaryCopy()) {
            byte[] payload = encodeContainersBinaryCopy(rows, ids, legacySmallIntY);
            executeCopyIn("COPY " + prefix + "container (rowid, time, \"user\", wid, x, y, z, type, data, amount, meta_id, action, rolled_back) FROM STDIN (FORMAT BINARY)", payload);
            return;
        }
        insertContainersUnnest(rows, ids, legacySmallIntY);
    }

    private void writeEntityContainersChunk(List<EntityContainerRow> rows) throws SQLException {
        Long[] ids = dictionary.itemIds(rows.stream().map(EntityContainerRow::metadata).toArray(byte[][]::new));
        boolean legacySmallIntY = PostgresSchema.usesLegacySmallIntY(prefix, "entity_container");
        if (rows.size() >= copyMinRows && canUseBinaryCopy()) {
            byte[] payload = encodeEntityContainersBinaryCopy(rows, ids, legacySmallIntY);
            executeCopyIn("COPY " + prefix + "entity_container (rowid, time, \"user\", entity_spawn_rowid, wid, x, y, z, type, data, amount, meta_id, action, rolled_back) FROM STDIN (FORMAT BINARY)", payload);
            return;
        }
        insertEntityContainersUnnest(rows, ids, legacySmallIntY);
    }

    private void writeItemsChunk(List<ItemRow> rows) throws SQLException {
        Long[] ids = dictionary.itemIds(rows.stream().map(ItemRow::data).toArray(byte[][]::new));
        boolean legacySmallIntY = PostgresSchema.usesLegacySmallIntY(prefix, "item");
        if (rows.size() >= copyMinRows && canUseBinaryCopy()) {
            byte[] payload = encodeItemsBinaryCopy(rows, ids, legacySmallIntY);
            executeCopyIn("COPY " + prefix + "item (rowid, time, \"user\", wid, x, y, z, type, meta_id, amount, action, rolled_back) FROM STDIN (FORMAT BINARY)", payload);
            return;
        }
        insertItemsUnnest(rows, ids, legacySmallIntY);
    }

    public static byte[] encodeBlocksBinaryCopy(List<BlockRow> rows) {
        return encodeBlocksBinaryCopy(rows, null, false);
    }

    public static byte[] encodeBlocksBinaryCopy(List<BlockRow> rows, boolean legacySmallIntY) {
        return encodeBlocksBinaryCopy(rows, null, legacySmallIntY);
    }

    private static byte[] encodeBlocksBinaryCopy(List<BlockRow> rows, Long[] ids, boolean legacySmallIntY) {
        int i = 0;
        PostgresBinaryCopyEncoder enc = new PostgresBinaryCopyEncoder(rows.size() * 96);
        for (BlockRow r : rows) {
            enc.startRow(13);
            enc.writeLong(r.rowId());
            enc.writeLong(r.time());
            enc.writeInt(r.userId());
            enc.writeSmallInt(r.worldId());
            enc.writeInt(r.x());
            writeYBinary(enc, r.y(), legacySmallIntY);
            enc.writeInt(r.z());
            enc.writeInt(r.type());
            enc.writeInt(r.data());
            if (ids == null) enc.writeBytea(r.meta());
            else enc.writeNullableLong(ids[i++]);
            enc.writeBytea(r.blockData());
            enc.writeSmallInt(r.action());
            enc.writeSmallInt(r.rolledBack());
        }
        return enc.finish();
    }

    public static byte[] encodeContainersBinaryCopy(List<ContainerRow> rows) {
        return encodeContainersBinaryCopy(rows, null, false);
    }

    public static byte[] encodeContainersBinaryCopy(List<ContainerRow> rows, boolean legacySmallIntY) {
        return encodeContainersBinaryCopy(rows, null, legacySmallIntY);
    }

    private static byte[] encodeContainersBinaryCopy(List<ContainerRow> rows, Long[] ids, boolean legacySmallIntY) {
        int i = 0;
        PostgresBinaryCopyEncoder enc = new PostgresBinaryCopyEncoder(rows.size() * 96);
        for (ContainerRow r : rows) {
            enc.startRow(13);
            enc.writeLong(r.rowId());
            enc.writeLong(r.time());
            enc.writeInt(r.userId());
            enc.writeSmallInt(r.worldId());
            enc.writeInt(r.x());
            writeYBinary(enc, r.y(), legacySmallIntY);
            enc.writeInt(r.z());
            enc.writeInt(r.type());
            enc.writeInt(r.data());
            enc.writeInt(r.amount());
            if (ids == null) enc.writeBytea(r.metadata());
            else enc.writeNullableLong(ids[i++]);
            enc.writeSmallInt(r.action());
            enc.writeSmallInt(r.rolledBack());
        }
        return enc.finish();
    }

    public static byte[] encodeEntityContainersBinaryCopy(List<EntityContainerRow> rows) {
        return encodeEntityContainersBinaryCopy(rows, null, false);
    }

    public static byte[] encodeEntityContainersBinaryCopy(List<EntityContainerRow> rows, boolean legacySmallIntY) {
        return encodeEntityContainersBinaryCopy(rows, null, legacySmallIntY);
    }

    private static byte[] encodeEntityContainersBinaryCopy(List<EntityContainerRow> rows, Long[] ids, boolean legacySmallIntY) {
        int i = 0;
        PostgresBinaryCopyEncoder enc = new PostgresBinaryCopyEncoder(rows.size() * 100);
        for (EntityContainerRow r : rows) {
            enc.startRow(14);
            enc.writeLong(r.rowId());
            enc.writeLong(r.time());
            enc.writeInt(r.userId());
            enc.writeInt(r.entitySpawnRowId());
            enc.writeSmallInt(r.worldId());
            enc.writeInt(r.x());
            writeYBinary(enc, r.y(), legacySmallIntY);
            enc.writeInt(r.z());
            enc.writeInt(r.type());
            enc.writeInt(r.data());
            enc.writeInt(r.amount());
            if (ids == null) enc.writeBytea(r.metadata());
            else enc.writeNullableLong(ids[i++]);
            enc.writeSmallInt(r.action());
            enc.writeSmallInt(r.rolledBack());
        }
        return enc.finish();
    }

    public static byte[] encodeItemsBinaryCopy(List<ItemRow> rows) {
        return encodeItemsBinaryCopy(rows, null, false);
    }

    public static byte[] encodeItemsBinaryCopy(List<ItemRow> rows, boolean legacySmallIntY) {
        return encodeItemsBinaryCopy(rows, null, legacySmallIntY);
    }

    private static byte[] encodeItemsBinaryCopy(List<ItemRow> rows, Long[] ids, boolean legacySmallIntY) {
        int i = 0;
        PostgresBinaryCopyEncoder enc = new PostgresBinaryCopyEncoder(rows.size() * 96);
        for (ItemRow r : rows) {
            enc.startRow(12);
            enc.writeLong(r.rowId());
            enc.writeLong(r.time());
            enc.writeInt(r.userId());
            enc.writeSmallInt(r.worldId());
            enc.writeInt(r.x());
            writeYBinary(enc, r.y(), legacySmallIntY);
            enc.writeInt(r.z());
            enc.writeInt(r.type());
            if (ids == null) enc.writeBytea(r.data());
            else enc.writeNullableLong(ids[i++]);
            enc.writeInt(r.amount());
            enc.writeSmallInt(r.action());
            enc.writeSmallInt(r.rolledBack());
        }
        return enc.finish();
    }

    private static void writeYBinary(PostgresBinaryCopyEncoder enc, int y, boolean legacySmallIntY) {
        if (legacySmallIntY) {
            enc.writeSmallInt(PostgresSchema.clampSmallInt(y));
        }
        else {
            enc.writeInt(y);
        }
    }

    private void bindYArray(PreparedStatement ps, int index, Integer[] ys, boolean legacySmallIntY) throws SQLException {
        if (legacySmallIntY) {
            Short[] clamped = new Short[ys.length];
            for (int i = 0; i < ys.length; i++) {
                clamped[i] = PostgresSchema.clampSmallInt(ys[i]);
            }
            bindArray(ps, index, "int2", clamped);
        }
        else {
            bindArray(ps, index, "int4", ys);
        }
    }

    private void insertBlocksUnnest(List<BlockRow> rows, Long[] ids, boolean legacySmallIntY) throws SQLException {
        int n = rows.size();
        Long[] rowIds = new Long[n];
        Long[] times = new Long[n];
        Integer[] users = new Integer[n];
        Short[] wids = new Short[n];
        Integer[] xs = new Integer[n];
        Integer[] ys = new Integer[n];
        Integer[] zs = new Integer[n];
        Integer[] types = new Integer[n];
        Integer[] datas = new Integer[n];
        byte[][] blockDatas = new byte[n][];
        Short[] actions = new Short[n];
        Short[] rolledBacks = new Short[n];
        for (int i = 0; i < n; i++) {
            BlockRow r = rows.get(i);
            rowIds[i] = r.rowId();
            times[i] = r.time();
            users[i] = r.userId();
            wids[i] = r.worldId();
            xs[i] = r.x();
            ys[i] = r.y();
            zs[i] = r.z();
            types[i] = r.type();
            datas[i] = r.data();
            blockDatas[i] = r.blockData();
            actions[i] = r.action();
            rolledBacks[i] = r.rolledBack();
        }
        String yType = legacySmallIntY ? "smallint" : "int";
        String sql = "INSERT INTO " + prefix + "block (rowid, time, \"user\", wid, x, y, z, type, data, meta_id, blockdata, action, rolled_back) "
                + "SELECT * FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::smallint[], ?::int[], ?::" + yType + "[], ?::int[], ?::int[], ?::int[], ?::bigint[], ?::bytea[], ?::smallint[], ?::smallint[])";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bindArray(ps, 1, "bigint", rowIds);
            bindArray(ps, 2, "bigint", times);
            bindArray(ps, 3, "int4", users);
            bindArray(ps, 4, "int2", wids);
            bindArray(ps, 5, "int4", xs);
            bindYArray(ps, 6, ys, legacySmallIntY);
            bindArray(ps, 7, "int4", zs);
            bindArray(ps, 8, "int4", types);
            bindArray(ps, 9, "int4", datas);
            bindArray(ps, 10, "bigint", ids);
            bindArray(ps, 11, "bytea", blockDatas);
            bindArray(ps, 12, "int2", actions);
            bindArray(ps, 13, "int2", rolledBacks);
            ps.executeUpdate();
        }
    }

    private void insertContainersUnnest(List<ContainerRow> rows, Long[] ids, boolean legacySmallIntY) throws SQLException {
        int n = rows.size();
        Long[] rowIds = new Long[n];
        Long[] times = new Long[n];
        Integer[] users = new Integer[n];
        Short[] wids = new Short[n];
        Integer[] xs = new Integer[n];
        Integer[] ys = new Integer[n];
        Integer[] zs = new Integer[n];
        Integer[] types = new Integer[n];
        Integer[] datas = new Integer[n];
        Integer[] amounts = new Integer[n];
        Short[] actions = new Short[n];
        Short[] rolledBacks = new Short[n];
        for (int i = 0; i < n; i++) {
            ContainerRow r = rows.get(i);
            rowIds[i] = r.rowId();
            times[i] = r.time();
            users[i] = r.userId();
            wids[i] = r.worldId();
            xs[i] = r.x();
            ys[i] = r.y();
            zs[i] = r.z();
            types[i] = r.type();
            datas[i] = r.data();
            amounts[i] = r.amount();
            actions[i] = r.action();
            rolledBacks[i] = r.rolledBack();
        }
        String yType = legacySmallIntY ? "smallint" : "int";
        String sql = "INSERT INTO " + prefix + "container (rowid, time, \"user\", wid, x, y, z, type, data, amount, meta_id, action, rolled_back) "
                + "SELECT * FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::smallint[], ?::int[], ?::" + yType + "[], ?::int[], ?::int[], ?::int[], ?::int[], ?::bigint[], ?::smallint[], ?::smallint[])";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bindArray(ps, 1, "bigint", rowIds);
            bindArray(ps, 2, "bigint", times);
            bindArray(ps, 3, "int4", users);
            bindArray(ps, 4, "int2", wids);
            bindArray(ps, 5, "int4", xs);
            bindYArray(ps, 6, ys, legacySmallIntY);
            bindArray(ps, 7, "int4", zs);
            bindArray(ps, 8, "int4", types);
            bindArray(ps, 9, "int4", datas);
            bindArray(ps, 10, "int4", amounts);
            bindArray(ps, 11, "bigint", ids);
            bindArray(ps, 12, "int2", actions);
            bindArray(ps, 13, "int2", rolledBacks);
            ps.executeUpdate();
        }
    }

    private void insertEntityContainersUnnest(List<EntityContainerRow> rows, Long[] ids, boolean legacySmallIntY) throws SQLException {
        int n = rows.size();
        Long[] rowIds = new Long[n];
        Long[] times = new Long[n];
        Integer[] users = new Integer[n];
        Integer[] spawnIds = new Integer[n];
        Short[] wids = new Short[n];
        Integer[] xs = new Integer[n];
        Integer[] ys = new Integer[n];
        Integer[] zs = new Integer[n];
        Integer[] types = new Integer[n];
        Integer[] datas = new Integer[n];
        Integer[] amounts = new Integer[n];
        Short[] actions = new Short[n];
        Short[] rolledBacks = new Short[n];
        for (int i = 0; i < n; i++) {
            EntityContainerRow r = rows.get(i);
            rowIds[i] = r.rowId();
            times[i] = r.time();
            users[i] = r.userId();
            spawnIds[i] = r.entitySpawnRowId();
            wids[i] = r.worldId();
            xs[i] = r.x();
            ys[i] = r.y();
            zs[i] = r.z();
            types[i] = r.type();
            datas[i] = r.data();
            amounts[i] = r.amount();
            actions[i] = r.action();
            rolledBacks[i] = r.rolledBack();
        }
        String yType = legacySmallIntY ? "smallint" : "int";
        String sql = "INSERT INTO " + prefix + "entity_container (rowid, time, \"user\", entity_spawn_rowid, wid, x, y, z, type, data, amount, meta_id, action, rolled_back) "
                + "SELECT * FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::int[], ?::smallint[], ?::int[], ?::" + yType + "[], ?::int[], ?::int[], ?::int[], ?::int[], ?::bigint[], ?::smallint[], ?::smallint[])";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bindArray(ps, 1, "bigint", rowIds);
            bindArray(ps, 2, "bigint", times);
            bindArray(ps, 3, "int4", users);
            bindArray(ps, 4, "int4", spawnIds);
            bindArray(ps, 5, "int2", wids);
            bindArray(ps, 6, "int4", xs);
            bindYArray(ps, 7, ys, legacySmallIntY);
            bindArray(ps, 8, "int4", zs);
            bindArray(ps, 9, "int4", types);
            bindArray(ps, 10, "int4", datas);
            bindArray(ps, 11, "int4", amounts);
            bindArray(ps, 12, "bigint", ids);
            bindArray(ps, 13, "int2", actions);
            bindArray(ps, 14, "int2", rolledBacks);
            ps.executeUpdate();
        }
    }

    private void insertItemsUnnest(List<ItemRow> rows, Long[] ids, boolean legacySmallIntY) throws SQLException {
        int n = rows.size();
        Long[] rowIds = new Long[n];
        Long[] times = new Long[n];
        Integer[] users = new Integer[n];
        Short[] wids = new Short[n];
        Integer[] xs = new Integer[n];
        Integer[] ys = new Integer[n];
        Integer[] zs = new Integer[n];
        Integer[] types = new Integer[n];
        Integer[] amounts = new Integer[n];
        Short[] actions = new Short[n];
        Short[] rolledBacks = new Short[n];
        for (int i = 0; i < n; i++) {
            ItemRow r = rows.get(i);
            rowIds[i] = r.rowId();
            times[i] = r.time();
            users[i] = r.userId();
            wids[i] = r.worldId();
            xs[i] = r.x();
            ys[i] = r.y();
            zs[i] = r.z();
            types[i] = r.type();
            amounts[i] = r.amount();
            actions[i] = r.action();
            rolledBacks[i] = r.rolledBack();
        }
        String yType = legacySmallIntY ? "smallint" : "int";
        String sql = "INSERT INTO " + prefix + "item (rowid, time, \"user\", wid, x, y, z, type, meta_id, amount, action, rolled_back) "
                + "SELECT * FROM UNNEST(?::bigint[], ?::bigint[], ?::int[], ?::smallint[], ?::int[], ?::" + yType + "[], ?::int[], ?::int[], ?::bigint[], ?::int[], ?::smallint[], ?::smallint[])";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            bindArray(ps, 1, "bigint", rowIds);
            bindArray(ps, 2, "bigint", times);
            bindArray(ps, 3, "int4", users);
            bindArray(ps, 4, "int2", wids);
            bindArray(ps, 5, "int4", xs);
            bindYArray(ps, 6, ys, legacySmallIntY);
            bindArray(ps, 7, "int4", zs);
            bindArray(ps, 8, "int4", types);
            bindArray(ps, 9, "bigint", ids);
            bindArray(ps, 10, "int4", amounts);
            bindArray(ps, 11, "int2", actions);
            bindArray(ps, 12, "int2", rolledBacks);
            ps.executeUpdate();
        }
    }

    private void bindArray(PreparedStatement ps, int index, String sqlType, Object[] values) throws SQLException {
        Array array = connection.createArrayOf(sqlType, values);
        ps.setArray(index, array);
    }

    private boolean canUseBinaryCopy() {
        try {
            return connection.isWrapperFor(BaseConnection.class);
        }
        catch (SQLException exception) {
            return false;
        }
    }

    private void executeCopyIn(String copySql, byte[] payload) throws SQLException {
        try {
            BaseConnection pgConn = connection.unwrap(BaseConnection.class);
            CopyManager copyManager = new CopyManager(pgConn);
            copyManager.copyIn(copySql, new ByteArrayInputStream(payload));
        }
        catch (IOException exception) {
            throw new SQLException("PostgreSQL COPY BINARY stream failed", exception);
        }
    }
}
