package top.minesunshineone.hyperprotect.integration.craftengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.UUID;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Entity;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies zero-error soft-dependency isolation when CraftEngine is absent.
 */
class CraftEngineSoftDependTest {

    @BeforeEach
    void resetBefore() {
        CraftEngineBridge.resetForTest();
    }

    @AfterEach
    void resetAfter() {
        CraftEngineBridge.resetForTest();
    }

    @Test
    void bridgeOperatesSafelyAsNoopWithoutCraftEngineInstalled() {
        Block block = mock(Block.class);
        Entity entity = mock(Entity.class);
        Inventory inventory = mock(Inventory.class);
        InventoryHolder holder = mock(InventoryHolder.class);
        ItemStack stack = mock(ItemStack.class);
        World world = mock(World.class);
        Location location = new Location(world, 10, 64, -20);

        assertFalse(CraftEngineBridge.isAvailable());
        assertNull(CraftEngineBridge.getCustomItemId(stack));
        assertNull(CraftEngineBridge.buildCustomItem("my:ruby_sword", 1));
        assertFalse(CraftEngineBridge.isCustomItemId("my:ruby_sword"));

        assertFalse(CraftEngineBridge.isCustomBlock(block));
        assertFalse(CraftEngineBridge.isCustomBlockId("my:ruby_ore"));
        assertNull(CraftEngineBridge.getCustomBlockStateString(block));
        assertNull(CraftEngineBridge.getCustomBlockBukkitData("my:ruby_ore[lit=true]", "my:ruby_ore"));
        assertFalse(CraftEngineBridge.placeCustomBlock(location, "my:ruby_ore", "my:ruby_ore"));
        assertFalse(CraftEngineBridge.removeCustomBlock(block, true));
        assertNull(CraftEngineBridge.getCustomBlockStorageContents(block));

        assertFalse(CraftEngineBridge.isCustomFurnitureId("my:chair"));
        assertFalse(CraftEngineBridge.placeFurniture(location, "my:chair", "default", null));
        assertFalse(CraftEngineBridge.removeFurniture(location, "my:chair", true));
        assertFalse(CraftEngineBridge.isFurnitureEntity(entity));

        assertFalse(CraftEngineBridge.isVirtualContainer(holder));
        assertNull(CraftEngineBridge.resolveContainerLocation(inventory));
        assertNull(CraftEngineBridge.resolveBlockOrFurnitureInventory(block));
        CraftEngineBridge.markContainerChanged(block, inventory);
        assertFalse(CraftEngineBridge.hasDisplayFurniture(block));
        assertNull(CraftEngineBridge.getDisplayFurnitureItem(block));
        assertFalse(CraftEngineBridge.setDisplayFurnitureItem(block, stack));

        assertSame(CraftEngineLocaleSnapshot.EMPTY, CraftEngineBridge.localeSnapshot());
        assertNull(CraftEngineBridge.getClientTranslationKey("my:ruby_sword"));
        assertNull(CraftEngineBridge.getChineseName("my:ruby_sword"));
        assertNull(CraftEngineBridge.resolveChineseAlias("红宝石剑"));
        assertTrue(CraftEngineBridge.loadedIds().isEmpty());
        assertTrue(CraftEngineBridge.loadedChineseNames().isEmpty());
        assertFalse(CraftEngineBridge.isKnownId("my:unregistered_id"));
        assertFalse(CraftEngineBridge.isKnownId("minecraft:stone"));
    }

    @Test
    void inspectWindowAndReplacedStateHandoffWorkWithoutCraftEngine() {
        UUID playerId = UUID.randomUUID();
        assertFalse(CraftEngineBridge.isWithinRecentInspectWindow(playerId));

        CraftEngineBridge.markRecentInspect(playerId);
        assertTrue(CraftEngineBridge.isWithinRecentInspectWindow(playerId));

        CraftEngineBridge.clearRecentInspect(playerId);
        assertFalse(CraftEngineBridge.isWithinRecentInspectWindow(playerId));

        World world = mock(World.class);
        UUID worldId = UUID.randomUUID();
        org.mockito.Mockito.when(world.getUID()).thenReturn(worldId);
        Location loc = new Location(world, 5, 70, 12);
        BlockState state = mock(BlockState.class);

        CraftEngineBridge.recordReplacedBlockState(loc, state);
        BlockState consumed = CraftEngineBridge.consumeReplacedBlockState(new Location(world, 5, 70, 12));
        assertSame(state, consumed);
        assertNull(CraftEngineBridge.consumeReplacedBlockState(loc));
    }

    @Test
    void localeSnapshotStripsFormattingAndDetectsAmbiguousAliases() {
        assertEquals("红宝石剑", CraftEngineLocaleSnapshot.stripFormatting("<!i><#ff2244><bold>红宝石剑</bold>"));
        assertEquals("樱花椅", CraftEngineLocaleSnapshot.stripFormatting("§x§f§f§a§a§c§c§l樱花椅§r"));
        assertNull(CraftEngineLocaleSnapshot.stripFormatting("<gold>   </gold>"));

        CraftEngineLocaleSnapshot snapshot = CraftEngineLocaleSnapshot.builder()
                .putClientKey("my:ruby_sword", "item.my.ruby_sword")
                .putChineseName("my:ruby_sword", "<red>红宝石剑")
                .putChineseName("pack1:shared_chair", "木椅")
                .putChineseName("pack2:shared_chair", "木椅")
                .build();

        assertEquals("item.my.ruby_sword", snapshot.getClientTranslationKey("MY:RUBY_SWORD"));
        assertEquals("红宝石剑", snapshot.getChineseName("my:ruby_sword"));
        assertEquals("my:ruby_sword", snapshot.resolveChineseAlias(" 红宝石剑 "));
        // Ambiguous alias must not falsely map to either ID
        assertNull(snapshot.resolveChineseAlias("木椅"));
        assertTrue(snapshot.chineseNames().contains("红宝石剑"));
        assertFalse(snapshot.chineseNames().contains("木椅"));
        assertNotNull(snapshot.loadedIds());
        assertEquals(3, snapshot.loadedIds().size());
    }
}
