package net.coreprotect.listener.block;

import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Entity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.CauldronLevelChangeEvent;
import org.bukkit.event.block.CauldronLevelChangeEvent.ChangeReason;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.utility.EntityUtils;

public final class CauldronLevelChangeListener implements Listener {

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onCauldronLevelChange(CauldronLevelChangeEvent event) {
        if (event.isCancelled()) {
            return;
        }
        Block block = event.getBlock();
        World world = block.getWorld();
        Config config = Config.getConfig(world);
        ChangeReason reason = event.getReason();
        boolean bucket = reason == ChangeReason.BUCKET_FILL || reason == ChangeReason.BUCKET_EMPTY;
        if (bucket ? !config.BUCKETS : !config.BLOCK_PLACE) {
            return;
        }
        FarmControlConfig farmConfig = FarmControlConfig.active();
        if (event.getEntity() == null) {
            if (!config.UNKNOWN_LOGGING || !farmConfig.isCauldronNaturalChange()) {
                return;
            }
        }
        else if (!farmConfig.isCauldronChange()) {
            return;
        }

        BlockState before = block.getState();
        BlockState after = event.getNewState();
        if (after == null || (before.getType() == after.getType() && before.getBlockData().equals(after.getBlockData()))) {
            return;
        }

        String actor = resolveActor(event.getEntity(), reason);
        Queue.queueBlockPlace(actor, before, before.getType(), before, after.getType(), -1, 0, after.getBlockData().getAsString());
    }

    static String resolveActor(Entity entity, ChangeReason reason) {
        if (entity != null) {
            String user = EntityUtils.getBreakUser(entity, null);
            if (user != null && !user.isEmpty()) {
                return user;
            }
        }
        if (reason != null) {
            switch (reason) {
                case NATURAL_FILL:
                    return "#rain";
                case EVAPORATE:
                case EXTINGUISH:
                    return "#fire";
                default:
                    break;
            }
        }
        return "#cauldron";
    }
}
