package net.coreprotect.utility;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.paper.PaperInterface;

class TeleportCompletionTest {
    @Test
    void foliaWaitsForResultEvenWhenTeleportIsRejected() {
        var original = PaperAdapter.ADAPTER;
        try {
            PaperAdapter.ADAPTER = mock(PaperInterface.class);
            Player player = mock(Player.class);
            World world = mock(World.class);
            Block air = mock(Block.class);
            when(air.getType()).thenReturn(Material.AIR);
            when(air.isPassable()).thenReturn(true);
            when(world.getMaxHeight()).thenReturn(320);
            when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenReturn(air);
            var pending = new CompletableFuture<Boolean>();
            when(PaperAdapter.ADAPTER.teleportAsync(eq(player), any(Location.class))).thenReturn(pending);
            var completion = Teleport.performSafeTeleport(player, new Location(world, 0, 64, 0), true, true,
                    new Teleport.PlayerTeleportState(false, false));
            assertFalse(completion.isDone());
            pending.complete(false);
            assertTrue(completion.isDone());
        }
        finally {
            PaperAdapter.ADAPTER = original;
        }
    }
}
