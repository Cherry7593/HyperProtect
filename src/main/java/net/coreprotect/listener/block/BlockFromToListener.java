package net.coreprotect.listener.block;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.WorldUtils;

public final class BlockFromToListener extends Queue implements Listener {

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onBlockFromTo(BlockFromToEvent event) {
        if (event.isCancelled()) {
            return;
        }
        Block block = event.getBlock();
        Material type = block.getType();
        BlockData blockData = block.getBlockData();
        if (blockData instanceof Waterlogged) {
            Waterlogged waterlogged = (Waterlogged) blockData;
            if (waterlogged.isWaterlogged()) {
                type = Material.WATER;
                blockData = type.createBlockData();
            }
        }

        World world = block.getWorld();
        Config config = Config.getConfig(world);
        if ((config.WATER_FLOW && type == Material.WATER) || (config.LAVA_FLOW && type == Material.LAVA)) {
            Block toBlock = event.getToBlock();
            if (!WorldUtils.ownsBlock(world, toBlock.getX(), toBlock.getZ())) return;
            // Hot-path: inspect cheap target Material & lightweight dedup/farm-control BEFORE calling toBlock.getState() or getAsString()!
            Material toType = toBlock.getType();
            boolean targetIsAir = BlockUtils.isAir(toType);

            String defaultActor = (type == Material.WATER) ? "#water" : "#lava";
            String actor = defaultActor;
            long originTimestamp = 0L;

            if (config.LIQUID_TRACKING) {
                long maxAgeMillis = FarmControlConfig.active().getLiquidTrackingMaxAgeMillis();
                CacheHandler.BlockSourceEntry src = CacheHandler.getBlockSourceEntry(world, block.getX(), block.getY(), block.getZ());
                actor = resolveLiquidActor(src, type, System.currentTimeMillis(), maxAgeMillis);
                if (src != null && actor.equals(src.actor())) {
                    originTimestamp = src.originTimestampMillis();
                }
            }

            // Fix B6: evaluate lightweight FarmControlEngine POINT rule for BOTH air & non-air target blocks
            // BEFORE allocating BlockState snapshots or BlockData strings!
            if (actor.startsWith("#")) {
                Material checkMaterial = targetIsAir ? type : toType;
                String customBlockId = targetIsAir ? null : CraftEngineBridge.getCustomBlockStateString(toBlock);
                if (FarmControlEngine.active().evaluateBlockEvent(
                        FarmControlConfig.RuleId.LIQUID_COBBLE_AND_FLUSH, actor, world.getName(),
                        toBlock.getX(), toBlock.getY(), toBlock.getZ(), checkMaterial, customBlockId, null) != FarmControlEngine.Decision.ALLOW) {
                    // Still propagate degraded source so downstream cobble generators see #water/#lava
                    CacheHandler.propagateBlockSource(world, toBlock.getX(), toBlock.getY(), toBlock.getZ(), actor, type, originTimestamp);
                    return;
                }
            }

            if (config.DUPLICATE_SUPPRESSION && actor.startsWith("#") && targetIsAir) {
                String cacheId = toBlock.getX() + "." + toBlock.getY() + "." + toBlock.getZ() + "." + WorldUtils.getWorldId(world.getName());
                int timestamp = (int) (System.currentTimeMillis() / 1000L);
                Object[] cacheData = CacheHandler.spreadCache.get(cacheId);
                CacheHandler.spreadCache.put(cacheId, new Object[] { timestamp, type });
                if (cacheData != null && cacheData[1] == type) {
                    CacheHandler.propagateBlockSource(world, toBlock.getX(), toBlock.getY(), toBlock.getZ(), actor, type, originTimestamp);
                    return;
                }
            }

            if (blockData instanceof Levelled) {
                Levelled levelled = (Levelled) blockData;
                int spread = type == Material.LAVA && !BukkitAdapter.ADAPTER.isUltraWarm(world) ? 2 : 1;
                levelled.setLevel(flowLevel(levelled.getLevel(), toBlock.getY() < block.getY(), spread));
            }

            BlockState before = toBlock.getState();
            BlockState toBlockState = targetIsAir ? null : before;
            String customReplacedState = targetIsAir ? null : CraftEngineBridge.getCustomBlockStateString(toBlock);
            if (customReplacedState != null) {
                if (config.CONTAINER_TRANSACTIONS) {
                    ItemStack[] customStorage = CraftEngineBridge.getCustomBlockStorageContents(toBlock);
                    if (customStorage != null) {
                        InventoryChangeListener.queueContainerBreak(actor, toBlock.getLocation(), toType, customStorage);
                    }
                }
                Queue.queueBlockBreak(actor, before, null, customReplacedState, 0);
                toBlockState = null;
            }

            if (toBlockState != null && before.getBlockData() instanceof Waterlogged) {
                String user = actor;
                Material liquid = type;
                long propagatedOrigin = originTimestamp;
                boolean wasWaterlogged = ((Waterlogged) before.getBlockData()).isWaterlogged();
                String flowData = blockData.getAsString();
                Scheduler.runTask(CoreProtect.getInstance(), () -> {
                    BlockData after = toBlock.getBlockData();
                    if (after.getMaterial() == liquid) {
                        queueFlow(user, before, before, liquid, after.getAsString(), propagatedOrigin);
                    }
                    else if (liquid == Material.WATER && !wasWaterlogged && after.getMaterial() == before.getType()
                            && after instanceof Waterlogged && ((Waterlogged) after).isWaterlogged()) {
                        queueFlow(user, before, null, liquid, flowData, propagatedOrigin);
                    }
                }, before.getLocation());
            }
            else {
                queueFlow(actor, before, toBlockState, type, blockData.getAsString(), originTimestamp);
            }
        }
        else if (type == Material.DRAGON_EGG) {
            Location location = block.getLocation();
            int worldId = WorldUtils.getWorldId(location.getWorld().getName());
            int x = location.getBlockX();
            int y = location.getBlockY();
            int z = location.getBlockZ();
            String coordinates = x + "." + y + "." + z + "." + worldId + "." + type.name();
            String user = "#entity";

            Object[] data = CacheHandler.interactCache.get(coordinates);
            if (data != null && data[1] == Material.DRAGON_EGG) {
                long newTime = System.currentTimeMillis();
                long oldTime = (long) data[0];

                if ((newTime - oldTime) >= 0 && (newTime - oldTime) <= 50) {
                    user = (String) data[2];
                }
                CacheHandler.interactCache.remove(coordinates);
            }

            if (config.BLOCK_BREAK) {
                Queue.queueBlockBreak(user, block.getState(), block.getType(), block.getBlockData().getAsString(), 0);
            }
            if (config.BLOCK_PLACE) {
                Block toBlock = event.getToBlock();
                if (!WorldUtils.ownsBlock(world, toBlock.getX(), toBlock.getZ())) return;
                BlockState toBlockState = toBlock.getState();
                if (config.BLOCK_MOVEMENT) {
                    toBlockState = BlockUtil.gravityScan(toBlock.getLocation(), type, user).getState();
                }

                Queue.queueBlockPlace(user, toBlockState, block.getType(), toBlockState, type, -1, 0, blockData.getAsString());
            }
        }
    }

    static int flowLevel(int sourceLevel, boolean falling, int spread) {
        return falling ? 8 : Math.min(7, (sourceLevel & 7) + spread);
    }

    /**
     * Resolves liquid attribution respecting the non-renewable {@code originTimestamp} hard cap (B6).
     */
    public static String resolveLiquidActor(CacheHandler.BlockSourceEntry src, Material liquidType, long nowMillis, long maxAgeMillis) {
        String fallback = liquidType == Material.LAVA ? "#lava" : "#water";
        if (src == null || src.material() != liquidType || src.actor() == null || src.actor().isEmpty()) {
            return fallback;
        }
        if (src.actor().startsWith("#")) {
            return src.actor();
        }
        long ageMillis = nowMillis - src.originTimestampMillis();
        return (ageMillis >= 0L && ageMillis <= maxAgeMillis) ? src.actor() : fallback;
    }

    private static void queueFlow(String user, BlockState target, BlockState replaced, Material liquid, String data, long originTimestamp) {
        CacheHandler.propagateBlockSource(target.getWorld(), target.getX(), target.getY(), target.getZ(), user, liquid, originTimestamp);
        Queue.queueBlockPlace(user, target, liquid, replaced, liquid, -1, 0, data);
    }
}
