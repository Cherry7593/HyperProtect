package top.minesunshineone.hyperprotect.farm;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

import top.minesunshineone.hyperprotect.farm.FarmControlConfig.Action;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig.RuleConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig.RuleId;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig.Scope;

class MachineContainerCoalescerTest {

    private static World mockWorld(String name) {
        World world = mock(World.class);
        UUID uid = UUID.nameUUIDFromBytes(name.getBytes());
        when(world.getName()).thenReturn(name);
        when(world.getUID()).thenReturn(uid);
        return world;
    }

    private static ItemStack mockItem(Material mat, int amount, boolean hasMeta) {
        int[] mutableAmt = { amount };
        ItemStack stack = mock(ItemStack.class);
        when(stack.getType()).thenReturn(mat);
        when(stack.getAmount()).thenAnswer(i -> mutableAmt[0]);
        doAnswer(i -> {
            mutableAmt[0] = i.getArgument(0);
            return null;
        }).when(stack).setAmount(anyInt());
        when(stack.getMaxStackSize()).thenReturn(64);
        when(stack.hasItemMeta()).thenReturn(hasMeta);
        when(stack.getItemMeta()).thenReturn(null);
        when(stack.clone()).thenAnswer(inv -> mockItem(mat, mutableAmt[0], hasMeta));
        return stack;
    }

    @Test
    void autoWindowRespondsToRateButPressureAlwaysWins() {
        assertEquals(10, MachineContainerCoalescer.chooseWindowSeconds(2, 10, 100, .4));
        assertEquals(30, MachineContainerCoalescer.chooseWindowSeconds(20, 10, 100, .4));
        assertEquals(60, MachineContainerCoalescer.chooseWindowSeconds(200, 10, 100, .4));
        assertEquals(5, MachineContainerCoalescer.chooseWindowSeconds(200, 75, 100, .4));
        assertEquals(5, MachineContainerCoalescer.chooseWindowSeconds(200, 10, 100, .85));
    }

    @Test
    void manualDurationSurvivesSamplingAndExpiresAtConfiguredTime() {
        var yaml = new org.bukkit.configuration.file.YamlConfiguration();
        yaml.set("farm-control.container-coalescing.window-seconds", "2m");
        var cfg = FarmControlConfig.fromYaml(yaml);
        assertEquals(120, cfg.getContainerCoalescingWindowSeconds());
        AtomicLong clock = new AtomicLong();
        var coalescer = new MachineContainerCoalescer(new FarmControlEngine(cfg), clock::get);
        var loc = new Location(mockWorld("manual"), 1, 64, 1);
        List<Integer> amounts = new ArrayList<>();
        coalescer.setSinks((actor, where, type, before, after) -> amounts.add(after[0].getAmount()), null);
        coalescer.recordBlockDelta("#hopper", loc, Material.HOPPER, new ItemStack[0], new ItemStack[]{mockItem(Material.STONE, 4, false)});
        coalescer.flushExpired();
        clock.set(119999);
        assertEquals(0, coalescer.flushExpired());
        clock.incrementAndGet();
        assertEquals(1, coalescer.flushExpired());
        assertEquals(List.of(4), amounts);
    }

    @Test
    void existingGlobalCoalescerSeesNewConfigAfterReload() {
        var previous = FarmControlEngine.active();
        var previousConfig = FarmControlConfig.active();
        var coalescer = MachineContainerCoalescer.active();
        try {
            FarmControlEngine.reload(previousConfig.toBuilder().enabled(false).build());
            Location loc = new Location(mockWorld("reload"), 0, 64, 0);
            assertFalse(coalescer.recordBlockDelta("#hopper", loc, Material.CHEST, new ItemStack[0], new ItemStack[0]));
            assertFalse(coalescer.recordEntityDelta("#hopper", UUID.randomUUID(), EntityType.MINECART, loc, new ItemStack[0], new ItemStack[0]));
        }
        finally {
            FarmControlConfig.setActive(previousConfig);
            FarmControlEngine.setActive(previous);
        }
    }

    @Test
    void disablingCoalescingDrainsPendingDeltasBeforeTheCallerPublishesRawEvents() {
        var cfg = FarmControlConfig.defaults();
        var engine = new FarmControlEngine(cfg);
        var coalescer = new MachineContainerCoalescer(engine, () -> 0L);
        var loc = new Location(mockWorld("reload-pending"), 1, 64, 1);
        var id = UUID.randomUUID();
        List<String> flushed = new ArrayList<>();
        coalescer.setSinks((actor, where, type, before, after) -> flushed.add("block:" + after[0].getAmount()),
                (actor, uuid, type, where, before, after) -> flushed.add("entity:" + after[0].getAmount()));
        ItemStack[] empty = {}, added = {mockItem(Material.STONE, 3, false)};
        assertTrue(coalescer.recordBlockDelta("#hopper", loc, Material.CHEST, empty, added));
        assertTrue(coalescer.recordEntityDelta("#hopper", id, EntityType.HOPPER_MINECART, loc, empty, added));
        engine.updateConfig(cfg.toBuilder().enabled(false).build());
        assertFalse(coalescer.recordBlockDelta("#hopper", loc, Material.CHEST, added, empty));
        assertEquals(List.of("block:3"), flushed);
        assertFalse(coalescer.recordEntityDelta("#hopper", id, EntityType.HOPPER_MINECART, loc, added, empty));
        assertEquals(List.of("block:3", "entity:3"), flushed);
        assertEquals(0, coalescer.totalActiveBuckets());
    }

    @Test
    void netDeltaCoalescingFolds150HopperTransfersAndCancelsAddRemove() {
        AtomicLong clockMillis = new AtomicLong(1_750_000_000_000L);
        FarmControlConfig cfg = FarmControlConfig.defaults();
        FarmControlEngine engine = new FarmControlEngine(cfg, () -> clockMillis.get() / 1000L);
        MachineContainerCoalescer coalescer = new MachineContainerCoalescer(engine, clockMillis::get);

        List<ItemStack[]> emittedAfter = new ArrayList<>();
        coalescer.setSinks((actor, loc, type, before, after) -> emittedAfter.add(after), null);

        World world = mockWorld("world");
        Location chestLoc = new Location(world, 10, 64, 10);

        // 150 rapid +1 cobblestone hopper inserts within 45s window -> collapsed into 1 single flush of exact quantity 150!
        for (int i = 0; i < 150; i++) {
            assertTrue(coalescer.recordBlockDelta("#hopper", chestLoc, Material.CHEST,
                    new ItemStack[0], new ItemStack[] { mockItem(Material.COBBLESTONE, 1, false) }));
        }
        assertEquals(0, emittedAfter.size(), "Must stay coalesced inside 45s window");

        // Advance past 45s window -> flushes as 1 batch with exact total 150 (64 + 64 + 22)
        clockMillis.addAndGet(46_000L);
        assertEquals(1, coalescer.flushExpired());
        assertEquals(1, emittedAfter.size());
        int totalLogged = 0;
        for (ItemStack s : emittedAfter.get(0)) {
            if (s != null) {
                totalLogged += s.getAmount();
            }
        }
        assertEquals(150, totalLogged, "Coalesced batch must preserve 100% exact item count");

        // Cancel-out test: +10 iron then -10 iron in same window -> 0 emitted batches!
        emittedAfter.clear();
        coalescer.recordBlockDelta("#dispenser", chestLoc, Material.DISPENSER,
                new ItemStack[0], new ItemStack[] { mockItem(Material.IRON_INGOT, 10, false) });
        coalescer.recordBlockDelta("#dispenser", chestLoc, Material.DISPENSER,
                new ItemStack[] { mockItem(Material.IRON_INGOT, 10, false) }, new ItemStack[0]);
        clockMillis.addAndGet(46_000L);
        coalescer.flushExpired();
        assertEquals(0, emittedAfter.size(), "Net-zero add/remove delta must cancel out completely");
    }

    @Test
    void hotMachineContainerPreservesValuableAndMetaItemsWhileSuppressingBulkCommodities() {
        AtomicLong clockMillis = new AtomicLong(1_750_000_000_000L);
        FarmControlConfig cfg = FarmControlConfig.defaults().toBuilder()
                .mode(FarmControlConfig.Mode.ENFORCE)
                .rule(RuleId.MACHINE_CONTAINER, new RuleConfig(Scope.POINT, 600, 2, Action.VALUABLE_ONLY, 300, 600, false, false))
                .build();
        FarmControlEngine engine = new FarmControlEngine(cfg, () -> clockMillis.get() / 1000L);
        MachineContainerCoalescer coalescer = new MachineContainerCoalescer(engine, clockMillis::get);

        List<ItemStack[]> emittedAfter = new ArrayList<>();
        coalescer.setSinks(null, (actor, uuid, type, loc, before, after) -> emittedAfter.add(after));

        World world = mockWorld("world");
        Location cartLoc = new Location(world, 20, 64, 20);
        UUID cartUuid = UUID.randomUUID();

        // First 2 batches (within burstAllow=2) log ordinary cobblestone 100% faithfully
        for (int b = 0; b < 2; b++) {
            coalescer.recordEntityDelta("#hopper", cartUuid, EntityType.HOPPER_MINECART, cartLoc,
                    new ItemStack[0], new ItemStack[] { mockItem(Material.COBBLESTONE, 5, false) });
            clockMillis.addAndGet(46_000L);
            coalescer.flushExpired();
        }
        assertEquals(2, emittedAfter.size());

        // 3rd batch: container is now HOT (VALUABLE_ONLY) -> plain cobblestone suppressed,
        // while DIAMOND and meta-bearing items are 100% preserved!
        emittedAfter.clear();
        coalescer.recordEntityDelta("#hopper", cartUuid, EntityType.HOPPER_MINECART, cartLoc,
                new ItemStack[0], new ItemStack[] {
                        mockItem(Material.COBBLESTONE, 64, false),
                        mockItem(Material.DIAMOND, 3, false),
                        mockItem(Material.PAPER, 1, true) // custom/renamed meta item
                });
        clockMillis.addAndGet(46_000L);
        coalescer.flushExpired();

        assertEquals(1, emittedAfter.size());
        List<Material> loggedMaterials = new ArrayList<>();
        for (ItemStack s : emittedAfter.get(0)) {
            if (s != null) {
                loggedMaterials.add(s.getType());
            }
        }
        assertFalse(loggedMaterials.contains(Material.COBBLESTONE), "Bulk commodity must be suppressed in hot VALUABLE_ONLY mode");
        assertTrue(loggedMaterials.contains(Material.DIAMOND), "Valuable material must NEVER be suppressed");
        assertTrue(loggedMaterials.contains(Material.PAPER), "Item with ItemMeta must NEVER be suppressed");
        assertTrue(coalescer.totalSuppressedItems() >= 64L);
    }

    @Test
    void fineGrainedMachineSwitchesBlockDisabledActors() {
        AtomicLong clockMillis = new AtomicLong(1_750_000_000_000L);
        FarmControlConfig cfg = FarmControlConfig.defaults(); // crafter=false, furnace=false, copper_golem=true, dispenser=true
        FarmControlEngine engine = new FarmControlEngine(cfg, () -> clockMillis.get() / 1000L);
        MachineContainerCoalescer coalescer = new MachineContainerCoalescer(engine, clockMillis::get);

        List<String> actors = new ArrayList<>();
        coalescer.setSinks((actor, loc, type, before, after) -> actors.add(actor), null);

        World world = mockWorld("world");
        Location loc = new Location(world, 5, 64, 5);
        ItemStack[] delta = new ItemStack[] { mockItem(Material.STICK, 4, false) };

        coalescer.recordBlockDelta("#crafter", loc, Material.CHEST, new ItemStack[0], delta);
        coalescer.recordBlockDelta("#furnace", loc, Material.FURNACE, new ItemStack[0], delta);
        coalescer.recordBlockDelta("#copper_golem", loc, Material.CHEST, new ItemStack[0], delta);
        coalescer.recordBlockDelta("#dispenser", loc, Material.DISPENSER, new ItemStack[0], delta);
        coalescer.flushAll();

        assertFalse(actors.contains("#crafter"));
        assertFalse(actors.contains("#furnace"));
        assertTrue(actors.contains("#copper_golem"));
        assertTrue(actors.contains("#dispenser"));
    }
    @Test
    void disabledMasterBypassesBlockAndEntityCoalescing() {
        var cfg = FarmControlConfig.defaults().toBuilder().enabled(false).build();
        var coalescer = new MachineContainerCoalescer(new FarmControlEngine(cfg), () -> 0L);
        Location loc = new Location(mockWorld("disabled"), 0, 0, 0);
        ItemStack[] items = {mockItem(Material.STONE, 1, false)};
        assertFalse(coalescer.recordBlockDelta("#hopper", loc, Material.CHEST, new ItemStack[0], items));
        assertFalse(coalescer.recordEntityDelta("#hopper", UUID.randomUUID(), EntityType.MINECART, loc, new ItemStack[0], items));
        assertEquals(0, coalescer.totalActiveBuckets());
    }

    @Test
    void boundaryFlushPreservesActorOrderAndDoesNotTouchNeighbor() {
        var cfg = FarmControlConfig.defaults().toBuilder().furnaceTransactions(true).crafterTransactions(true).build();
        var coalescer = new MachineContainerCoalescer(new FarmControlEngine(cfg), () -> 0L);
        Location loc = new Location(mockWorld("boundary"), -1, 64, 0);
        List<String> actors = new ArrayList<>();
        coalescer.setSinks((actor, where, type, before, after) -> actors.add(actor), null);
        ItemStack[] items = {mockItem(Material.STONE, 1, false)};
        for (String actor : List.of("#furnace", "#hopper", "#crafter")) {
            coalescer.recordBlockDelta(actor, loc, Material.CHEST, new ItemStack[0], items);
        }
        coalescer.recordBlockDelta("#hopper", loc.clone().add(1,0,0), Material.CHEST, new ItemStack[0], items);
        coalescer.flushBlockLocation(loc);
        assertEquals(List.of("#furnace", "#hopper", "#crafter"), actors);
        assertEquals(1, coalescer.activeBlockBucketCount());
        assertTrue(MachineContainerCoalescer.computeDeltas(items, items).isEmpty());
    }

    @Test
    void coalesceModeEmitsSingleX9999SummaryRowForBulkItemsWhileFlushingValuablesImmediately() {
        org.bukkit.configuration.file.YamlConfiguration yaml = new org.bukkit.configuration.file.YamlConfiguration();
        yaml.set("farm-control.mode", "enforce");
        yaml.set("farm-control.container-coalescing.enabled", true);
        yaml.set("farm-control.container-coalescing.window-seconds", 30);
        yaml.set("farm-control.container-coalescing.max-stack-per-batch", 512);
        yaml.set("farm-control.container-coalescing.hot-summary-max-amount", 9999);
        yaml.set("farm-control.rules.machine-container.burst-allow", 2);
        yaml.set("farm-control.rules.machine-container.action", "COALESCE");
        yaml.set("farm-control.rules.machine-container.sample-interval-seconds", 300);

        AtomicLong clockMs = new AtomicLong(1_750_000_000_000L);
        FarmControlConfig cfg = FarmControlConfig.fromYaml(yaml);
        FarmControlEngine engine = new FarmControlEngine(cfg, () -> clockMs.get() / 1000L);
        MachineContainerCoalescer coalescer = new MachineContainerCoalescer(engine, clockMs::get);

        List<ItemStack> emittedAdded = new ArrayList<>();
        coalescer.setSinks((actor, loc, type, before, after) -> {
            for (ItemStack s : after) {
                if (s != null) {
                    emittedAdded.add(s);
                }
            }
        }, null);

        World world = mockWorld("world");
        Location chest = new Location(world, 10, 64, 10);

        // Burn burst-allow=2 normal batches
        for (int i = 0; i < 2; i++) {
            coalescer.recordBlockDelta("#hopper", chest, Material.CHEST, new ItemStack[0], new ItemStack[] { mockItem(Material.ROTTEN_FLESH, 64, false) });
            clockMs.addAndGet(31_000L);
            coalescer.flushExpired();
        }
        emittedAdded.clear();

        // Now container is HOT under COALESCE!
        // Feed 10 batches of 1000 rotten flesh (= 10,000 total) + 1 unenchanted netherite sword
        coalescer.recordBlockDelta("#hopper", chest, Material.CHEST, new ItemStack[0],
                new ItemStack[] { mockItem(Material.ROTTEN_FLESH, 500, false), mockItem(Material.NETHERITE_SWORD, 1, false) });
        clockMs.addAndGet(31_000L);
        coalescer.flushExpired();

        // Netherite sword flushed IMMEDIATELY; 500 rotten flesh held in hot summary bucket (not yet 9999 or 300s)
        assertEquals(1, emittedAdded.size(), "Only the valuable netherite sword should flush immediately");
        assertEquals(Material.NETHERITE_SWORD, emittedAdded.get(0).getType());
        assertEquals(1, emittedAdded.get(0).getAmount());
        emittedAdded.clear();

        // Feed remaining 9499 rotten flesh across batches -> reaches 9999 -> emits 1 SINGLE row x9999!
        for (int b = 0; b < 19; b++) {
            int qty = (b == 18) ? 499 : 500;
            coalescer.recordBlockDelta("#hopper", chest, Material.CHEST, new ItemStack[0],
                    new ItemStack[] { mockItem(Material.ROTTEN_FLESH, qty, false) });
            clockMs.addAndGet(10_000L);
            if (b == 18) {
                clockMs.addAndGet(31_000L);
            }
            coalescer.flushExpired();
        }

        assertEquals(1, emittedAdded.size(), "9999 rotten flesh must consolidate into ONE single summary row");
        assertEquals(Material.ROTTEN_FLESH, emittedAdded.get(0).getType());
        assertEquals(9999, emittedAdded.get(0).getAmount());
    }

    @Test
    void expandedValuableTagsProtectGearTemplatesHeadsDiscsAndEmptyContainers() throws Exception {
        try (var in = getClass().getClassLoader().getResourceAsStream("config.yml")) {
            assertNotNull(in);
            var yaml = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
                    new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
            FarmControlConfig cfg = FarmControlConfig.fromYaml(yaml);
            assertEquals(Action.COALESCE, cfg.getRule(RuleId.MACHINE_CONTAINER).action());
            assertEquals(9999, cfg.getContainerCoalescingHotSummaryMaxAmount());

            // Category tags + expanded materials
            assertTrue(cfg.isValuableItemMaterial(Material.SHULKER_BOX));
            assertTrue(cfg.isValuableItemMaterial(Material.BUNDLE));
            assertTrue(cfg.isValuableItemMaterial(Material.NETHERITE_SWORD));
            assertTrue(cfg.isValuableItemMaterial(Material.DIAMOND_PICKAXE));
            assertTrue(cfg.isValuableItemMaterial(Material.NETHERITE_UPGRADE_SMITHING_TEMPLATE));
            assertTrue(cfg.isValuableItemMaterial(Material.DRAGON_HEAD));
            assertTrue(cfg.isValuableItemMaterial(Material.MUSIC_DISC_PIGSTEP));
            assertTrue(cfg.isValuableItemMaterial(Material.ANCIENT_DEBRIS));
            assertTrue(cfg.isValuableItemMaterial(Material.CONDUIT));
            assertTrue(cfg.isValuableItemMaterial(Material.ECHO_SHARD));
            assertTrue(cfg.isValuableItemMaterial(Material.OMINOUS_TRIAL_KEY));

            // Bulk commodities are NOT valuable
            assertFalse(cfg.isValuableItemMaterial(Material.COBBLESTONE));
            assertFalse(cfg.isValuableItemMaterial(Material.ROTTEN_FLESH));
            assertFalse(cfg.isValuableItemMaterial(Material.GOLD_NUGGET));
            assertFalse(cfg.isValuableItemMaterial(Material.BONE));
        }
    }

    @Test
    void boundaryDrainFindsHotOnlyBucketsAfterNormalWindowExpires() {
        var yaml = new org.bukkit.configuration.file.YamlConfiguration();
        yaml.set("farm-control.mode", "enforce");
        yaml.set("farm-control.container-coalescing.enabled", true);
        yaml.set("farm-control.container-coalescing.window-seconds", 30);
        yaml.set("farm-control.rules.machine-container.burst-allow", 2);
        yaml.set("farm-control.rules.machine-container.action", "COALESCE");
        yaml.set("farm-control.rules.machine-container.sample-interval-seconds", 300);
        var clock = new AtomicLong(1_750_000_000_000L);
        var engine = new FarmControlEngine(FarmControlConfig.fromYaml(yaml), () -> clock.get() / 1000L);
        var c = new MachineContainerCoalescer(engine, clock::get);
        var chest = new Location(mockWorld("boundary"), 20, 64, 20);
        var cart = UUID.randomUUID();
        var blocks = new ArrayList<Integer>();
        var entities = new ArrayList<Integer>();
        c.setSinks((a,l,t,b,v) -> blocks.add(v[0].getAmount()), (a,u,t,l,b,v) -> entities.add(v[0].getAmount()));
        for (int i = 0; i < 4; i++) {
            var items = new ItemStack[]{ mockItem(Material.COBBLESTONE, 64, false) };
            c.recordBlockDelta("#hopper", chest, Material.CHEST, new ItemStack[0], items);
            c.recordEntityDelta("#hopper", cart, EntityType.CHEST_MINECART, chest, new ItemStack[0], items);
            clock.addAndGet(31_000L);
            c.flushExpired();
        }
        assertTrue(c.activeBlockBucketCount() > 0 && c.activeEntityBucketCount() > 0);
        blocks.clear(); entities.clear();
        c.flushBlockLocation(chest);
        c.flushEntity(cart);
        c.flushBlockLocation(chest);
        c.flushEntity(cart);
        assertEquals(0, c.totalActiveBuckets());
        assertEquals(1, blocks.size());
        assertEquals(1, entities.size());
    }

    @Test
    void coalesceModeNeverDropsPartial7000OnIdleBoundaryOrShutdown() {
        org.bukkit.configuration.file.YamlConfiguration yaml = new org.bukkit.configuration.file.YamlConfiguration();
        yaml.set("farm-control.mode", "enforce");
        yaml.set("farm-control.container-coalescing.enabled", true);
        yaml.set("farm-control.container-coalescing.window-seconds", 30);
        yaml.set("farm-control.container-coalescing.max-stack-per-batch", 512);
        yaml.set("farm-control.container-coalescing.hot-summary-max-amount", 9999);
        yaml.set("farm-control.rules.machine-container.burst-allow", 2);
        yaml.set("farm-control.rules.machine-container.action", "COALESCE");
        yaml.set("farm-control.rules.machine-container.sample-interval-seconds", 300);

        AtomicLong clockMs = new AtomicLong(1_750_000_000_000L);
        FarmControlConfig cfg = FarmControlConfig.fromYaml(yaml);
        FarmControlEngine engine = new FarmControlEngine(cfg, () -> clockMs.get() / 1000L);
        MachineContainerCoalescer coalescer = new MachineContainerCoalescer(engine, clockMs::get);

        List<ItemStack> emittedAdded = new ArrayList<>();
        coalescer.setSinks((actor, loc, type, before, after) -> {
            for (ItemStack s : after) {
                if (s != null) {
                    emittedAdded.add(s);
                }
            }
        }, null);

        World world = mockWorld("world");
        Location chest = new Location(world, 20, 64, 20);
        // Prime hot state
        for (int i = 0; i < 2; i++) {
            coalescer.recordBlockDelta("#hopper", chest, Material.CHEST, new ItemStack[0], new ItemStack[] { mockItem(Material.COBBLESTONE, 64, false) });
            clockMs.addAndGet(31_000L);
            coalescer.flushExpired();
        }
        emittedAdded.clear();

        // Scenario A: Farm stops at 7000 (< 9999) -> held while active, then flushes 1 single row x7000 after 30s idle!
        for (int i = 0; i < 14; i++) {
            coalescer.recordBlockDelta("#hopper", chest, Material.CHEST, new ItemStack[0], new ItemStack[] { mockItem(Material.COBBLESTONE, 500, false) });
            clockMs.addAndGet(5_000L);
            coalescer.flushExpired();
        }
        assertTrue(emittedAdded.isEmpty(), "Hot bucket holds 7000 while farm is actively running");

        clockMs.addAndGet(31_000L); // 30s true idle (no new items)
        coalescer.flushExpired();
        assertEquals(1, emittedAdded.size(), "Stopped farm at 7000 must flush as 1 single row after idle");
        assertEquals(7000, emittedAdded.get(0).getAmount());
        emittedAdded.clear();

        // Scenario B: Player opens/breaks chest at 3500 -> boundary flush emits x3500 immediately!
        for (int i = 0; i < 7; i++) {
            coalescer.recordBlockDelta("#hopper", chest, Material.CHEST, new ItemStack[0], new ItemStack[] { mockItem(Material.COBBLESTONE, 500, false) });
        }
        coalescer.flushBlockLocation(chest);
        assertEquals(1, emittedAdded.size());
        assertEquals(3500, emittedAdded.get(0).getAmount());
        emittedAdded.clear();

        // Scenario C: Server shuts down at 2345 -> flushAll emits x2345 with zero loss!
        coalescer.recordBlockDelta("#hopper", chest, Material.CHEST, new ItemStack[0], new ItemStack[] { mockItem(Material.COBBLESTONE, 2345, false) });
        coalescer.flushAll();
        assertEquals(1, emittedAdded.size());
        assertEquals(2345, emittedAdded.get(0).getAmount());
    }

}
