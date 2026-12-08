package net.coreprotect.listener.player;

import java.util.Arrays;
import java.util.Set;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.utility.HopperTransactionUtils;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.Validate;

public final class HopperPushListener {

    private HopperPushListener() {
        throw new IllegalStateException("Listener class");
    }

    static boolean shouldLogTransfer(String actor, Config config, FarmControlConfig farm, ItemStack item) {
        if (!config.CONTAINER_TRANSACTIONS) return false;
        if ("#crafter".equals(actor)) return farm.isCrafterTransactions();
        return config.HOPPER_TRANSACTIONS && farm.isHopperContainerTransfer()
                && (!config.HOPPER_FILTER_META || item.hasItemMeta());
    }

    static void processHopperPush(Location location, String user, InventoryHolder sourceHolder, InventoryHolder destinationHolder, ItemStack item) {
        if (location == null || location.getWorld() == null || sourceHolder == null || destinationHolder == null || item == null || item.getAmount() <= 0) {
            return;
        }

        Inventory destinationInventory = destinationHolder.getInventory();
        Location destinationLocation = destinationInventory.getLocation();
        if (destinationLocation == null) {
            destinationLocation = CraftEngineBridge.resolveContainerLocation(destinationInventory);
        }
        if (destinationLocation == null || destinationLocation.getWorld() == null) {
            return;
        }

        // Fix B12: check destination world config rather than source world config
        Config destConfig = Config.getConfig(destinationLocation.getWorld());
        boolean willLog = shouldLogTransfer(user, destConfig, FarmControlConfig.active(), item);

        if (!willLog && !HopperTransactionUtils.hasAnyTransaction()) {
            return;
        }

        String sourceTxId = (Validate.isContainer(sourceHolder) && Validate.isHopper(sourceHolder))
                ? HopperTransactionUtils.getTransactionId(location) : null;
        String destTxId = HopperTransactionUtils.getTransactionId(destinationLocation);

        // Fast short-circuit BEFORE cloning destination inventory while preserving active hasTransaction guards
        if (!willLog && (sourceTxId == null || !HopperTransactionUtils.hasTransaction(sourceTxId))
                && !HopperTransactionUtils.hasTransaction(destTxId)) {
            return;
        }

        String loggingChestId = HopperTransactionUtils.getHopperPushId(destinationLocation);
        Object[] lastAbort = ConfigHandler.hopperAbort.get(loggingChestId);
        ItemStack[] destinationContents = destinationInventory.getContents();
        if (lastAbort != null && ((Set<?>) lastAbort[0]).contains(item) && Arrays.equals(destinationContents, (ItemStack[]) lastAbort[1])) {
            return;
        }

        // Zero-clone canAdd check directly on destinationContents (eliminates full-box ItemStack.clone() per hopper push!)
        if (!ItemUtils.canAddContainer(destinationContents, item, destinationInventory.getMaxStackSize())) {
            ItemStack[] destinationSnapshot = ItemUtils.getContainerState(destinationContents);
            ConfigHandler.hopperAbort.put(loggingChestId, HopperTransactionUtils.createAbortState(lastAbort, destinationSnapshot, item.clone()));
            return;
        }

        ConfigHandler.hopperAbort.remove(loggingChestId);
        ItemStack movedItem = item.clone();

        if (sourceTxId != null) {
            HopperTransactionUtils.recordItemRemoved(sourceTxId, movedItem);
        }
        if (!willLog) {
            if (HopperTransactionUtils.hasTransaction(destTxId)) {
                HopperTransactionUtils.recordItemAdded(destTxId, movedItem);
            }
            return;
        }

        Material destinationType = InventoryChangeListener.resolveContainerType(destinationHolder);
        // C2a: skip full container deep-clone + Location clone when an identical capture is already pending
        // on this tick and no pending hopper-pull needs checkpoint reconciliation at this location.
        if (ContainerCapture.isDuplicatePending(user, destinationType, destinationLocation, null)
                && !HopperPullListener.hasPendingPull(destinationLocation)) {
            return;
        }

        ItemStack[] destinationContainer = ItemUtils.getContainerState(destinationContents);
        HopperPullListener.flushPendingPull(destinationLocation, destinationContainer);

        ContainerCapture.begin(user, destinationType, destinationLocation.clone(), destinationInventory, destinationContainer, null);
    }
}
