package net.coreprotect.database.statement;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.ConsumerWriteBatch;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LocationQuery;
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.model.SignState;
import net.coreprotect.model.action.SignActions;
import net.coreprotect.model.rollback.SignRollbackChange;
import net.coreprotect.utility.serialize.BinaryCodecSupport;

public class SignStatement {

    private SignStatement() {
        throw new IllegalStateException("Database class");
    }

    public static void insert(ConsumerWriteBatch batch, int batchCount, int time, int id, int wid, int x, int y, int z, int action, int color, int colorSecondary, int data, int waxed, int face, String line1, String line2, String line3, String line4, String line5, String line6, String line7, String line8) {
        try {
            batch.addSign(batchCount, time, id, wid, x, y, z, action, color, colorSecondary, data, waxed, face, new String[] {
                    BinaryCodecSupport.sanitizePostgresText(line1),
                    BinaryCodecSupport.sanitizePostgresText(line2),
                    BinaryCodecSupport.sanitizePostgresText(line3),
                    BinaryCodecSupport.sanitizePostgresText(line4),
                    BinaryCodecSupport.sanitizePostgresText(line5),
                    BinaryCodecSupport.sanitizePostgresText(line6),
                    BinaryCodecSupport.sanitizePostgresText(line7),
                    BinaryCodecSupport.sanitizePostgresText(line8)
            });
        }
        catch (Exception e) {
            Database.handleWriteFailure(e);
        }
    }

    /**
     * Builds the sign state lookup query with TimescaleDB-compatible time-first ordering
     * ({@code ORDER BY time DESC, rowid DESC} / {@code time ASC, rowid ASC}) on PostgreSQL.
     */
    public static String buildLoadBlockStateSql(String prefix, DatabaseType type, boolean before) {
        DatabaseType effectiveType = type != null ? type : DatabaseType.MYSQL;
        String order;
        if (effectiveType.isPostgreSQL()) {
            order = before ? InspectorLookup.PG_DESCENDING_EVENT_ORDER : InspectorLookup.PG_ASCENDING_EVENT_ORDER;
        }
        else {
            order = before ? ConfigHandler.getDescendingEventOrder() : ConfigHandler.getAscendingEventOrder();
        }
        String comparison = before ? "<" : ">=";
        String facePredicate = effectiveType.isPostgreSQL() ? "face=?" : "COALESCE(face,0)=?";
        return "SELECT rowid, time, color, color_secondary, data, waxed, line_1, line_2, line_3, line_4, line_5, line_6, line_7, line_8 FROM "
                + prefix + "sign WHERE " + effectiveType.getUserColumn() + "=? AND "
                + LocationQuery.predicate("wid", "=?") + " AND " + LocationQuery.predicate("x", "=?") + " AND y=? AND "
                + LocationQuery.predicate("z", "=?") + " AND time" + comparison + "? AND " + facePredicate + " ORDER BY " + order + " LIMIT 1";
    }

    public static SignState loadBlockState(Connection connection, int actor, int world, int x, int y, int z, int time, boolean before) throws SQLException {
        DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
        String query = buildLoadBlockStateSql(ConfigHandler.prefix, type, before);
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setInt(1, actor);
            statement.setInt(2, world);
            statement.setInt(3, x);
            statement.setInt(4, y);
            statement.setInt(5, z);
            statement.setInt(6, time);
            SignFace front = readFace(statement, 0);
            SignFace back = readFace(statement, 1);
            if (front == null) {
                return back == null ? null : back.state;
            }
            if (back == null) {
                return front.state;
            }

            int comparisonOrder = type.isPostgreSQL()
                    ? compareEventOrder(front.time, front.rowId, back.time, back.rowId)
                    : Long.compare(front.rowId, back.rowId);
            return (before ? comparisonOrder >= 0 : comparisonOrder <= 0)
                    ? front.state.withFace(back.state, false) : back.state.withFace(front.state, true);
        }
    }

    private static int compareEventOrder(long leftTime, long leftRowId, long rightTime, long rightRowId) {
        int timeCompare = Long.compare(leftTime, rightTime);
        return timeCompare != 0 ? timeCompare : Long.compare(leftRowId, rightRowId);
    }

    private static SignFace readFace(PreparedStatement statement, int face) throws SQLException {
        statement.setInt(7, face);
        try (ResultSet result = statement.executeQuery()) {
            return result.next() ? new SignFace(result.getLong("rowid"), result.getLong("time"), SignState.read(result)) : null;
        }
    }

    private static final class SignFace {
        private final long rowId;
        private final long time;
        private final SignState state;

        private SignFace(long rowId, long time, SignState state) {
            this.rowId = rowId;
            this.time = time;
            this.state = state;
        }
    }

    /**
     * Builds the PostgreSQL/TimescaleDB-native single-table {@code CROSS JOIN LATERAL} query over {@code unnest(...)}
     * to resolve previous sign states in batch without a 64-branch {@code UNION ALL} lock explosion and with
     * static batch-level {@code s.time <= ?} ({@code max(after_time)}) plus per-row {@code s.time <= req.after_time}
     * chunk pruning and {@code ORDER BY s.time DESC, s.rowid DESC LIMIT 1}.
     */
    public static String buildPostgresRollbackStatesSql(String prefix) {
        return "SELECT previous_sign.*, req.after_id FROM "
                + "unnest(?::bigint[], ?::bigint[], ?::smallint[], ?::int[], ?::int[], ?::int[], ?::smallint[]) "
                + "AS req(after_id, after_time, wid, x, y, z, face) "
                + "CROSS JOIN LATERAL ("
                + "SELECT s.rowid, s.time, s.\"user\" AS actor, s.action, s.face, s.color, s.color_secondary, s.data, s.waxed, "
                + "s.line_1, s.line_2, s.line_3, s.line_4, s.line_5, s.line_6, s.line_7, s.line_8 "
                + "FROM " + prefix + "sign s "
                + "WHERE s.wid = req.wid AND s.x = req.x AND s.y = req.y AND s.z = req.z "
                + "AND s.face = req.face "
                + "AND s.time <= ? "
                + "AND s.time <= req.after_time AND (s.time, s.rowid) < (req.after_time, req.after_id) "
                + "ORDER BY s.time DESC, s.rowid DESC LIMIT 1"
                + ") AS previous_sign";
    }

    public static void loadRollbackStates(Statement statement, List<Object[]> rows) throws SQLException {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
        if (type.isPostgreSQL()) {
            loadRollbackStatesPostgres(statement.getConnection(), ConfigHandler.prefix, rows);
            return;
        }
        loadRollbackStatesMysql(statement.getConnection(), ConfigHandler.prefix, type, rows);
    }

    private static void loadRollbackStatesPostgres(Connection connection, String prefix, List<Object[]> rows) throws SQLException {
        String sql = buildPostgresRollbackStatesSql(prefix);
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int start = 0; start < rows.size(); start += 64) {
                int end = Math.min(start + 64, rows.size());
                int batchSize = end - start;
                Map<Long, Object[]> selected = new HashMap<>(batchSize * 2);
                Long[] afterIds = new Long[batchSize];
                Long[] afterTimes = new Long[batchSize];
                Short[] wids = new Short[batchSize];
                Integer[] xs = new Integer[batchSize];
                Integer[] ys = new Integer[batchSize];
                Integer[] zs = new Integer[batchSize];
                Short[] faces = new Short[batchSize];
                long maxAfterTime = Long.MIN_VALUE;
                for (int i = 0; i < batchSize; i++) {
                    Object[] row = rows.get(start + i);
                    long id = ((Number) row[0]).longValue();
                    long afterTime = ((Number) row[1]).longValue();
                    selected.put(id, row);
                    afterIds[i] = Long.valueOf(id);
                    afterTimes[i] = Long.valueOf(afterTime);
                    if (afterTime > maxAfterTime) {
                        maxAfterTime = afterTime;
                    }
                    wids[i] = Short.valueOf(((Number) row[10]).shortValue());
                    xs[i] = Integer.valueOf(((Number) row[3]).intValue());
                    ys[i] = Integer.valueOf(((Number) row[4]).intValue());
                    zs[i] = Integer.valueOf(((Number) row[5]).intValue());
                    faces[i] = Short.valueOf((short) (((SignRollbackChange) row[14]).isFront() ? 0 : 1));
                }

                Array[] arrays = new Array[7];
                try {
                    arrays[0] = connection.createArrayOf("int8", afterIds);
                    arrays[1] = connection.createArrayOf("int8", afterTimes);
                    arrays[2] = connection.createArrayOf("int2", wids);
                    arrays[3] = connection.createArrayOf("int4", xs);
                    arrays[4] = connection.createArrayOf("int4", ys);
                    arrays[5] = connection.createArrayOf("int4", zs);
                    arrays[6] = connection.createArrayOf("int2", faces);
                    for (int i = 0; i < arrays.length; i++) {
                        ps.setArray(i + 1, arrays[i]);
                    }
                    ps.setLong(8, maxAfterTime);
                    try (ResultSet result = ps.executeQuery()) {
                        applyRollbackStateResults(result, selected);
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

    private static void loadRollbackStatesMysql(Connection connection, String prefix, DatabaseType type, List<Object[]> rows) throws SQLException {
        for (int start = 0; start < rows.size(); start += 64) {
            int end = Math.min(start + 64, rows.size());
            Map<Long, Object[]> selected = new HashMap<>();
            StringBuilder query = new StringBuilder();
            for (int index = start; index < end; index++) {
                Object[] row = rows.get(index);
                long id = ((Number) row[0]).longValue();
                selected.put(id, row);
                if (query.length() > 0) {
                    query.append(" UNION ALL ");
                }
                query.append("SELECT previous_sign.*, ? AS after_id FROM (SELECT rowid, time, ")
                        .append(type.getUserColumn()).append(" AS actor, action, face, color, color_secondary, data, waxed, line_1, line_2, line_3, line_4, line_5, line_6, line_7, line_8 FROM ")
                        .append(prefix).append("sign WHERE ").append(LocationQuery.predicate("wid", "=?"))
                        .append(" AND ").append(LocationQuery.predicate("x", "=?")).append(" AND y=?")
                        .append(" AND ").append(LocationQuery.predicate("z", "=?"))
                        .append(" AND COALESCE(face,0)=? AND rowid<? ORDER BY rowid DESC LIMIT 1) previous_sign");
            }
            try (PreparedStatement ps = connection.prepareStatement(query.toString())) {
                int param = 1;
                for (int index = start; index < end; index++) {
                    Object[] row = rows.get(index);
                    long id = ((Number) row[0]).longValue();
                    ps.setLong(param++, id);
                    ps.setInt(param++, ((Number) row[10]).intValue());
                    ps.setInt(param++, ((Number) row[3]).intValue());
                    ps.setInt(param++, ((Number) row[4]).intValue());
                    ps.setInt(param++, ((Number) row[5]).intValue());
                    ps.setInt(param++, ((SignRollbackChange) row[14]).isFront() ? 0 : 1);
                    ps.setLong(param++, id);
                }
                try (ResultSet result = ps.executeQuery()) {
                    applyRollbackStateResults(result, selected);
                }
            }
        }
    }

    private static void applyRollbackStateResults(ResultSet result, Map<Long, Object[]> selected) throws SQLException {
        while (result.next()) {
            Object[] row = selected.get(result.getLong("after_id"));
            if (row == null) {
                continue;
            }
            SignRollbackChange change = (SignRollbackChange) row[14];
            int action = result.getInt("action");
            long elapsed = ((Number) row[1]).longValue() - result.getLong("time");
            if ((action == SignActions.BEFORE || action == SignActions.BREAK && elapsed == 1L)
                    && result.getInt("actor") == ((Number) row[2]).intValue() && (result.getInt("face") == 0) == change.isFront()) {
                change.setBefore(SignState.read(result));
            }
        }
    }
}
