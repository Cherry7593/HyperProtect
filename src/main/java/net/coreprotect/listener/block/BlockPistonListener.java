package net.coreprotect.listener.block;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.PistonMoveReaction;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPistonEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.utility.BlockUtils;

public final class BlockPistonListener extends Queue implements Listener {

    protected void onBlockPiston(BlockPistonEvent event) {
        if (event.isCancelled()) {
            return;
        }

        Block piston = event.getBlock();
        World world = piston.getWorld();
        Config config = Config.getConfig(world);
        // Fix B9: require PISTONS and at least one of BLOCK_BREAK/BLOCK_PLACE
        if (!config.PISTONS || (!config.BLOCK_BREAK && !config.BLOCK_PLACE)) {
            return;
        }

        boolean retracting = event instanceof BlockPistonRetractEvent;
        List<Block> blocks = retracting ? ((BlockPistonRetractEvent) event).getBlocks() : ((BlockPistonExtendEvent) event).getBlocks();
        if (blocks.isEmpty()) {
            return;
        }

        // Guardrail: never suppress if any moved block is a protected high-value block (container, sign, beacon, etc.)
        FarmControlConfig farmConfig = FarmControlConfig.active();
        boolean hasProtectedBlock = false;
        for (Block b : blocks) {
            if (farmConfig.isProtectedBlock(b.getType()) || CraftEngineBridge.isCustomBlock(b)) {
                hasProtectedBlock = true;
                break;
            }
        }

        // Fix B9: route piston farm cycles through POINT governance BEFORE snapshotting all BlockStates!
        if (!hasProtectedBlock && FarmControlEngine.active().evaluateBlockEvent(
                FarmControlConfig.RuleId.PISTON_FARM, "#piston", world,
                piston.getX(), piston.getY(), piston.getZ(), piston.getType()) != FarmControlEngine.Decision.ALLOW) {
            return;
        }

        BlockData pistonData = piston.getBlockData();
        BlockFace movement = event.getDirection();
        BlockFace facing = pistonData instanceof Directional ? ((Directional) pistonData).getFacing()
                : retracting ? movement.getOppositeFace() : movement;
        Block head = piston.getRelative(facing);
        Map<Block, BlockState> originals = new LinkedHashMap<>();
        Map<Block, String> customStates = new HashMap<>();
        for (Block block : blocks) {
            originals.put(block, block.getState());
            String ceState = CraftEngineBridge.getCustomBlockStateString(block);
            if (ceState != null) {
                customStates.put(block, ceState);
            }
        }

        Set<Block> recorded = new HashSet<>(originals.keySet());
        recorded.add(head);
        if (config.BLOCK_BREAK) {
            for (Block block : originals.keySet()) {
                BlockBreakListener.processBlockBreak(null, "#piston", block, true, BlockUtil.NONE, recorded);
            }
        }

        if (config.BLOCK_PLACE) {
            for (Map.Entry<Block, BlockState> entry : originals.entrySet()) {
                Block source = entry.getKey();
                if (source.getPistonMoveReaction() == PistonMoveReaction.BREAK) {
                    continue;
                }
                Block destination = source.getRelative(movement);
                BlockState before = destination.getState();
                BlockState replaced = originals.containsKey(destination) || destination.equals(head) || BlockUtils.isAir(before.getType()) ? null : before;
                BlockState moved = entry.getValue();
                String customState = customStates.get(source);
                String movedData = customState != null ? customState : moved.getBlockData().getAsString();
                queueBlockPlaceValidate("#piston", before, destination, replaced, moved.getType(), -1, 0, movedData, 3);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onBlockPistonExtend(BlockPistonExtendEvent event) {
        onBlockPiston(event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onBlockPistonRetract(BlockPistonRetractEvent event) {
        onBlockPiston(event);
    }
}
