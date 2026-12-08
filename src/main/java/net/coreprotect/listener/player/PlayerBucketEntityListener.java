package net.coreprotect.listener.player;

import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerBucketEntityEvent;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.listener.entity.EntityDeathListener;

public final class PlayerBucketEntityListener implements Listener {

    @EventHandler(priority = EventPriority.LOWEST)
    protected void onInspectBucketEntity(PlayerBucketEntityEvent event) {
        if (Boolean.TRUE.equals(ConfigHandler.inspecting.get(event.getPlayer().getName())) && PlayerInteractListener.hasInspectPermission(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onPlayerBucketEntity(PlayerBucketEntityEvent event) {
        if (event.isCancelled()) {
            return;
        }
        Entity entity = event.getEntity();
        Player player = event.getPlayer();
        if (!(entity instanceof LivingEntity) || entity.getWorld() == null) {
            return;
        }
        Config config = Config.getConfig(entity.getWorld());
        if (!config.ENTITY_KILLS || !FarmControlConfig.active().isBucketEntity()) {
            return;
        }
        EntityDeathListener.logEntityDeath((LivingEntity) entity, player.getName());
    }
}
