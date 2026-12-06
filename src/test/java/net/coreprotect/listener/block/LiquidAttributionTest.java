package net.coreprotect.listener.block;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFromToEvent;
import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.WorldUtils;
import org.bukkit.block.Block;
import org.junit.jupiter.api.Test;

import net.coreprotect.thread.CacheHandler.BlockSourceEntry;

class LiquidAttributionTest {
    @Test
    void onlyMatchingLiveLiquidSourcesBypassGeneratorSwitch() {
        var lava = new BlockSourceEntry(2000, 1000, "Builder", Material.LAVA);
        assertEquals("Builder", BlockFormListener.resolveSourceActor(lava, 2000, 1500));
        assertTrue(BlockFormListener.shouldLogFormation(false, "Builder"));
        assertFalse(BlockFormListener.shouldLogFormation(false, BlockFormListener.resolveSourceActor(lava, 2600, 1500)));
        assertEquals("#water", BlockFromToListener.resolveLiquidActor(lava, Material.WATER, 2000, 1500));
        assertEquals("#lava", BlockFromToListener.resolveLiquidActor(lava, Material.LAVA, 999, 1500));
        assertEquals("", BlockFormListener.resolveSourceActor(new BlockSourceEntry(2000, 1000, "Builder", Material.STONE), 2000, 1500));
    }

    @Test
    void playerCastIsQueuedButUnattributedGeneratorDoesNotSnapshot() {
        Config config = new Config();
        config.BLOCK_PLACE = config.LIQUID_TRACKING = config.WATER_FLOW = config.UNKNOWN_LOGGING = true;
        World world = mock(World.class);
        Block block = mock(Block.class);
        BlockState before = mock(BlockState.class), after = mock(BlockState.class);
        BlockData data = mock(BlockData.class);
        when(world.getName()).thenReturn("world");
        when(block.getWorld()).thenReturn(world);
        when(block.getType()).thenReturn(Material.WATER);
        when(block.getState()).thenReturn(before);
        when(after.getType()).thenReturn(Material.COBBLESTONE);
        when(after.getBlockData()).thenReturn(data);
        when(data.getAsString()).thenReturn("minecraft:cobblestone");
        BlockFormEvent event = new BlockFormEvent(block, after);
        var farm = FarmControlConfig.defaults().toBuilder().cobbleGenerator(false).build();
        long now = System.currentTimeMillis();
        try (var configs = mockStatic(Config.class); var farms = mockStatic(FarmControlConfig.class, CALLS_REAL_METHODS);
                var sources = mockStatic(CacheHandler.class); var queue = mockStatic(Queue.class)) {
            configs.when(() -> Config.getConfig(world)).thenReturn(config);
            farms.when(FarmControlConfig::active).thenReturn(farm);
            var listener = new BlockFormListener();
            listener.onBlockForm(event);
            verify(block, never()).getState();
            queue.verifyNoInteractions();
            sources.when(() -> CacheHandler.getBlockSourceEntry(world, 0, 0, 0))
                    .thenReturn(new BlockSourceEntry(now, now, "Builder", Material.WATER));
            listener.onBlockForm(event);
            queue.verify(() -> Queue.queueBlockPlace("Builder", before, Material.WATER, before,
                    Material.COBBLESTONE, -1, 0, "minecraft:cobblestone"));
        }
    }

    @Test
    void flowEventOnFoliaNeverReadsForeignTargetState() {
        World world = mock(World.class);
        Block source = mock(Block.class), target = mock(Block.class);
        BlockFromToEvent event = mock(BlockFromToEvent.class);
        when(event.getBlock()).thenReturn(source);
        when(event.getToBlock()).thenReturn(target);
        when(source.getType()).thenReturn(Material.WATER);
        when(source.getWorld()).thenReturn(world);
        when(target.getX()).thenReturn(-17);
        Config config = new Config();
        config.WATER_FLOW = true;
        try (var configs = mockStatic(Config.class); var ownership = mockStatic(WorldUtils.class)) {
            configs.when(() -> Config.getConfig(world)).thenReturn(config);
            new BlockFromToListener().onBlockFromTo(event);
            ownership.verify(() -> WorldUtils.ownsBlock(world, -17, 0));
        }
        verify(target, never()).getType();
        verify(target, never()).getBlockData();
        verify(target, never()).getState();
    }

    @Test
    void tntAttributionNeedsNoNeighboringWorldState() {
        Block block = mock(Block.class);
        assertEquals("#fire", TNTPrimeUtil.getFireUser(block, "#fire"));
        verify(block, never()).getRelative(any(org.bukkit.block.BlockFace.class));
    }
}
