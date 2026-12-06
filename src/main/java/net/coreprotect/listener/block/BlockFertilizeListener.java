package net.coreprotect.listener.block;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFertilizeEvent;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import net.coreprotect.thread.CacheHandler;

public final class BlockFertilizeListener extends Queue implements Listener {

    // Monotonic claim window (250ms) absorbs Folia region jitter / GC pauses without degrading #dispenser into #bonemeal (B3)
    private static final long DISPENSER_CLAIM_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(250L);
    private static final long DISPENSER_CLAIM_FALLBACK_MILLIS = 250L;

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onBlockFertilize(BlockFertilizeEvent event) {
        if (event.isCancelled()) {
            return;
        }

        Block block = event.getBlock();
        Config config = Config.getConfig(block.getWorld());
        if (!config.BLOCK_PLACE) {
            return;
        }

        Material blockType = block.getType();
        Location location = block.getLocation();
        List<BlockState> blocks = event.getBlocks();
        boolean singleBlockGrowth = blocks.size() == 1 && blocks.get(0).getLocation().equals(location);
        boolean mushroomGrowthBlock = isMushroomGrowthBlock(blockType);

        if (mushroomGrowthBlock && (!config.MUSHROOM_GROWTH || singleBlockGrowth)) {
            return;
        }
        if (!mushroomGrowthBlock && Tag.SAPLINGS.isTagged(blockType) && (!config.TREE_GROWTH || singleBlockGrowth)) {
            return;
        }
        if (blockType == Material.AIR && blocks.size() > 1 && Tag.LOGS.isTagged(blocks.get(1).getType()) && !config.TREE_GROWTH) {
            return;
        }

        String user = "#bonemeal";
        Player player = event.getPlayer();
        if (player != null) {
            user = player.getName();
        }
        else {
            String key = CacheHandler.locationKey(location);
            Object[] data = CacheHandler.redstoneCache.remove(key);
            if (data != null && isWithinDispenserClaimWindow(data, System.nanoTime(), System.currentTimeMillis())) {
                user = (String) data[1];
            }
        }

        // Fix B3: respect both dispensers and dispenser-bonemeal toggles
        FarmControlConfig farmConfig = FarmControlConfig.active();
        if ("#dispenser".equals(user) && (!config.DISPENSERS || !farmConfig.isDispenserBonemeal())) {
            return;
        }

        // Fix B3: route automated bonemeal growth through 8x8x8 micro-region pulse governance
        // (players with event.getPlayer() != null NEVER enter suppression).
        if (player == null && FarmControlEngine.active().evaluateBlockEvent(
                FarmControlConfig.RuleId.DISPENSER_BONEMEAL, user, block.getWorld(),
                block.getX(), block.getY(), block.getZ(), blockType) != FarmControlEngine.Decision.ALLOW) {
            return;
        }

        for (BlockState newBlock : blocks) {
            Queue.queueBlockPlace(user, newBlock, newBlock.getType(), newBlock.getBlock().getState(), newBlock.getType(), -1, 0, newBlock.getBlockData().getAsString());
        }
    }

    static boolean isWithinDispenserClaimWindow(Object[] data, long nowNanos, long nowMillis) {
        if (data == null || data.length < 2) {
            return false;
        }
        if (data.length >= 3 && data[2] instanceof Long recordedNanos) {
            long elapsedNanos = nowNanos - recordedNanos;
            return elapsedNanos >= 0L && elapsedNanos <= DISPENSER_CLAIM_WINDOW_NANOS;
        }
        if (data[0] instanceof Long recordedMillis) {
            long elapsedMillis = nowMillis - recordedMillis;
            return elapsedMillis >= 0L && elapsedMillis <= DISPENSER_CLAIM_FALLBACK_MILLIS;
        }
        return false;
    }

    private static boolean isMushroomGrowthBlock(Material blockType) {
        return blockType == Material.CRIMSON_FUNGUS || blockType == Material.WARPED_FUNGUS || blockType.name().toLowerCase(Locale.ROOT).contains("mushroom");
    }
}
