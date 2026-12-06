package net.coreprotect.listener.block;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.EntityBlockFormEvent;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import net.coreprotect.thread.CacheHandler;

public final class BlockFormListener extends Queue implements Listener {

    private static final BlockFace[] ADJACENT_LIQUID_FACES = { BlockFace.EAST, BlockFace.WEST, BlockFace.SOUTH, BlockFace.NORTH, BlockFace.UP, BlockFace.DOWN };

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onBlockForm(BlockFormEvent event) {
        if (event.isCancelled() || event instanceof EntityBlockFormEvent) {
            return;
        }
        Block block = event.getBlock();
        World world = block.getWorld();
        Config config = Config.getConfig(world);
        // Fix B4: respect block-place: false
        if (!config.BLOCK_PLACE) {
            return;
        }

        BlockState newState = event.getNewState();
        Material newType = newState.getType();
        int x = block.getX();
        int y = block.getY();
        int z = block.getZ();
        boolean isLiquidForm = newType == Material.OBSIDIAN || newType == Material.COBBLESTONE || newType == Material.STONE
                || newType == Material.BASALT || "BRITTLE_ICE".equals(newType.name())
                || block.getType().name().endsWith("_CONCRETE_POWDER")
                || newType.name().endsWith("_CONCRETE");

        boolean log = false;
        FarmControlConfig farmConfig = FarmControlConfig.active();
        // Disabling attribution must not turn unknown logging into an alternate generator log.
        if (isLiquidForm && (!config.WATER_FLOW && !config.LAVA_FLOW
                || !config.LIQUID_TRACKING && !farmConfig.isCobbleGenerator())) return;
        if (config.LIQUID_TRACKING && isLiquidForm) {
            long now = System.currentTimeMillis();
            long maxAge = farmConfig.getLiquidTrackingMaxAgeMillis();
            String actor = resolveSourceActor(CacheHandler.getBlockSourceEntry(world, x, y, z), newType, now, maxAge);
            if (actor.isEmpty() || actor.startsWith("#")) {
                for (BlockFace face : ADJACENT_LIQUID_FACES) {
                    String candidate = resolveSourceActor(CacheHandler.getBlockSourceEntry(world,
                            x + face.getModX(), y + face.getModY(), z + face.getModZ()), now, maxAge);
                    if (!candidate.isEmpty() && (actor.isEmpty() || !candidate.startsWith("#"))) actor = candidate;
                    if (!actor.isEmpty() && !actor.startsWith("#")) break;
                }
            }
            if (!shouldLogFormation(farmConfig.isCobbleGenerator(), actor)) return;
            if (!actor.isEmpty()) {
                // Fix B4: POINT revisit hotspot control — griefer cobble mountains (new coords) are 100% logged;
                // cobble/basalt/obsidian generators repeating on the same coordinate are suppressed.
                if (FarmControlEngine.active().evaluateBlockEvent(
                        FarmControlConfig.RuleId.LIQUID_COBBLE_AND_FLUSH, actor, world, x, y, z, newType) != FarmControlEngine.Decision.ALLOW) {
                    return;
                }
                log = true;
                BlockState before = block.getState();
                Queue.queueBlockPlace(actor, before, block.getType(), before, newType, -1, 0, newState.getBlockData().getAsString());
            }
        }
        if (!log && config.UNKNOWN_LOGGING && CacheHandler.getBlockSourceActor(world, x, y, z).isEmpty()) {
            if (FarmControlEngine.active().evaluateBlockEvent(
                    FarmControlConfig.RuleId.LIQUID_COBBLE_AND_FLUSH, "#unknown", world, x, y, z, newType) != FarmControlEngine.Decision.ALLOW) {
                return;
            }
            BlockState before = block.getState();
            Queue.queueBlockPlace("#unknown", before, block.getType(), before, newType, -1, 0, newState.getBlockData().getAsString());
        }
    }

    static boolean shouldLogFormation(boolean logGenerators, String actor) {
        return logGenerators || (!actor.isEmpty() && !actor.startsWith("#"));
    }

    static String resolveSourceActor(CacheHandler.BlockSourceEntry entry, long now, long maxAge) {
        return resolveSourceActor(entry, null, now, maxAge);
    }

    static String resolveSourceActor(CacheHandler.BlockSourceEntry entry, Material newType, long now, long maxAge) {
        if (entry == null || entry.material() == null) {
            return "";
        }
        Material mat = entry.material();
        if (mat == Material.WATER || mat == Material.LAVA) {
            return BlockFromToListener.resolveLiquidActor(entry, mat, now, maxAge);
        }
        // Concrete powder placed by a player into natural water keeps player attribution
        if (newType != null && newType.name().endsWith("_CONCRETE") && mat.name().endsWith("_CONCRETE_POWDER")
                && mat.name().equals(newType.name() + "_POWDER") && entry.hasFreshPlayer(now, maxAge)) {
            return entry.actor();
        }
        return "";
    }
}
