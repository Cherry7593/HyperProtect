package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import top.minesunshineone.hyperprotect.database.postgres.PostgresRollbackState.EventRef;
import net.coreprotect.model.rollback.RollbackUpdateTargets;

class PostgresRollbackStateTest {

    @Test
    void rollbackWritesUpsertIntoRollbackStateAndNeverUpdatesEventTables() throws SQLException {
        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeBatch()).thenReturn(new int[] { 1, 1 });

        List<EventRef> events = List.of(new EventRef(1001L, 1_700_000_100L), new EventRef(1002L, 1_700_000_200L));
        int count = PostgresRollbackState.apply(conn, "co_", PostgresRollbackState.TABLE_BLOCK, 1, events);

        assertEquals(2, count);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCaptor.capture());
        String sql = sqlCaptor.getValue();
        assertTrue(sql.startsWith("INSERT INTO co_rollback_state"));
        assertTrue(sql.contains("ON CONFLICT (table_id, event_rowid) DO UPDATE"));
        verify(ps, times(2)).addBatch();
        verify(ps, times(1)).executeBatch();
    }

    @Test
    void restoreToZeroDeletesOverrideRowsFromRollbackState() throws SQLException {
        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeBatch()).thenReturn(new int[] { 1, 1 });

        int count = PostgresRollbackState.applyByRowIds(
                conn, "co_", PostgresRollbackState.TABLE_CONTAINER, 0, List.of(50L, 51L), 1_700_000_000L);

        assertEquals(2, count);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCaptor.capture());
        assertEquals("DELETE FROM co_rollback_state WHERE table_id = ? AND event_rowid = ?", sqlCaptor.getValue());
        verify(ps, times(2)).addBatch();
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
            assertTrue(sql.contains("NOT EXISTS (SELECT 1 FROM co_" + table + " e WHERE e.time = rs.event_time AND e.rowid = rs.event_rowid)"),
                    "Expected e.time = rs.event_time PK/chunk pruning correlation for " + table + ", got: " + sql);
        }
        verify(ps).setShort(1, PostgresRollbackState.TABLE_BLOCK);
        verify(ps).setShort(1, PostgresRollbackState.TABLE_CONTAINER);
        verify(ps).setShort(1, PostgresRollbackState.TABLE_ITEM);
        verify(ps).setShort(1, PostgresRollbackState.TABLE_ENTITY_CONTAINER);
        verify(ps).setShort(1, PostgresRollbackState.TABLE_SIGN);
        verify(ps).setShort(1, PostgresRollbackState.TABLE_ENTITY_INTERACTION);
        verify(ps, times(6)).setLong(2, 1_700_000_000L);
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
                + "AND NOT EXISTS (SELECT 1 FROM co_sign e WHERE e.time = rs.event_time AND e.rowid = rs.event_rowid)", sql);
        verify(ps).setShort(1, PostgresRollbackState.TABLE_SIGN);
        verify(ps).setLong(2, 1_600_000_000L);
        verify(ps).setLong(3, 1_700_000_000L);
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
