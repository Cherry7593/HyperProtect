package top.minesunshineone.hyperprotect.integration.craftengine;

import java.util.Collections;
import java.util.Set;

import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

/**
 * Default no-op {@link CraftEngineProvider} active whenever CraftEngine is not installed or disabled.
 */
final class NoopCraftEngineProvider implements CraftEngineProvider {

    static final NoopCraftEngineProvider INSTANCE = new NoopCraftEngineProvider();

    private NoopCraftEngineProvider() {
    }

    @Override
    public boolean isAvailable() {
        return false;
    }

    @Override
    public String getCustomItemId(ItemStack item) {
        return null;
    }

    @Override
    public ItemStack buildCustomItem(String customId, int amount) {
        return null;
    }

    @Override
    public boolean isCustomItemId(String id) {
        return false;
    }

    @Override
    public boolean isCustomBlock(Block block) {
        return false;
    }

    @Override
    public boolean isCustomBlockId(String id) {
        return false;
    }

    @Override
    public String getCustomBlockStateString(Block block) {
        return null;
    }

    @Override
    public BlockData getCustomBlockBukkitData(String blockStateString, String blockId) {
        return null;
    }

    @Override
    public boolean placeCustomBlock(Location location, String blockStateString, String blockId) {
        return false;
    }

    @Override
    public boolean removeCustomBlock(Block block, boolean clearInventories) {
        return false;
    }

    @Override
    public ItemStack[] getCustomBlockStorageContents(Block block) {
        return null;
    }

    @Override
    public boolean isCustomFurnitureId(String id) {
        return false;
    }

    @Override
    public boolean placeFurniture(Location location, String furnitureId, String variant, byte[] pdcBytes) {
        return false;
    }

    @Override
    public boolean removeFurniture(Location location, String furnitureId, boolean clearInventories) {
        return false;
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
        return null;
    }

    @Override
    public void markContainerChanged(Block block, Inventory inventory) {
    }

    @Override
    public boolean hasDisplayFurniture(Block block) {
        return false;
    }

    @Override
    public ItemStack getDisplayFurnitureItem(Block block) {
        return null;
    }

    @Override
    public boolean setDisplayFurnitureItem(Block block, ItemStack item) {
        return false;
    }

    @Override
    public CraftEngineLocaleSnapshot localeSnapshot() {
        return CraftEngineLocaleSnapshot.EMPTY;
    }

    @Override
    public boolean isKnownLoadedId(String id) {
        return false;
    }

    @Override
    public Set<String> loadedIds() {
        return Collections.emptySet();
    }

    @Override
    public void refreshLocaleSnapshot() {
    }
}
