package net.coreprotect.listener.block;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Bed;
import org.bukkit.entity.Player;
import org.bukkit.event.block.TNTPrimeEvent;
import org.junit.jupiter.api.Test;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.CacheHandler.BlockSourceEntry;

class AttributionEvidenceTest {
    @Test
    void spongePhysicsCannotInheritAnUnrelatedCoordinateOwner() {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        Block sponge = mock(Block.class), target = mock(Block.class);
        when(sponge.getWorld()).thenReturn(world);
        BlockState before = mock(BlockState.class), after = mock(BlockState.class);
        BlockData data = mock(BlockData.class);
        when(after.getBlock()).thenReturn(target);
        when(after.getType()).thenReturn(Material.AIR);
        when(target.getState()).thenReturn(before);
        when(before.getType()).thenReturn(Material.WATER);
        when(before.getBlockData()).thenReturn(data);
        when(data.getAsString()).thenReturn("minecraft:water");
        var event = new org.bukkit.event.block.SpongeAbsorbEvent(sponge, java.util.List.of(after));
        Config cfg = new Config();
        cfg.BLOCK_BREAK = true;
        try (var configs = mockStatic(Config.class); var queue = mockStatic(Queue.class)) {
            configs.when(() -> Config.getConfig(world)).thenReturn(cfg);
            CacheHandler.recordBlockSource(world, 0, 0, 0, "NotThePlayer", Material.SAND);
            new SpongeAbsorbListener().onSpongeAbsorb(event);
            queue.verify(() -> Queue.queueBlockBreak("#sponge", before, Material.WATER, "minecraft:water", 0));
        }
    }

    @Test
    void primeUsesOnlyExplicitEntityOrExactFreshFireAndNeverQueuesCancelledEvents() {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        Block target = mock(Block.class), source = mock(Block.class);
        when(target.getWorld()).thenReturn(world);
        when(source.getWorld()).thenReturn(world);
        when(source.getX()).thenReturn(1);
        when(target.getType()).thenReturn(Material.TNT);
        BlockState state = mock(BlockState.class);
        BlockData data = mock(BlockData.class);
        when(target.getState()).thenReturn(state);
        when(target.getBlockData()).thenReturn(data);
        when(data.getAsString()).thenReturn("minecraft:tnt");
        Player alex = mock(Player.class);
        when(alex.getName()).thenReturn("Alex");
        Config cfg = new Config();
        cfg.EXPLOSIONS = true;
        TNTPrimeListener listener = new TNTPrimeListener();
        TNTPrimeEvent fire = new TNTPrimeEvent(target, TNTPrimeEvent.PrimeCause.FIRE, null, source);
        try (var config = mockStatic(Config.class); var queue = mockStatic(Queue.class)) {
            config.when(() -> Config.getConfig(world)).thenReturn(cfg);
            CacheHandler.recordBlockSource(world, 0, 0, 0, "Unrelated", Material.FIRE);
            CacheHandler.recordBlockSource(world, 1, 0, 0, "Builder", Material.AIR);
            listener.onTNTPrime(fire);
            queue.verify(() -> Queue.queueBlockBreak("#tnt", state, Material.TNT, "minecraft:tnt", 0));
            CacheHandler.recordBlockSource(world, 1, 0, 0, "Sam", Material.SOUL_FIRE);
            listener.onTNTPrime(fire);
            queue.verify(() -> Queue.queueBlockBreak("Sam", state, Material.TNT, "minecraft:tnt", 0));
            listener.onTNTPrime(new TNTPrimeEvent(target, TNTPrimeEvent.PrimeCause.FIRE, alex, source));
            queue.verify(() -> Queue.queueBlockBreak("Alex", state, Material.TNT, "minecraft:tnt", 0));
            fire.setCancelled(true);
            listener.onTNTPrime(fire);
            queue.verifyNoMoreInteractions();
            CacheHandler.clearFireSource(world, 1, 0, 0);
            assertEquals("#fire", TNTPrimeUtil.getFireUser(source, "#fire"));
        }
    }

    @Test
    void originNotRefreshTimeAndPowderMustMatchTheActualResult() {
        var red = new BlockSourceEntry(300, 100, "Alex", Material.RED_CONCRETE_POWDER);
        assertFalse(red.hasFreshPlayer(99, 200));
        assertTrue(red.hasFreshPlayer(300, 200));
        assertFalse(red.hasFreshPlayer(301, 200));
        assertEquals("", BlockFormListener.resolveSourceActor(red, Material.BLUE_CONCRETE, 300, 200));
        assertEquals("", BlockFormListener.resolveSourceActor(red, 300, 200)); // adjacent candidates: liquids only
    }

    @Test
    void bedMatchesItsOwnHeadInSameTickOnly() {
        var prev = top.minesunshineone.hyperprotect.farm.FarmControlConfig.active();
        top.minesunshineone.hyperprotect.farm.FarmControlConfig.setActive(
                top.minesunshineone.hyperprotect.farm.FarmControlConfig.defaults().toBuilder().explosionPlayerAttribution(true).build());
        try {
            World world = mock(World.class);
            when(world.getUID()).thenReturn(UUID.randomUUID());
            Block foot = mock(Block.class);
            when(foot.getWorld()).thenReturn(world);
            when(foot.getType()).thenReturn(Material.RED_BED);
            Bed bed = mock(Bed.class);
            when(bed.getPart()).thenReturn(Bed.Part.FOOT);
            when(bed.getFacing()).thenReturn(BlockFace.EAST);
            when(foot.getBlockData()).thenReturn(bed);
            BlockState head = mock(BlockState.class);
            when(head.getWorld()).thenReturn(world);
            when(head.getType()).thenReturn(Material.RED_BED);
            BlockExplodeListener.recordBlockDetonator(foot, "Alex");
            assertNull(BlockExplodeListener.consumeBlockDetonator(head)); // west of head
            when(head.getX()).thenReturn(1);
            when(head.getType()).thenReturn(Material.RESPAWN_ANCHOR);
            assertNull(BlockExplodeListener.consumeBlockDetonator(head));
            when(head.getType()).thenReturn(Material.RED_BED);
            assertEquals("Alex", BlockExplodeListener.consumeBlockDetonator(head));
            assertNull(BlockExplodeListener.consumeBlockDetonator(head));
            BlockExplodeListener.recordBlockDetonator(foot, "Sam");
            when(world.getGameTime()).thenReturn(1L);
            assertNull(BlockExplodeListener.consumeBlockDetonator(head));
        }
        finally {
            top.minesunshineone.hyperprotect.farm.FarmControlConfig.setActive(prev);
        }
    }
}
