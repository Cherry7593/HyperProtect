package top.minesunshineone.hyperprotect.integration.craftengine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.coreprotect.command.TabHandler;
import net.coreprotect.command.parser.MaterialParser;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.rollback.RollbackBlockHandler;
import net.coreprotect.database.rollback.RollbackCounters;
import net.coreprotect.database.rollback.RollbackUtil;
import net.coreprotect.language.LanguageService;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.model.PendingBlockChange;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.item.ItemTransactionActions;
import net.coreprotect.utility.Chat;

/**
 * Integration tests driven by a Fake {@link CraftEngineProvider} verifying localization,
 * Chinese alias search, {@link MaterialParser}, {@link TabHandler}, custom block/furniture
 * rollback, and virtual container/display slot replay without CraftEngine runtime.
 */
class CraftEngineIntegrationTest {

    private FakeCraftEngineProvider fake;
    private boolean previousHoverEvents;

    @BeforeEach
    void setUp() {
        previousHoverEvents = Config.getGlobal().HOVER_EVENTS;
        Config.getGlobal().HOVER_EVENTS = true;
        ConfigHandler.materials.clear();
        ConfigHandler.materialsReversed.clear();

        fake = new FakeCraftEngineProvider();
        CraftEngineBridge.setProviderForTest(fake);
        LanguageService.loadLocal(null, "zh_CN", null);
    }

    @AfterEach
    void tearDown() {
        CraftEngineBridge.resetForTest();
        TabHandler.setMaterialsForTest(null);
        Config.getGlobal().HOVER_EVENTS = previousHoverEvents;
        LanguageService.loadLocal(null, "en", null);
        ConfigHandler.materials.clear();
        ConfigHandler.materialsReversed.clear();
    }

    @Test
    void localizedNamesSupportsClientKeyServerOnlyUnknownAndReverseAlias() {
        // 1. Item with client resource pack translation key -> native TRANSLATE tag + merged hover
        String rubyTag = LocalizedNames.formatMaterialComponent("my:ruby_sword", "Sharpness V", true);
        assertTrue(rubyTag.contains(Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_TRANSLATE + "|item.my.ruby_sword|红宝石剑|"),
                "Expected TRANSLATE tag with client key and zh fallback, got: " + rubyTag);
        assertTrue(rubyTag.contains("my:ruby_sword"));
        assertTrue(rubyTag.contains("Sharpness V"));

        // 2. Item with server l10n / plain Chinese name only (no client key) -> POPUP with zh display & ID hover
        String wandTag = LocalizedNames.formatMaterialComponent("my:magic_wand", null, true);
        assertTrue(wandTag.contains(Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_POPUP + "|"),
                "Expected POPUP tag for server-only Chinese name, got: " + wandTag);
        assertTrue(wandTag.contains("魔法杖"));
        assertTrue(wandTag.contains("my:magic_wand"));

        // 3. Unknown custom namespace ID -> plain custom ID preserved
        assertEquals("other:mystery_item", LocalizedNames.formatMaterialComponent("other:mystery_item", null, true));

        // 4. Plain localized formatting in Chinese mode
        assertEquals("红宝石剑", LocalizedNames.formatMaterialPlain("my:ruby_sword"));
        assertEquals("樱花椅", LocalizedNames.formatMaterialPlain("my:sakura_chair"));

        // 5. Reverse Chinese alias search
        assertEquals("my:ruby_sword", LocalizedNames.resolveMaterialAlias("红宝石剑"));
        assertEquals("my:sakura_chair", LocalizedNames.resolveMaterialAlias("樱花椅"));
        assertEquals("my:ruby_ore", LocalizedNames.resolveMaterialAlias("红宝石矿"));
        assertEquals("minecraft:diamond_sword", LocalizedNames.resolveMaterialAlias("钻石剑"));
    }

    @Test
    void materialParserResolvesCraftEngineIdsChineseAliasesAndHistoricalDbIds() {
        CommandSender sender = mock(CommandSender.class);

        // Include by namespace:id and by Chinese alias
        List<Object> includeResult = MaterialParser.parseRestricted(
                sender,
                new String[] { "l", "a:container", "i:红宝石剑,my:ruby_ore" },
                List.of(LookupActions.CONTAINER));
        assertNotNull(includeResult);
        assertEquals(List.of("my:ruby_sword", "my:ruby_ore"), includeResult);

        // Exclude by furniture Chinese alias and direct ID
        Map<Object, Boolean> excludeResult = MaterialParser.parseExcluded(
                sender,
                new String[] { "l", "e:樱花椅,my:magic_wand" },
                List.of(LookupActions.BLOCK_BREAK));
        assertNotNull(excludeResult);
        assertTrue(excludeResult.containsKey("my:sakura_chair"));
        assertTrue(excludeResult.containsKey("my:magic_wand"));

        // Historical ID present in co_material_map (not currently loaded in CE)
        ConfigHandler.materials.put("legacy:retired_relic", 9001);
        ConfigHandler.materialsReversed.put(9001, "legacy:retired_relic");
        assertTrue(CraftEngineBridge.isKnownId("legacy:retired_relic"));
        assertTrue(MaterialParser.isBlockOrEntity("legacy:retired_relic"));
        assertTrue(MaterialParser.isBlockOrEntity("红宝石剑"));

        List<Object> historicalInclude = MaterialParser.parseRestricted(
                sender,
                new String[] { "l", "i:legacy:retired_relic" },
                List.of(LookupActions.BLOCK_BREAK));
        assertEquals(List.of("legacy:retired_relic"), historicalInclude);
    }

    @Test
    void tabHandlerCompletesCraftEngineIdsAndChineseNames() {
        TabHandler.setMaterialsForTest(List.of("stone", "oak_stairs", "diamond_sword", "#container"));
        TabHandler handler = new TabHandler();
        Player player = mock(Player.class);
        Command cmd = mock(Command.class);
        when(player.hasPermission("coreprotect.lookup")).thenReturn(true);

        List<String> idMatches = handler.onTabComplete(player, cmd, "co", new String[] { "l", "i:my:ruby" });
        assertNotNull(idMatches);
        assertTrue(idMatches.contains("i:my:ruby_sword"));
        assertTrue(idMatches.contains("i:my:ruby_ore"));

        // Spaced parameter: /co l i: my:ruby -> must NOT double-prefix with my:my:
        List<String> spacedMatches = handler.onTabComplete(player, cmd, "co", new String[] { "l", "i:", "my:ruby" });
        assertNotNull(spacedMatches);
        assertTrue(spacedMatches.contains("my:ruby_sword"));
        assertFalse(spacedMatches.contains("my:my:ruby_sword"));

        // Chinese mode tab completion
        List<String> zhMatches = handler.onTabComplete(player, cmd, "co", new String[] { "l", "i:红" });
        assertNotNull(zhMatches);
        assertTrue(zhMatches.contains("i:红宝石剑"));
        assertTrue(zhMatches.contains("i:红宝石矿"));
    }

    @Test
    void rollbackBlockHandlerRestoresAndRemovesCustomBlocksWithInventoryClearing() {
        World world = mock(World.class);
        Block block = mock(Block.class);
        Location loc = new Location(world, 12, 64, -8);
        when(block.getLocation()).thenReturn(loc);
        when(block.getWorld()).thenReturn(world);
        when(block.getType()).thenReturn(Material.NOTE_BLOCK);

        int customTypeId = 7001;
        ConfigHandler.materials.put("my:ruby_ore", customTypeId);
        ConfigHandler.materialsReversed.put(customTypeId, "my:ruby_ore");

        Map<Block, PendingBlockChange> chunkChanges = new LinkedHashMap<>();
        RollbackCounters counters = new RollbackCounters();

        // 1. Restore custom block with state properties
        boolean restored = RollbackBlockHandler.processBlockChange(
                world, block, new Object[14], 0, true, chunkChanges, true,
                null, Material.AIR, null, counters, null, Material.AIR, true, null,
                null, null, "Alice", null, 12, 64, -8, customTypeId, 0, 0, 1, "my:ruby_ore[lit=true]");
        assertTrue(restored);
        assertEquals("my:ruby_ore[lit=true]", fake.lastPlacedBlockState);
        assertEquals("my:ruby_ore", fake.lastPlacedBlockId);

        // 2. Remove existing custom block during rollback (must pass clearInventories=true to prevent dupe drops!)
        fake.customBlockPresent = true;
        boolean removed = RollbackBlockHandler.processBlockChange(
                world, block, new Object[14], 0, true, chunkChanges, true,
                null, Material.NOTE_BLOCK, null, counters, null, Material.NOTE_BLOCK, true, null,
                null, null, "Alice", Material.AIR, 12, 64, -8, 0, 0, 1, 1, "");
        assertTrue(removed);
        assertTrue(fake.lastRemoveBlockClearedInventory, "Removing custom storage block MUST clear inventories before CE removal");
    }

    @Test
    void foreignFurnitureOnlySucceedsAfterOwningRegionActuallyAppliesIt() {
        World world = mock(World.class);
        String marker = CraftEngineFurnitureData.encode("my:chair", "floor", 18.5, 70, -3.5, 0f, 0f);
        var plugin = mock(net.coreprotect.CoreProtect.class);
        var callback = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        var owner = new java.util.concurrent.atomic.AtomicBoolean();
        var admitted = new java.util.concurrent.atomic.AtomicBoolean(true);
        try (var regions = org.mockito.Mockito.mockStatic(net.coreprotect.utility.WorldUtils.class);
                var core = org.mockito.Mockito.mockStatic(net.coreprotect.CoreProtect.class);
                var scheduler = org.mockito.Mockito.mockStatic(net.coreprotect.thread.Scheduler.class)) {
            core.when(net.coreprotect.CoreProtect::getInstance).thenReturn(plugin);
            regions.when(() -> net.coreprotect.utility.WorldUtils.ownsBlock(world, 18, -4)).thenAnswer(i -> owner.get());
            scheduler.when(() -> net.coreprotect.thread.Scheduler.scheduleSyncDelayedTask(org.mockito.Mockito.eq(plugin),
                    org.mockito.Mockito.any(Runnable.class), org.mockito.Mockito.any(Runnable.class),
                    org.mockito.Mockito.any(Location.class), org.mockito.Mockito.eq(0)))
                    .thenAnswer(i -> { callback.set(i.getArgument(1)); return null; });
            for (int pass = 0; pass < 3; pass++) {
                owner.set(false);
                var change = CraftEngineFurnitureRollback.applyAsync(world, marker, null, false, false, admitted::get);
                assertFalse(change.isDone(), "Scheduling alone must not publish a rollback marker");
                owner.set(true);
                when(world.isChunkLoaded(1, -1)).thenReturn(pass != 0);
                admitted.set(pass != 1);
                callback.getAndSet(null).run();
                assertEquals(pass == 2, change.join());
                assertEquals(pass == 2 ? "my:chair" : null, fake.lastPlacedFurnitureId);
            }
        }
    }

    @Test
    void furnitureRollbackRestoresPdcAndRemovesWithInventoryClearing() {
        World world = mock(World.class);
        String marker = CraftEngineFurnitureData.encode("my:sakura_chair", "floor", 5.5, 70.0, -3.5, 90.0f, 12.5f);
        byte[] pdc = new byte[] { 1, 2, 3, 4, 5 };
        List<Object> meta = CraftEngineFurnitureData.wrapPdcMeta(pdc);

        assertTrue(CraftEngineFurnitureRollback.apply(world, marker, meta, false, true));
        assertEquals("my:sakura_chair", fake.lastPlacedFurnitureId);
        assertEquals("floor", fake.lastPlacedFurnitureVariant);
        assertArrayEquals(pdc, fake.lastPlacedFurniturePdc);
        assertEquals(90.0f, fake.lastPlacedFurnitureLoc.getYaw(), 1e-6f);
        assertEquals(12.5f, fake.lastPlacedFurnitureLoc.getPitch(), 1e-6f);

        assertTrue(CraftEngineFurnitureRollback.apply(world, marker, null, true, true));
        assertEquals("my:sakura_chair", fake.lastRemovedFurnitureId);
        assertTrue(fake.lastRemovedFurnitureClearedInv);
    }

    @Test
    void rollbackUtilResolvesVirtualStorageAndDisplayFurnitureTargetsAndCustomItems() {
        World world = mock(World.class);
        Block block = mock(Block.class);
        when(block.getWorld()).thenReturn(world);
        when(block.getType()).thenReturn(Material.BARRIER);

        Inventory fakeVirtualInv = mock(Inventory.class);
        fake.virtualBlockInventory = fakeVirtualInv;

        ItemStack sample = mock(ItemStack.class);
        when(sample.getType()).thenReturn(Material.PAPER);
        when(sample.getAmount()).thenReturn(1);

        RollbackUtil.ContainerItem dummyItem = RollbackUtil.decodeContainerItem(sample, null);
        RollbackUtil.ContainerTarget resolved = RollbackUtil.resolveContainer(block, dummyItem);
        assertNotNull(resolved);
        assertTrue(resolved.isCraftEngine());
        assertSame(fakeVirtualInv, resolved.container());

        // Display furniture fallback when block has no SimpleStorage inventory
        fake.virtualBlockInventory = null;
        fake.hasDisplayFurniture = true;
        fake.displayItem = null;
        RollbackUtil.ContainerTarget displayTarget = RollbackUtil.resolveContainer(block, dummyItem);
        assertNotNull(displayTarget);
        assertTrue(displayTarget.isCraftEngine());

        ItemStack sword = mock(ItemStack.class);
        when(sword.getType()).thenReturn(Material.PAPER);
        when(sword.getAmount()).thenReturn(1);
        when(sword.clone()).thenReturn(sword);

        RollbackUtil.ContainerReplayResult addResult = RollbackUtil.replayContainerItems(
                displayTarget.type(), displayTarget.container(), 0, sword, ItemTransactionActions.ADD);
        assertTrue(addResult.applied());
        assertSame(sword, fake.displayItem);

        // Fallback buildCustomItem when hp:raw_item is absent
        int customItemTypeId = 8001;
        ConfigHandler.materials.put("my:ruby_sword", customItemTypeId);
        ConfigHandler.materialsReversed.put(customItemTypeId, "my:ruby_sword");
        fake.builtCustomItem = sword;

        RollbackUtil.ContainerItem decoded = RollbackUtil.decodeContainerItem(customItemTypeId, 1, null);
        assertNotNull(decoded);
        assertSame(sword, decoded.stack());
        assertNull(fake.lastBuiltCustomItemError);
    }

    private static final class FakeCraftEngineProvider implements CraftEngineProvider {

        private final CraftEngineLocaleSnapshot snapshot = CraftEngineLocaleSnapshot.builder()
                .putClientKey("my:ruby_sword", "item.my.ruby_sword")
                .putChineseName("my:ruby_sword", "<gold>红宝石剑")
                .putChineseName("my:magic_wand", "魔法杖")
                .putClientKey("my:ruby_ore", "block.my.ruby_ore")
                .putChineseName("my:ruby_ore", "红宝石矿")
                .putClientKey("my:sakura_chair", "furniture.my.sakura_chair")
                .putChineseName("my:sakura_chair", "樱花椅")
                .build();

        private final Map<String, Boolean> customBlocks = new HashMap<>(Map.of("my:ruby_ore", true));
        private final Map<String, Boolean> customFurniture = new HashMap<>(Map.of("my:sakura_chair", true));

        boolean customBlockPresent;
        String lastPlacedBlockState;
        String lastPlacedBlockId;
        boolean lastRemoveBlockClearedInventory;

        String lastPlacedFurnitureId;
        String lastPlacedFurnitureVariant;
        byte[] lastPlacedFurniturePdc;
        Location lastPlacedFurnitureLoc;
        String lastRemovedFurnitureId;
        boolean lastRemovedFurnitureClearedInv;

        Inventory virtualBlockInventory;
        boolean hasDisplayFurniture;
        ItemStack displayItem;
        ItemStack builtCustomItem;
        String lastBuiltCustomItemError;

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public String getCustomItemId(ItemStack item) {
            return null;
        }

        @Override
        public ItemStack buildCustomItem(String customId, int amount) {
            if ("my:ruby_sword".equals(customId)) {
                return builtCustomItem;
            }
            lastBuiltCustomItemError = customId;
            return null;
        }

        @Override
        public boolean isCustomItemId(String id) {
            return "my:ruby_sword".equals(id) || "my:magic_wand".equals(id);
        }

        @Override
        public boolean isCustomBlock(Block block) {
            return customBlockPresent;
        }

        @Override
        public boolean isCustomBlockId(String id) {
            return id != null && customBlocks.containsKey(id.toLowerCase(Locale.ROOT));
        }

        @Override
        public String getCustomBlockStateString(Block block) {
            return customBlockPresent ? "my:ruby_ore[lit=true]" : null;
        }

        @Override
        public BlockData getCustomBlockBukkitData(String blockStateString, String blockId) {
            return null;
        }

        @Override
        public boolean placeCustomBlock(Location location, String blockStateString, String blockId) {
            lastPlacedBlockState = blockStateString;
            lastPlacedBlockId = blockId;
            return true;
        }

        @Override
        public boolean removeCustomBlock(Block block, boolean clearInventories) {
            lastRemoveBlockClearedInventory = clearInventories;
            customBlockPresent = false;
            return true;
        }

        @Override
        public ItemStack[] getCustomBlockStorageContents(Block block) {
            return null;
        }

        @Override
        public boolean isCustomFurnitureId(String id) {
            return id != null && customFurniture.containsKey(id.toLowerCase(Locale.ROOT));
        }

        @Override
        public boolean placeFurniture(Location location, String furnitureId, String variant, byte[] pdcBytes) {
            lastPlacedFurnitureLoc = location;
            lastPlacedFurnitureId = furnitureId;
            lastPlacedFurnitureVariant = variant;
            lastPlacedFurniturePdc = pdcBytes;
            return true;
        }

        @Override
        public boolean removeFurniture(Location location, String furnitureId, boolean clearInventories) {
            lastRemovedFurnitureId = furnitureId;
            lastRemovedFurnitureClearedInv = clearInventories;
            return true;
        }

        @Override
        public boolean isFurnitureEntity(Entity entity) {
            return false;
        }

        @Override
        public boolean isVirtualContainer(InventoryHolder holder) {
            return false;
        }

        @Override
        public Location resolveContainerLocation(Inventory inventory) {
            return null;
        }

        @Override
        public Inventory resolveBlockOrFurnitureInventory(Block block) {
            return virtualBlockInventory;
        }

        @Override
        public void markContainerChanged(Block block, Inventory inventory) {
        }

        @Override
        public boolean hasDisplayFurniture(Block block) {
            return hasDisplayFurniture;
        }

        @Override
        public ItemStack getDisplayFurnitureItem(Block block) {
            return displayItem;
        }

        @Override
        public boolean setDisplayFurnitureItem(Block block, ItemStack item) {
            displayItem = item;
            return true;
        }

        @Override
        public CraftEngineLocaleSnapshot localeSnapshot() {
            return snapshot;
        }

        @Override
        public boolean isKnownLoadedId(String id) {
            return snapshot.containsLoadedId(id);
        }

        @Override
        public Set<String> loadedIds() {
            return snapshot.loadedIds();
        }

        @Override
        public void refreshLocaleSnapshot() {
        }
    }
}
