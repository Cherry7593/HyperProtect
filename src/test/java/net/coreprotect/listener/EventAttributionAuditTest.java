package net.coreprotect.listener;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.entity.AnimalTamer;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.EnderCrystal;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LightningStrike;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Pig;
import org.bukkit.entity.Player;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.Wolf;
import org.bukkit.entity.WitherSkull;
import org.bukkit.event.block.CauldronLevelChangeEvent.ChangeReason;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.projectiles.BlockProjectileSource;
import org.junit.jupiter.api.Test;

import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.Decision;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.MobFarmCategory;
import top.minesunshineone.hyperprotect.farm.MachineContainerCoalescer;
import net.coreprotect.listener.block.BlockExplodeListener;
import net.coreprotect.listener.block.BlockFormListener;
import net.coreprotect.listener.block.CauldronLevelChangeListener;
import net.coreprotect.listener.entity.EntityExplodeListener;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.EntityUtils;

class EventAttributionAuditTest {

    @Test
    void tntCyclesTerminateAndOnlyRealPlayersOverrideTnt() {
        TNTPrimed a = mock(TNTPrimed.class), b = mock(TNTPrimed.class);
        when(a.getType()).thenReturn(EntityType.TNT);
        when(a.getSource()).thenReturn(b);
        when(b.getSource()).thenReturn(a);
        assertEquals("#tnt", EntityUtils.getBreakUser(a, null));
        when(b.getSource()).thenReturn(b);
        assertEquals("#tnt", EntityUtils.getBreakUser(a, null));
        Player player = mock(Player.class);
        when(player.getName()).thenReturn("Alex");
        when(b.getSource()).thenReturn(player);
        assertEquals("Alex", EntityUtils.getBreakUser(a, null));
        when(b.getSource()).thenReturn(mock(Pig.class));
        assertEquals("#tnt", EntityUtils.getBreakUser(a, null));
    }

    @Test
    void damageSourceCanIdentifyAShooterEvenWhenDirectProjectileHasNoShooter() {
        EntityDamageByEntityEvent hit = mock(EntityDamageByEntityEvent.class);
        var source = mock(org.bukkit.damage.DamageSource.class);
        Player shooter = mock(Player.class);
        when(hit.getDamageSource()).thenReturn(source);
        when(hit.getDamager()).thenReturn(mock(WitherSkull.class));
        when(source.getCausingEntity()).thenReturn(shooter);
        assertEquals(shooter, EntityUtils.getDamager(hit));
    }

    @Test
    void entityUtilsUnwrapsIndirectPlayerSources() {
        Player alice = mock(Player.class);
        when(alice.getName()).thenReturn("Alice");
        when(alice.getType()).thenReturn(EntityType.PLAYER);

        // 1. Player-primed TNT
        TNTPrimed tnt = mock(TNTPrimed.class);
        when(tnt.getType()).thenReturn(EntityType.TNT);
        when(tnt.getSource()).thenReturn(alice);
        assertEquals("Alice", EntityUtils.getBreakUser(tnt, "#tnt"));

        // Unowned TNT stays #tnt
        TNTPrimed naturalTnt = mock(TNTPrimed.class);
        when(naturalTnt.getType()).thenReturn(EntityType.TNT);
        when(naturalTnt.getSource()).thenReturn(null);
        assertEquals("#tnt", EntityUtils.getBreakUser(naturalTnt, "#tnt"));

        // 2. Tamed Wolf (even if owner is offline AnimalTamer)
        AnimalTamer bob = mock(AnimalTamer.class);
        when(bob.getName()).thenReturn("Bob");
        Wolf wolf = mock(Wolf.class);
        when(wolf.getType()).thenReturn(EntityType.WOLF);
        when(wolf.isTamed()).thenReturn(true);
        when(wolf.getOwner()).thenReturn(bob);
        assertEquals("Bob", EntityUtils.getBreakUser(wolf, "#wolf"));

        // 3. Lingering Potion AreaEffectCloud
        AreaEffectCloud cloud = mock(AreaEffectCloud.class);
        when(cloud.getType()).thenReturn(EntityType.AREA_EFFECT_CLOUD);
        when(cloud.getSource()).thenReturn(alice);
        assertEquals("Alice", EntityUtils.getBreakUser(cloud, "#area_effect_cloud"));

        // 4. Channeling Trident LightningStrike
        LightningStrike lightning = mock(LightningStrike.class);
        when(lightning.getType()).thenReturn(EntityType.LIGHTNING_BOLT);
        when(lightning.getCausingPlayer()).thenReturn(alice);
        assertEquals("Alice", EntityUtils.getBreakUser(lightning, "#lightning"));

        // 5. End Crystal broken by player
        EnderCrystal crystal = mock(EnderCrystal.class);
        when(crystal.getType()).thenReturn(EntityType.END_CRYSTAL);
        EntityDamageByEntityEvent crystalHit = mock(EntityDamageByEntityEvent.class);
        when(crystalHit.getDamager()).thenReturn(alice);
        when(crystal.getLastDamageCause()).thenReturn(crystalHit);
        assertEquals("Alice", EntityUtils.getBreakUser(crystal, "#end_crystal"));

        // 6. Orphaned WitherSkull attributes to #wither (not #explosion)
        WitherSkull skull = mock(WitherSkull.class);
        when(skull.getType()).thenReturn(EntityType.WITHER_SKULL);
        when(skull.getShooter()).thenReturn(null);
        assertEquals("#wither", EntityUtils.getBreakUser(skull, "#explosion"));
    }

    @Test
    void explosionListenersDefaultToClassicTagAndResolvePlayerWhenOptedIn() {
        Player steve = mock(Player.class);
        when(steve.getName()).thenReturn("Steve");
        when(steve.getType()).thenReturn(EntityType.PLAYER);

        // Creeper lit by flint-and-steel
        UUID creeperId = UUID.randomUUID();
        Creeper creeper = mock(Creeper.class);
        when(creeper.getUniqueId()).thenReturn(creeperId);
        when(creeper.getType()).thenReturn(EntityType.CREEPER);
        when(creeper.getIgniter()).thenReturn(steve);

        // Player-primed TNT
        TNTPrimed tnt = mock(TNTPrimed.class);
        when(tnt.getType()).thenReturn(EntityType.TNT);
        when(tnt.getSource()).thenReturn(steve);

        // Default (explosion-player-attribution=false): explosions use classic #tnt / #creeper tags
        assertEquals("#tnt", invokeEntityExplosionUser(tnt));
        assertEquals("#creeper", invokeEntityExplosionUser(creeper));

        // Dispensed fireball attributes to #dispenser
        WitherSkull dispensed = mock(WitherSkull.class);
        when(dispensed.getType()).thenReturn(EntityType.WITHER_SKULL);
        when(dispensed.getShooter()).thenReturn(mock(BlockProjectileSource.class));
        assertEquals("#dispenser", invokeEntityExplosionUser(dispensed));

        // Bed / Respawn Anchor detonator cache is skipped when explosion-player-attribution=false
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        Block bedBlock = mock(Block.class);
        when(bedBlock.getWorld()).thenReturn(world);
        when(bedBlock.getX()).thenReturn(10);
        when(bedBlock.getY()).thenReturn(64);
        when(bedBlock.getZ()).thenReturn(-20);
        when(bedBlock.getType()).thenReturn(Material.RED_BED);
        BlockState exploded = mock(BlockState.class);
        when(exploded.getWorld()).thenReturn(world);
        when(exploded.getX()).thenReturn(10);
        when(exploded.getY()).thenReturn(64);
        when(exploded.getZ()).thenReturn(-20);
        when(exploded.getType()).thenReturn(Material.RED_BED);
        BlockExplodeListener.recordBlockDetonator(bedBlock, "Steve");
        assertEquals(null, invokeConsumeBlockDetonator(exploded));

        // Opt-in (explosion-player-attribution=true): resolves detonator player
        FarmControlConfig prev = FarmControlConfig.active();
        try {
            FarmControlConfig.setActive(FarmControlConfig.defaults().toBuilder().explosionPlayerAttribution(true).build());
            assertEquals("Steve", invokeEntityExplosionUser(tnt));
            assertEquals("Steve", invokeEntityExplosionUser(creeper));
            // A creeper without a server-reported igniter remains natural.
            when(creeper.getIgniter()).thenReturn(null);
            assertEquals("#creeper", invokeEntityExplosionUser(creeper));

            BlockExplodeListener.recordBlockDetonator(bedBlock, "Steve");
            assertEquals("Steve", invokeConsumeBlockDetonator(exploded));
        }
        finally {
            FarmControlConfig.setActive(prev);
        }
    }

    @Test
    void concretePowderHardeningPreservesPlayerAttribution() {
        long now = System.currentTimeMillis();
        CacheHandler.BlockSourceEntry entry = new CacheHandler.BlockSourceEntry(now, now - 2000L, "Alex", Material.RED_CONCRETE_POWDER);
        String resolved = invokeResolveFormActor(entry, Material.RED_CONCRETE, now, 120_000L);
        assertEquals("Alex", resolved);
    }

    @Test
    void hopperGroundPickupBypassPreservesValuableItemsWhenContainerTransferDisabled() {
        org.bukkit.configuration.file.YamlConfiguration yaml = new org.bukkit.configuration.file.YamlConfiguration();
        yaml.set("logging.hopper-container-transfer", false);
        yaml.set("farm-control.container-coalescing.enabled", true);
        yaml.set("farm-control.container-coalescing.window-seconds", 30);
        FarmControlConfig cfg = FarmControlConfig.fromYaml(yaml);
        AtomicLong clock = new AtomicLong(10_000L);
        FarmControlEngine engine = new FarmControlEngine(cfg, () -> clock.get() / 1000L);
        MachineContainerCoalescer coalescer = new MachineContainerCoalescer(engine, clock::get);

        AtomicInteger emitted = new AtomicInteger();
        coalescer.setSinks((actor, loc, type, before, after) -> emitted.incrementAndGet(), null);

        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(world.getName()).thenReturn("world");
        Location loc = new Location(world, 5, 64, 5);

        ItemStack diamond = mock(ItemStack.class);
        when(diamond.getType()).thenReturn(Material.DIAMOND);
        when(diamond.getAmount()).thenReturn(1);
        when(diamond.clone()).thenReturn(diamond);

        // Regular container-to-container transfer is suppressed by hopper-container-transfer: false
        assertTrue(coalescer.recordBlockDelta("#hopper", loc, Material.HOPPER, new ItemStack[0], new ItemStack[] { diamond }, false));
        coalescer.flushAll();
        assertEquals(0, emitted.get(), "Regular hopper transfer must be suppressed when hopper-container-transfer=false");

        // Ground pickup with bypassActorSwitch=true is preserved!
        assertTrue(coalescer.recordBlockDelta("#hopper", loc, Material.HOPPER, new ItemStack[0], new ItemStack[] { diamond }, true));
        coalescer.flushAll();
        assertEquals(1, emitted.get(), "Hopper ground pickup with bypassActorSwitch=true must NOT be swallowed");
    }

    @Test
    void farmControlProtectsManualLivestockKillsShulkersLeashedPigsAndEnchantedGear() {
        org.bukkit.configuration.file.YamlConfiguration yaml = new org.bukkit.configuration.file.YamlConfiguration();
        yaml.set("logging.mob-farms.types.livestock", false);
        FarmControlConfig cfg = FarmControlConfig.fromYaml(yaml);
        FarmControlEngine engine = new FarmControlEngine(cfg, () -> 1000L);

        // Environmental livestock kill IS suppressed by types.livestock: false
        assertEquals(Decision.SUPPRESS_DROP, engine.evaluateMobFarmKill("#cramming", "world", 0, 64, 0, "COW", DamageCause.CRAMMING, false));
        // Real player manually killing a cow is NEVER suppressed by types.livestock: false
        assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("Steve", "world", 0, 64, 0, "COW", DamageCause.ENTITY_ATTACK, false));

        // Shulker is protected
        assertTrue(FarmControlEngine.isProtectedEntityTypeName("SHULKER"));

        // Leashed mob is protected
        LivingEntity leashed = mock(LivingEntity.class);
        when(leashed.getType()).thenReturn(EntityType.COW);
        when(leashed.isLeashed()).thenReturn(true);
        assertTrue(FarmControlEngine.isProtectedEntity(leashed, cfg));

        // Saddled pig is protected
        Pig saddledPig = mock(Pig.class);
        when(saddledPig.getType()).thenReturn(EntityType.PIG);
        when(saddledPig.hasSaddle()).thenReturn(true);
        assertTrue(FarmControlEngine.isProtectedEntity(saddledPig, cfg));

        // Mob holding player-dropped gear (dropChance == 2.0f) is protected
        LivingEntity armed = mock(LivingEntity.class);
        when(armed.getType()).thenReturn(EntityType.ZOMBIE);
        EntityEquipment eq = mock(EntityEquipment.class);
        ItemStack sword = mock(ItemStack.class);
        when(sword.getType()).thenReturn(Material.IRON_SWORD);
        when(eq.getItemInMainHand()).thenReturn(sword);
        when(eq.getItemInMainHandDropChance()).thenReturn(2.0f);
        when(armed.getEquipment()).thenReturn(eq);
        assertTrue(FarmControlEngine.isProtectedEntity(armed, cfg));

        // Plain zombie without gear is not protected
        LivingEntity plain = mock(LivingEntity.class);
        when(plain.getType()).thenReturn(EntityType.ZOMBIE);
        assertFalse(FarmControlEngine.isProtectedEntity(plain, cfg));
    }

    @Test
    void cauldronLevelChangeResolvesActors() {
        Player player = mock(Player.class);
        when(player.getName()).thenReturn("Alex");
        when(player.getType()).thenReturn(EntityType.PLAYER);

        assertEquals("Alex", invokeCauldronActor(player, ChangeReason.BUCKET_EMPTY));
        assertEquals("#rain", invokeCauldronActor(null, ChangeReason.NATURAL_FILL));
        assertEquals("#fire", invokeCauldronActor(null, ChangeReason.EVAPORATE));
        assertEquals("#cauldron", invokeCauldronActor(null, ChangeReason.UNKNOWN));
    }

    @Test
    void newLoggingAndAttributionSwitchesParseFromBundledConfigAndRespectToggle() throws Exception {
        try (var in = getClass().getClassLoader().getResourceAsStream("config.yml")) {
            assertTrue(in != null);
            var yaml = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
                    new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(10, yaml.getInt("maximum-pool-size"));
            FarmControlConfig cfg = FarmControlConfig.fromYaml(yaml);
            assertFalse(cfg.isDispenserShear());
            assertFalse(cfg.isFrostWalker());
            assertTrue(cfg.isSpongeAbsorb());
            assertTrue(cfg.isCauldronChange());
            assertFalse(cfg.isCauldronNaturalChange());
            assertTrue(cfg.isPlayerBlockModify());
            assertTrue(cfg.isBucketEntity());
            assertTrue(cfg.isIndirectPlayerAttribution());
            assertFalse(cfg.isExplosionPlayerAttribution());
            assertFalse(cfg.isHopperContainerTransfer());
            assertFalse(cfg.isEntityKillsEnvironmental());
            assertFalse(cfg.isMobFarmDropsPickup());
            assertEquals(FarmControlConfig.Mode.OBSERVE, cfg.getMode());
            assertTrue(cfg.isPlayerInteractionDedupEnabled());
            assertEquals(120, cfg.getFireTrackingMaxAgeSeconds());
            assertFalse(cfg.isBoatLilyPad());
            assertFalse(yaml.getBoolean("hopper-transactions"));
            assertFalse(yaml.getBoolean("player-messages"));
            assertFalse(yaml.getBoolean("player-commands"));
            assertFalse(yaml.getBoolean("player-sessions"));
            assertFalse(yaml.getBoolean("leaf-decay"));
            assertFalse(yaml.getBoolean("tree-growth"));
            assertFalse(yaml.getBoolean("mushroom-growth"));
            assertFalse(yaml.getBoolean("vine-growth"));
            assertFalse(yaml.getBoolean("sculk-spread"));
            assertFalse(yaml.getBoolean("water-flow"));
            assertTrue(yaml.getBoolean("lava-flow"));
        }

        // Verify indirect-player-attribution: false degrades TNT/Wolf back to #tnt / #wolf
        FarmControlConfig prev = FarmControlConfig.active();
        try {
            var overrideYaml = new org.bukkit.configuration.file.YamlConfiguration();
            overrideYaml.set("logging.indirect-player-attribution", false);
            overrideYaml.set("logging.fire-tracking-max-age-seconds", 300);
            overrideYaml.set("logging.frost-walker", true);
            overrideYaml.set("logging.cauldron-natural-change", true);
            overrideYaml.set("logging.entity-change.boat-lily-pad", false);
            FarmControlConfig disabledIndirect = FarmControlConfig.fromYaml(overrideYaml);
            assertEquals(300, disabledIndirect.getFireTrackingMaxAgeSeconds());
            assertTrue(disabledIndirect.isFrostWalker());
            assertTrue(disabledIndirect.isCauldronNaturalChange());
            assertFalse(disabledIndirect.isBoatLilyPad());
            assertFalse(disabledIndirect.isEntityChangeAllowed("#boat"));

            FarmControlConfig.setActive(disabledIndirect);
            Player alice = mock(Player.class);
            when(alice.getName()).thenReturn("Alice");
            when(alice.getType()).thenReturn(EntityType.PLAYER);

            TNTPrimed tnt = mock(TNTPrimed.class);
            when(tnt.getType()).thenReturn(EntityType.TNT);
            when(tnt.getSource()).thenReturn(alice);
            assertEquals("#tnt", EntityUtils.getBreakUser(tnt, "#tnt"));
            assertEquals("#tnt", invokeEntityExplosionUser(tnt));
        }
        finally {
            FarmControlConfig.setActive(prev);
        }
    }

    // Reflection helpers for package-private methods across listener packages
    private static String invokeEntityExplosionUser(org.bukkit.entity.Entity entity) {
        try {
            var m = EntityExplodeListener.class.getDeclaredMethod("getExplosionUser", org.bukkit.entity.Entity.class);
            m.setAccessible(true);
            return (String) m.invoke(null, entity);
        }
        catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String invokeConsumeBlockDetonator(BlockState block) {
        try {
            var m = BlockExplodeListener.class.getDeclaredMethod("consumeBlockDetonator", BlockState.class);
            m.setAccessible(true);
            return (String) m.invoke(null, block);
        }
        catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String invokeResolveFormActor(CacheHandler.BlockSourceEntry entry, Material newType, long now, long maxAge) {
        try {
            var m = BlockFormListener.class.getDeclaredMethod("resolveSourceActor", CacheHandler.BlockSourceEntry.class, Material.class, long.class, long.class);
            m.setAccessible(true);
            return (String) m.invoke(null, entry, newType, now, maxAge);
        }
        catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String invokeCauldronActor(org.bukkit.entity.Entity entity, ChangeReason reason) {
        try {
            var m = CauldronLevelChangeListener.class.getDeclaredMethod("resolveActor", org.bukkit.entity.Entity.class, ChangeReason.class);
            m.setAccessible(true);
            return (String) m.invoke(null, entity, reason);
        }
        catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
