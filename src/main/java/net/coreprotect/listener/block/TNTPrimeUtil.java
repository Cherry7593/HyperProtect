package net.coreprotect.listener.block;

import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.EntityUtils;

public final class TNTPrimeUtil {

    public static volatile boolean useTNTPrimeEvent = false;

    private TNTPrimeUtil() {
    }

    public static void logPrime(Block block, Entity primer, Block fireSource) {
        if (block.getType() != Material.TNT || !Config.getConfig(block.getWorld()).EXPLOSIONS) {
            return;
        }

        String user = getUser(primer);
        if (primer == null && fireSource != null) {
            user = getFireUser(fireSource, user);
        }
        Queue.queueBlockBreak(user, block.getState(), Material.TNT, block.getBlockData().getAsString(), 0);
    }

    // The argument is the source reported by the event, never the victim or its neighbours.
    public static String getFireUser(Block source, String fallback) {
        FarmControlConfig config = FarmControlConfig.active();
        if (source == null || !config.isIndirectPlayerAttribution()) return fallback;
        var entry = CacheHandler.getBlockSourceEntry(source.getWorld(), source.getX(), source.getY(), source.getZ());
        return entry != null && entry.isFire() && entry.hasFreshPlayer(System.currentTimeMillis(), config.getFireTrackingMaxAgeMillis())
                ? entry.actor() : fallback;
    }

    public static String getUser(Entity entity) {
        return EntityUtils.getBreakUser(entity, "#tnt");
    }
}
