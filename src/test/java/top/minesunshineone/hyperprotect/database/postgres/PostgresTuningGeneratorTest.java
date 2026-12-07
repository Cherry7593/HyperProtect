package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.database.postgres.PostgresTuningGenerator.PluginMemoryBudget;
import top.minesunshineone.hyperprotect.database.postgres.PostgresTuningGenerator.TuningRecommendation;

class PostgresTuningGeneratorTest {

    @Test
    void proportionalFormulasMatchMasterPlanAt8Gb12Gb16Gb() {
        long mib = PostgresTuningGenerator.MIB;
        long gib = PostgresTuningGenerator.GIB;

        TuningRecommendation t8 = PostgresTuningGenerator.compute(8L * gib, 8, 4, 11, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertEquals(2621L * mib, t8.sharedBuffersBytes()); // ~32% of 8GB
        assertEquals(6390L * mib, t8.effectiveCacheSizeBytes()); // ~78% of 8GB
        assertEquals(16L * mib, t8.workMemBytes());
        assertEquals(512L * mib, t8.maintenanceWorkMemBytes());
        assertEquals(30, t8.maxConnections()); // 4 + 11 + 15
        assertEquals(64, t8.maxCachedChunksPerHypertable());
        assertEquals(16, t8.maxOpenChunksPerInsert());
        assertEquals(2, t8.maxParallelWorkersPerGather());
        assertEquals("12h", t8.recommendedHotWindowLabel());

        TuningRecommendation t12 = PostgresTuningGenerator.compute(12L * gib, 16, 4, 16, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertEquals(24L * mib, t12.workMemBytes());
        assertEquals(768L * mib, t12.maintenanceWorkMemBytes());
        assertEquals(35, t12.maxConnections());
        assertEquals(96, t12.maxCachedChunksPerHypertable());
        assertEquals(16, t12.maxOpenChunksPerInsert());
        assertEquals(4, t12.maxParallelWorkersPerGather());
        assertEquals("12h-24h", t12.recommendedHotWindowLabel());

        TuningRecommendation t16 = PostgresTuningGenerator.compute(16L * gib, 32, 4, 21, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertEquals(32L * mib, t16.workMemBytes());
        assertEquals(1024L * mib, t16.maintenanceWorkMemBytes());
        assertEquals(40, t16.maxConnections());
        assertEquals(128, t16.maxCachedChunksPerHypertable());
        assertEquals(16, t16.maxOpenChunksPerInsert());
        assertEquals(4, t16.maxParallelWorkersPerGather());
        assertEquals("24h", t16.recommendedHotWindowLabel());
    }

    @Test
    void clampingEnforcesSafeMinimumAndMaximumBounds() {
        long mib = PostgresTuningGenerator.MIB;
        long gib = PostgresTuningGenerator.GIB;

        // Tiny 1GB DB budget hits lower clamps
        TuningRecommendation tiny = PostgresTuningGenerator.compute(1L * gib, 2, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertEquals(8L * mib, tiny.workMemBytes());
        assertEquals(256L * mib, tiny.maintenanceWorkMemBytes());
        assertEquals(32, tiny.maxCachedChunksPerHypertable());
        assertEquals(8, tiny.maxOpenChunksPerInsert()); // min(16, 32/4) = 8
        assertEquals(1, tiny.maxParallelWorkersPerGather());

        // Huge 128GB DB budget hits upper clamps
        TuningRecommendation huge = PostgresTuningGenerator.compute(128L * gib, 64, DatabaseType.POSTGRESQL_TIMESCALEDB);
        assertEquals(64L * mib, huge.workMemBytes());
        assertEquals(2L * gib, huge.maintenanceWorkMemBytes());
        assertEquals(512, huge.maxCachedChunksPerHypertable());
        assertEquals(16, huge.maxOpenChunksPerInsert());
        assertEquals(4, huge.maxParallelWorkersPerGather());
    }

    @Test
    void confSnippetRespectsNativeVsTimescaleMode() {
        TuningRecommendation ts = PostgresTuningGenerator.compute(12L * PostgresTuningGenerator.GIB, 16, DatabaseType.POSTGRESQL_TIMESCALEDB);
        String tsConf = ts.toPostgresqlConfSnippet();
        assertTrue(tsConf.contains("shared_buffers ="));
        assertTrue(tsConf.contains("effective_cache_size ="));
        assertFalse(tsConf.lines().anyMatch(line -> line.startsWith("jit =")));
        assertFalse(tsConf.lines().anyMatch(line -> line.startsWith("plan_cache_mode =")));
        assertTrue(tsConf.contains("max_wal_size = 3GB"));
        assertTrue(tsConf.contains("autovacuum_vacuum_insert_scale_factor = 0.02"));
        assertTrue(tsConf.contains("autovacuum_vacuum_insert_threshold = 10000"));
        assertFalse(tsConf.lines().anyMatch(line -> line.startsWith("synchronous_commit")));
        assertTrue(tsConf.contains("postgres-async-commit: false"));
        assertTrue(tsConf.contains("wal_compression = on"));
        assertTrue(tsConf.contains("timescaledb.enable_chunk_skipping = on"));
        assertTrue(tsConf.contains("timescaledb.max_cached_chunks_per_hypertable = 96"));
        assertTrue(tsConf.contains("default_toast_compression = 'lz4'"));

        TuningRecommendation pg = PostgresTuningGenerator.compute(12L * PostgresTuningGenerator.GIB, 16, DatabaseType.POSTGRESQL);
        String pgConf = pg.toPostgresqlConfSnippet();
        assertTrue(pgConf.contains("shared_buffers ="));
        assertFalse(pgConf.lines().anyMatch(line -> line.startsWith("jit =")));
        assertFalse(pgConf.lines().anyMatch(line -> line.startsWith("plan_cache_mode =")));
        assertTrue(pgConf.contains("max_wal_size = 3GB"));
        assertTrue(pgConf.contains("autovacuum_vacuum_insert_scale_factor = 0.02"));
        assertTrue(pgConf.contains("autovacuum_vacuum_insert_threshold = 10000"));
        assertFalse(pgConf.lines().anyMatch(line -> line.startsWith("synchronous_commit")));
        assertFalse(pgConf.contains("timescaledb.enable_chunk_skipping"));
        assertFalse(pgConf.contains("timescaledb.max_cached_chunks_per_hypertable"));

        // max_wal_size clamping bounds [2GB, 16GB]
        assertEquals(2L * PostgresTuningGenerator.GIB,
                PostgresTuningGenerator.compute(1L * PostgresTuningGenerator.GIB, 2, DatabaseType.POSTGRESQL).recommendedMaxWalSizeBytes());
        assertEquals(16L * PostgresTuningGenerator.GIB,
                PostgresTuningGenerator.compute(128L * PostgresTuningGenerator.GIB, 64, DatabaseType.POSTGRESQL).recommendedMaxWalSizeBytes());
    }

    @Test
    void parsesPostgresSizeStringsAccurately() {
        assertEquals(128L * PostgresTuningGenerator.MIB, PostgresTuningGenerator.parsePostgresSizeBytes("128MB"));
        assertEquals(4L * PostgresTuningGenerator.GIB, PostgresTuningGenerator.parsePostgresSizeBytes("4GB"));
        assertEquals(16_384L * 1024L, PostgresTuningGenerator.parsePostgresSizeBytes("16384kB"));
        assertEquals(8192L, PostgresTuningGenerator.parsePostgresSizeBytes("8192B"));
        assertEquals(1024L * PostgresTuningGenerator.GIB, PostgresTuningGenerator.parsePostgresSizeBytes("1TB"));
        assertNull(PostgresTuningGenerator.parsePostgresSizeBytes(null));
        assertNull(PostgresTuningGenerator.parsePostgresSizeBytes(""));
        assertNull(PostgresTuningGenerator.parsePostgresSizeBytes("auto"));
    }

    @Test
    void pluginMemoryBudgetScalesProportionallyWithHeap() {
        long mib = PostgresTuningGenerator.MIB;
        long gib = PostgresTuningGenerator.GIB;

        // 8GB heap hits min floors (32MB queue, 16MB cache, 4MB dedup)
        PluginMemoryBudget small = PostgresTuningGenerator.computePluginMemoryBudget(8L * gib);
        assertEquals(32L * mib, small.queueMemoryBytes());
        assertEquals(16L * mib, small.cacheMemoryBytes());
        assertEquals(4L * mib, small.dedupCacheBytes());

        // 160GB heap scales smoothly (~245MB queue, ~131MB cache, 64MB dedup cap)
        PluginMemoryBudget large = PostgresTuningGenerator.computePluginMemoryBudget(160L * gib);
        assertTrue(large.queueMemoryBytes() > 200L * mib && large.queueMemoryBytes() <= 512L * mib);
        assertTrue(large.cacheMemoryBytes() > 100L * mib && large.cacheMemoryBytes() <= 256L * mib);
        assertEquals(64L * mib, large.dedupCacheBytes());
    }
}
