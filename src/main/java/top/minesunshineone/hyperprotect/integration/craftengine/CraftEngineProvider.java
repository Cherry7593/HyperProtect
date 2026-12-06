package top.minesunshineone.hyperprotect.integration.craftengine;

import java.util.Set;

import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

/**
 * Pure Java/Bukkit integration boundary for CraftEngine.
 *
 * <p>MUST contain zero {@code net.momirealms.*} imports so HyperProtect loads and runs cleanly
 * with zero {@link NoClassDefFoundError} when CraftEngine is not installed.
 */
public interface CraftEngineProvider {

    boolean isAvailable();

    // --- Custom Items ---

    String getCustomItemId(ItemStack item);

    ItemStack buildCustomItem(String customId, int amount);

    boolean isCustomItemId(String id);

    // --- Custom Blocks ---

    boolean isCustomBlock(Block block);

    boolean isCustomBlockId(String id);

    /**
     * Returns the serialized CraftEngine block state string (e.g. {@code my:block[facing=north]})
     * if {@code block} is a CraftEngine custom block, or {@code null} otherwise.
     */
    String getCustomBlockStateString(Block block);

    /**
     * Resolves the client-visible Bukkit {@link BlockData} for rollback preview packets.
     */
    BlockData getCustomBlockBukkitData(String blockStateString, String blockId);

    boolean placeCustomBlock(Location location, String blockStateString, String blockId);

    /**
     * Removes a CraftEngine custom block at {@code block}. When {@code clearInventories} is true,
     * any attached {@code SimpleStorageBlockEntityController} inventory MUST be flushed and cleared
     * prior to removal so CraftEngine's {@code onRemove()} does not duplicate items on the ground.
     */
    boolean removeCustomBlock(Block block, boolean clearInventories);

    /**
     * Returns a snapshot of items inside a custom block's virtual storage controller, or {@code null}.
     */
    ItemStack[] getCustomBlockStorageContents(Block block);

    // --- Custom Furniture ---

    boolean isCustomFurnitureId(String id);

    boolean placeFurniture(Location location, String furnitureId, String variant, byte[] pdcBytes);

    /**
     * Removes matching CraftEngine furniture at {@code location} within the current chunk (Folia-safe).
     * When {@code clearInventories} is true, clears virtual storage/display items prior to removal.
     */
    boolean removeFurniture(Location location, String furnitureId, boolean clearInventories);

    boolean isFurnitureEntity(Entity entity);

    // --- Virtual Containers (Zero NMS) ---

    boolean isVirtualContainer(InventoryHolder holder);

    Location resolveContainerLocation(Inventory inventory);

    Inventory resolveBlockOrFurnitureInventory(Block block);

    /**
     * Marks a CraftEngine virtual storage block entity or furniture dirty for persistence without NMS.
     */
    void markContainerChanged(Block block, Inventory inventory);

    boolean hasDisplayFurniture(Block block);

    ItemStack getDisplayFurnitureItem(Block block);

    boolean setDisplayFurnitureItem(Block block, ItemStack item);

    // --- Localization & Completion ---

    CraftEngineLocaleSnapshot localeSnapshot();

    boolean isKnownLoadedId(String id);

    Set<String> loadedIds();

    default LoadedCounts loadedCounts() {
        return LoadedCounts.EMPTY;
    }

    void refreshLocaleSnapshot();

    record LoadedCounts(int items, int blocks, int furniture) {
        public static final LoadedCounts EMPTY = new LoadedCounts(0, 0, 0);

        public int total() {
            return items + blocks + furniture;
        }
    }
}
