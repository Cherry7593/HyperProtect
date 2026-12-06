package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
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

        String join = PostgresRollbackState.leftJoinClause("co_", "b", "rs", PostgresRollbackState.TABLE_BLOCK);
        assertEquals("LEFT JOIN co_rollback_state AS rs ON rs.table_id = 0 AND rs.event_rowid = b.rowid", join);

        Connection conn = mock(Connection.class);
        assertThrows(IllegalArgumentException.class, () ->
                PostgresRollbackState.apply(conn, "co_", PostgresRollbackState.TABLE_BLOCK, 9, List.of(new EventRef(1L, 1L))));
    }
}
