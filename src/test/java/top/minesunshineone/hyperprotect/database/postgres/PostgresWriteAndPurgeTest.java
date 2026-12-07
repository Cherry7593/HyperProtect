package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
        var row = new PostgresCopyWriteBatch.BlockRow(1, 2, 3, (short) 4, 5, 6, 7,
                Integer.MAX_VALUE, 8, null, null, (short) 1, (short) 0);
        ByteBuffer wire = ByteBuffer.wrap(PostgresCopyWriteBatch.encodeBlocksBinaryCopy(List.of(row)));
        wire.position(19); // signature, flags, header extension length
        assertEquals(13, wire.getShort());
        for (int width : new int[]{8, 8, 4, 2, 4, 4, 4}) {
            assertEquals(width, wire.getInt());
            wire.position(wire.position() + width);
        }
        assertEquals(4, wire.getInt());
        assertEquals(Integer.MAX_VALUE, wire.getInt());
        assertEquals(4, wire.getInt());
        assertEquals(8, wire.getInt());
    }

    @Test
    void binaryCopyAndUnnestSupportLosslessIntYAndLegacyClampedSmallIntY() throws Exception {
        try {
            // 1. Default INTEGER y: Binary COPY writes 4-byte lossless 188946 and -50000
            var highRow = new PostgresCopyWriteBatch.BlockRow(1, 2, 3, (short) 4, 5, 188_946, 7,
                    1, 0, null, null, (short) 1, (short) 0);
            var lowRow = new PostgresCopyWriteBatch.BlockRow(2, 3, 3, (short) 4, 5, -50_000, 7,
                    1, 0, null, null, (short) 1, (short) 0);

            ByteBuffer intWire = ByteBuffer.wrap(PostgresCopyWriteBatch.encodeBlocksBinaryCopy(List.of(highRow, lowRow), false));
            intWire.position(19);
            assertEquals(13, intWire.getShort());
            for (int width : new int[]{8, 8, 4, 2, 4}) {
                assertEquals(width, intWire.getInt());
                intWire.position(intWire.position() + width);
            }
            assertEquals(4, intWire.getInt(), "INTEGER y column must encode as 4-byte int4 in Binary COPY");
            assertEquals(188_946, intWire.getInt());

            // 2. Legacy compressed SMALLINT y: Binary COPY writes 2-byte clamped 32767 and -32768
            ByteBuffer shortWire = ByteBuffer.wrap(PostgresCopyWriteBatch.encodeBlocksBinaryCopy(List.of(highRow, lowRow), true));
            shortWire.position(19);
            assertEquals(13, shortWire.getShort());
            for (int width : new int[]{8, 8, 4, 2, 4}) {
                assertEquals(width, shortWire.getInt());
                shortWire.position(shortWire.position() + width);
            }
            assertEquals(2, shortWire.getInt(), "Legacy SMALLINT y column must encode as 2-byte int2 in Binary COPY");
            assertEquals(Short.MAX_VALUE, shortWire.getShort());

            // Advance to row 2 y column in shortWire
            for (int width : new int[]{4, 4, 4}) { // z, type, data
                assertEquals(width, shortWire.getInt());
                shortWire.position(shortWire.position() + width);
            }
            assertEquals(-1, shortWire.getInt()); // meta NULL
            assertEquals(-1, shortWire.getInt()); // blockData NULL
            for (int width : new int[]{2, 2}) { // action, rolled_back
                assertEquals(width, shortWire.getInt());
                shortWire.position(shortWire.position() + width);
            }
            assertEquals(13, shortWire.getShort()); // row 2 col count
            for (int width : new int[]{8, 8, 4, 2, 4}) {
                assertEquals(width, shortWire.getInt());
                shortWire.position(shortWire.position() + width);
            }
            assertEquals(2, shortWire.getInt());
            assertEquals(Short.MIN_VALUE, shortWire.getShort());

            // 3. UNNEST path: lossless int4 when INTEGER, clamped int2 when legacy SMALLINT
            List<String> unnestSqls = new ArrayList<>();
            List<String> yArrayTypes = new ArrayList<>();
            List<Object[]> yArrayValues = new ArrayList<>();
            Connection conn = mock(Connection.class);
            Statement txStmt = mock(Statement.class);
            PreparedStatement seqPs = mock(PreparedStatement.class);
            ResultSet seqRs = mock(ResultSet.class);
            PreparedStatement unnestPs = mock(PreparedStatement.class);
            when(conn.createStatement()).thenReturn(txStmt);
            when(conn.isWrapperFor(any())).thenReturn(false);
            when(conn.prepareStatement("SELECT nextval(?)")).thenReturn(seqPs);
            when(seqPs.executeQuery()).thenReturn(seqRs);
            when(seqRs.next()).thenReturn(true);
            when(seqRs.getLong(1)).thenReturn(1000L);
            when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("UNNEST"))).thenAnswer(inv -> {
                unnestSqls.add(inv.getArgument(0));
                return unnestPs;
            });
            when(unnestPs.executeUpdate()).thenReturn(2);
            Array[] lastArrays = new Array[14];
            when(conn.createArrayOf(anyString(), any(Object[].class))).thenAnswer(inv -> {
                Array arr = mock(Array.class);
                when(arr.getBaseTypeName()).thenReturn(inv.getArgument(0));
                when(arr.getArray()).thenReturn(inv.getArgument(1));
                return arr;
            });
            org.mockito.Mockito.doAnswer(inv -> {
                int idx = inv.getArgument(0);
                Array arr = inv.getArgument(1);
                lastArrays[idx] = arr;
                if (idx == 6) {
                    yArrayTypes.add(arr.getBaseTypeName());
                    yArrayValues.add((Object[]) arr.getArray());
                }
                return null;
            }).when(unnestPs).setArray(org.mockito.ArgumentMatchers.anyInt(), any(Array.class));

            // INTEGER mode
            PostgresSchema.setLegacySmallIntYForTesting("co_", "block", false);
            try (PostgresCopyWriteBatch batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL, "co_", new PostgresHiLoSequence(), 1000, 64)) {
                batch.addBlock(0, 1_700_000_000, 1, 1, 10, 188_946, 20, 1, 0, null, null, 1, 0);
                batch.addBlock(1, 1_700_000_001, 1, 1, 11, -50_000, 20, 1, 0, null, null, 1, 0);
                batch.flushAllHighVolumeBuffers();
            }
            assertTrue(unnestSqls.get(0).contains("?::smallint[], ?::int[], ?::int[], ?::int[]"), unnestSqls.get(0));
            assertEquals("int4", yArrayTypes.get(0));
            assertArrayEquals(new Integer[]{188_946, -50_000}, yArrayValues.get(0));

            // Legacy SMALLINT mode
            PostgresSchema.setLegacySmallIntYForTesting("co_", "block", true);
            try (PostgresCopyWriteBatch batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL, "co_", new PostgresHiLoSequence(), 1000, 64)) {
                batch.addBlock(0, 1_700_000_000, 1, 1, 10, 188_946, 20, 1, 0, null, null, 1, 0);
                batch.addBlock(1, 1_700_000_001, 1, 1, 11, -50_000, 20, 1, 0, null, null, 1, 0);
                batch.flushAllHighVolumeBuffers();
            }
            assertTrue(unnestSqls.get(1).contains("?::smallint[], ?::int[], ?::smallint[], ?::int[]"), unnestSqls.get(1));
            assertEquals("int2", yArrayTypes.get(1));
            assertArrayEquals(new Short[]{Short.MAX_VALUE, Short.MIN_VALUE}, yArrayValues.get(1));
        }
        finally {
            PostgresSchema.clearLegacySmallIntYCacheForTesting();
        }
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
    void systemicBatchFailureIsNotAcknowledgedOrRetriedAsAPoisonRow() throws Exception {
        Connection conn = mock(Connection.class);
        Statement sp = mock(Statement.class);
        when(conn.createStatement()).thenReturn(sp);
        var batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL, "co_", new PostgresHiLoSequence(), 1000, 64);
        SQLException failure = new SQLException("serialization failure", "40001");

        when(conn.getAutoCommit()).thenReturn(true);
        // Outside explicit transaction: zero happy-path savepoints and systemic 40001 fails immediately without bisecting
        assertEquals(failure, assertThrows(SQLException.class, () -> batch.flushWithBisect("block", List.of(1, 2), rows -> { throw failure; })));
        verify(sp, never()).execute(org.mockito.ArgumentMatchers.startsWith("SAVEPOINT "));

        // Inside explicit transaction: rolls back this flush and still rethrows systemic 40001 without bisecting
        batch.begin();
        assertEquals(failure, assertThrows(SQLException.class, () -> batch.flushWithBisect("block", List.of(1, 2), rows -> { throw failure; })));
        verify(sp, times(1)).execute(org.mockito.ArgumentMatchers.startsWith("SAVEPOINT hp_batch_"));
        verify(sp, times(1)).execute(org.mockito.ArgumentMatchers.startsWith("ROLLBACK TO SAVEPOINT hp_batch_"));

        assertThrows(SQLException.class, () -> PostgresCopyWriteBatch.smallint(32768));
        assertEquals(-32768, PostgresCopyWriteBatch.smallint(-32768));
        batch.close();
    }

    @Test
    void addBlockReturningIdBatchesRowsAndBoundsEachFlushWithItsOwnSavepoint() throws Exception {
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

        List<String> txSqls = new ArrayList<>();
        when(txStmt.execute(anyString())).thenAnswer(inv -> {
            txSqls.add(inv.getArgument(0));
            return false;
        });

        try (PostgresCopyWriteBatch batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL, "co_", new PostgresHiLoSequence(), 4, 64)) {
            batch.begin();
            long id1 = batch.addBlockReturningId(1_700_000_000, 1, 1, 1, 64, 1, 1, 0, null, null, 1, 0);
            long id2 = batch.addBlockReturningId(1_700_000_001, 1, 1, 2, 64, 1, 1, 0, null, null, 1, 0);
            assertEquals(1L, id1);
            assertEquals(2L, id2);
            // Neither call should have flushed prematurely (threshold = 4)
            verify(unnestPs, never()).executeUpdate();

            // Trigger 3 flushes (12 rows / threshold 4 = 3 flushes) inside one commit cycle
            for (int i = 0; i < 10; i++) {
                batch.addBlock(i, 1_700_000_002 + i, 1, 1, 3 + i, 64, 1, 1, 0, null, null, 1, 0);
            }
            assertTrue(batch.commit());
        }

        // All 3 flushes use UNNEST; none leaves its savepoint open across other writes.
        verify(unnestPs, times(3)).executeUpdate();
        long savepointCount = txSqls.stream().filter(s -> s.startsWith("SAVEPOINT ")).count();
        long releaseCount = txSqls.stream().filter(s -> s.startsWith("RELEASE SAVEPOINT ")).count();
        assertEquals(3L, savepointCount, "Expected a SAVEPOINT for each flush: " + txSqls);
        assertEquals(3L, releaseCount, "Expected a RELEASE after each flush: " + txSqls);
    }

    @Test
    void copyRecoveryKeepsInterleavedNonCopyWrite() throws Exception {
        Connection conn = mock(Connection.class);
        Statement txStmt = mock(Statement.class);
        when(conn.createStatement()).thenReturn(txStmt);
        List<Integer> persisted = new ArrayList<>();
        java.util.Map<String, Integer> marks = new java.util.HashMap<>();
        when(txStmt.execute(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            String name = sql.substring(sql.lastIndexOf(' ') + 1);
            if (sql.startsWith("SAVEPOINT ")) marks.put(name, persisted.size());
            if (sql.startsWith("RELEASE SAVEPOINT ")) marks.remove(name);
            if (sql.startsWith("ROLLBACK TO SAVEPOINT ")) persisted.subList(marks.get(name), persisted.size()).clear();
            return false;
        });
        try (var batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL, "co_", new PostgresHiLoSequence(), 1000, 64)) {
            batch.begin();
            batch.flushWithBisect("block", List.of(10, 20), persisted::addAll);
            persisted.add(25); // Simulate an intervening SQL write not issued by a COPY writer.
            batch.flushWithBisect("block", List.of(30, -999, 40), rows -> {
                if (rows.contains(-999)) throw new SQLException("Simulated bad value", "22003");
                persisted.addAll(rows);
            });
            assertTrue(batch.commit());
        }
        assertEquals(List.of(10, 20, 25, 30, 40), persisted);
        assertTrue(marks.isEmpty());
    }
}
