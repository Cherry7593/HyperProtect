package net.coreprotect.listener.world;

import java.util.Locale;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.PortalCreateEvent;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.WorldUtils;

public final class PortalCreateListener extends Queue implements Listener {

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onPortalCreate(PortalCreateEvent event) {
        World world = event.getWorld();
        if (event.isCancelled() || !Config.getConfig(world).PORTALS) {
            return;
        }

        String user = resolveActor(event);
        for (BlockState blockState : event.getBlocks()) {
            if (!WorldUtils.ownsBlock(world, blockState.getX(), blockState.getZ())) continue;
            Material type = blockState.getType();
            BlockState oldBlock = blockState.getBlock().getState();
            if (oldBlock.getType() == type && oldBlock.getBlockData().equals(blockState.getBlockData())) {
                continue;
            }

            if (BlockUtils.isAir(type)) {
                Queue.queueBlockBreak(user, oldBlock, oldBlock.getType(), oldBlock.getBlockData().getAsString(), 0);
            }
            else {
                Queue.queueBlockPlace(user, blockState, oldBlock.getType(), oldBlock, type, -1, 0, blockState.getBlockData().getAsString());
            }
        }
    }

    private static String resolveActor(PortalCreateEvent event) {
        Entity entity = event.getEntity();
        if (entity instanceof Player) {
            return entity.getName();
        }
        if (entity != null) {
            String resolved = EntityUtils.getBreakUser(entity, null);
            return resolved != null ? resolved : "#" + entity.getType().name().toLowerCase(Locale.ROOT);
        }
        FarmControlConfig config = FarmControlConfig.active();
        if (event.getReason() != PortalCreateEvent.CreateReason.FIRE || !config.isIndirectPlayerAttribution()) return "#portal";
        String candidate = null;
        long now = System.currentTimeMillis();
        for (BlockState block : event.getBlocks()) {
            Material type = block.getType();
            if (type != Material.NETHER_PORTAL && type != Material.FIRE && type != Material.SOUL_FIRE) continue;
            if (!WorldUtils.ownsBlock(event.getWorld(), block.getX(), block.getZ())) return "#portal";
            Material live = block.getBlock().getType();
            if (live != Material.FIRE && live != Material.SOUL_FIRE) continue;
            var entry = CacheHandler.getBlockSourceEntry(event.getWorld(), block.getX(), block.getY(), block.getZ());
            if (entry == null || entry.material() != live || !entry.hasFreshPlayer(now, config.getFireTrackingMaxAgeMillis())) return "#portal";
            if (candidate != null && !candidate.equals(entry.actor())) return "#portal";
            candidate = entry.actor();
        }
        return candidate == null ? "#portal" : candidate;
    }
}
