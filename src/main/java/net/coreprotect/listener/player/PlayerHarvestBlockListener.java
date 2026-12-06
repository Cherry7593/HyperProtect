package net.coreprotect.listener.player;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerHarvestBlockEvent;

import net.coreprotect.CoreProtect;
import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.BlockUtils;

public final class PlayerHarvestBlockListener implements Listener {

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onPlayerHarvestBlock(PlayerHarvestBlockEvent event) {
        if (event.isCancelled()) {
            return;
        }
        Block block = event.getHarvestedBlock();
        World world = block.getWorld();
        Config config = Config.getConfig(world);
        if (!config.BLOCK_PLACE || !FarmControlConfig.active().isPlayerBlockModify()) {
            return;
        }

        Player player = event.getPlayer();
        String user = player.getName();
        BlockState before = block.getState();
        Location location = block.getLocation();
        Scheduler.runTask(CoreProtect.getInstance(), () -> {
            BlockState after = location.getBlock().getState();
            if (!BlockUtils.isAir(after.getType())
                    && (after.getType() != before.getType() || !after.getBlockData().equals(before.getBlockData()))) {
                Queue.queueBlockPlace(user, before, before.getType(), before, after.getType(), -1, 0, after.getBlockData().getAsString());
            }
        }, location);
    }
}
