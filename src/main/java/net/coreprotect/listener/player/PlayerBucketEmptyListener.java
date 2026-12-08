package net.coreprotect.listener.player;

import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerBucketEmptyEvent;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.consumer.Queue;
import net.coreprotect.thread.CacheHandler;

public final class PlayerBucketEmptyListener implements Listener {

    @EventHandler(priority = EventPriority.LOWEST)
    protected void inspectBucketEmpty(PlayerBucketEmptyEvent event) {
        if (Boolean.TRUE.equals(ConfigHandler.inspecting.get(event.getPlayer().getName())) && PlayerInteractListener.hasInspectPermission(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onPlayerBucketEmpty(PlayerBucketEmptyEvent event) {
        Block block = event.getBlock();
        Config config = Config.getConfig(block.getWorld());
        // Fix B12: align bucket empty with BlockDispenseListener by checking both BUCKETS and BLOCK_PLACE
        if (!event.isCancelled() && config.BUCKETS && config.BLOCK_PLACE) {
            Material type = event.getBucket() == Material.LAVA_BUCKET ? Material.LAVA : BukkitAdapter.ADAPTER.getBucketContents(event.getBucket());
            if (type == null || type == Material.AIR) {
                type = Material.WATER;
            }
            BlockState blockState = block.getState();
            // Record synchronously so same-tick BlockFormEvent (e.g. cobble/obsidian/concrete) sees player attribution
            CacheHandler.recordBlockSource(block.getWorld(), block.getX(), block.getY(), block.getZ(), event.getPlayer().getName(), type);
            Queue.queueBlockPlaceValidate(event.getPlayer().getName(), blockState, block, blockState, type, 1, 1, null, 0);
        }
    }
}
