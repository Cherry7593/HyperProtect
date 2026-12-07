package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import net.coreprotect.consumer.Consumer;
import net.coreprotect.consumer.RollbackUpdateEntry;
import net.coreprotect.consumer.process.Process;
import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.database.postgres.PostgresRollbackState.EventRef;
import net.coreprotect.model.rollback.RollbackUpdateTargets;

class PostgresRollbackStateTest {

    @Test
    void rollbackWritesUpsertIntoRollbackStateAndUsesUnnestAtThresholdTwo() throws SQLException {
        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        Array idsArray = mock(Array.class);
        Array timesArray = mock(Array.class);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(conn.createArrayOf(eq("bigint"), any(Object[].class))).thenReturn(idsArray, timesArray);
        when(ps.executeUpdate()).thenReturn(2);

        List<EventRef> events = List.of(new EventRef(1001L, 1_700_000_100L), new EventRef(1002L, 1_700_000_200L));
        int count = PostgresRollbackState.apply(conn, "co_", PostgresRollbackState.TABLE_BLOCK, 1, events);

        assertEquals(2, count);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCaptor.capture());
        String sql = sqlCaptor.getValue();
        assertTrue(sql.startsWith("INSERT INTO co_rollback_state(table_id,event_rowid,event_time,rolled_back) SELECT ?,id,t,? FROM unnest("), sql);
        assertTrue(sql.contains("ON CONFLICT(table_id,event_rowid) DO UPDATE"), sql);
        verify(ps, times(1)).executeUpdate();
        verify(idsArray).free();
        verify(timesArray).free();
    }

    @Test
    void singleEventUsesDirectPreparedStatementPath() throws SQLException {
        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeBatch()).thenReturn(new int[] { 1 });

        int count = PostgresRollbackState.apply(
                conn, "co_", PostgresRollbackState.TABLE_BLOCK, 1, List.of(new EventRef(1001L, 1_700_000_100L)));

        assertEquals(1, count);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCaptor.capture());
        assertTrue(sqlCaptor.getValue().startsWith("INSERT INTO co_rollback_state (table_id, event_rowid, event_time, rolled_back) VALUES"));
        verify(ps, times(1)).addBatch();
        verify(ps, times(1)).executeBatch();
    }

    @Test
    void restoreToZeroDeletesOverrideRowsUsingAnyAtThresholdTwo() throws SQLException {
        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        Array idsArray = mock(Array.class);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(conn.createArrayOf(eq("bigint"), any(Object[].class))).thenReturn(idsArray);
        when(ps.executeUpdate()).thenReturn(2);

        int count = PostgresRollbackState.applyByRowIds(
                conn, "co_", PostgresRollbackState.TABLE_CONTAINER, 0, List.of(50L, 51L), 1_700_000_000L);

        assertEquals(2, count);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCaptor.capture());
        assertEquals("DELETE FROM co_rollback_state WHERE table_id=? AND event_rowid=ANY(?::bigint[])", sqlCaptor.getValue());
        verify(ps, times(1)).executeUpdate();
        verify(idsArray).free();
    }

    @Test
    void rollbackUpdateEntryWithEventTimeBypassesApplyByRowIdsOnDroppedRowIdIndexTables() throws Exception {
        Connection conn = mock(Connection.class);
        Statement txStmt = mock(Statement.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        Array idsArray = mock(Array.class);
        Array timesArray = mock(Array.class);
        List<String> executedSql = new ArrayList<>();
        when(conn.createStatement()).thenReturn(txStmt);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            executedSql.add(inv.getArgument(0));
            return ps;
        });
        when(conn.createArrayOf(eq("bigint"), any(Object[].class))).thenReturn(idsArray, timesArray);
        when(ps.executeUpdate()).thenReturn(2);

        try (PostgresCopyWriteBatch batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL_TIMESCALEDB, "hp_", new PostgresHiLoSequence(), 1000, 64)) {
            RollbackUpdateEntry timedEntry = new RollbackUpdateEntry(
                    Process.CONTAINER_ROLLBACK_UPDATE, 0, List.of(201L, 202L), 1, 1_700_123_456L);
            assertEquals(1_700_123_456L, timedEntry.eventTime());
            Consumer.applyRollbackUpdateEntry(batch, timedEntry);
        }

        assertEquals(1, executedSql.size());
        String sql = executedSql.get(0);
        assertTrue(sql.contains("INSERT INTO hp_rollback_state") && sql.contains("unnest("), sql);
        assertFalse(sql.contains("FROM hp_container"), "Timed entry must never scan dropped-_rowid_idx hypertable: " + sql);

        // Untimed fallback (eventTime == 0) still delegates safely to applyByRowIds
        executedSql.clear();
        when(conn.createArrayOf(eq("bigint"), any(Object[].class))).thenReturn(idsArray);
        try (PostgresCopyWriteBatch batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL_TIMESCALEDB, "hp_", new PostgresHiLoSequence(), 1000, 64)) {
            RollbackUpdateEntry untimedEntry = new RollbackUpdateEntry(
                    Process.CONTAINER_ROLLBACK_UPDATE, 0, List.of(301L), 1);
            assertEquals(0L, untimedEntry.eventTime());
            Consumer.applyRollbackUpdateEntry(batch, untimedEntry);
        }
        assertEquals(1, executedSql.size());
        assertTrue(executedSql.get(0).contains("FROM hp_container WHERE rowid=ANY(?::bigint[])"), executedSql.get(0));
    }

    @Test
    void targetMappingAndInvalidStateValidation() {
        assertEquals(PostgresRollbackState.TABLE_BLOCK, PostgresRollbackState.tableIdForTarget(RollbackUpdateTargets.BLOCK));
        assertEquals(PostgresRollbackState.TABLE_CONTAINER, PostgresRollbackState.tableIdForTarget(RollbackUpdateTargets.CONTAINER));
        assertEquals(PostgresRollbackState.TABLE_ITEM, PostgresRollbackState.tableIdForTarget(RollbackUpdateTargets.INVENTORY_ITEM));
        assertEquals(PostgresRollbackState.TABLE_ENTITY_CONTAINER, PostgresRollbackState.tableIdForTarget(RollbackUpdateTargets.ENTITY_CONTAINER));
        assertEquals(PostgresRollbackState.TABLE_SIGN, PostgresRollbackState.tableIdForTarget(RollbackUpdateTargets.SIGN));
        assertTrue(PostgresRollbackState.isRollbackTrackedTable("block"));
        assertTrue(PostgresRollbackState.isRollbackTrackedTable("sign"));
        assertFalse(PostgresRollbackState.isRollbackTrackedTable("chat"));
        assertFalse(PostgresRollbackState.isRollbackTrackedTable("skull"));

        String join = PostgresRollbackState.leftJoinClause("co_", "b", "rs", PostgresRollbackState.TABLE_BLOCK);
        assertEquals("LEFT JOIN co_rollback_state AS rs ON rs.table_id = 0 AND rs.event_rowid = b.rowid", join);

        Connection conn = mock(Connection.class);
        assertThrows(IllegalArgumentException.class, () ->
                PostgresRollbackState.apply(conn, "co_", PostgresRollbackState.TABLE_BLOCK, 9, List.of(new EventRef(1L, 1L))));
    }

    @Test
    void deleteAllBeforeScopesPerTableIdAndCorrelatesEventTimeForChunkPruning() throws SQLException {
        Connection conn = mock(Connection.class);
        List<String> executedSql = new ArrayList<>();
        PreparedStatement ps = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            executedSql.add(inv.getArgument(0));
            return ps;
        });
        when(ps.executeUpdate()).thenReturn(2, 3, 1, 0, 4, 5);

        int total = PostgresRollbackState.deleteAllBefore(conn, "co_", 1_700_000_000L);

        assertEquals(15, total);
        assertEquals(6, executedSql.size());
        for (int i = 0; i < PostgresRollbackState.ROLLBACK_TABLES.size(); i++) {
            String table = PostgresRollbackState.ROLLBACK_TABLES.get(i);
            String sql = executedSql.get(i);
            assertTrue(sql.startsWith("DELETE FROM co_rollback_state rs WHERE rs.table_id = ? AND rs.event_time < ?"),
                    "Expected leading table_id and event_time predicate for " + table + ", got: " + sql);
            assertTrue(sql.contains("NOT EXISTS (SELECT 1 FROM co_" + table + " e WHERE e.time = rs.event_time AND e.rowid = rs.event_rowid AND e.time < ?)"),
                    "Expected constant e.time < ? + e.time = rs.event_time chunk pruning correlation for " + table + ", got: " + sql);
        }
        verify(ps).setShort(1, PostgresRollbackState.TABLE_BLOCK);
        verify(ps).setShort(1, PostgresRollbackState.TABLE_CONTAINER);
        verify(ps).setShort(1, PostgresRollbackState.TABLE_ITEM);
        verify(ps).setShort(1, PostgresRollbackState.TABLE_ENTITY_CONTAINER);
        verify(ps).setShort(1, PostgresRollbackState.TABLE_SIGN);
        verify(ps).setShort(1, PostgresRollbackState.TABLE_ENTITY_INTERACTION);
        verify(ps, times(6)).setLong(2, 1_700_000_000L);
        verify(ps, times(6)).setLong(3, 1_700_000_000L);
    }

    @Test
    void deleteOrphanedInRangeBoundsByTimeWindowAndSkipsNonTrackedTables() throws SQLException {
        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeUpdate()).thenReturn(7);

        assertEquals(0, PostgresRollbackState.deleteOrphanedInRange(conn, "co_", "chat", 1_600_000_000L, 1_700_000_000L));
        assertEquals(0, PostgresRollbackState.deleteOrphanedInRange(conn, "co_", "skull", 1_600_000_000L, 1_700_000_000L));
        verify(conn, never()).prepareStatement(anyString());

        int deleted = PostgresRollbackState.deleteOrphanedInRange(conn, "co_", "sign", 1_600_000_000L, 1_700_000_000L);
        assertEquals(7, deleted);

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCaptor.capture());
        String sql = sqlCaptor.getValue();
        assertEquals("DELETE FROM co_rollback_state rs WHERE rs.table_id = ? AND rs.event_time >= ? AND rs.event_time < ? "
                + "AND NOT EXISTS (SELECT 1 FROM co_sign e WHERE e.time = rs.event_time AND e.rowid = rs.event_rowid AND e.time >= ? AND e.time < ?)", sql);
        verify(ps).setShort(1, PostgresRollbackState.TABLE_SIGN);
        verify(ps).setLong(2, 1_600_000_000L);
        verify(ps).setLong(3, 1_700_000_000L);
        verify(ps).setLong(4, 1_600_000_000L);
        verify(ps).setLong(5, 1_700_000_000L);
    }

    @Test
    void applyByRowIdsWithTimeBoundsPushesTimeBetweenForPrimaryKeyChunkPruning() throws SQLException {
        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        java.sql.Array sqlArray = mock(java.sql.Array.class);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(conn.createArrayOf(org.mockito.ArgumentMatchers.eq("bigint"), org.mockito.ArgumentMatchers.any(Object[].class))).thenReturn(sqlArray);
        when(ps.executeUpdate()).thenReturn(2);

        int updated = PostgresRollbackState.applyByRowIds(
                conn, "hp_", PostgresRollbackState.TABLE_BLOCK, 1,
                List.of(1001L, 1002L), 1_700_000_000L, 1_700_000_120L, 1_700_000_999L);

        assertEquals(2, updated);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCaptor.capture());
        String sql = sqlCaptor.getValue();
        assertTrue(sql.contains("FROM hp_block WHERE time BETWEEN ? AND ? AND rowid=ANY(?::bigint[])"), sql);
        verify(ps).setShort(1, PostgresRollbackState.TABLE_BLOCK);
        verify(ps).setShort(2, (short) 1);
        verify(ps).setLong(3, 1_700_000_000L);
        verify(ps).setLong(4, 1_700_000_120L);
        verify(ps).setArray(5, sqlArray);
        verify(sqlArray).free();
    }
}
