package net.coreprotect.utility;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.bukkit.entity.ChestedHorse;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Llama;
import org.bukkit.inventory.AbstractHorseInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.LlamaInventory;

public final class HorseContainerUtils {

    private HorseContainerUtils() {
        throw new IllegalStateException("Utility class");
    }

    public static boolean isHorseContainer(EntityType type) {
        return type == EntityType.DONKEY || type == EntityType.MULE || type == EntityType.LLAMA || type == EntityType.TRADER_LLAMA;
    }

    // Chest storage has three rows. Depending on the platform/version, getContents()
    // prefixes it with zero, one (saddle), or two (saddle and body) equipment slots.
    private static int storageOffset(int size) {
        return size % 3;
    }

    public static int getViewSize(Inventory inventory) {
        // The horse GUI retains both equipment slots even if getSize() omits them.
        return inventory.getSize() - storageOffset(inventory.getSize()) + 2;
    }

    public static ItemStack[] normalizeContents(EntityType type, ItemStack[] contents) {
        if (!isHorseContainer(type)) {
            return ItemUtils.getContainerState(contents);
        }
        int offset = storageOffset(contents.length);
        ItemStack[] normalized = new ItemStack[contents.length - offset + 2];
        System.arraycopy(contents, 0, normalized, 0, offset);
        System.arraycopy(contents, offset, normalized, 2, contents.length - offset);
        return ItemUtils.getContainerState(normalized);
    }

    // Snapshots always use saddle/decor at 0/1 and storage from 2, independent
    // of the native inventory layout. Read separate equipment through its API.
    public static ItemStack[] getContents(Entity entity, ItemStack[] contents) {
        ItemStack[] snapshot = normalizeContents(entity.getType(), contents);
        if (entity instanceof ChestedHorse) {
            AbstractHorseInventory inventory = ((ChestedHorse) entity).getInventory();
            if (inventory instanceof LlamaInventory) {
                snapshot[1] = copyItem(((LlamaInventory) inventory).getDecor());
            }
            else {
                snapshot[0] = copyItem(inventory.getSaddle());
            }
        }
        return snapshot;
    }

    public static ItemStack[] replaySnapshot(Entity entity, Inventory inventory) {
        return isHorseContainer(entity.getType()) ? getContents(entity, inventory.getContents()) : ItemUtils.getContainerState(inventory.getStorageContents());
    }

    public static void setContents(Entity entity, ItemStack[] contents) {
        Inventory inventory = ((InventoryHolder) entity).getInventory();
        if (!(entity instanceof ChestedHorse)) {
            inventory.setContents(ItemUtils.getContainerState(contents));
            return;
        }

        ItemStack[] nativeContents = inventory.getContents();
        int offset = storageOffset(nativeContents.length);
        if (contents.length != nativeContents.length - offset + 2) {
            throw new IllegalArgumentException("Horse container storage size changed");
        }
        System.arraycopy(contents, 2, nativeContents, offset, contents.length - 2);
        inventory.setContents(ItemUtils.getContainerState(nativeContents));
        AbstractHorseInventory horseInventory = ((ChestedHorse) entity).getInventory();
        if (horseInventory instanceof LlamaInventory) {
            ((LlamaInventory) horseInventory).setDecor(copyItem(contents[1]));
        }
        else {
            horseInventory.setSaddle(copyItem(contents[0]));
        }
    }

    // Kill payload slots 0..10 are the legacy living-entity fields, not placed-entity state.
    private static final int KILL_EXTENSION = 11;
    private static final String INVENTORY_V1 = "horse_inventory_v1";

    public static Map<String, Object> encodeKillInventory(ItemStack[] normalized) {
        List<Object> slots = new ArrayList<>(normalized.length);
        for (ItemStack stack : normalized) {
            slots.add(stack == null || BlockUtils.isAir(stack.getType()) ? null : stack.serializeAsBytes());
        }
        return Map.of(INVENTORY_V1, slots);
    }

    public static ItemStack[] decodeKillInventory(List<?> kill) {
        if (kill == null || kill.size() <= KILL_EXTENSION || !(kill.get(KILL_EXTENSION) instanceof Map<?, ?> extension)
                || !(extension.get(INVENTORY_V1) instanceof List<?> slots)
                || slots.size() < 2 || slots.size() > 17 || (slots.size() - 2) % 3 != 0) return null;
        ItemStack[] contents = new ItemStack[slots.size()];
        for (int i = 0; i < contents.length; i++) {
            Object slot = slots.get(i);
            if (slot == null) continue;
            if (!(slot instanceof byte[] bytes) || bytes.length == 0) return null;
            contents[i] = ItemStack.deserializeBytes(bytes);
        }
        return contents;
    }

    public static void restoreKillInventory(ChestedHorse horse, ItemStack[] contents) {
        int columns = (contents.length - 2) / 3;
        // Llama chest capacity depends on strength; a newly spawned llama can differ.
        if (horse instanceof Llama llama && columns > 0 && llama.getStrength() != columns) {
            horse.setCarryingChest(false);
            llama.setStrength(columns);
        }
        horse.setCarryingChest(columns > 0);
        setContents(horse, contents);
    }

    private static ItemStack copyItem(ItemStack item) {
        return item == null ? null : item.clone();
    }
}
