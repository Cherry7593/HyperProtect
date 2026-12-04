package net.coreprotect.listener.block;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.thread.CacheHandler;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.Lightable;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockIgniteEvent;
import org.junit.jupiter.api.Test;

/** Deterministic budget for expensive Bukkit operations; not a mock-based wall-clock benchmark. */
class IgniteCostTest {
    @Test
    void cancelledAndDispenseDuplicatesAreCheapButPlayersStillLog() {
        World world = mock(World.class);
        Block target = mock(Block.class), dispenser = mock(Block.class);
        BlockState snapshot = mock(BlockState.class);
        Lightable data = mock(Lightable.class);
        when(target.getWorld()).thenReturn(world);
        when(target.getType()).thenReturn(Material.CAMPFIRE);
        when(target.getState()).thenReturn(snapshot);
        when(target.getBlockData()).thenReturn(data);
        when(dispenser.getWorld()).thenReturn(world);
        when(dispenser.getType()).thenReturn(Material.DISPENSER);
        when(data.getAsString()).thenReturn("lit");
        var event = mock(BlockIgniteEvent.class);
        when(event.getBlock()).thenReturn(target);
        when(event.getCause()).thenReturn(BlockIgniteEvent.IgniteCause.FLINT_AND_STEEL);
        when(event.getIgnitingBlock()).thenReturn(dispenser);
        var cfg = new Config();
        cfg.BLOCK_IGNITE = cfg.DISPENSERS = true;
        try (var configs = mockStatic(Config.class); var queue = mockStatic(Queue.class); var cache = mockStatic(CacheHandler.class)) {
            configs.when(() -> Config.getConfig(world)).thenReturn(cfg);
            var listener = new BlockIgniteListener();
            listener.onBlockIgnite(event);
            queue.verifyNoInteractions();
            long skipped = snapshots(target);
            clearInvocations(target);
            var player = mock(Player.class);
            when(player.getName()).thenReturn("Alex");
            when(event.getPlayer()).thenReturn(player);
            listener.onBlockIgnite(event);
            queue.verify(() -> Queue.queueBlockPlace("Alex", snapshot, Material.CAMPFIRE, snapshot, Material.CAMPFIRE, -1, 0, "lit"));
            long accepted = snapshots(target);
            System.out.printf("IGNITE snapshot calls: duplicate=%d player=%d%n", skipped, accepted);
            assertEquals(0, skipped);
            assertEquals(1, accepted);
            when(event.isCancelled()).thenReturn(true);
            clearInvocations(target);
            listener.onBlockIgnite(event);
            verifyNoInteractions(target);
        }
    }

    private static long snapshots(Block target) {
        return mockingDetails(target).getInvocations().stream().filter(i -> i.getMethod().getName().equals("getState")).count();
    }
}
