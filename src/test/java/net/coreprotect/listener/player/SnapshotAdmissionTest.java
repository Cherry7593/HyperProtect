package net.coreprotect.listener.player;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.utility.HopperTransactionUtils;

class SnapshotAdmissionTest {
    @Test
    void rejectionDoesNotPublishSideStateOrShiftNextAcceptedSnapshot() {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        Location at = new Location(world, 1, 2, 3);
        String actor = "#hopper";
        String key = HopperTransactionUtils.getLoggingId(actor, Material.CHEST, at);
        String tx = HopperTransactionUtils.getTransactionId(actor, Material.CHEST, at);
        try (var queue = mockStatic(Queue.class)) {
            queue.when(() -> Queue.addForceContainer(eq(key), any())).thenCallRealMethod();
            queue.when(() -> Queue.removeForceContainer(key)).thenCallRealMethod();
            queue.when(() -> Queue.pollForceContainer(key)).thenCallRealMethod();
            queue.when(() -> Queue.pollForceContainer(key, 0)).thenCallRealMethod();
            queue.when(() -> Queue.getForceContainerSize(key)).thenCallRealMethod();
            queue.when(() -> Queue.tryQueueContainerTransaction(eq(actor), eq(at), eq(Material.CHEST), any(), anyInt()))
                    .thenReturn(false, true, false, true);
            for (int i = 0; i < 4; i++) {
                InventoryChangeListener.queueContainerTransaction(actor, at, Material.CHEST, new ItemStack[i+1], new ItemStack[i+2]);
                if (i == 0) {
                    assertFalse(ConfigHandler.oldContainer.containsKey(key));
                    assertFalse(ConfigHandler.loggingChest.containsKey(key));
                    assertFalse(HopperTransactionUtils.hasTransaction(tx));
                }
            }
            assertEquals(1, ConfigHandler.loggingChest.get(key));
            var old = ConfigHandler.oldContainer.get(key);
            assertEquals(2, old.size());
            assertEquals(2, old.remove(0).length);
            assertEquals(4, old.remove(0).length);
            assertEquals(3, Queue.pollForceContainer(key).length);
            assertEquals(5, Queue.pollForceContainer(key).length);
            assertEquals(0, Queue.getForceContainerSize(key));
        } finally {
            ConfigHandler.loggingChest.remove(key);
            ConfigHandler.oldContainer.remove(key);
            Queue.removeForceContainer(key);
            HopperTransactionUtils.removeOwner(tx, key);
        }
    }
}
