package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.PurgeFilter;

class PostgresWriteAndPurgeTest {

    @Test
    void binaryCopyEncoderProducesValidPgCopyWireFormatAndStripsNul() {
        PostgresBinaryCopyEncoder enc = new PostgresBinaryCopyEncoder(256);
        UUID uuid = UUID.fromString("12345678-1234-5678-9abc-def012345678");
        enc.startRow(6);
        enc.writeLong(999L);
        enc.writeInt(42);
        enc.writeSmallInt((short) 7);
        enc.writeNull();
        enc.writeText("hi\u0000pg");
        enc.writeUuid(uuid);
        byte[] wire = enc.finish();

        ByteBuffer buf = ByteBuffer.wrap(wire);
        byte[] sig = new byte[11];
        buf.get(sig);
        assertArrayEquals(PostgresBinaryCopyEncoder.HEADER_SIGNATURE, sig);
        assertEquals(0, buf.getInt()); // flags
        assertEquals(0, buf.getInt()); // header extension length
        assertEquals((short) 6, buf.getShort()); // column count

        assertEquals(8, buf.getInt());
        assertEquals(999L, buf.getLong());

        assertEquals(4, buf.getInt());
        assertEquals(42, buf.getInt());

        assertEquals(2, buf.getInt());
        assertEquals((short) 7, buf.getShort());

        assertEquals(-1, buf.getInt()); // NULL

        assertEquals(4, buf.getInt()); // "hipg" after NUL stripping!
        byte[] textBytes = new byte[4];
        buf.get(textBytes);
        assertEquals("hipg", new String(textBytes));

        assertEquals(16, buf.getInt());
        assertEquals(uuid.getMostSignificantBits(), buf.getLong());
        assertEquals(uuid.getLeastSignificantBits(), buf.getLong());

        assertEquals((short) -1, buf.getShort()); // EOF trailer
        assertEquals(0, buf.remaining());
    }

    @Test
    void binaryCopyWritesTypeAsFourBytesWithoutWideningAdjacentColumns() {
        var row = new PostgresCopyWriteBatch.BlockRow(1, 2, 3, (short) 4, 5, (short) 6, 7,
                Integer.MAX_VALUE, 8, null, null, (short) 1, (short) 0);
        ByteBuffer wire = ByteBuffer.wrap(PostgresCopyWriteBatch.encodeBlocksBinaryCopy(List.of(row)));
        wire.position(19); // signature, flags, header extension length
        assertEquals(13, wire.getShort());
        for (int width : new int[]{8, 8, 4, 2, 4, 2, 4}) {
            assertEquals(width, wire.getInt());
            wire.position(wire.position() + width);
        }
        assertEquals(4, wire.getInt());
        assertEquals(Integer.MAX_VALUE, wire.getInt());
        assertEquals(4, wire.getInt());
        assertEquals(8, wire.getInt());
    }

    @Test
    void copyWriteBatchSavepointBisectsPoisonRowWhilePersistingValidRows() throws Exception {
        Connection conn = mock(Connection.class);
        Statement spStmt = mock(Statement.class);
        when(conn.createStatement()).thenReturn(spStmt);

        PostgresCopyWriteBatch batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL, "co_", new PostgresHiLoSequence(), 1000, 64);
        List<Integer> persisted = new ArrayList<>();
        List<Integer> rows = List.of(1, 2, -999, 4, 5); // -999 is poison row

        batch.flushWithBisect("block", rows, chunk -> {
            if (chunk.contains(-999)) {
                throw new SQLException("Simulated bad row", "22003");
            }
            persisted.addAll(chunk);
        });

        assertEquals(List.of(1, 2, 4, 5), persisted);
        batch.close();
    }

    @Test
    void copyWriteBatchUnnestFlushesSmallBatchesInSingleRtt() throws Exception {
        Connection conn = mock(Connection.class);
        Statement txStmt = mock(Statement.class);
        PreparedStatement seqPs = mock(PreparedStatement.class);
        ResultSet seqRs = mock(ResultSet.class);
        PreparedStatement unnestPs = mock(PreparedStatement.class);
        Array mockArray = mock(Array.class);

        when(conn.createStatement()).thenReturn(txStmt);
        when(conn.isWrapperFor(any())).thenReturn(false);
        when(conn.createArrayOf(anyString(), any())).thenReturn(mockArray);
        when(conn.prepareStatement("SELECT nextval(?)")).thenReturn(seqPs);
        when(seqPs.executeQuery()).thenReturn(seqRs);
        when(seqRs.next()).thenReturn(true);
        when(seqRs.getLong(1)).thenReturn(1000L);
        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("UNNEST"))).thenReturn(unnestPs);
        when(unnestPs.executeUpdate()).thenReturn(2);

        try (PostgresCopyWriteBatch batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL, "co_", new PostgresHiLoSequence(), 1000, 64)) {
            batch.addBlock(0, 1_700_000_000, 1, 1, 10, 64, 20, 1, 0, null, null, 1, 0);
            batch.addBlock(1, 1_700_000_001, 1, 1, 11, 64, 20, 1, 0, null, null, 1, 0);
            batch.flushAllHighVolumeBuffers();
        }

        verify(unnestPs, times(1)).executeUpdate();
    }

    @Test
    void advisoryLockAcquiresVerifiesAndUnlocksOnClose() throws SQLException {
        Connection conn = mock(Connection.class);
        PreparedStatement lockPs = mock(PreparedStatement.class);
        PreparedStatement unlockPs = mock(PreparedStatement.class);
        ResultSet lockRs = mock(ResultSet.class);
        ResultSet unlockRs = mock(ResultSet.class);

        when(conn.prepareStatement("SELECT pg_try_advisory_lock(hashtext(?))")).thenReturn(lockPs);
        when(conn.prepareStatement("SELECT pg_advisory_unlock(hashtext(?))")).thenReturn(unlockPs);
        when(lockPs.executeQuery()).thenReturn(lockRs);
        when(lockRs.next()).thenReturn(true);
        when(lockRs.getBoolean(1)).thenReturn(true);
        when(unlockPs.executeQuery()).thenReturn(unlockRs);
        when(conn.isClosed()).thenReturn(false);
        when(conn.isValid(3)).thenReturn(true);

        PostgresAdvisoryLock lock = PostgresAdvisoryLock.acquire(() -> conn, "public", "co_", false, 0L, 50L);
        assertEquals("public.co_", lock.lockKey());
        assertTrue(lock.isHeld());
        assertTrue(lock.verifyAlive(3));

        lock.close();
        assertFalse(lock.isHeld());
        verify(unlockPs).executeQuery();
        verify(conn).close();
    }

    @Test
    void advisoryLockThrowsWhenHeldByAnotherInstance() throws SQLException {
        Connection conn = mock(Connection.class);
        PreparedStatement lockPs = mock(PreparedStatement.class);
        ResultSet lockRs = mock(ResultSet.class);
        when(conn.prepareStatement("SELECT pg_try_advisory_lock(hashtext(?))")).thenReturn(lockPs);
        when(lockPs.executeQuery()).thenReturn(lockRs);
        when(lockRs.next()).thenReturn(true);
        when(lockRs.getBoolean(1)).thenReturn(false);

        assertThrows(SQLException.class, () ->
                PostgresAdvisoryLock.acquire(() -> conn, "public", "co_", false, 0L, 50L));
        verify(conn).close();
    }

    @Test
    void deduplicationStoreCachesResolvedHashesAndAvoidsDuplicateQueries() throws SQLException {
        Connection conn = mock(Connection.class);
        when(conn.getAutoCommit()).thenReturn(true);
        when(conn.getMetaData()).thenReturn(mock(java.sql.DatabaseMetaData.class));
        PreparedStatement insertPs = mock(PreparedStatement.class);
        ResultSet insertRs = mock(ResultSet.class);
        when(conn.prepareStatement(anyString())).thenReturn(insertPs);
        when(insertPs.executeQuery()).thenReturn(insertRs);
        when(insertRs.next()).thenReturn(true);
        when(insertRs.getInt(1)).thenReturn(77);
        when(insertRs.getLong(1)).thenReturn(9001L);

        DeduplicationStore store = new DeduplicationStore(4L * 1024L * 1024L);

        int id1 = store.resolveBlockStateId(conn, "co_", (short) 1, "facing=north,waterlogged=false");
        int id2 = store.resolveBlockStateId(conn, "co_", (short) 1, "facing=north,waterlogged=false");
        assertEquals(77, id1);
        assertEquals(77, id2);
        // Only 1 DB round-trip; second call hit Caffeine cache!
        verify(insertPs, times(1)).executeQuery();

        byte[] itemBytes = new byte[] { 1, 2, 3, 4, 5 };
        long metaId1 = store.resolveItemMetaId(conn, "co_", itemBytes);
        long metaId2 = store.resolveItemMetaId(conn, "co_", Arrays.copyOf(itemBytes, itemBytes.length));
        assertEquals(9001L, metaId1);
        assertEquals(9001L, metaId2);
        verify(insertPs, times(2)).executeQuery();
    }

    @Test
    void purgeExecutorParsesPartitionBoundsAndRunsOnlineTimescaleDropChunks() throws Exception {
        PostgresPurgeExecutor.PartitionRange r1 = PostgresPurgeExecutor.parsePartitionRangeBounds(
                "co_block_p_20231114_0000", "FOR VALUES FROM ('1700000000') TO ('1700043200')");
        assertNotNull(r1);
        assertEquals(1_700_000_000L, r1.fromInclusive());
        assertEquals(1_700_043_200L, r1.toExclusive());
        assertNull(PostgresPurgeExecutor.parsePartitionRangeBounds("co_block_default", "DEFAULT"));

        // Mock TimescaleDB online purge with no active entity references
        Connection conn = mock(Connection.class);
        PreparedStatement checkPs = mock(PreparedStatement.class);
        ResultSet emptyRs = mock(ResultSet.class);
        PreparedStatement dropPs = mock(PreparedStatement.class);
        ResultSet dropRs = mock(ResultSet.class);
        PreparedStatement deletePs = mock(PreparedStatement.class);

        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("drop_chunks"))).thenReturn(dropPs);
        when(dropPs.executeQuery()).thenReturn(dropRs);
        when(dropRs.next()).thenReturn(true, false, true, false, true, false, true, false, true, false, true, false, true, false, true, false, true, false);

        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("SELECT 1 FROM"))).thenReturn(checkPs);
        when(checkPs.executeQuery()).thenReturn(emptyRs);
        when(emptyRs.next()).thenReturn(false);

        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("DELETE FROM"))).thenReturn(deletePs);
        when(deletePs.executeUpdate()).thenReturn(5);

        PurgeFilter globalTimeFilter = new PurgeFilter(0L, 1_700_000_000L, 0, null, List.of(), List.of(), List.of(), false);
        assertTrue(PostgresPurgeExecutor.canRunOnline(globalTimeFilter));

        PostgresPurgeExecutor.PurgeSummary summary = PostgresPurgeExecutor.executeOnlinePurge(
                conn, DatabaseType.POSTGRESQL_TIMESCALEDB, "co_", globalTimeFilter, () -> {});

        assertEquals(9L, summary.chunksOrPartitionsDropped()); // 9 event tables
        assertEquals(0L, summary.protectedSlicesWithTargetedDelete());
        assertEquals(5L, summary.rollbackStateRowsDeleted());
    }

    @Test
    void nativePostgresPurgeDetachesCleanPartitionsAndProtectsActiveEntitySpawnSlice() throws Exception {
        Connection conn = mock(Connection.class);
        when(conn.getAutoCommit()).thenReturn(true);
        PreparedStatement partQuery = mock(PreparedStatement.class);
        ResultSet blockPartsRs = mock(ResultSet.class);
        ResultSet emptyPartsRs = mock(ResultSet.class);
        PreparedStatement activeCheckPs = mock(PreparedStatement.class);
        ResultSet activeCheckRs = mock(ResultSet.class);
        Statement ddlStmt = mock(Statement.class);
        PreparedStatement deletePs = mock(PreparedStatement.class);

        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("pg_inherits"))).thenReturn(partQuery);
        when(partQuery.executeQuery()).thenReturn(blockPartsRs, emptyPartsRs);
        when(blockPartsRs.next()).thenReturn(true, true, false);
        when(blockPartsRs.getString(1)).thenReturn("co_block_p_old_clean", "co_block_p_old_active");
        when(blockPartsRs.getString(2)).thenReturn(
                "FOR VALUES FROM ('1600000000') TO ('1600043200')",
                "FOR VALUES FROM ('1600043200') TO ('1600086400')");
        when(emptyPartsRs.next()).thenReturn(false);

        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("SELECT 1 FROM"))).thenReturn(activeCheckPs);
        when(activeCheckPs.executeQuery()).thenReturn(activeCheckRs);
        // 1st partition has NO active entity_spawn -> detach+drop; 2nd HAS active entity_spawn -> targeted delete!
        when(activeCheckRs.next()).thenReturn(false, true);

        List<String> ddlExecuted = new ArrayList<>();
        when(conn.createStatement()).thenReturn(ddlStmt);
        when(ddlStmt.execute(anyString())).thenAnswer(inv -> {
            ddlExecuted.add(inv.getArgument(0));
            return false;
        });

        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("DELETE FROM"))).thenReturn(deletePs);
        when(deletePs.executeUpdate()).thenReturn(12, 0);
        PreparedStatement orphanCleanup = mock(PreparedStatement.class);
        when(conn.prepareStatement(org.mockito.ArgumentMatchers.startsWith("DELETE FROM co_rollback_state"))).thenReturn(orphanCleanup);
        when(orphanCleanup.executeUpdate()).thenReturn(3);

        PurgeFilter filter = new PurgeFilter(0L, 1_700_000_000L, 0, null, List.of(), List.of(), List.of(), false);
        PostgresPurgeExecutor.PurgeSummary summary = PostgresPurgeExecutor.executeOnlinePurge(
                conn, DatabaseType.POSTGRESQL, "co_", filter, () -> {});

        assertEquals(1L, summary.chunksOrPartitionsDropped());
        assertEquals(1L, summary.protectedSlicesWithTargetedDelete());
        assertEquals(12L, summary.rowsDeleted());
        assertEquals(3L, summary.rollbackStateRowsDeleted());
        assertTrue(ddlExecuted.contains("ALTER TABLE co_block DETACH PARTITION co_block_p_old_clean CONCURRENTLY"));
        assertTrue(ddlExecuted.contains("DROP TABLE IF EXISTS co_block_p_old_clean"));
        assertFalse(ddlExecuted.stream().anyMatch(s -> s.contains("co_block_p_old_active")));
    }
    @Test
    void systemicBatchFailureIsNotAcknowledgedOrRetriedAsAPoisonRow() throws Exception {
        Connection conn = mock(Connection.class);
        Statement sp = mock(Statement.class);
        when(conn.createStatement()).thenReturn(sp);
        var batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL, "co_", new PostgresHiLoSequence(), 1000, 64);
        SQLException failure = new SQLException("serialization failure", "40001");
        assertEquals(failure, assertThrows(SQLException.class, () -> batch.flushWithBisect("block", List.of(1, 2), rows -> { throw failure; })));
        verify(sp, times(1)).execute(org.mockito.ArgumentMatchers.startsWith("SAVEPOINT "));
        assertThrows(SQLException.class, () -> PostgresCopyWriteBatch.smallint(32768));
        assertEquals(-32768, PostgresCopyWriteBatch.smallint(-32768));
    }

    @Test
    void clampYPreservesNormalHeightsAndClampsOutOfRangeValues() {
        assertEquals((short) -64, PostgresCopyWriteBatch.clampY(-64));
        assertEquals((short) 0, PostgresCopyWriteBatch.clampY(0));
        assertEquals((short) 320, PostgresCopyWriteBatch.clampY(320));
        assertEquals(Short.MIN_VALUE, PostgresCopyWriteBatch.clampY(Short.MIN_VALUE));
        assertEquals(Short.MAX_VALUE, PostgresCopyWriteBatch.clampY(Short.MAX_VALUE));

        assertEquals(Short.MAX_VALUE, PostgresCopyWriteBatch.clampY(32768));
        assertEquals(Short.MAX_VALUE, PostgresCopyWriteBatch.clampY(188946));
        assertEquals(Short.MAX_VALUE, PostgresCopyWriteBatch.clampY(Integer.MAX_VALUE));
        assertEquals(Short.MAX_VALUE, PostgresCopyWriteBatch.clampY(Long.MAX_VALUE));

        assertEquals(Short.MIN_VALUE, PostgresCopyWriteBatch.clampY(-32769));
        assertEquals(Short.MIN_VALUE, PostgresCopyWriteBatch.clampY(-100000));
        assertEquals(Short.MIN_VALUE, PostgresCopyWriteBatch.clampY(Integer.MIN_VALUE));
        assertEquals(Short.MIN_VALUE, PostgresCopyWriteBatch.clampY(Long.MIN_VALUE));

        assertThrows(SQLException.class, () -> PostgresCopyWriteBatch.smallint(-32769));
    }

    @Test
    void runtimeEventWritesClampOutOfRangeYWithoutThrowing() throws Exception {
        Connection conn = mock(Connection.class);
        PreparedStatement sessionPs = mock(PreparedStatement.class);
        PreparedStatement chatPs = mock(PreparedStatement.class);
        PreparedStatement commandPs = mock(PreparedStatement.class);
        PreparedStatement signPs = mock(PreparedStatement.class);
        PreparedStatement interactionPs = mock(PreparedStatement.class);
        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("co_session"))).thenReturn(sessionPs);
        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("co_chat"))).thenReturn(chatPs);
        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("co_command"))).thenReturn(commandPs);
        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("co_sign"))).thenReturn(signPs);
        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("co_entity_interaction"))).thenReturn(interactionPs);
        when(interactionPs.executeUpdate()).thenReturn(1);

        var batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL, "co_", new PostgresHiLoSequence(), 1000, 64);
        batch.addSession(0, 1700000000, 1, 1, 10, 188946, 20, 1);
        batch.addChat(0, 1700000001L, 1, 1, 10, -50000, 20, "hi");
        batch.addCommand(0, 1700000002L, 1, 1, 10, 99999, 20, "/spawn");
        batch.addSign(0, 1700000003, 1, 1, 10, 40000, 20, 1, 0, 0, 0, 0, 0, new String[]{"a", "", "", "", "", "", "", ""});
        batch.addEntityInteraction(1700000004, 1, 7, 1, 10, -99999, 20, 2, 1, null, 0);

        verify(sessionPs).setInt(5, Short.MAX_VALUE);
        verify(chatPs).setInt(5, Short.MIN_VALUE);
        verify(commandPs).setInt(5, Short.MAX_VALUE);
        verify(signPs).setInt(5, Short.MAX_VALUE);
        verify(interactionPs).setInt(6, Short.MIN_VALUE);
    }

}
