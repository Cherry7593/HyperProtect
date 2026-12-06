package net.coreprotect.listener.block;

import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.SpongeAbsorbEvent;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.WorldUtils;

public final class SpongeAbsorbListener implements Listener {

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onSpongeAbsorb(SpongeAbsorbEvent event) {
        if (event.isCancelled()) {
            return;
        }
        Block sponge = event.getBlock();
        World world = sponge.getWorld();
        Config config = Config.getConfig(world);
        if ((!config.BLOCK_BREAK && !config.BLOCK_PLACE) || !FarmControlConfig.active().isSpongeAbsorb()) {
            return;
        }

        // Absorption is a physics update, not necessarily caused by whoever placed the sponge.
        String actor = "#sponge";
        for (BlockState newState : event.getBlocks()) {
            if (!WorldUtils.ownsBlock(world, newState.getX(), newState.getZ())) {
                continue;
            }
            Block target = newState.getBlock();
            BlockState before = target.getState();
            if (before.getType() == newState.getType() && before.getBlockData().equals(newState.getBlockData())) {
                continue;
            }
            CacheHandler.clearLiquidSource(world, target.getX(), target.getY(), target.getZ());
            if (BlockUtils.isAir(newState.getType())) {
                if (config.BLOCK_BREAK) {
                    Queue.queueBlockBreak(actor, before, before.getType(), before.getBlockData().getAsString(), 0);
                }
            }
            else if (config.BLOCK_PLACE) {
                Queue.queueBlockPlace(actor, before, before.getType(), before, newState.getType(), -1, 0, newState.getBlockData().getAsString());
            }
        }
    }

}
