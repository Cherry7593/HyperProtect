package net.coreprotect.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.coreprotect.consumer.BoundedDiskSpillQueue;
import top.minesunshineone.hyperprotect.database.postgres.DeduplicationStore;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.thread.CacheHandler;

class MemoryConfigTest {

    private static final long MIB = MemoryConfig.MIB;
    private static final long GIB = MemoryConfig.GIB;

    @Test
    void autoProfileScalesProportionallyWithHeap() {
        MemoryConfig small = MemoryConfig.defaultsForHeap(8L * GIB);
        MemoryConfig large = MemoryConfig.defaultsForHeap(160L * GIB);

        assertEquals(MemoryConfig.Profile.AUTO, small.profile());
        assertEquals(32L * MIB, small.queueBytes());
        assertEquals(16L * MIB, small.cacheBytes());
        assertEquals(4L * MIB, small.dedupCacheBytes());
        assertEquals(1.0d, small.farmTrackerScale(), 1e-6);

        assertTrue(large.queueBytes() > small.queueBytes());
        assertTrue(large.cacheBytes() > small.cacheBytes());
        assertTrue(large.dedupCacheBytes() > small.dedupCacheBytes());
        assertEquals(4.0d, large.farmTrackerScale(), 1e-6);
        assertEquals(large.queueBytes() * 4L, large.diskSpillBytes());
    }

    @Test
    void profilesAdjustBudgetsAndFarmTracker() {
        YamlConfiguration lowYaml = new YamlConfiguration();
        lowYaml.set("memory.profile", "low");
        MemoryConfig low = MemoryConfig.fromYaml(lowYaml, 32L * GIB);

        YamlConfiguration highYaml = new YamlConfiguration();
        highYaml.set("memory.profile", "high");
        MemoryConfig high = MemoryConfig.fromYaml(highYaml, 32L * GIB);

        assertEquals(MemoryConfig.Profile.LOW, low.profile());
        assertEquals(MemoryConfig.Profile.HIGH, high.profile());
        assertTrue(high.queueBytes() > low.queueBytes());
        assertTrue(high.cacheBytes() > low.cacheBytes());
        assertTrue(high.dedupCacheBytes() > low.dedupCacheBytes());
        assertEquals(0.5d, low.farmTrackerScale(), 1e-6);
        assertEquals(2.0d, high.farmTrackerScale(), 1e-6);

        // FarmControlConfig also honors memory.profile when farm-tracker is auto
        lowYaml.set("memory.farm-tracker", "auto");
        FarmControlConfig fcLow = FarmControlConfig.fromYaml(lowYaml);
        assertEquals(0.5d, fcLow.getScaleFactor(), 1e-6);
    }

    @Test
    void explicitSizesPercentagesAndZeroSpillAreParsed() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("memory.profile", "balanced");
        yaml.set("memory.queue", "256M");
        yaml.set("memory.disk-spill", "0");
        yaml.set("memory.cache", "0.5%");
        yaml.set("memory.dedup-cache", "32MB");
        yaml.set("memory.farm-tracker", "1.5");

        MemoryConfig cfg = MemoryConfig.fromYaml(yaml, 16L * GIB);
        assertEquals(256L * MIB, cfg.queueBytes());
        assertEquals(0L, cfg.diskSpillBytes());
        assertEquals(Math.round(16L * GIB * 0.005d), cfg.cacheBytes());
        assertEquals(32L * MIB, cfg.dedupCacheBytes());
        assertEquals(1.5d, cfg.farmTrackerScale(), 1e-6);

        // Also check G/GB/off syntax
        YamlConfiguration yaml2 = new YamlConfiguration();
        yaml2.set("memory.queue", "1G");
        yaml2.set("memory.disk-spill", "2.5G");
        yaml2.set("memory.cache", "128"); // bare number = MiB
        MemoryConfig cfg2 = MemoryConfig.fromYaml(yaml2, 64L * GIB);
        assertEquals(1L * GIB, cfg2.queueBytes());
        assertEquals(Math.round(2.5d * GIB), cfg2.diskSpillBytes());
        assertEquals(128L * MIB, cfg2.cacheBytes());
        assertEquals("1G", MemoryConfig.formatCompactSize(cfg2.queueBytes()));
        assertEquals("2.5G", MemoryConfig.formatCompactSize(cfg2.diskSpillBytes()));
        assertEquals("128M", MemoryConfig.formatCompactSize(cfg2.cacheBytes()));
    }

    @Test
    void invalidAndExtremeValuesFallBackOrClampSafely() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("memory.queue", "99999G");
        yaml.set("memory.cache", "not-a-size");
        yaml.set("memory.dedup-cache", "-50M");
        yaml.set("memory.disk-spill", "off");

        MemoryConfig cfg = MemoryConfig.fromYaml(yaml, 8L * GIB);
        // Queue clamped to max(4M, min(2G, heap/4)) = 2G on 8G heap
        assertEquals(2L * GIB, cfg.queueBytes());
        // Invalid values fall back to default auto profile
        assertEquals(16L * MIB, cfg.cacheBytes());
        assertEquals(4L * MIB, cfg.dedupCacheBytes());
        assertEquals(0L, cfg.diskSpillBytes());
    }

    @Test
    void legacyFarmControlScaleRemainsSupported() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("memory.farm-control-scale", "large");
        MemoryConfig cfg = MemoryConfig.fromYaml(yaml, 8L * GIB);
        assertEquals(2.0d, cfg.farmTrackerScale(), 1e-6);

        FarmControlConfig fc = FarmControlConfig.fromYaml(yaml);
        assertEquals(2.0d, fc.getScaleFactor(), 1e-6);
    }

    @Test
    void runtimeComponentsApplyMemoryConfigLive(@TempDir Path tempDir) {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("memory.cache", "64M");
        yaml.set("memory.dedup-cache", "16M");
        yaml.set("memory.disk-spill", "512M");
        MemoryConfig cfg = MemoryConfig.fromYaml(yaml, 32L * GIB);

        double prevScale = CacheHandler.activeCacheScale();
        try {
            CacheHandler.applyMemoryConfig(cfg);
            assertEquals(4.0d, CacheHandler.activeCacheScale(), 1e-6);
        }
        finally {
            CacheHandler.applyMemoryConfig(MemoryConfig.defaults());
            assertTrue(CacheHandler.activeCacheScale() > 0.0d && prevScale > 0.0d);
        }

        DeduplicationStore store = new DeduplicationStore(4L * MIB);
        store.resize(cfg.dedupCacheBytes());
        assertEquals(16L * MIB, store.maxCacheWeightBytes());

        BoundedDiskSpillQueue queue = new BoundedDiskSpillQueue(4096, tempDir, 64L * MIB);
        queue.setMaxSpillBytes(cfg.diskSpillBytes());
        assertEquals(512L * MIB, queue.maxSpillBytes());
    }

    @Test
    void bundledConfigYamlLoadsCleanly() throws Exception {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("config.yml")) {
            assertTrue(in != null, "bundled config.yml must exist");
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
            MemoryConfig cfg = MemoryConfig.fromYaml(yaml, 32L * GIB);
            assertEquals(MemoryConfig.Profile.AUTO, cfg.profile());
            assertEquals("auto", cfg.queueSpec());
            assertEquals("auto", cfg.diskSpillSpec());
            assertEquals("auto", cfg.cacheSpec());
            assertEquals("auto", cfg.dedupCacheSpec());
            assertEquals("auto", cfg.farmTrackerSpec());
        }
    }
}
