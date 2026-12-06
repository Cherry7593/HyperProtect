package top.minesunshineone.hyperprotect.farm;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import top.minesunshineone.hyperprotect.farm.FarmControlConfig.Action;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig.Mode;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig.RuleConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig.RuleId;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig.Scope;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.Decision;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.HotspotSnapshot;

class FarmControlEngineTest {

    private static FarmControlConfig enforceConfig() {
        return FarmControlConfig.defaults().toBuilder().mode(Mode.ENFORCE).build();
    }

    @Test
    void slowRevisitsDoNotAccumulateIntoAnArtificialBurst() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        var engine = new FarmControlEngine(enforceConfig(), clock::get);
        for (int i = 0; i < 12; i++) {
            assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.LIQUID_COBBLE_AND_FLUSH,
                    "#water", "world", 0, 64, 0, Material.COBBLESTONE, null));
            clock.addAndGet(250); // only two events in any 300-second window
        }
    }

    @Test
    void longSampleIntervalAndLargeConfiguredBurstRemainReachable() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        var rule = new FarmControlConfig.RuleConfig(FarmControlConfig.Scope.POINT, 3600, 4096,
                FarmControlConfig.Action.SAMPLE, 1200, 3600, false, false);
        var engine = new FarmControlEngine(enforceConfig().toBuilder().rule(RuleId.DISPENSER_LIQUID, rule).build(), clock::get);
        java.util.function.Supplier<Decision> event = () -> engine.evaluateBlockEvent(RuleId.DISPENSER_LIQUID,
                "#dispenser", "world", 0, 64, 0, Material.WATER, null);
        for (int i = 0; i < 4096; i++) assertEquals(Decision.ALLOW, event.get());
        assertEquals(Decision.SUPPRESS_DROP, event.get());
        clock.addAndGet(1199);
        assertEquals(Decision.SUPPRESS_DROP, event.get());
        clock.incrementAndGet();
        assertEquals(Decision.ALLOW, event.get());
        assertEquals(Decision.SUPPRESS_DROP, event.get());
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
    void region8x8x8BonemealGovernanceAndFarmTopReporting() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        FarmControlEngine engine = new FarmControlEngine(enforceConfig(), clock::get);

        // Dispenser bonemeal moss farm hits randomized coordinates within the same 8x8x8 region (0..7, 64..71, 0..7)
        int allowed = 0;
        int suppressed = 0;
        for (int pulse = 0; pulse < 30; pulse++) {
            int rx = pulse % 8;
            int ry = 64 + (pulse % 4);
            int rz = (pulse * 3) % 8;
            Decision d = engine.evaluateBlockEvent(RuleId.DISPENSER_BONEMEAL, "#dispenser", "world", rx, ry, rz, Material.MOSS_BLOCK, null);
            if (d == Decision.ALLOW) {
                allowed++;
            }
            else {
                suppressed++;
            }
        }
        assertEquals(8, allowed, "Default burstAllow=8 pulses must be allowed in 8x8x8 region");
        assertEquals(22, suppressed, "Subsequent 22 random-offset pulses in same 8x8x8 region must be suppressed");

        // Player manually bonemealing in the exact same hot 8x8x8 region -> 100% allowed!
        assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.DISPENSER_BONEMEAL, "Steve", "world", 2, 65, 2, Material.MOSS_BLOCK, null));

        // Verify /co farmtop hotspot reporting
        List<HotspotSnapshot> top = engine.getTopHotspots(5);
        assertEquals(1, top.size());
        assertEquals("#dispenser", top.get(0).actor());
        assertEquals("dispenser-bonemeal", top.get(0).ruleKey());
        assertEquals(22L, top.get(0).suppressedCount());
    }

    @Test
    void playerInteractionLeadingEdgeAndPlayerSwitchGuaranteed() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        FarmControlEngine engine = new FarmControlEngine(enforceConfig().toBuilder().neverSuppressPlayers(false).playerInteractionDedupEnabled(true).build(), clock::get);

        // First click by Alice -> ALWAYS logged
        assertTrue(engine.shouldLogPlayerInteraction("world", 10, 64, 10, "Alice", 60));
        // Rapid spam by Alice within 60s -> suppressed
        clock.addAndGet(5);
        assertFalse(engine.shouldLogPlayerInteraction("world", 10, 64, 10, "Alice", 60));
        // Different player Bob clicks same block -> ALWAYS logged immediately!
        assertTrue(engine.shouldLogPlayerInteraction("world", 10, 64, 10, "Bob", 60));
        // Bob spamming within 60s -> suppressed
        assertFalse(engine.shouldLogPlayerInteraction("world", 10, 64, 10, "Bob", 60));
        // Cooldown expires -> Bob logged again
        clock.addAndGet(65);
        assertTrue(engine.shouldLogPlayerInteraction("world", 10, 64, 10, "Bob", 60));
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
    void yamlConfigParsingAndHeapProportionalScaling() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("logging.hopper-pickup", true);
        yaml.set("logging.dispenser-container", false);
        yaml.set("logging.liquid-tracking-max-age-seconds", 90);
        yaml.set("logging.entity-change.villager-farming", true);
        yaml.set("logging.entity-change.snowman-snow", true);
        yaml.set("farm-control.enabled", true);
        yaml.set("farm-control.mode", "enforce");
        yaml.set("farm-control.rules.piston-farm.burst-allow", 6);
        yaml.set("memory.farm-control-scale", "large");

        FarmControlConfig cfg = FarmControlConfig.fromYaml(yaml);
        assertEquals(Mode.ENFORCE, cfg.getMode());
        assertTrue(cfg.isEnforcing());
        assertTrue(cfg.isHopperPickup());
        assertFalse(cfg.isDispenserContainer());
        assertEquals(90, cfg.getLiquidTrackingMaxAgeSeconds());
        assertTrue(cfg.isVillagerFarming());
        assertTrue(cfg.isSnowmanSnow());
        assertEquals(6, cfg.getRule(RuleId.PISTON_FARM).burstAllow());
        assertEquals(2.0, cfg.getScaleFactor(), 0.001);

        // Verify auto heap scaling produces larger scale for bigger heaps
        double smallHeap = FarmControlConfig.resolveScaleFactor("auto", 2L * 1024 * 1024 * 1024);
        double bigHeap = FarmControlConfig.resolveScaleFactor("auto", 128L * 1024 * 1024 * 1024);
        assertTrue(bigHeap > smallHeap, "Auto scale must grow proportionally with JVM heap");
    }
    @Test
    void playerInteractionDedupWorksIndependentlyOfNeverSuppressPlayersAndObserveMode() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        // Defaults have mode=OBSERVE and never-suppress-players=true; enabling dedup must immediately take effect!
        FarmControlConfig cfg = FarmControlConfig.defaults().toBuilder()
                .playerInteractionDedupEnabled(true)
                .build();
        assertTrue(cfg.isObserveOnly());
        assertTrue(cfg.isNeverSuppressPlayers());

        FarmControlEngine engine = new FarmControlEngine(cfg, clock::get);
        UUID entity = UUID.randomUUID();

        // First block & entity click by Alice -> ALWAYS logged
        assertTrue(engine.shouldLogPlayerInteraction("world", 1, 2, 3, "Alice", 60));
        assertTrue(engine.shouldLogPlayerEntityInteraction("world", entity, "Alice"));
        // Rapid spam by Alice within cooldown -> suppressed even with neverSuppressPlayers=true & mode=OBSERVE
        clock.addAndGet(2);
        assertFalse(engine.shouldLogPlayerInteraction("world", 1, 2, 3, "Alice", 60));
        assertFalse(engine.shouldLogPlayerEntityInteraction("world", entity, "Alice"));
        // Different player Bob clicks same target -> ALWAYS logged immediately
        assertTrue(engine.shouldLogPlayerInteraction("world", 1, 2, 3, "Bob", 60));
        assertTrue(engine.shouldLogPlayerEntityInteraction("world", entity, "Bob"));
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
    void perRuleModeOverrideEnforcesSingleRuleUnderGlobalObserveAndObservesUnderGlobalEnforce() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("farm-control.enabled", true);
        yaml.set("farm-control.mode", "observe");
        yaml.set("farm-control.rules.dispenser-bonemeal.mode", "enforce");
        yaml.set("farm-control.rules.dispenser-bonemeal.burst-allow", 2);
        yaml.set("farm-control.rules.piston-farm.mode", "inherit");
        yaml.set("farm-control.rules.piston-farm.burst-allow", 2);

        FarmControlConfig cfg = FarmControlConfig.fromYaml(yaml);
        assertEquals(Mode.OBSERVE, cfg.getMode());
        assertEquals(Mode.ENFORCE, cfg.getRule(RuleId.DISPENSER_BONEMEAL).modeOverride());
        assertNull(cfg.getRule(RuleId.PISTON_FARM).modeOverride());

        FarmControlEngine engine = new FarmControlEngine(cfg, clock::get);
        // dispenser-bonemeal has mode: enforce -> burst 2 allowed, 3rd suppressed!
        assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.DISPENSER_BONEMEAL, "#dispenser", "world", 1, 64, 1, Material.MOSS_BLOCK, null));
        assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.DISPENSER_BONEMEAL, "#dispenser", "world", 2, 64, 1, Material.MOSS_BLOCK, null));
        assertEquals(Decision.SUPPRESS_DROP, engine.evaluateBlockEvent(RuleId.DISPENSER_BONEMEAL, "#dispenser", "world", 3, 64, 1, Material.MOSS_BLOCK, null));

        // piston-farm inherits global mode: observe -> still ALLOW after burst 2 (records hotspot)
        for (int i = 0; i < 6; i++) {
            assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.PISTON_FARM, "#piston", "world", 20, 64, 20, Material.PISTON, null));
        }

        // Reverse: global enforce + single rule mode: observe
        YamlConfiguration revYaml = new YamlConfiguration();
        revYaml.set("farm-control.mode", "enforce");
        revYaml.set("farm-control.rules.piston-farm.mode", "observe");
        revYaml.set("farm-control.rules.piston-farm.burst-allow", 2);
        FarmControlConfig revCfg = FarmControlConfig.fromYaml(revYaml);
        FarmControlEngine revEngine = new FarmControlEngine(revCfg, clock::get);
        for (int i = 0; i < 6; i++) {
            assertEquals(Decision.ALLOW, revEngine.evaluateBlockEvent(RuleId.PISTON_FARM, "#piston", "world", 20, 64, 20, Material.PISTON, null));
        }
    }

    @Test
    void neverSuppressBlocksSupportsBedsDoorsAndCraftEngineCustomBlockIds() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("farm-control.mode", "enforce");
        yaml.set("farm-control.never-suppress-blocks", List.of("#beds", "#doors", "my:vault", "custom:Special_Chest"));
        FarmControlConfig cfg = FarmControlConfig.fromYaml(yaml);

        assertTrue(cfg.isProtectBeds());
        assertTrue(cfg.isProtectDoors());
        assertFalse(cfg.isProtectContainers());
        assertFalse(cfg.isProtectSigns());

        assertTrue(cfg.isProtectedBlock(Material.RED_BED));
        assertTrue(cfg.isProtectedBlock(Material.WHITE_BED));
        assertTrue(cfg.isProtectedBlock(Material.OAK_DOOR));
        assertTrue(cfg.isProtectedBlock(Material.IRON_DOOR));
        assertFalse(cfg.isProtectedBlock(Material.OAK_TRAPDOOR));
        assertFalse(cfg.isProtectedBlock(Material.COBBLESTONE));

        // CraftEngine custom IDs (bare ID and full blockstate string, case-insensitive)
        assertTrue(cfg.isProtectedBlock(Material.COBBLESTONE, "my:vault"));
        assertTrue(cfg.isProtectedBlock(Material.COBBLESTONE, "MY:VAULT[facing=north]"));
        assertTrue(cfg.isProtectedBlock(Material.STONE, "custom:special_chest[open=true]"));
        assertFalse(cfg.isProtectedBlock(Material.COBBLESTONE, "my:other_block"));

        // Verify engine never suppresses protected CraftEngine custom blocks or beds/doors even on hot POINT
        FarmControlEngine engine = new FarmControlEngine(cfg, () -> 1_750_000_000L);
        for (int i = 0; i < 10; i++) {
            assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.WITHER_CAGE, "#wither", "world", 10, 64, 10, Material.COBBLESTONE, "my:vault", null));
            assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.WITHER_CAGE, "#wither", "world", 10, 64, 10, Material.RED_BED, null, null));
            assertEquals(Decision.ALLOW, engine.evaluateBlockEvent(RuleId.WITHER_CAGE, "#wither", "world", 10, 64, 10, Material.OAK_DOOR, null, null));
        }
    }

    @Test
    void bundledConfigYmlUsesSafePointScopesForBlockRulesAndRegion8x8x8ForBonemealAndMobFarms() throws Exception {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("config.yml")) {
            assertNotNull(in);
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
            FarmControlConfig cfg = FarmControlConfig.fromYaml(yaml);

            RuleConfig wither = cfg.getRule(RuleId.WITHER_CAGE);
            assertEquals(Scope.POINT, wither.scope());
            assertEquals(300, wither.windowSeconds());
            assertEquals(2, wither.burstAllow());
            assertEquals(Action.SAMPLE, wither.action());
            assertEquals(300, wither.sampleIntervalSeconds());
            assertEquals(600, wither.cooldownSeconds());
            assertTrue(wither.enableEntityCageDetector());
            assertTrue(wither.farmableMaterialsOnly());

            RuleConfig liquid = cfg.getRule(RuleId.LIQUID_COBBLE_AND_FLUSH);
            assertEquals(Scope.POINT, liquid.scope());
            assertEquals(300, liquid.windowSeconds());
            assertEquals(2, liquid.burstAllow());
            assertEquals(Action.DROP, liquid.action());
            assertEquals(600, liquid.cooldownSeconds());
            assertTrue(liquid.farmableMaterialsOnly());

            RuleConfig piston = cfg.getRule(RuleId.PISTON_FARM);
            assertEquals(Scope.POINT, piston.scope());
            assertEquals(120, piston.windowSeconds());
            assertEquals(4, piston.burstAllow());
            assertEquals(Action.DROP, piston.action());
            assertEquals(300, piston.cooldownSeconds());

            RuleConfig mobFarming = cfg.getRule(RuleId.MOB_FARMING);
            assertEquals(Scope.POINT, mobFarming.scope());
            assertEquals(600, mobFarming.windowSeconds());
            assertEquals(2, mobFarming.burstAllow());
            assertEquals(Action.DROP, mobFarming.action());
            assertEquals(600, mobFarming.cooldownSeconds());

            RuleConfig dispenserLiquid = cfg.getRule(RuleId.DISPENSER_LIQUID);
            assertEquals(Scope.POINT, dispenserLiquid.scope());
            assertEquals(300, dispenserLiquid.windowSeconds());
            assertEquals(2, dispenserLiquid.burstAllow());
            assertEquals(Action.DROP, dispenserLiquid.action());
            assertEquals(600, dispenserLiquid.cooldownSeconds());

            assertEquals(Scope.REGION_8X8X8, cfg.getRule(RuleId.DISPENSER_BONEMEAL).scope());
            assertEquals(Scope.REGION_8X8X8, cfg.getRule(RuleId.ENTITY_KILLS_ENVIRONMENTAL).scope());
            assertEquals(Scope.REGION_8X8X8, cfg.getRule(RuleId.MOB_FARM_KILLS).scope());
            assertEquals(Scope.REGION_8X8X8, cfg.getRule(RuleId.MOB_FARM_DROPS_PICKUP).scope());
        }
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
