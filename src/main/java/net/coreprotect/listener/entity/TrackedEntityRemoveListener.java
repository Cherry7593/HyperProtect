package net.coreprotect.listener.entity;

import org.bukkit.entity.Entity;
import org.bukkit.entity.minecart.ExplosiveMinecart;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityRemoveEvent;

import net.coreprotect.listener.player.EntityInteractionListener;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.utility.EntitySpawnTracking;

public final class TrackedEntityRemoveListener implements Listener {

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemove(EntityRemoveEvent event) {
        Entity entity = event.getEntity();
        InventoryChangeListener.flushEntityContainer(entity);
        if (entity instanceof ExplosiveMinecart) {
            ExplosiveMinecart minecart = (ExplosiveMinecart) entity;
            switch (event.getCause()) {
                case DEATH:
                case HIT:
                    if (VehicleDestroyListener.completeTntRemoval(minecart)) {
                        return;
                    }
                    break;
                case EXPLODE:
                    VehicleDestroyListener.logTntExplosion(minecart);
                    return;
                default:
                    VehicleDestroyListener.cancelTntRemoval(minecart);
                    break;
            }
        }
        switch (event.getCause()) {
            case ENTER_BLOCK:
                EntitySpawnTracking.handleUnload(entity);
                return;
            case TRANSFORMATION:
            case UNLOAD:
                return;
            case DEATH:
            case HIT:
                if (!EntitySpawnTracking.isCushion(entity)) {
                    return;
                }
                break;
            case PLUGIN:
                if (EntitySpawnTracking.isCoreProtectRemoval(entity.getUniqueId())) {
                    return;
                }
                break;
            default:
                break;
        }

        if (EntitySpawnTracking.isTrackedOrPendingIdentity(entity)) {
            EntityInteractionListener.flushPendingInteractions(entity);
            EntitySpawnTracking.recordRemoval(entity);
        }
    }
}
