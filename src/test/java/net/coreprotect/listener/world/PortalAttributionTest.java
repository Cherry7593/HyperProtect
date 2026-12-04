package net.coreprotect.listener.world;

import static org.mockito.Mockito.*;

import java.util.List;
import java.util.UUID;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.world.PortalCreateEvent;
import org.junit.jupiter.api.Test;
import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.thread.CacheHandler;

class PortalAttributionTest {
    @Test
    void onlyLiveMatchingFireCanAttributeAnEntitylessPortal() {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        BlockState after = mock(BlockState.class), before = mock(BlockState.class);
        Block live = mock(Block.class);
        when(after.getWorld()).thenReturn(world);
        when(after.getType()).thenReturn(Material.NETHER_PORTAL);
        when(after.getBlock()).thenReturn(live);
        when(live.getState()).thenReturn(before);
        when(before.getType()).thenReturn(Material.AIR);
        BlockData data = mock(BlockData.class);
        when(after.getBlockData()).thenReturn(data);
        when(data.getAsString()).thenReturn("portal");
        var cfg = new Config();
        cfg.PORTALS = true;
        var listener = new PortalCreateListener();
        var event = new PortalCreateEvent(List.of(after), world, null, PortalCreateEvent.CreateReason.FIRE);
        try (var configs = mockStatic(Config.class); var queue = mockStatic(Queue.class)) {
            configs.when(() -> Config.getConfig(world)).thenReturn(cfg);
            CacheHandler.recordBlockSource(world, 0, 0, 0, "Alex", Material.FIRE);
            when(live.getType()).thenReturn(Material.AIR);
            listener.onPortalCreate(event);
            queue.verify(() -> Queue.queueBlockPlace("#portal", after, Material.AIR, before, Material.NETHER_PORTAL, -1, 0, "portal"));
            when(live.getType()).thenReturn(Material.FIRE);
            listener.onPortalCreate(event);
            queue.verify(() -> Queue.queueBlockPlace("Alex", after, Material.AIR, before, Material.NETHER_PORTAL, -1, 0, "portal"));
            Player player = mock(Player.class);
            when(player.getName()).thenReturn("Pat");
            listener.onPortalCreate(new PortalCreateEvent(List.of(after), world, player, PortalCreateEvent.CreateReason.NETHER_PAIR));
            queue.verify(() -> Queue.queueBlockPlace("Pat", after, Material.AIR, before, Material.NETHER_PORTAL, -1, 0, "portal"));
        }
    }
}
