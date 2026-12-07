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
