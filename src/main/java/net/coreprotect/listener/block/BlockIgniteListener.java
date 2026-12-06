package net.coreprotect.listener.block;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Lightable;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Fireball;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockIgniteEvent.IgniteCause;
import org.bukkit.inventory.ItemStack;
import org.bukkit.projectiles.BlockProjectileSource;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.logger.ItemLogger;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.listener.player.ProjectileLaunchListener;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.WorldUtils;

public final class BlockIgniteListener extends Queue implements Listener {

    private static final BlockFace[] NEIGHBORS = { BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST, BlockFace.UP, BlockFace.DOWN };

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onBlockIgnite(BlockIgniteEvent event) {
        if (event.isCancelled()) return;
        Block block = event.getBlock();
        World world = block.getWorld();
        Config config = Config.getConfig(world);
        Player player = event.getPlayer();
        boolean dispenser = config.BLOCK_IGNITE && player == null && isDispenserIgnition(event);
        if (!config.BLOCK_IGNITE || (!config.DISPENSERS && dispenser)) {
            CacheHandler.clearFireSource(world, block.getX(), block.getY(), block.getZ());
            return;
        }

        Material blockType = block.getType();
        boolean lightable = BlockGroup.LIGHTABLES.contains(blockType);
        IgniteCause cause = event.getCause();
        // The dispense listener already logs this exact action. No world scan or snapshot needed.
        if (dispenser && lightable && cause == IgniteCause.FLINT_AND_STEEL) return;

        int x = block.getX(), y = block.getY(), z = block.getZ();
        int minY = world.getMinHeight();
        Material below = y > minY ? world.getBlockAt(x, y - 1, z).getType() : Material.AIR;
        if (y > minY && cause == IgniteCause.ENDER_CRYSTAL && below == Material.AIR) return;
        Material blockIgnited = lightable ? blockType : (BlockGroup.SOUL_BLOCKS.contains(below) ? Material.SOUL_FIRE : Material.FIRE);
        if (player == null && cause == IgniteCause.FIREBALL && (blockType == Material.AIR || blockType == Material.CAVE_AIR)
                && BlockGroup.LIGHTABLES.contains(below)) return;
        if (player == null && blockIgnited == Material.FIRE && cause == IgniteCause.LAVA && event.getIgnitingBlock() != null
                && !hasPotentialFuel(world, x, y, z, minY, world.getMaxHeight())) return;

        BlockState before = block.getState();
        BlockState replacedBlock = lightable ? before : null;
        String blockDataString;
        if (lightable) {
            BlockData data = block.getBlockData();
            if (data instanceof Lightable lit) lit.setLit(true);
            blockDataString = data.getAsString();
        }
        else {
            blockDataString = blockIgnited.createBlockData().getAsString();
        }

        if (player == null) {
            String actor = "#fire";
            long originTimestamp = System.currentTimeMillis();
            FarmControlConfig farmConfig = FarmControlConfig.active();
            Entity ignitingEntity = event.getIgnitingEntity();
            if (dispenser) {
                actor = "#dispenser";
            }
            else if (ignitingEntity != null) {
                String entityActor = EntityUtils.getBreakUser(ignitingEntity, null);
                if (entityActor != null && !entityActor.isEmpty()) {
                    actor = entityActor;
                }
            }
            else if ((cause == IgniteCause.SPREAD || cause == IgniteCause.LAVA) && event.getIgnitingBlock() != null) {
                Block ignitingBlock = event.getIgnitingBlock();
                if (farmConfig.isIndirectPlayerAttribution()) {
                    CacheHandler.BlockSourceEntry src = CacheHandler.getBlockSourceEntry(world, ignitingBlock.getX(), ignitingBlock.getY(), ignitingBlock.getZ());
                    long maxAge = farmConfig.getFireTrackingMaxAgeMillis();
                    if (src != null && src.hasFreshPlayer(originTimestamp, maxAge)
                            && ((cause == IgniteCause.SPREAD && src.isFire())
                                    || (cause == IgniteCause.LAVA && src.material() == Material.LAVA))) {
                        actor = src.actor();
                        originTimestamp = src.originTimestampMillis();
                    }
                }
            }

            Queue.queueBlockPlace(actor, before, blockType, replacedBlock, blockIgnited, -1, 0, blockDataString);
            if (actor.startsWith("#")) {
                CacheHandler.clearFireSource(world, block.getX(), block.getY(), block.getZ());
            }
            else {
                CacheHandler.propagateBlockSource(world, x, y, z, actor, blockIgnited, originTimestamp);
            }
        }
        else {
            if (cause == IgniteCause.FIREBALL) {
                ProjectileLaunchListener.playerLaunchProjectile(player.getLocation(), player.getName(), new ItemStack(Material.FIRE_CHARGE), 1, -1, 1, ItemLogger.ITEM_THROW);
            }

            Queue.queueBlockPlace(player.getName(), before, blockType, replacedBlock, blockIgnited, -1, 0, blockDataString);
            CacheHandler.recordBlockSource(world, x, y, z, player.getName(), blockIgnited);
        }
    }

    static boolean hasPotentialFuel(World world, int x, int y, int z, int minY, int maxY) {
        for (BlockFace face : NEIGHBORS) {
            int ny = y + face.getModY();
            if (ny < minY || ny >= maxY) continue;
            int nx = x + face.getModX(), nz = z + face.getModZ();
            // Unknown across a region boundary: do not drop a legitimate ignition.
            if (!WorldUtils.ownsBlock(world, nx, nz) || world.getBlockAt(nx, ny, nz).getType().isBurnable()) return true;
        }
        return false;
    }

    private static boolean isDispenserIgnition(BlockIgniteEvent event) {
        Block ignitingBlock = event.getIgnitingBlock();
        if (ignitingBlock != null && WorldUtils.ownsBlock(ignitingBlock.getWorld(), ignitingBlock.getX(), ignitingBlock.getZ())
                && ignitingBlock.getType() == Material.DISPENSER) {
            return true;
        }

        // A dispensed fire charge becomes a fireball, and fireball ignitions report no igniting
        // block. Dispensers are the only blocks that launch projectiles, so the shooter still
        // identifies the dispenser after it has been broken and the block is gone.
        if (event.getIgnitingEntity() instanceof Fireball) {
            return ((Fireball) event.getIgnitingEntity()).getShooter() instanceof BlockProjectileSource;
        }

        return false;
    }

}
