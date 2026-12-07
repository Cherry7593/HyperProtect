package net.coreprotect.database.statement;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.serialize.BinaryCodecSupport;
import net.coreprotect.utility.serialize.BlockMetaCodec;
import net.coreprotect.utility.serialize.ItemMetaCodec;

public class BlockStatement {

    private BlockStatement() {
        throw new IllegalStateException("Database class");
    }

    public static void insert(ConsumerWriteBatch batch, int batchCount, int time, int id, int wid, int x, int y, int z, int type, int data, List<Object> meta, String blockData, int action, int rolledBack) {
        insertChecked(batch, batchCount, time, id, wid, x, y, z, type, data, meta, blockData, action, rolledBack);
    }

    public static boolean insertChecked(ConsumerWriteBatch batch, int batchCount, int time, int id, int wid, int x, int y, int z, int type, int data, List<Object> meta, String blockData, int action, int rolledBack) {
        try {
            byte[] bBlockData = BlockUtils.stringToByteData(BinaryCodecSupport.sanitizePostgresText(blockData), type);
            byte[] byteData = serializeMetadata(meta);
            batch.addBlock(batchCount, time, id, wid, x, y, z, type, data, byteData, bBlockData, action, rolledBack);
            return true;
        }
        catch (Exception e) {
            Database.handleWriteFailure(e);
            return false;
        }
    }

    public static long insertImmediate(ConsumerWriteBatch batch, int time, int id, int wid, int x, int y, int z, int type, int data, List<Object> meta, String blockData, int action, int rolledBack) throws Exception {
        byte[] bBlockData = BlockUtils.stringToByteData(BinaryCodecSupport.sanitizePostgresText(blockData), type);
        byte[] byteData = serializeMetadata(meta);
        return batch.addBlockReturningId(time, id, wid, x, y, z, type, data, byteData, bBlockData, action, rolledBack);
    }

    public static final long BLOCK_TYPE_TIME_SLACK_SECONDS = 60L;

    public static String buildLoadTypesByRowIdsWithTimeSql(String prefix) {
        return "SELECT matched.id, matched.type FROM "
                + "unnest(?::bigint[], ?::bigint[], ?::bigint[]) AS req(target_id, min_time, max_time) "
                + "CROSS JOIN LATERAL ("
                + "SELECT b.rowid AS id, b.type FROM " + prefix + "block b "
                + "WHERE b.time BETWEEN ? AND ? "
                + "AND b.time BETWEEN req.min_time AND req.max_time "
                + "AND b.rowid = req.target_id LIMIT 1"
                + ") AS matched";
    }

    public static Map<Long, Integer> loadTypesByRowIds(Connection connection, Collection<Long> rowIds) throws SQLException {
        Map<Long, Integer> types = new HashMap<>();
        String query = "SELECT rowid AS id,type FROM " + ConfigHandler.prefix + "block WHERE rowid";
        StatementBatches.selectInLongs(connection, query, rowIds, ConfigHandler.databaseType, row -> {
            int type = row.getInt("type");
            if (!row.wasNull()) {
                types.put(row.getLong("id"), type);
            }
        });
        return types;
    }

    /**
     * Loads block {@code type} values for the given {@code rowid -> eventTime} entries.
     * On PostgreSQL/TimescaleDB, entries with a positive timestamp use {@code PRIMARY KEY (time, rowid)}
     * with both batch-level and per-row {@code time BETWEEN} chunk/partition pruning (no {@code _rowid_idx} needed).
     */
    public static Map<Long, Integer> loadTypesByRowIds(Connection connection, Map<Long, Long> rowIdToTime) throws SQLException {
        Map<Long, Integer> types = new HashMap<>();
        if (rowIdToTime == null || rowIdToTime.isEmpty()) {
            return types;
        }
        DatabaseType dbType = ConfigHandler.databaseType;
        if (dbType == null || !dbType.isPostgreSQL()) {
            return loadTypesByRowIds(connection, rowIdToTime.keySet());
        }

        List<Map.Entry<Long, Long>> timed = new ArrayList<>();
        List<Long> untimed = new ArrayList<>();
        for (Map.Entry<Long, Long> entry : rowIdToTime.entrySet()) {
            Long id = entry.getKey();
            if (id == null || id.longValue() <= 0L) {
                continue;
            }
            Long time = entry.getValue();
            if (time != null && time.longValue() > 0L) {
                timed.add(entry);
            }
            else {
                untimed.add(id);
            }
        }

        if (!timed.isEmpty()) {
            String sql = buildLoadTypesByRowIdsWithTimeSql(ConfigHandler.prefix);
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                for (int start = 0; start < timed.size(); start += 500) {
                    int end = Math.min(start + 500, timed.size());
                    int batchSize = end - start;
                    Long[] targetIds = new Long[batchSize];
                    Long[] minTimes = new Long[batchSize];
                    Long[] maxTimes = new Long[batchSize];
                    long batchMin = Long.MAX_VALUE;
                    long batchMax = Long.MIN_VALUE;
                    for (int i = 0; i < batchSize; i++) {
                        Map.Entry<Long, Long> entry = timed.get(start + i);
                        long eventTime = entry.getValue().longValue();
                        long minT = Math.max(0L, eventTime - BLOCK_TYPE_TIME_SLACK_SECONDS);
                        long maxT = eventTime + BLOCK_TYPE_TIME_SLACK_SECONDS;
                        targetIds[i] = entry.getKey();
                        minTimes[i] = Long.valueOf(minT);
                        maxTimes[i] = Long.valueOf(maxT);
                        if (minT < batchMin) {
                            batchMin = minT;
                        }
                        if (maxT > batchMax) {
                            batchMax = maxT;
                        }
                    }
                    Array[] arrays = new Array[3];
                    try {
                        arrays[0] = connection.createArrayOf("int8", targetIds);
                        arrays[1] = connection.createArrayOf("int8", minTimes);
                        arrays[2] = connection.createArrayOf("int8", maxTimes);
                        ps.setArray(1, arrays[0]);
                        ps.setArray(2, arrays[1]);
                        ps.setArray(3, arrays[2]);
                        ps.setLong(4, batchMin);
                        ps.setLong(5, batchMax);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                int type = rs.getInt("type");
                                if (!rs.wasNull()) {
                                    types.put(rs.getLong("id"), type);
                                }
                            }
                        }
                    }
                    finally {
                        for (Array array : arrays) {
                            if (array != null) {
                                try {
                                    array.free();
                                }
                                catch (SQLException ignored) {
                                    // Ignore driver cleanup errors.
                                }
                            }
                        }
                    }
                }
            }
        }

        // The hint comes from entity_spawn.time, not necessarily block.time (e.g. migrated rows).
        for (Map.Entry<Long, Long> entry : timed) {
            if (!types.containsKey(entry.getKey())) {
                untimed.add(entry.getKey());
            }
        }
        if (!untimed.isEmpty()) {
            types.putAll(loadTypesByRowIds(connection, untimed));
        }
        return types;
    }

    public static byte[] serializeMetadata(List<Object> metadata) {
        return serializeMetadata(metadata, ConfigHandler.databaseType);
    }

    public static byte[] serializeMetadata(List<Object> metadata, DatabaseType databaseType) {
        if (metadata == null) {
            return null;
        }
        try {
            return BlockMetaCodec.encode(metadata);
        }
        catch (Exception exception) {
            ErrorReporter.report(exception, ConfigHandler.EDITION_BRANCH.contains("-dev"));
            return null;
        }
    }

    public static List<Object> deserializeMetadata(byte[] metadata) {
        if (metadata == null) {
            return null;
        }
        try {
            if (ItemMetaCodec.isEncoded(metadata)) {
                return ItemMetaCodec.decode(metadata);
            }
            if (BlockMetaCodec.isEncoded(metadata)) {
                return BlockMetaCodec.decode(metadata);
            }
            return null;
        }
        catch (Exception exception) {
            ErrorReporter.report(exception);
            return null;
        }
    }
}
