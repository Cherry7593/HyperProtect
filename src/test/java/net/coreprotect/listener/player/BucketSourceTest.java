package net.coreprotect.listener.player;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import net.coreprotect.config.Config;
import net.coreprotect.thread.CacheHandler;

class BucketSourceTest {
    @Test
    void drainingInvalidatesOnlyAnAcceptedLiquidFillEvenWithBreakLoggingOff() {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        Block block = mock(Block.class);
        when(block.getWorld()).thenReturn(world);
        PlayerBucketFillEvent event = mock(PlayerBucketFillEvent.class);
        when(event.getBlock()).thenReturn(block);
        var result = mock(ItemStack.class);
        when(event.getItemStack()).thenReturn(result);
        when(result.getType()).thenReturn(Material.WATER_BUCKET);
        CacheHandler.recordBlockSource(world, 0, 0, 0, "Alex", Material.WATER);
        Config cfg = new Config();
        cfg.BLOCK_BREAK = false;
        try (var configs = mockStatic(Config.class)) {
            configs.when(() -> Config.getConfig(world)).thenReturn(cfg);
            when(event.isCancelled()).thenReturn(true);
            var listener = new PlayerBucketFillListener();
            listener.onPlayerBucketFill(event);
            assertEquals("Alex", CacheHandler.getBlockSourceEntry(world, 0, 0, 0).actor());
            when(event.isCancelled()).thenReturn(false);
            listener.onPlayerBucketFill(event);
            assertNull(CacheHandler.getBlockSourceEntry(world, 0, 0, 0));
        }
    }
}
