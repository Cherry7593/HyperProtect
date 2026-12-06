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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import com.zaxxer.hikari.HikariConfig;

import org.junit.jupiter.api.Test;

import net.coreprotect.command.PurgeCommand;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.PurgeFilter;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.RelationalConsumerWriteBatch;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.thread.CacheHandler;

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
    void purgeExecutorParsesPartitionBoundsAndRunsOnlineTimescaleDropChunks() throws Exception {
        PostgresPurgeExecutor.PartitionRange r1 = PostgresPurgeExecutor.parsePartitionRangeBounds(
                "co_block_p_20231114_0000", "FOR VALUES FROM ('1700000000') TO ('1700043200')");
        assertNotNull(r1);
        assertEquals(1_700_000_000L, r1.fromInclusive());
        assertEquals(1_700_043_200L, r1.toExclusive());
        assertNull(PostgresPurgeExecutor.parsePartitionRangeBounds("co_block_default", "DEFAULT"));

        // Mock TimescaleDB online purge with 1 expired chunk per event table and no active entity references
        Connection conn = mock(Connection.class);
        PreparedStatement chunkPs = mock(PreparedStatement.class);
        ResultSet chunkRs = mock(ResultSet.class);
        PreparedStatement checkPs = mock(PreparedStatement.class);
        ResultSet emptyRs = mock(ResultSet.class);
        PreparedStatement dropPs = mock(PreparedStatement.class);
        ResultSet dropRs = mock(ResultSet.class);
        PreparedStatement deletePs = mock(PreparedStatement.class);
        PreparedStatement rollbackCleanupPs = mock(PreparedStatement.class);
        List<String> executedDeletes = new ArrayList<>();

        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("timescaledb_information.chunks"))).thenReturn(chunkPs);
        when(chunkPs.executeQuery()).thenReturn(chunkRs);
        // 9 event tables, 1 expired chunk each
        when(chunkRs.next()).thenReturn(
                true, false, true, false, true, false,
                true, false, true, false, true, false,
                true, false, true, false, true, false);
        when(chunkRs.getString(1)).thenReturn("_timescaledb_internal");
        when(chunkRs.getString(2)).thenReturn("_hyper_1_1_chunk");
        when(chunkRs.getLong(3)).thenReturn(1_600_000_000L);
        when(chunkRs.getLong(4)).thenReturn(1_600_043_200L);
        when(chunkRs.getBoolean(5)).thenReturn(true);

        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("drop_chunks"))).thenReturn(dropPs);
        when(dropPs.executeQuery()).thenReturn(dropRs);
        when(dropRs.next()).thenReturn(
                true, false, true, false, true, false,
                true, false, true, false, true, false,
                true, false, true, false, true, false);

        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("SELECT 1 FROM"))).thenReturn(checkPs);
        when(checkPs.executeQuery()).thenReturn(emptyRs);
        when(emptyRs.next()).thenReturn(false);

        when(conn.prepareStatement(org.mockito.ArgumentMatchers.startsWith("DELETE FROM "))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            executedDeletes.add(sql);
            return sql.startsWith("DELETE FROM co_rollback_state") ? rollbackCleanupPs : deletePs;
        });
        when(deletePs.executeUpdate()).thenReturn(4, 2); // entity=4, skull=2
        when(rollbackCleanupPs.executeUpdate()).thenReturn(5, 0, 0, 0, 0, 0);

        PurgeFilter globalTimeFilter = new PurgeFilter(0L, 1_700_000_000L, 0, null, List.of(), List.of(), List.of(), false);
        assertTrue(PostgresPurgeExecutor.canRunOnline(globalTimeFilter));

        PostgresPurgeExecutor.PurgeSummary summary = PostgresPurgeExecutor.executeOnlinePurge(
                conn, DatabaseType.POSTGRESQL_TIMESCALEDB, "co_", globalTimeFilter, () -> {});

        assertEquals(9L, summary.chunksOrPartitionsDropped()); // 9 event tables dropped individually
        assertEquals(0L, summary.protectedSlicesWithTargetedDelete());
        assertEquals(6L, summary.rowsDeleted()); // entity (4) + skull (2); zero unnecessary event-table DELETEs
        assertEquals(5L, summary.rollbackStateRowsDeleted());
        assertTrue(executedDeletes.stream().anyMatch(s -> s.startsWith("DELETE FROM co_entity ")));
        assertTrue(executedDeletes.stream().anyMatch(s -> s.startsWith("DELETE FROM co_skull ")));
        assertFalse(executedDeletes.stream().anyMatch(s -> s.startsWith("DELETE FROM co_block ")));
        verify(dropPs, times(9)).setLong(2, 1_600_043_200L);
        verify(dropPs, times(9)).setLong(3, 1_599_999_999L);
    }

    @Test
    void timescalePurgeDropsUnreferencedChunksEvenWhenAnotherOldChunkHasLiveEntity() throws Exception {
        Connection conn = mock(Connection.class);
        PreparedStatement chunkPs = mock(PreparedStatement.class);
        ResultSet blockChunksRs = mock(ResultSet.class);
        ResultSet emptyChunksRs = mock(ResultSet.class);
        PreparedStatement activeCheckPs = mock(PreparedStatement.class);
        ResultSet activeCheckRs = mock(ResultSet.class);
        PreparedStatement matchCheckPs = mock(PreparedStatement.class);
        ResultSet matchCheckRs = mock(ResultSet.class);
        PreparedStatement dropPs = mock(PreparedStatement.class);
        ResultSet dropRs = mock(ResultSet.class);
        PreparedStatement deletePs = mock(PreparedStatement.class);
        List<String> executedSql = new ArrayList<>();

        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            executedSql.add(sql);
            if (sql.contains("timescaledb_information.chunks")) {
                return chunkPs;
            }
            if (sql.contains("drop_chunks")) {
                return dropPs;
            }
            if (sql.contains("active_ref")) {
                return activeCheckPs;
            }
            if (sql.startsWith("SELECT 1 FROM co_block WHERE ")) {
                return matchCheckPs;
            }
            return deletePs;
        });

        when(chunkPs.executeQuery()).thenReturn(blockChunksRs, emptyChunksRs);
        when(emptyChunksRs.next()).thenReturn(false);
        // 3 expired chunks on co_block: chunk 1 has a live entity (protected), chunks 2 & 3 are clean (dropped!)
        when(blockChunksRs.next()).thenReturn(true, true, true, false);
        when(blockChunksRs.getString(1)).thenReturn("_timescaledb_internal");
        when(blockChunksRs.getString(2)).thenReturn("chunk_1", "chunk_2", "chunk_3");
        when(blockChunksRs.getLong(3)).thenReturn(1_600_000_000L, 1_600_043_200L, 1_600_086_400L);
        when(blockChunksRs.getLong(4)).thenReturn(1_600_043_200L, 1_600_086_400L, 1_600_129_600L);
        when(blockChunksRs.getBoolean(5)).thenReturn(true, true, false);

        when(activeCheckPs.executeQuery()).thenReturn(activeCheckRs);
        when(activeCheckRs.next()).thenReturn(true, false, false);

        when(matchCheckPs.executeQuery()).thenReturn(matchCheckRs);
        when(matchCheckRs.next()).thenReturn(true);

        when(dropPs.executeQuery()).thenReturn(dropRs);
        when(dropRs.next()).thenReturn(true, false, true, false);

        when(deletePs.executeUpdate()).thenReturn(15, 0);

        PurgeFilter filter = new PurgeFilter(0L, 1_700_000_000L, 0, null, List.of(), List.of(), List.of(), false);
        PostgresPurgeExecutor.PurgeSummary summary = PostgresPurgeExecutor.executeOnlinePurge(
                conn, DatabaseType.POSTGRESQL_TIMESCALEDB, "co_", filter, () -> {});

        assertEquals(2L, summary.chunksOrPartitionsDropped());
        assertEquals(1L, summary.protectedSlicesWithTargetedDelete());
        assertEquals(15L, summary.rowsDeleted());

        // Active reference check on co_block splits OR into UNION ALL
        assertTrue(executedSql.stream().anyMatch(s -> s.contains("UNION ALL") && s.contains("es.block_rowid IS NOT NULL") && s.contains("es.kill_rowid IS NOT NULL")));
        assertFalse(executedSql.stream().anyMatch(s -> s.contains("es.block_rowid = b.rowid OR")));

        // Targeted delete is strictly bounded to protected chunk 1 only (outer AND inner time bounds!)
        List<String> blockDeletes = executedSql.stream().filter(s -> s.startsWith("DELETE FROM co_block ")).toList();
        assertEquals(1, blockDeletes.size());
        assertTrue(blockDeletes.get(0).startsWith("DELETE FROM co_block WHERE time >= 1600000000 AND time < 1600043200 AND (time, rowid) IN ("),
                "Outer DELETE must include explicit time bounds for partition/chunk pruning: " + blockDeletes.get(0));
        assertTrue(executedSql.stream().anyMatch(s -> s.contains("recompress_chunk")),
                "Compressed chunk with deleted rows should trigger optional recompress_chunk hygiene");
        verify(dropPs).setLong(2, 1_600_086_400L);
        verify(dropPs).setLong(3, 1_600_043_199L);
        verify(dropPs).setLong(2, 1_600_129_600L);
        verify(dropPs).setLong(3, 1_600_086_399L);
    }

    @Test
    void timescalePurgeSkipsCompressedBoundaryChunkDeleteWhenNoRowsExistBeforeCutoff() throws Exception {
        Connection conn = mock(Connection.class);
        PreparedStatement chunkPs = mock(PreparedStatement.class);
        ResultSet blockChunksRs = mock(ResultSet.class);
        ResultSet emptyChunksRs = mock(ResultSet.class);
        PreparedStatement matchCheckPs = mock(PreparedStatement.class);
        ResultSet matchCheckRs = mock(ResultSet.class);
        PreparedStatement deletePs = mock(PreparedStatement.class);
        List<String> executedSql = new ArrayList<>();

        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            executedSql.add(sql);
            if (sql.contains("timescaledb_information.chunks")) {
                return chunkPs;
            }
            if (sql.startsWith("SELECT 1 FROM co_block WHERE ")) {
                return matchCheckPs;
            }
            return deletePs;
        });

        when(chunkPs.executeQuery()).thenReturn(blockChunksRs, emptyChunksRs);
        when(emptyChunksRs.next()).thenReturn(false);
        // Single compressed boundary chunk straddling cutoff 1_700_000_000
        when(blockChunksRs.next()).thenReturn(true, false);
        when(blockChunksRs.getString(1)).thenReturn("_timescaledb_internal");
        when(blockChunksRs.getString(2)).thenReturn("boundary_chunk");
        when(blockChunksRs.getLong(3)).thenReturn(1_699_980_000L);
        when(blockChunksRs.getLong(4)).thenReturn(1_700_023_200L);
        when(blockChunksRs.getBoolean(5)).thenReturn(true);

        when(matchCheckPs.executeQuery()).thenReturn(matchCheckRs);
        when(matchCheckRs.next()).thenReturn(false); // No rows < cutoff inside compressed boundary chunk
        when(deletePs.executeUpdate()).thenReturn(0);

        PurgeFilter filter = new PurgeFilter(0L, 1_700_000_000L, 0, null, List.of(), List.of(), List.of(), false);
        PostgresPurgeExecutor.PurgeSummary summary = PostgresPurgeExecutor.executeOnlinePurge(
                conn, DatabaseType.POSTGRESQL_TIMESCALEDB, "co_", filter, () -> {});

        assertEquals(0L, summary.chunksOrPartitionsDropped());
        assertEquals(0L, summary.rowsDeleted());
        assertTrue(executedSql.stream().anyMatch(s -> s.startsWith("SELECT 1 FROM co_block WHERE time >= 1699980000 AND time < 1700000000")));
        assertFalse(executedSql.stream().anyMatch(s -> s.startsWith("DELETE FROM co_block ")),
                "Compressed boundary chunk without matching rows < cutoff must NOT execute DELETE");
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
        List<String> executedDeletes = new ArrayList<>();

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

        PreparedStatement orphanCleanup = mock(PreparedStatement.class);
        when(conn.prepareStatement(org.mockito.ArgumentMatchers.startsWith("DELETE FROM "))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            executedDeletes.add(sql);
            return sql.startsWith("DELETE FROM co_rollback_state") ? orphanCleanup : deletePs;
        });
        when(deletePs.executeUpdate()).thenReturn(12, 0);
        when(orphanCleanup.executeUpdate()).thenReturn(3, 0, 0, 0, 0, 0);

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
        assertTrue(executedDeletes.stream().anyMatch(s -> s.startsWith("DELETE FROM co_skull ")));
    }

    @Test
    void scopedPurgePushesGridPredicatesSplitsOrBatchesKillEntitiesAndCleansRollbackState() throws Exception {
        Integer[] radius = new Integer[] { 10, 120, 140, 60, 70, -200, -180 };
        PurgeFilter filter = new PurgeFilter(1_600_000_000L, 1_700_000_000L, 1, radius, List.of(), List.of(), List.of(), true);

        String pgBlockCond = filter.deleteCondition("block", "hp_", DatabaseType.POSTGRESQL);
        assertTrue(pgBlockCond.contains("grid_x BETWEEN 0 AND 1"), "Expected grid_x BETWEEN 0 AND 1, got: " + pgBlockCond);
        assertTrue(pgBlockCond.contains("grid_z = -2"), "Expected grid_z = -2, got: " + pgBlockCond);
        assertTrue(pgBlockCond.contains("NOT EXISTS (SELECT 1 FROM hp_entity_spawn AS es WHERE es.removed = 0 AND es.block_rowid IS NOT NULL AND es.block_rowid = hp_block.rowid)"));
        assertTrue(pgBlockCond.contains("AND NOT EXISTS (SELECT 1 FROM hp_entity_spawn AS es WHERE es.removed = 0 AND es.kill_rowid IS NOT NULL AND hp_block.action = 3 AND hp_block.type <> 0 AND es.kill_rowid = hp_block.data)"));
        assertFalse(pgBlockCond.contains("es.block_rowid = hp_block.rowid OR"));

        String mysqlBlockCond = filter.deleteCondition("block", "hp_", DatabaseType.MYSQL);
        assertFalse(mysqlBlockCond.contains("grid_x"), "MySQL blockCondition must not emit grid_x");
        assertFalse(mysqlBlockCond.contains("grid_z"), "MySQL blockCondition must not emit grid_z");

        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        List<String> executedSql = new ArrayList<>();
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            executedSql.add(inv.getArgument(0));
            return ps;
        });
        when(ps.executeUpdate()).thenReturn(6, 10, 2); // entity kill batch (6), block batch (10), rollback_state (2)

        long removed = PostgresPurgeExecutor.executeScopedPurge(
                conn, "hp_", filter, List.of("block", "container"), () -> {});

        assertEquals(18L, removed);
        assertEquals(3, executedSql.size());
        assertTrue(executedSql.get(0).startsWith("DELETE FROM hp_entity WHERE rowid IN (SELECT rowid FROM hp_entity WHERE rowid IN (SELECT data FROM hp_block WHERE ")
                && executedSql.get(0).endsWith("LIMIT 10000)"));
        assertTrue(executedSql.get(0).contains("grid_x BETWEEN 0 AND 1"));
        assertTrue(executedSql.get(1).startsWith("DELETE FROM hp_block WHERE time >= 1600000000 AND time < 1700000000 AND (time, rowid) IN (SELECT time, rowid FROM hp_block WHERE ")
                && executedSql.get(1).endsWith("LIMIT 10000)"),
                "Scoped purge DELETE must push outer time bounds for PG17/TimescaleDB pruning: " + executedSql.get(1));
        assertTrue(executedSql.get(2).startsWith("DELETE FROM hp_rollback_state rs WHERE rs.table_id = ? AND rs.event_time >= ? AND rs.event_time < ?")
                && executedSql.get(2).contains("e.time = rs.event_time AND e.rowid = rs.event_rowid"));
    }

    @Test
    void optimizeSweepsOrphanEntitiesGcsDedupMapsAndVacuumAnalyzesMutableHeapTables() throws Exception {
        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        Statement stmt = mock(Statement.class);
        List<String> preparedSql = new ArrayList<>();
        List<String> executedDdl = new ArrayList<>();
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            preparedSql.add(inv.getArgument(0));
            return ps;
        });
        when(ps.executeUpdate()).thenReturn(4, 3, 2);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.execute(anyString())).thenAnswer(inv -> {
            executedDdl.add(inv.getArgument(0));
            return false;
        });
        when(conn.getAutoCommit()).thenReturn(true, false);

        PurgeFilter filter = new PurgeFilter(1_600_000_000L, 1_700_000_000L, 0, null, List.of(), List.of(), List.of(), false);
        long orphanEntities = PostgresPurgeExecutor.sweepOrphanedEntities(conn, "hp_", filter, () -> {});
        long dedupRemoved = PostgresPurgeExecutor.gcOrphanedDedupMaps(conn, "hp_", () -> {});

        assertEquals(4L, orphanEntities);
        assertEquals(5L, dedupRemoved);
        assertTrue(preparedSql.get(0).startsWith("DELETE FROM hp_entity WHERE rowid IN (SELECT rowid FROM hp_entity WHERE time < 1700000000 AND time >= 1600000000")
                && preparedSql.get(0).contains("b.time = hp_entity.time")
                && preparedSql.get(0).endsWith("LIMIT 10000)"));
        assertTrue(preparedSql.get(1).startsWith("DELETE FROM hp_skull_profile_map WHERE id IN (SELECT id FROM hp_skull_profile_map WHERE NOT EXISTS (SELECT 1 FROM hp_skull s WHERE s.profile_id = hp_skull_profile_map.id) LIMIT 10000)"));
        assertTrue(preparedSql.get(2).startsWith("DELETE FROM hp_item_meta_map WHERE id IN (SELECT id FROM hp_item_meta_map WHERE NOT EXISTS (SELECT 1 FROM hp_block b WHERE b.meta_id = hp_item_meta_map.id)"));

        PostgresPurgeExecutor.vacuumAnalyzeMutableTables(conn, "hp_", true, () -> {}, () -> {});
        assertEquals(List.of(
                "VACUUM ANALYZE hp_rollback_state",
                "VACUUM ANALYZE hp_entity_spawn",
                "VACUUM ANALYZE hp_entity",
                "VACUUM ANALYZE hp_skull",
                "VACUUM ANALYZE hp_item_meta_map",
                "VACUUM ANALYZE hp_skull_profile_map"), executedDdl);

        executedDdl.clear();
        PostgresPurgeExecutor.vacuumAnalyzeMutableTables(conn, "hp_", false, () -> {}, () -> {});
        assertEquals(List.of(
                "ANALYZE hp_rollback_state",
                "ANALYZE hp_entity_spawn",
                "ANALYZE hp_entity",
                "ANALYZE hp_skull"), executedDdl);
    }

    @Test
    void failedSecondDictionarySweepInvalidatesCachesAfterTheFirstDelete() throws Exception {
        Connection conn = mock(Connection.class);
        PreparedStatement skulls = mock(PreparedStatement.class);
        PreparedStatement items = mock(PreparedStatement.class);
        Runnable invalidate = mock(Runnable.class);
        when(conn.prepareStatement(anyString())).thenReturn(skulls, items);
        when(skulls.executeUpdate()).thenReturn(1);
        SQLException failure = new SQLException("second delete failed");
        when(items.executeUpdate()).thenThrow(failure);

        assertEquals(failure, assertThrows(SQLException.class, () ->
                PostgresPurgeExecutor.gcOrphanedDedupMaps(conn, "hp_", () -> {}, invalidate)));
        var ordered = org.mockito.Mockito.inOrder(skulls, items, invalidate);
        ordered.verify(skulls).executeUpdate();
        ordered.verify(items).executeUpdate();
        ordered.verify(invalidate).run();
    }

    @Test
    void deleteOrphanedEntityRowsBoundsByCutoffAndUsesLinkedBlockIdOnPostgres() throws Exception {
        DatabaseType previousType = ConfigHandler.databaseType;
        ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
        try {
            Connection conn = mock(Connection.class);
            PreparedStatement ps = mock(PreparedStatement.class);
            List<String> executedSql = new ArrayList<>();
            when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
                executedSql.add(inv.getArgument(0));
                return ps;
            });
            when(ps.executeUpdate()).thenReturn(2, 3, 5);

            PurgeFilter filter = new PurgeFilter(1_600_000_000L, 1_700_000_000L, 0, null, List.of(), List.of(), List.of(), false);
            long deleted = PurgeCommand.deleteOrphanedEntityRows(conn, "hp_", filter);

            assertEquals(5L, deleted);
            assertEquals(3, executedSql.size());
            assertTrue(executedSql.get(0).startsWith("UPDATE hp_entity_spawn SET kill_rowid = NULL WHERE rowid IN (SELECT es.rowid FROM hp_entity_spawn es WHERE es.time < 1700000000")
                    && executedSql.get(0).endsWith("LIMIT 10000)"));
            assertTrue(executedSql.get(1).startsWith("UPDATE hp_entity_spawn SET block_rowid = NULL WHERE rowid IN (SELECT es.rowid FROM hp_entity_spawn es WHERE es.time < 1700000000 AND es.time >= 1600000000")
                    && executedSql.get(1).contains("FROM hp_block e WHERE e.rowid = es.block_rowid)")
                    && executedSql.get(1).endsWith("LIMIT 10000)"));
            assertTrue(executedSql.get(2).startsWith("DELETE FROM hp_entity_spawn WHERE rowid IN (SELECT rowid FROM hp_entity_spawn WHERE ")
                    && executedSql.get(2).endsWith("LIMIT 10000)"));
        }
        finally {
            ConfigHandler.databaseType = previousType;
        }
    }
    @Test
    void systemicBatchFailureIsNotAcknowledgedOrRetriedAsAPoisonRow() throws Exception {
        Connection conn = mock(Connection.class);
        Statement sp = mock(Statement.class);
        when(conn.createStatement()).thenReturn(sp);
        var batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL, "co_", new PostgresHiLoSequence(), 1000, 64);
        SQLException failure = new SQLException("serialization failure", "40001");

        // Outside explicit transaction: zero happy-path savepoints and systemic 40001 fails immediately without bisecting
        assertEquals(failure, assertThrows(SQLException.class, () -> batch.flushWithBisect("block", List.of(1, 2), rows -> { throw failure; })));
        verify(sp, never()).execute(org.mockito.ArgumentMatchers.startsWith("SAVEPOINT "));

        // Inside explicit transaction: rolls back single cycle savepoint and still rethrows systemic 40001 without bisecting
        batch.begin();
        assertEquals(failure, assertThrows(SQLException.class, () -> batch.flushWithBisect("block", List.of(1, 2), rows -> { throw failure; })));
        verify(sp, times(1)).execute(org.mockito.ArgumentMatchers.startsWith("SAVEPOINT hp_hv_cycle_"));
        verify(sp, times(1)).execute(org.mockito.ArgumentMatchers.startsWith("ROLLBACK TO SAVEPOINT hp_hv_cycle_"));

        assertThrows(SQLException.class, () -> PostgresCopyWriteBatch.smallint(32768));
        assertEquals(-32768, PostgresCopyWriteBatch.smallint(-32768));
        batch.close();
    }

    @Test
    void postgresPoolGucsConfigureJitPlanCacheConditionalChunkSkippingAsyncCommitAndMaintenance() throws Exception {
        DatabaseType prevType = ConfigHandler.databaseType;
        boolean prevAsyncCommit = ConfigHandler.postgresAsyncCommit;
        try {
            // Native PG17 read pool: jit=off, plan_cache_mode=force_custom_plan, statement_timeout=35000, NO chunk_skipping!
            ConfigHandler.databaseType = DatabaseType.POSTGRESQL;
            HikariConfig pgRead = ConfigHandler.createPostgresReadOnlyHikariConfig();
            String pgReadOpts = pgRead.getDataSourceProperties().getProperty("options");
            assertTrue(pgReadOpts.contains("-c jit=off"), pgReadOpts);
            assertTrue(pgReadOpts.contains("-c plan_cache_mode=force_custom_plan"), pgReadOpts);
            assertTrue(pgReadOpts.contains("-c statement_timeout=35000"), pgReadOpts);
            assertTrue(pgReadOpts.contains("-c lock_timeout=5000"), pgReadOpts);
            assertTrue(pgReadOpts.contains("-c idle_in_transaction_session_timeout=30000"), pgReadOpts);
            assertFalse(pgReadOpts.contains("timescaledb.enable_chunk_skipping"),
                    "Native PG17 read pool MUST NOT send timescaledb.enable_chunk_skipping: " + pgReadOpts);
            assertEquals("45", pgRead.getDataSourceProperties().getProperty("socketTimeout"));

            // TimescaleDB read pool: includes conditional timescaledb.enable_chunk_skipping=on
            ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
            HikariConfig tsRead = ConfigHandler.createPostgresReadOnlyHikariConfig();
            String tsReadOpts = tsRead.getDataSourceProperties().getProperty("options");
            assertTrue(tsReadOpts.contains("-c jit=off"), tsReadOpts);
            assertTrue(tsReadOpts.contains("-c plan_cache_mode=force_custom_plan"), tsReadOpts);
            assertTrue(tsReadOpts.contains("-c statement_timeout=35000"), tsReadOpts);
            assertTrue(tsReadOpts.contains("-c timescaledb.enable_chunk_skipping=on"), tsReadOpts);

            // Maintenance properties: socketTimeout=0, statement_timeout=0, conditional chunk_skipping
            Properties pgMaint = ConfigHandler.postgresMaintenanceProperties(DatabaseType.POSTGRESQL);
            assertEquals("0", pgMaint.getProperty("socketTimeout"));
            assertTrue(pgMaint.getProperty("options").contains("-c statement_timeout=0"));
            assertTrue(pgMaint.getProperty("options").contains("-c jit=off"));
            assertTrue(pgMaint.getProperty("options").contains("-c plan_cache_mode=force_custom_plan"));
            assertFalse(pgMaint.getProperty("options").contains("timescaledb.enable_chunk_skipping"));

            Properties tsMaint = ConfigHandler.postgresMaintenanceProperties(DatabaseType.POSTGRESQL_TIMESCALEDB);
            assertEquals("0", tsMaint.getProperty("socketTimeout"));
            assertTrue(tsMaint.getProperty("options").contains("-c timescaledb.enable_chunk_skipping=on"));

            // Write pool optional synchronous_commit=off
            ConfigHandler.postgresAsyncCommit = true;
            String asyncWriteOpts = ConfigHandler.createPostgresHikariConfig().getDataSourceProperties().getProperty("options");
            assertTrue(asyncWriteOpts.contains("-c synchronous_commit=off"), asyncWriteOpts);
            assertTrue(asyncWriteOpts.contains("-c idle_in_transaction_session_timeout=60000"), asyncWriteOpts);

            ConfigHandler.postgresAsyncCommit = false;
            String syncWriteOpts = ConfigHandler.createPostgresHikariConfig().getDataSourceProperties().getProperty("options");
            assertFalse(syncWriteOpts.contains("synchronous_commit=off"), syncWriteOpts);

            // Config YAML parsing for postgres-async-commit
            Config cfgEnabled = new Config();
            cfgEnabled.loadDefaults();
            assertTrue(cfgEnabled.POSTGRES_ASYNC_COMMIT);

            Config cfgDisabled = new Config();
            cfgDisabled.load(new ByteArrayInputStream("postgres-async-commit: false\n".getBytes(StandardCharsets.UTF_8)));
            assertFalse(cfgDisabled.POSTGRES_ASYNC_COMMIT);

            // Unrecognized GUC detection helper
            assertTrue(ConfigHandler.isUnrecognizedPostgresGucError(
                    new SQLException("FATAL: unrecognized configuration parameter \"timescaledb.enable_chunk_skipping\"", "42704")));
            assertFalse(ConfigHandler.isUnrecognizedPostgresGucError(
                    new SQLException("connection refused", "08001")));
        }
        finally {
            ConfigHandler.databaseType = prevType;
            ConfigHandler.postgresAsyncCommit = prevAsyncCommit;
        }
    }

    @Test
    void queryGuardAlignsWithReadPoolSizeAndManagesStreamingAutoCommitScope() throws Exception {
        try {
            QueryGuard.alignWithReadPoolSize(6);
            assertEquals(6, QueryGuard.maxConcurrentQueries());
            QueryGuard.alignWithReadPoolSize(64);
            assertEquals(32, QueryGuard.maxConcurrentQueries());

            // Streaming read scope disables autoCommit when enabled, commits & restores autoCommit on close
            Connection conn = mock(Connection.class);
            PreparedStatement ps = mock(PreparedStatement.class);
            when(conn.getAutoCommit()).thenReturn(true);
            when(conn.isClosed()).thenReturn(false);
            when(conn.prepareStatement("SELECT 1", ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)).thenReturn(ps);

            String result = QueryGuard.withStreamingRead(conn, c -> {
                try (PreparedStatement stmt = QueryGuard.prepareStreamingRead(c, "SELECT 1", 30, 256)) {
                    assertNotNull(stmt);
                }
                return "ok";
            });
            assertEquals("ok", result);
            verify(conn).setAutoCommit(false);
            verify(ps).setQueryTimeout(30);
            verify(ps).setFetchSize(256);
            verify(conn).commit();
            verify(conn).setAutoCommit(true);

            // When autoCommit was already false, scope leaves transaction management to caller
            Connection txConn = mock(Connection.class);
            when(txConn.getAutoCommit()).thenReturn(false);
            try (QueryGuard.StreamingScope ignored = QueryGuard.beginStreamingRead(txConn)) {
                // no-op
            }
            verify(txConn, never()).setAutoCommit(false);
            verify(txConn, never()).commit();
            verify(txConn, never()).setAutoCommit(true);
        }
        finally {
            QueryGuard.resetForTesting();
        }
    }

    @Test
    void addBlockReturningIdDoesNotPrematurelyFlushAndAmortizesCycleSavepoints() throws Exception {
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

        // All 3 flushes happened via UNNEST, but ONLY 1 cycle SAVEPOINT + 1 RELEASE was emitted!
        verify(unnestPs, times(3)).executeUpdate();
        long savepointCount = txSqls.stream().filter(s -> s.startsWith("SAVEPOINT ")).count();
        long releaseCount = txSqls.stream().filter(s -> s.startsWith("RELEASE SAVEPOINT ")).count();
        assertEquals(1L, savepointCount, "Expected 1 amortized cycle SAVEPOINT across 3 flushes, got: " + txSqls);
        assertEquals(1L, releaseCount, "Expected 1 RELEASE SAVEPOINT across 3 flushes, got: " + txSqls);
    }

    @Test
    void copyWriteBatchInTransactionReplaysPriorGoodChunksAndIsolatesPoisonRow() throws Exception {
        Connection conn = mock(Connection.class);
        Statement txStmt = mock(Statement.class);
        when(conn.createStatement()).thenReturn(txStmt);

        List<String> controlSql = new ArrayList<>();
        when(txStmt.execute(anyString())).thenAnswer(inv -> {
            controlSql.add(inv.getArgument(0));
            return false;
        });

        List<Integer> persisted = new ArrayList<>();
        try (PostgresCopyWriteBatch batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL, "co_", new PostgresHiLoSequence(), 1000, 64)) {
            batch.begin();
            // Chunk 1 succeeds under cycle savepoint
            batch.flushWithBisect("block", List.of(10, 20), rows -> persisted.addAll(rows));
            // Simulate rollback of chunk 1 when cycle savepoint rolls back on chunk 2 poison row
            org.mockito.Mockito.doAnswer(inv -> {
                String sql = inv.getArgument(0);
                controlSql.add(sql);
                if (sql.startsWith("ROLLBACK TO SAVEPOINT hp_hv_cycle_")) {
                    persisted.clear();
                }
                return false;
            }).when(txStmt).execute(anyString());

            // Chunk 2 contains poison row -999 -> triggers rollback to cycle savepoint, replays chunk 1, bisects chunk 2!
            batch.flushWithBisect("block", List.of(30, -999, 40), rows -> {
                if (rows.contains(-999)) {
                    throw new SQLException("Simulated bad value", "22003");
                }
                persisted.addAll(rows);
            });
            assertTrue(batch.commit());
        }

        assertEquals(List.of(10, 20, 30, 40), persisted);
        assertTrue(controlSql.stream().anyMatch(s -> s.startsWith("ROLLBACK TO SAVEPOINT hp_hv_cycle_")));
    }

    @Test
    void relationalConsumerWriteBatchBatchesEntityInteractionWrites() throws Exception {
        Connection conn = mock(Connection.class);
        Statement txStmt = mock(Statement.class);
        PreparedStatement eiPs = mock(PreparedStatement.class);
        when(conn.createStatement()).thenReturn(txStmt);
        when(conn.prepareStatement(org.mockito.ArgumentMatchers.contains("entity_interaction"))).thenReturn(eiPs);
        when(eiPs.executeBatch()).thenReturn(new int[] { 1, 1, 1 });

        try (RelationalConsumerWriteBatch batch = new RelationalConsumerWriteBatch(conn, DatabaseType.POSTGRESQL, TablePrefix.of("hp_"))) {
            batch.begin();
            batch.addEntityInteraction(1_700_000_000, 1, 10, 1, 5, 64, 5, 2, 1, null, 0);
            batch.addEntityInteraction(1_700_000_001, 1, 11, 1, 6, 64, 6, 2, 1, new byte[] { 1, 2 }, 0);
            batch.addEntityInteraction(1_700_000_002, 1, 12, 1, 7, 64, 7, 2, 1, null, 0);
            verify(eiPs, times(3)).addBatch();
            verify(eiPs, never()).executeUpdate();
            verify(eiPs, never()).executeBatch();
            assertTrue(batch.commit());
        }

        verify(eiPs, times(1)).executeBatch();
        verify(eiPs, never()).executeUpdate();
    }

    @Test
    void gcOrphanedDedupMapsSkipsItemMetaMapOnTimescaleWithCompressedChunks() throws Exception {
        Connection conn = mock(Connection.class);
        PreparedStatement skullPs = mock(PreparedStatement.class);
        PreparedStatement chunkProbePs = mock(PreparedStatement.class);
        ResultSet compressedRs = mock(ResultSet.class);
        Runnable clearCache = mock(Runnable.class);
        List<String> executedSql = new ArrayList<>();

        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            executedSql.add(sql);
            if (sql.contains("skull_profile_map")) {
                return skullPs;
            }
            if (sql.contains("timescaledb_information.chunks")) {
                return chunkProbePs;
            }
            throw new AssertionError("item_meta_map DELETE must NOT execute when compressed chunks exist: " + sql);
        });
        when(skullPs.executeUpdate()).thenReturn(7);
        when(chunkProbePs.executeQuery()).thenReturn(compressedRs);
        when(compressedRs.next()).thenReturn(true);

        long removed = PostgresPurgeExecutor.gcOrphanedDedupMaps(
                conn, DatabaseType.POSTGRESQL_TIMESCALEDB, "hp_", () -> {}, clearCache);

        assertEquals(7L, removed);
        assertTrue(executedSql.stream().anyMatch(s -> s.contains("hp_skull_profile_map")));
        assertFalse(executedSql.stream().anyMatch(s -> s.contains("hp_item_meta_map")));
        verify(clearCache, times(1)).run();
    }

    @Test
    void autoPurgeParsingAndPeriodicSchedulingWorkSafely() throws Exception {
        // Config parsing: durations, disabled values, legacy true+auto-purge-time, 24h safety floor
        assertEquals(0L, Config.parseAutoPurgeRetentionSeconds("false", null));
        assertEquals(0L, Config.parseAutoPurgeRetentionSeconds("off", null));
        assertEquals(0L, Config.parseAutoPurgeRetentionSeconds("12h", null)); // below 24h floor -> disabled
        assertEquals(30L * 86_400L, Config.parseAutoPurgeRetentionSeconds("30d", null));
        assertEquals(90L * 86_400L, Config.parseAutoPurgeRetentionSeconds("90", null));
        assertEquals(12L * 7L * 86_400L, Config.parseAutoPurgeRetentionSeconds("12w", null));
        assertEquals(6L * 30L * 86_400L, Config.parseAutoPurgeRetentionSeconds("6mo", null));
        assertEquals(45L * 86_400L, Config.parseAutoPurgeRetentionSeconds("true", "45d"));

        Config parsed = new Config();
        parsed.load(new ByteArrayInputStream("auto-purge: 30d\n".getBytes(StandardCharsets.UTF_8)));
        assertEquals(30L * 86_400L, parsed.autoPurgeRetentionSeconds());

        // Periodic dispatch in CacheHandler
        List<Runnable> dispatched = new ArrayList<>();
        CacheHandler.dispatchPeriodicAutoPurge(21_600, DatabaseType.POSTGRESQL, 0L, dispatched::add);
        CacheHandler.dispatchPeriodicAutoPurge(21_600, DatabaseType.MYSQL, 30L * 86_400L, dispatched::add);
        CacheHandler.dispatchPeriodicAutoPurge(100, DatabaseType.POSTGRESQL, 30L * 86_400L, dispatched::add);
        assertEquals(0, dispatched.size());

        CacheHandler.dispatchPeriodicAutoPurge(21_600, DatabaseType.POSTGRESQL, 30L * 86_400L, dispatched::add);
        CacheHandler.dispatchPeriodicAutoPurge(43_200, DatabaseType.POSTGRESQL_TIMESCALEDB, 30L * 86_400L, dispatched::add);
        assertEquals(2, dispatched.size());

        // Database.runAutoPurge invokes PostgresPurgeExecutor.executeOnlinePurge with cutoff = now - retention
        Connection conn = mock(Connection.class);
        PreparedStatement chunkPs = mock(PreparedStatement.class);
        ResultSet emptyChunkRs = mock(ResultSet.class);
        PreparedStatement deletePs = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            return sql.contains("timescaledb_information.chunks") ? chunkPs : deletePs;
        });
        when(chunkPs.executeQuery()).thenReturn(emptyChunkRs);
        when(emptyChunkRs.next()).thenReturn(false);
        when(deletePs.executeUpdate()).thenReturn(0);

        long now = 1_750_000_000L;
        long retention = 30L * 86_400L;
        PostgresPurgeExecutor.PurgeSummary summary = Database.runAutoPurge(
                conn, DatabaseType.POSTGRESQL_TIMESCALEDB, "hp_", retention, now, () -> {});
        assertNotNull(summary);
        verify(chunkPs, times(PostgresSchema.ALL_EVENT_TABLES.size())).setLong(2, now - retention);
    }

}
