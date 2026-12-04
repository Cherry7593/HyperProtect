package net.coreprotect.database.statement;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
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

    public static Map<Long, Integer> loadTypesByRowIds(Connection connection, Collection<Long> rowIds) throws SQLException {
        Map<Long, Integer> types = new HashMap<>();
        String query = "SELECT rowid AS id,type FROM " + ConfigHandler.prefix + "block WHERE rowid";
        StatementBatches.selectIn(connection, query, rowIds, PreparedStatement::setLong, row -> {
            int type = row.getInt("type");
            if (!row.wasNull()) {
                types.put(row.getLong("id"), type);
            }
        });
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
