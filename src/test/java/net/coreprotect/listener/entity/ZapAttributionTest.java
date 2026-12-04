package net.coreprotect.listener.entity;

import static org.mockito.Mockito.*;

import java.util.UUID;
import com.destroystokyo.paper.event.entity.EntityZapEvent;
import org.bukkit.entity.*;
import org.bukkit.event.entity.EntityTransformEvent;
import org.bukkit.event.entity.EntityTransformEvent.TransformReason;
import org.junit.jupiter.api.Test;
import net.coreprotect.utility.EntitySpawnTracking;

class ZapAttributionTest {
    @Test
    void pigZapLogsWithoutWaitingForAGenericTransform() {
        var listener = new EntityTransformListener();
        var zap = mock(EntityZapEvent.class);
        var pig = mock(Pig.class);
        when(zap.getEntity()).thenReturn(pig);
        try (var tracking = mockStatic(EntitySpawnTracking.class); var deaths = mockStatic(EntityDeathListener.class)) {
            when(zap.isCancelled()).thenReturn(true);
            listener.onEntityZap(zap);
            deaths.verifyNoInteractions();
            when(zap.isCancelled()).thenReturn(false);
            listener.onEntityZap(zap);
            deaths.verify(() -> EntityDeathListener.logEntityDeath(pig, "#lightning"));
        }
    }

    @Test
    void onlyTheMatchingReplacementCanConsumeTheChannelingPlayer() {
        var listener = new EntityTransformListener();
        var zap = mock(EntityZapEvent.class);
        var bolt = mock(LightningStrike.class);
        var player = mock(Player.class);
        when(player.getName()).thenReturn("Alex");
        when(bolt.getCausingPlayer()).thenReturn(player);
        when(zap.getBolt()).thenReturn(bolt);
        Entity first = mock(Entity.class), other = mock(Entity.class);
        when(first.getUniqueId()).thenReturn(UUID.randomUUID());
        when(other.getUniqueId()).thenReturn(UUID.randomUUID());
        when(zap.getReplacementEntity()).thenReturn(first);
        var victim = mock(Villager.class);
        var change = mock(EntityTransformEvent.class);
        when(change.getEntity()).thenReturn(victim);
        when(change.getTransformReason()).thenReturn(TransformReason.LIGHTNING);
        when(change.getTransformedEntity()).thenReturn(other, first, first);
        try (var tracking = mockStatic(EntitySpawnTracking.class); var deaths = mockStatic(EntityDeathListener.class)) {
            listener.onEntityZap(zap);
            deaths.verifyNoInteractions();
            listener.onEntityTransform(change);
            listener.onEntityTransform(change);
            listener.onEntityTransform(change);
            deaths.verify(() -> EntityDeathListener.logEntityDeath(victim, "Alex"));
            deaths.verify(() -> EntityDeathListener.logEntityDeath(victim, "#lightning"), times(2));
            verify(victim, never()).getLastDamageCause();
        }
    }
}
