package net.coreprotect.listener.entity;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.destroystokyo.paper.event.entity.EntityZapEvent;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Villager;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityTransformEvent;
import org.bukkit.event.entity.EntityTransformEvent.TransformReason;

import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.EntityUtils;

public final class EntityTransformListener implements Listener {

    // Zap and Transform have separate Bukkit handler lists. Correlate the actual replacement,
    // not the last entity that happened to damage the original.
    private final Cache<UUID, String> zapActors = Caffeine.newBuilder().maximumSize(1024)
            .expireAfterWrite(10, TimeUnit.SECONDS).build();

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityZap(EntityZapEvent event) {
        if (event.isCancelled()) return;
        String actor = EntityUtils.getBreakUser(event.getBolt(), "#lightning");
        if (event.getEntity() instanceof Pig pig) {
            // Paper dispatches PigZapEvent instead of a generic LIGHTNING transform for pigs.
            EntityDeathListener.logEntityDeath(pig, actor);
            EntitySpawnTracking.handleTransformation(pig, event.getTransformedEntities());
            return;
        }
        if (!actor.startsWith("#")) zapActors.put(event.getReplacementEntity().getUniqueId(), actor);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onEntityTransform(EntityTransformEvent event) {
        if (event.isCancelled()) {
            return;
        }
        Entity entity = event.getEntity();
        EntitySpawnTracking.handleTransformation(entity, event.getTransformedEntities());
        if (!(entity instanceof LivingEntity)) {
            return;
        }

        TransformReason reason = event.getTransformReason();
        if (reason == TransformReason.LIGHTNING) {
            // Preserve Channeling trident player attribution when available
            String actor = zapActors.asMap().remove(event.getTransformedEntity().getUniqueId());
            EntityDeathListener.logEntityDeath((LivingEntity) entity, actor == null ? "#lightning" : actor);
        }
        else if (reason == TransformReason.INFECTION && entity instanceof Villager) {
            // Villager infected by zombie does not fire EntityDeathEvent; log as kill so villagers can be audited/rolled back
            Entity attacker = EntityUtils.getDamager(entity.getLastDamageCause());
            String actor = attacker instanceof Zombie ? EntityUtils.getBreakUser(attacker, "#zombie") : "#zombie";
            EntityDeathListener.logEntityDeath((LivingEntity) entity, actor);
        }
    }
}
