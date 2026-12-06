package net.coreprotect.listener.player;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.bukkit.block.Crafter;
import org.bukkit.block.Dropper;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

import net.coreprotect.config.Config;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;

class TransferAttributionTest {
    @Test
    void distinguishPushingFromPullingOutOfTheSameSource() {
        Inventory source = mock(Inventory.class), destination = mock(Inventory.class);
        ItemStack item = mock(ItemStack.class);
        var push = new InventoryMoveItemEvent(source, item, destination, true);
        var pull = new InventoryMoveItemEvent(source, item, destination, false);
        var crafter = mock(Crafter.class);
        var dropper = mock(Dropper.class);
        assertEquals("#crafter", InventoryChangeListener.transferActor(push, crafter));
        assertEquals("#hopper", InventoryChangeListener.transferActor(pull, crafter));
        assertEquals("#dropper", InventoryChangeListener.transferActor(push, dropper));
        assertEquals("#hopper", InventoryChangeListener.transferActor(pull, dropper));
    }

    @Test
    void crafterOutputIsNotHopperTrafficEvenWhenItHasNoMetadata() {
        var config = new Config();
        config.CONTAINER_TRANSACTIONS = config.HOPPER_FILTER_META = true;
        config.HOPPER_TRANSACTIONS = false;
        var farm = mock(FarmControlConfig.class);
        when(farm.isCrafterTransactions()).thenReturn(true);
        when(farm.isHopperContainerTransfer()).thenReturn(true);
        var item = mock(ItemStack.class);
        assertTrue(HopperPushListener.shouldLogTransfer("#crafter", config, farm, item));
        assertFalse(HopperPushListener.shouldLogTransfer("#hopper", config, farm, item));
        config.HOPPER_TRANSACTIONS = true;
        assertFalse(HopperPushListener.shouldLogTransfer("#hopper", config, farm, item));
        when(item.hasItemMeta()).thenReturn(true);
        assertTrue(HopperPushListener.shouldLogTransfer("#hopper", config, farm, item));
        when(farm.isCrafterTransactions()).thenReturn(false);
        assertFalse(HopperPushListener.shouldLogTransfer("#crafter", config, farm, item));
    }
}
