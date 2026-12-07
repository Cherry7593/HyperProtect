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

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.junit.jupiter.api.Test;

import net.coreprotect.command.PurgeCommand;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.PurgeFilter;
import net.coreprotect.database.logger.EntitySpawnLogger;
import net.coreprotect.model.entity.EntitySpawnData;
import net.coreprotect.model.entity.EntitySpawnIdentity;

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
        verify(mockArray, times(13)).free();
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

    @Test
    void sweepOrphanedEntitiesIncludesConstantTimeBoundsInsideNotExists() throws Exception {
        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        List<String> sqls = new ArrayList<>();
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            sqls.add(inv.getArgument(0));
            return ps;
        });
        when(ps.executeUpdate()).thenReturn(3);

        PurgeFilter filter = new PurgeFilter(1_600_000_000L, 1_700_000_000L, 0, null, List.of(), List.of(), List.of(), false);
        long removed = PostgresPurgeExecutor.sweepOrphanedEntities(conn, "hp_", filter, null);

        assertEquals(3L, removed);
        assertEquals(1, sqls.size());
        String sql = sqls.get(0);
        assertTrue(sql.contains("FROM hp_block b WHERE b.time >= 1600000000 AND b.time < 1700000000 AND b.time = hp_entity.time"), sql);
    }

    @Test
    void hasActiveEntityReferencesUsesAction13MaterializedActiveCtesAndPresencePreCheck() throws Exception {
        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        List<String> sqls = new ArrayList<>();
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            sqls.add(inv.getArgument(0));
            return ps;
        });
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        // 1. Pre-check says zero active rows: skips ALL queries for block, entity_container, entity_interaction!
        assertFalse(PostgresPurgeExecutor.hasActiveEntityReferencesInRange(
                conn, "hp_", "block", 100L, 200L, PostgresPurgeExecutor.ActiveEntitySpawnPresence.NONE));
        assertFalse(PostgresPurgeExecutor.hasActiveEntityReferencesInRange(
                conn, "hp_", "entity_container", 100L, 200L, PostgresPurgeExecutor.ActiveEntitySpawnPresence.NONE));
        assertFalse(PostgresPurgeExecutor.hasActiveEntityReferencesInRange(
                conn, "hp_", "entity_interaction", 100L, 200L, PostgresPurgeExecutor.ActiveEntitySpawnPresence.NONE));
        assertTrue(sqls.isEmpty(), "Expected 0 SQL queries when presence pre-check is NONE, got: " + sqls);

        // 2. Only block_rowid active (kill_rowid absent): runs ONLY Arm 1 with WITH active AS MATERIALIZED and b.action = 13!
        var blockOnly = new PostgresPurgeExecutor.ActiveEntitySpawnPresence(true, true, false);
        assertFalse(PostgresPurgeExecutor.hasActiveEntityReferencesInRange(conn, "hp_", "block", 100L, 200L, blockOnly));
        assertEquals(1, sqls.size());
        assertTrue(sqls.get(0).contains("WITH active AS MATERIALIZED (SELECT block_rowid FROM hp_entity_spawn WHERE removed = 0 AND block_rowid IS NOT NULL)"), sqls.get(0));
        assertTrue(sqls.get(0).contains("AND b.action = 13 LIMIT 1"), sqls.get(0));

        // 3. Only kill_rowid active: runs ONLY Arm 2 driven from WITH active AS MATERIALIZED!
        sqls.clear();
        var killOnly = new PostgresPurgeExecutor.ActiveEntitySpawnPresence(true, false, true);
        assertFalse(PostgresPurgeExecutor.hasActiveEntityReferencesInRange(conn, "hp_", "block", 100L, 200L, killOnly));
        assertEquals(1, sqls.size());
        assertTrue(sqls.get(0).contains("WITH active AS MATERIALIZED (SELECT kill_rowid FROM hp_entity_spawn WHERE removed = 0 AND kill_rowid IS NOT NULL)"), sqls.get(0));
        assertTrue(sqls.get(0).contains("AND b.action = 3 AND b.type <> 0 LIMIT 1"), sqls.get(0));

        // 4. entity_container / entity_interaction driven from WITH active AS MATERIALIZED!
        sqls.clear();
        assertFalse(PostgresPurgeExecutor.hasActiveEntityReferencesInRange(conn, "hp_", "entity_container", 100L, 200L, blockOnly));
        assertFalse(PostgresPurgeExecutor.hasActiveEntityReferencesInRange(conn, "hp_", "entity_interaction", 100L, 200L, blockOnly));
        assertEquals(2, sqls.size());
        assertTrue(sqls.get(0).contains("WITH active AS MATERIALIZED (SELECT rowid FROM hp_entity_spawn WHERE removed = 0)"), sqls.get(0));
        assertTrue(sqls.get(0).contains("JOIN hp_entity_container t ON t.entity_spawn_rowid = a.rowid"), sqls.get(0));
        assertTrue(sqls.get(1).contains("JOIN hp_entity_interaction t ON t.entity_spawn_rowid = a.rowid"), sqls.get(1));

        // 5. probeActiveEntitySpawnPresence issues a single 1-RTT EXISTS probe
        sqls.clear();
        when(rs.next()).thenReturn(true);
        when(rs.getBoolean(1)).thenReturn(true);
        when(rs.getBoolean(2)).thenReturn(true);
        when(rs.getBoolean(3)).thenReturn(false);
        var probed = PostgresPurgeExecutor.probeActiveEntitySpawnPresence(conn, "hp_");
        assertEquals(new PostgresPurgeExecutor.ActiveEntitySpawnPresence(true, true, false), probed);
        assertEquals(1, sqls.size());
        assertTrue(sqls.get(0).contains("EXISTS (SELECT 1 FROM hp_entity_spawn WHERE removed = 0 AND block_rowid IS NOT NULL)"), sqls.get(0));
        assertTrue(sqls.get(0).contains("EXISTS (SELECT 1 FROM hp_entity_spawn WHERE removed = 0 AND kill_rowid IS NOT NULL)"), sqls.get(0));
    }

    @Test
    void deleteOrphanedEntityRowsMaterializesCandidatesWithTimeExclusionOnPostgresWhileKeepingMysqlUnchanged() throws Exception {
        PurgeFilter filter = new PurgeFilter(1_600_000_000L, 1_700_000_000L, 2, null, List.of(), List.of(), List.of(), false);

        // MySQL/SQLite condition remains 100% unchanged
        String mysqlCond = filter.unreferencedSpawnCondition("co_");
        assertTrue(mysqlCond.contains("NOT EXISTS (SELECT 1 FROM co_entity_container WHERE entity_spawn_rowid=co_entity_spawn.rowid)"), mysqlCond);
        assertFalse(mysqlCond.contains("ec.time >="), mysqlCond);

        // PostgreSQL condition includes time exclusion bounds
        String pgCond = filter.unreferencedSpawnCondition("hp_", DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertTrue(pgCond.contains("ec.time >= 1599999940 AND ec.time >= hp_entity_spawn.time - 60"), pgCond);
        assertTrue(pgCond.contains("ei.time >= 1599999940 AND ei.time >= hp_entity_spawn.time - 60"), pgCond);

        // PurgeCommand.deleteOrphanedEntityRows on PostgreSQL executes materialized keyset-paginated CTEs
        DatabaseType prevType = ConfigHandler.databaseType;
        try {
            ConfigHandler.databaseType = DatabaseType.POSTGRESQL_TIMESCALEDB;
            Connection conn = mock(Connection.class);
            PreparedStatement ps = mock(PreparedStatement.class);
            ResultSet rs = mock(ResultSet.class);
            List<String> sqls = new ArrayList<>();
            when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
                sqls.add(inv.getArgument(0));
                return ps;
            });
            when(ps.executeQuery()).thenReturn(rs);
            when(rs.next()).thenReturn(true, true, true);
            when(rs.getLong(1)).thenReturn(5L, 5L, 5L);
            when(rs.getInt(2)).thenReturn(50, 50, 50);
            when(rs.getLong(3)).thenReturn(1L, 2L, 4L);

            long deletedSpawns = PurgeCommand.deleteOrphanedEntityRows(conn, "hp_", filter);
            assertEquals(4L, deletedSpawns);
            assertEquals(3, sqls.size());

            // 1. kill_rowid NULL update
            assertTrue(sqls.get(0).contains("WITH cand AS MATERIALIZED ("), sqls.get(0));
            assertTrue(sqls.get(0).contains("SET kill_rowid = NULL"), sqls.get(0));
            // 2. block_rowid NULL update with action = 13 + time >= c.time - 60 + constant bound
            assertTrue(sqls.get(1).contains("WITH cand AS MATERIALIZED ("), sqls.get(1));
            assertTrue(sqls.get(1).contains("SET block_rowid = NULL"), sqls.get(1));
            assertTrue(sqls.get(1).contains("e.action = 13"), sqls.get(1));
            assertTrue(sqls.get(1).contains("e.time >= 1599999940 AND e.time >= c.time - 60"), sqls.get(1));
            assertTrue(sqls.get(1).contains("es.wid = 2"), sqls.get(1));
            // 3. unreferenced entity_spawn DELETE with materialized cand + ec.time/ei.time >= c.time - 60
            assertTrue(sqls.get(2).contains("WITH cand AS MATERIALIZED ("), sqls.get(2));
            assertTrue(sqls.get(2).contains("DELETE FROM hp_entity_spawn target USING cand c"), sqls.get(2));
            assertTrue(sqls.get(2).contains("ec.time >= 1599999940 AND ec.time >= c.time - 60"), sqls.get(2));
            assertTrue(sqls.get(2).contains("ei.time >= 1599999940 AND ei.time >= c.time - 60"), sqls.get(2));
        }
        finally {
            ConfigHandler.databaseType = prevType;
        }
    }

    @Test
    void entitySpawnLoggerOnPostgresPreallocatesBlockRowIdPreservesCopyBatchingAndPerFlushSavepoint() throws Exception {
        Connection conn = mock(Connection.class);
        Statement txStmt = mock(Statement.class);
        PreparedStatement seqPs = mock(PreparedStatement.class);
        ResultSet seqRs = mock(ResultSet.class);
        PreparedStatement spawnPs = mock(PreparedStatement.class);
        ResultSet spawnRs = mock(ResultSet.class);
        PreparedStatement unnestPs = mock(PreparedStatement.class);
        Array mockArray = mock(Array.class);

        List<String> executedPreparedSql = new ArrayList<>();
        List<String> txSqls = new ArrayList<>();
        when(conn.createStatement()).thenReturn(txStmt);
        when(txStmt.execute(anyString())).thenAnswer(inv -> {
            txSqls.add(inv.getArgument(0));
            return false;
        });
        when(conn.isWrapperFor(any())).thenReturn(false);
        when(conn.createArrayOf(anyString(), any())).thenReturn(mockArray);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            executedPreparedSql.add(sql);
            if ("SELECT nextval(?)".equals(sql)) return seqPs;
            if (sql.contains("INSERT INTO co_entity_spawn")) return spawnPs;
            if (sql.contains("UNNEST")) return unnestPs;
            return mock(PreparedStatement.class);
        });
        when(seqPs.executeQuery()).thenReturn(seqRs);
        when(seqRs.next()).thenReturn(true);
        when(seqRs.getLong(1)).thenReturn(1000L);
        when(spawnPs.executeQuery()).thenReturn(spawnRs);
        when(spawnRs.next()).thenReturn(true, true);
        when(spawnRs.getLong(1)).thenReturn(501L, 502L);
        when(unnestPs.executeUpdate()).thenReturn(2);

        World world = mock(World.class);
        Location loc = new Location(world, 10.5, 64.0, 20.5);
        EntitySpawnData spawn1 = EntitySpawnData.log(UUID.randomUUID(), EntityType.ZOMBIE, loc);
        EntitySpawnData spawn2 = EntitySpawnData.log(UUID.randomUUID(), EntityType.SKELETON, loc);

        try (PostgresCopyWriteBatch batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL_TIMESCALEDB, "co_", new PostgresHiLoSequence(), 4, 64)) {
            batch.begin();
            EntitySpawnIdentity id1 = EntitySpawnLogger.logResolvedIdentity(batch, 1_700_000_000, 1, spawn1, loc, 1, 54, null);
            EntitySpawnIdentity id2 = EntitySpawnLogger.logResolvedIdentity(batch, 1_700_000_001, 1, spawn2, loc, 1, 51, null);
            assertTrue(id1.hasSpawnLog());
            assertTrue(id2.hasSpawnLog());
            assertEquals(501, id1.getRowId());
            assertEquals(502, id2.getRowId());

            // Neither spawn forced a premature flush or a linkEntitySpawnBlock UPDATE!
            verify(unnestPs, never()).executeUpdate();
            assertTrue(executedPreparedSql.stream().noneMatch(s -> s.contains("UPDATE co_entity_spawn SET block_rowid")),
                    "Must pass pre-allocated blockRowId directly in INSERT without UPDATE: " + executedPreparedSql);
            // Both entity_spawn INSERTs received non-null pre-allocated Hi-Lo blockRowIds 1 and 2
            verify(spawnPs).setLong(2, 1L);
            verify(spawnPs).setLong(2, 2L);

            assertTrue(batch.commit());
        }

        // Single batched UNNEST flush on commit with its own per-flush savepoint (never spanning addEntitySpawn)
        verify(unnestPs, times(1)).executeUpdate();
        long spCount = txSqls.stream().filter(s -> s.startsWith("SAVEPOINT hp_batch_")).count();
        long relCount = txSqls.stream().filter(s -> s.startsWith("RELEASE SAVEPOINT hp_batch_")).count();
        assertEquals(1L, spCount, "Expected exactly 1 per-flush savepoint on commit: " + txSqls);
        assertEquals(1L, relCount, "Expected exactly 1 savepoint release on commit: " + txSqls);
        assertTrue(txSqls.stream().noneMatch(s -> s.contains("entity_spawn_log")),
                "Must not wrap PG entity spawn in executeAtomically savepoint: " + txSqls);
    }

    @Test
    void entitySpawnLoggerOnPostgresLeavesZeroOrphanedBlockRowWhenAddEntitySpawnFails() throws Exception {
        Connection conn = mock(Connection.class);
        Statement txStmt = mock(Statement.class);
        PreparedStatement seqPs = mock(PreparedStatement.class);
        ResultSet seqRs = mock(ResultSet.class);
        PreparedStatement spawnPs = mock(PreparedStatement.class);
        PreparedStatement unnestPs = mock(PreparedStatement.class);
        when(conn.createStatement()).thenReturn(txStmt);
        when(conn.isWrapperFor(any())).thenReturn(false);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if ("SELECT nextval(?)".equals(sql)) return seqPs;
            if (sql.contains("INSERT INTO co_entity_spawn")) return spawnPs;
            if (sql.contains("UNNEST")) return unnestPs;
            return mock(PreparedStatement.class);
        });
        when(seqPs.executeQuery()).thenReturn(seqRs);
        when(seqRs.next()).thenReturn(true);
        when(seqRs.getLong(1)).thenReturn(1000L);
        when(spawnPs.executeQuery()).thenThrow(new SQLException("duplicate uuid", "23505"));

        World world = mock(World.class);
        Location loc = new Location(world, 10.5, 64.0, 20.5);
        EntitySpawnData spawn = EntitySpawnData.log(UUID.randomUUID(), EntityType.ZOMBIE, loc);

        try (PostgresCopyWriteBatch batch = new PostgresCopyWriteBatch(conn, DatabaseType.POSTGRESQL, "co_", new PostgresHiLoSequence(), 4, 64)) {
            assertThrows(SQLException.class, () ->
                    EntitySpawnLogger.logResolvedIdentity(batch, 1_700_000_000, 1, spawn, loc, 1, 54, null));
            batch.flushAllHighVolumeBuffers();
        }
        verify(unnestPs, never()).executeUpdate();
    }

    @Test
    void writeDictionaryUsesReturningOneRttHappyPathAndSelectFallbackOnlyForConflicts() throws Exception {
        Connection conn = mock(Connection.class);
        java.sql.DatabaseMetaData meta = mock(java.sql.DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getURL()).thenReturn("jdbc:postgresql://localhost/test");
        when(conn.getSchema()).thenReturn("public");

        byte[] itemA = new byte[] { 10, 20, 30 };
        byte[] itemB = new byte[] { 40, 50, 60 };
        byte[] hashA = DeduplicationStore.sha256(itemA);
        byte[] hashB = DeduplicationStore.sha256(itemB);

        // 1. Happy path: INSERT ... RETURNING returns BOTH itemA and itemB -> 0 SELECT statements!
        PreparedStatement insertPs1 = mock(PreparedStatement.class);
        ResultSet insertRs1 = mock(ResultSet.class);
        PreparedStatement selectPs1 = mock(PreparedStatement.class);
        Array arr1 = mock(Array.class);
        Array arr2 = mock(Array.class);
        when(conn.createArrayOf(anyString(), any(Object[].class))).thenReturn(arr1, arr2);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("RETURNING meta_hash,id")) return insertPs1;
            if (sql.startsWith("SELECT meta_hash,id")) return selectPs1;
            return mock(PreparedStatement.class);
        });
        when(insertPs1.executeQuery()).thenReturn(insertRs1);
        when(insertRs1.next()).thenReturn(true, true, false);
        when(insertRs1.getBytes(1)).thenReturn(hashA, hashB);
        when(insertRs1.getLong(2)).thenReturn(101L, 102L);

        DeduplicationStore store = new DeduplicationStore(4L * 1024L * 1024L);
        DeduplicationStore.WriteDictionary dict1 = store.new WriteDictionary(conn, "hp_");
        Long[] happyIds = dict1.itemIds(new byte[][] { itemA, itemB, itemA });
        assertArrayEquals(new Long[] { 101L, 102L, 101L }, happyIds);
        verify(insertPs1, times(1)).executeQuery();
        verify(selectPs1, never()).executeQuery();
        verify(arr1).free();
        verify(arr2).free();

        // 2. Concurrent conflict path: INSERT ... RETURNING returns ONLY itemA; itemB hits ON CONFLICT ->
        //    follow-up SELECT runs ONLY for itemB!
        PreparedStatement insertPs2 = mock(PreparedStatement.class);
        ResultSet insertRs2 = mock(ResultSet.class);
        PreparedStatement selectPs2 = mock(PreparedStatement.class);
        ResultSet selectRs2 = mock(ResultSet.class);
        List<Object[]> createdArrays = new ArrayList<>();
        Array arr3 = mock(Array.class);
        Array arr4 = mock(Array.class);
        Array arr5 = mock(Array.class);
        when(conn.createArrayOf(anyString(), any(Object[].class))).thenAnswer(inv -> {
            createdArrays.add(inv.getArgument(1));
            return switch (createdArrays.size()) {
                case 1 -> arr3;
                case 2 -> arr4;
                default -> arr5;
            };
        });
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("RETURNING meta_hash,id")) return insertPs2;
            if (sql.startsWith("SELECT meta_hash,id")) return selectPs2;
            return mock(PreparedStatement.class);
        });
        when(insertPs2.executeQuery()).thenReturn(insertRs2);
        when(insertRs2.next()).thenReturn(true, false);
        when(insertRs2.getBytes(1)).thenReturn(hashA);
        when(insertRs2.getLong(2)).thenReturn(201L);

        when(selectPs2.executeQuery()).thenReturn(selectRs2);
        when(selectRs2.next()).thenReturn(true, false);
        when(selectRs2.getBytes(1)).thenReturn(hashB);
        when(selectRs2.getLong(2)).thenReturn(202L);

        DeduplicationStore.WriteDictionary dict2 = store.new WriteDictionary(conn, "hp_");
        Long[] conflictIds = dict2.itemIds(new byte[][] { itemA, itemB });
        assertArrayEquals(new Long[] { 201L, 202L }, conflictIds);
        verify(insertPs2, times(1)).executeQuery();
        verify(selectPs2, times(1)).executeQuery();
        // Verify the follow-up SELECT array contained ONLY the 1 unresolved hash (hashB), not hashA!
        assertEquals(3, createdArrays.size());
        assertEquals(1, createdArrays.get(2).length);
        assertArrayEquals(hashB, (byte[]) createdArrays.get(2)[0]);
        verify(arr3).free();
        verify(arr4).free();
        verify(arr5).free();

        // 3. Skull profileIds happy path: 1-RTT RETURNING profile_hash,id without follow-up SELECT
        var profile = new DeduplicationStore.SkullProfile("Alex", new byte[] { 1, 2, 3 });
        PreparedStatement profInsert = mock(PreparedStatement.class);
        ResultSet profInsertRs = mock(ResultSet.class);
        PreparedStatement profSelect = mock(PreparedStatement.class);
        List<byte[]> capturedProfileHashes = new ArrayList<>();
        Array pArr1 = mock(Array.class);
        Array pArr2 = mock(Array.class);
        Array pArr3 = mock(Array.class);
        int[] pIdx = { 0 };
        when(conn.createArrayOf(anyString(), any(Object[].class))).thenAnswer(inv -> {
            int idx = pIdx[0]++;
            if (idx == 0) {
                capturedProfileHashes.add((byte[]) ((Object[]) inv.getArgument(1))[0]);
                return pArr1;
            }
            return idx == 1 ? pArr2 : pArr3;
        });
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("RETURNING profile_hash,id")) return profInsert;
            if (sql.startsWith("SELECT profile_hash,id")) return profSelect;
            return mock(PreparedStatement.class);
        });
        when(profInsert.executeQuery()).thenReturn(profInsertRs);
        when(profInsertRs.next()).thenReturn(true, false);
        when(profInsertRs.getBytes(1)).thenAnswer(inv -> capturedProfileHashes.get(0));
        when(profInsertRs.getInt(2)).thenReturn(777);

        Integer[] profileIds = dict2.profileIds(new DeduplicationStore.SkullProfile[] { profile });
        assertArrayEquals(new Integer[] { 777 }, profileIds);
        verify(profInsert, times(1)).executeQuery();
        verify(profSelect, never()).executeQuery();
        verify(pArr1).free();
        verify(pArr2).free();
        verify(pArr3).free();
    }
}
