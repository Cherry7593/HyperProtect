package top.minesunshineone.hyperprotect.farm;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import top.minesunshineone.hyperprotect.farm.FarmControlConfig.Mode;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig.RuleId;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.Decision;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.HotspotSnapshot;

class FarmControlEngineTest {

    private static FarmControlConfig enforceConfig() {
        return FarmControlConfig.defaults().toBuilder().mode(Mode.ENFORCE).build();
    }

    @Test
    void defaultObserveModeNeverSuppressesEventsButTracksHotspotsForFarmTop() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        FarmControlConfig defaults = FarmControlConfig.defaults();
        assertEquals(Mode.OBSERVE, defaults.getMode());
        assertTrue(defaults.isObserveOnly());
        assertFalse(defaults.isEnforcing());

        FarmControlEngine engine = new FarmControlEngine(defaults, clock::get);
        for (int pulse = 0; pulse < 30; pulse++) {
            Decision d = engine.evaluateBlockEvent(RuleId.DISPENSER_BONEMEAL, "#dispenser", "world",
                    pulse % 8, 64 + (pulse % 4), (pulse * 3) % 8, Material.MOSS_BLOCK, null);
            assertEquals(Decision.ALLOW, d, "Default observe mode must NEVER suppress block events");
        }
        for (int i = 0; i < 40; i++) {
            Decision d = engine.evaluateMachineContainer("#hopper", "world", 50, 64, 50);
            assertEquals(Decision.ALLOW, d, "Default observe mode must NEVER suppress machine container batches");
        }

        assertTrue(engine.totalSuppressedCount() > 0L, "Observe mode must still record hotspot hit counts");
        List<HotspotSnapshot> top = engine.getTopHotspots(5);
        assertEquals(2, top.size(), "Observe mode must expose detected hotspots to /hp farmtop");
        assertTrue(top.stream().anyMatch(h -> h.actor().equals("#dispenser") && h.ruleKey().equals("dispenser-bonemeal")));
        assertTrue(top.stream().anyMatch(h -> h.actor().equals("#hopper") && h.ruleKey().equals("machine-container")));
    }

    @Test
    void witherCityDestructionZeroFalsePositiveVsWitherCageOver95PercentSuppression() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        FarmControlEngine engine = new FarmControlEngine(enforceConfig(), clock::get);

        // Scenario A: Griefer lures a Wither through Spawn/City breaking 600 unique blocks (including cobblestone & stone!)
        UUID cityWither = UUID.randomUUID();
        int cityLogged = 0;
        for (int i = 0; i < 600; i++) {
            int x = 100 + i;
            int y = 64 + (i % 5);
            int z = 200 + (i / 10);
            Material blockType = (i % 2 == 0) ? Material.COBBLESTONE : Material.STONE_BRICKS;
            Decision d = engine.evaluateBlockEvent(RuleId.WITHER_CAGE, "#wither", "world", x, y, z, blockType, cityWither);
            if (d == Decision.ALLOW) {
                cityLogged++;
            }
        }
        assertEquals(600, cityLogged, "Wither destroying unique city coordinates must have 0% false positives");
        assertFalse(engine.isWitherCaged(cityWither), "Roaming city Wither must NOT be flagged as caged");

        // Scenario B: Caged Wither farm repeatedly breaking the same 4 regenerated cobblestone blocks inside a 3x3x3 cage
        UUID cageWither = UUID.randomUUID();
        int totalCageEvents = 400; // 100 cycles x 4 coords
        int cageLogged = 0;
        int cageSuppressed = 0;
        for (int cycle = 0; cycle < 100; cycle++) {
            clock.incrementAndGet(); // 1 second per cycle (100s total < 300s sample interval)
            for (int offset = 0; offset < 4; offset++) {
                Decision d = engine.evaluateBlockEvent(RuleId.WITHER_CAGE, "#wither", "world",
                        500 + (offset & 1), 70, 500 + ((offset >> 1) & 1), Material.COBBLESTONE, cageWither);
                if (d == Decision.ALLOW) {
                    cageLogged++;
                }
                else {
                    cageSuppressed++;
                }
            }
        }
        double suppressionRatio = (double) cageSuppressed / totalCageEvents;
        assertTrue(engine.isWitherCaged(cageWither), "Caged Wither repeating same 4 coords must be detected");
        assertTrue(suppressionRatio > 0.95, "Wither cage suppression ratio must exceed 95%, was " + (suppressionRatio * 100.0) + "%");
        assertTrue(cageLogged >= 4, "Every cage coordinate must log its initial break");

        // Scenario C: Protected blocks (CHEST, BEACON, OAK_SIGN) inside the cage are NEVER suppressed!
        assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.WITHER_CAGE, "#wither", "world", 500, 70, 500, Material.CHEST, cageWither));
        assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.WITHER_CAGE, "#wither", "world", 500, 70, 500, Material.BEACON, cageWither));
        assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.WITHER_CAGE, "#wither", "world", 500, 70, 500, Material.OAK_SIGN, cageWither));

        // Scenario D: Wither escapes cage (moves > 5 blocks away) -> cage flag clears instantaneously!
        Decision escapeBreak = engine.evaluateBlockEvent(RuleId.WITHER_CAGE, "#wither", "world", 520, 70, 500, Material.COBBLESTONE, cageWither);
        assertEquals(Decision.ALLOW, escapeBreak);
        assertFalse(engine.isWitherCaged(cageWither), "Escaped Wither must immediately clear caged state");
    }

    @Test
    void cobbleMountainZeroFalsePositiveVsCobbleGeneratorSuppressionAndPlayerAntiPollution() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        FarmControlEngine engine = new FarmControlEngine(enforceConfig(), clock::get);

        // Griefer lava-casting a 200-block cobble mountain (every block is a new coordinate) -> 100% logged
        for (int i = 0; i < 200; i++) {
            assertEquals(Decision.ALLOW,
                    engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH, "#lava", "world", i, 80, i, Material.COBBLESTONE, null));
        }

        // Cobble generator repeating at (10, 64, 10): first 2 allowed, 3rd+ suppressed
        assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH, "#lava", "world", 10, 64, 10, Material.COBBLESTONE, null));
        assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH, "#lava", "world", 10, 64, 10, Material.COBBLESTONE, null));
        assertEquals(Decision.SUPPRESS_DROP, engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH, "#lava", "world", 10, 64, 10, Material.COBBLESTONE, null));

        // Real player NEVER suppressed even at the exact same hot coordinate!
        assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH, "Alice", "world", 10, 64, 10, Material.COBBLESTONE, null));

        // Anti-pollution: player breaks/places at (10, 64, 10) -> slot cleared, machine events logged fresh again!
        engine.onPlayerBlockMutation("world", 10, 64, 10);
        assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH, "#lava", "world", 10, 64, 10, Material.COBBLESTONE, null));
        assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH, "#lava", "world", 10, 64, 10, Material.COBBLESTONE, null));
        assertEquals(Decision.SUPPRESS_DROP, engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH, "#lava", "world", 10, 64, 10, Material.COBBLESTONE, null));
    }

    @Test
    void sharded64LongTableConcurrentStressNoOutOfBoundsOrCorruption() throws Exception {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        FarmControlEngine engine = new FarmControlEngine(FarmControlConfig.defaults(), clock::get);

        int threads = 16;
        int opsPerThread = 5_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < opsPerThread; i++) {
                        int x = (tid * 131) + (i % 256) - 128;
                        int y = -64 + (i % 320);
                        int z = (tid * -97) + ((i * 7) % 256) - 128;
                        engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH, "#water", "world_" + (tid & 3), x, y, z, Material.COBBLESTONE, null);
                        if ((i & 31) == 0) {
                            engine.evaluateBlockEvent(RuleId.DISPENSER_BONEMEAL, "#dispenser", "world", x, y, z, Material.MOSS_BLOCK, null);
                        }
                        if ((i & 63) == 0) {
                            engine.onPlayerBlockMutation("world", x, y, z);
                        }
                        if ((i & 15) == 0) {
                            engine.shouldLogPlayerInteraction("world", x, y, z, "Player" + tid, 10);
                        }
                    }
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }

        start.countDown();
        for (Future<?> f : futures) {
            f.get(); // fails test if any ArrayIndexOutOfBoundsException / NPE / concurrency bug occurred
        }
        pool.shutdownNow();

        assertTrue(engine.totalSuppressedCount() > 0L);
        assertFalse(engine.getTopHotspots(10).isEmpty());
    }

    @Test
    void liquidFlushFarmableMaterialsGuardrailProtectsRedstoneTorchesRailsButtonsAndBuildingBlocks() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        FarmControlEngine engine = new FarmControlEngine(enforceConfig(), clock::get);

        // Non-farmable blocks flushed by water (even repeatedly on the exact same coordinate) -> 100% ALLOW!
        Material[] protectedFlushMaterials = {
                Material.TORCH,
                Material.WALL_TORCH,
                Material.REDSTONE_WIRE,
                Material.REDSTONE_TORCH,
                Material.RAIL,
                Material.POWERED_RAIL,
                Material.STONE_BUTTON,
                Material.OAK_BUTTON,
                Material.LEVER,
                Material.REPEATER,
                Material.COMPARATOR,
                Material.STONE_BRICKS,
                Material.OAK_PLANKS
        };
        for (Material mat : protectedFlushMaterials) {
            for (int i = 0; i < 10; i++) {
                assertEquals(Decision.ALLOW,
                        engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH, "#water", "world", 50, 64, 50, mat, null),
                        "Liquid flushing non-farmable " + mat + " must NEVER be suppressed");
            }
        }

        // Farmable liquid materials (cobble/basalt/crops/concrete powder) repeat at same POINT -> first 2 allowed, 3rd suppressed
        assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH, "#water", "world", 60, 64, 60, Material.WHEAT, null));
        assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH, "#water", "world", 60, 64, 60, Material.WHEAT, null));
        assertEquals(Decision.SUPPRESS_DROP, engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH, "#water", "world", 60, 64, 60, Material.WHEAT, null));

        assertTrue(FarmControlEngine.isFarmableLiquidMaterial(Material.WHITE_CONCRETE));
        assertTrue(FarmControlEngine.isFarmableLiquidMaterial(Material.RED_CONCRETE_POWDER));
        assertTrue(FarmControlEngine.isFarmableLiquidMaterial(Material.BLUE_ICE));
        assertTrue(FarmControlEngine.isFarmableLiquidMaterial(Material.NETHER_WART));
        assertFalse(FarmControlEngine.isFarmableLiquidMaterial(Material.REDSTONE_WIRE));
        assertFalse(FarmControlEngine.isFarmableLiquidMaterial(Material.TORCH));
    }

    @Test
    void defaultsPreserveRepeatedPlayerInteractionsAndDoNotAliasTheThirtyThirdWorld() {
        FarmControlEngine engine = new FarmControlEngine(FarmControlConfig.defaults());
        for (int i = 0; i < 35; i++) {
            String world = "world_" + i;
            assertTrue(engine.shouldLogPlayerInteraction(world, 0, 64, 0, "Alice", 60));
            assertTrue(engine.shouldLogPlayerInteraction(world, 0, 64, 0, "Alice", 60));
            assertEquals(FarmControlEngine.Decision.ALLOW, engine.evaluateMachineContainer("#hopper", world, 0, 64, 0));
            for (int pulse = 0; pulse < 64; pulse++) {
                engine.evaluateMachineContainer("#hopper", world, 0, 64, 0);
            }
        }
    }

}
