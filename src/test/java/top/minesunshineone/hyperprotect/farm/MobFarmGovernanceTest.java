package top.minesunshineone.hyperprotect.farm;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.IronGolem;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.entity.Wolf;
import org.bukkit.entity.Zombie;
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import top.minesunshineone.hyperprotect.farm.FarmControlConfig.Mode;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig.RuleId;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.Decision;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.HotspotSnapshot;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine.MobFarmCategory;
import net.coreprotect.language.LanguageService;
import net.coreprotect.listener.entity.CreatureSpawnListener;
import net.coreprotect.listener.entity.EntityDeathListener;
import net.coreprotect.listener.entity.EntityPickupItemListener;
import net.coreprotect.utility.ChatUtils;
import net.kyori.adventure.text.Component;

class MobFarmGovernanceTest {

    private static World mockWorld(String name) {
        World w = mock(World.class);
        when(w.getName()).thenReturn(name);
        return w;
    }

    private static LivingEntity mockMob(EntityType type, World world, int x, int y, int z) {
        LivingEntity entity = mock(LivingEntity.class);
        when(entity.getType()).thenReturn(type);
        when(entity.getLocation()).thenReturn(new Location(world, x, y, z));
        when(entity.customName()).thenReturn(null);
        when(entity.getCustomName()).thenReturn(null);
        return entity;
    }

    private static ItemStack mockItem(Material material, boolean hasMeta, boolean enchanted) {
        ItemStack stack = mock(ItemStack.class);
        when(stack.getType()).thenReturn(material);
        when(stack.hasItemMeta()).thenReturn(hasMeta);
        when(stack.getAmount()).thenReturn(16);
        if (enchanted) {
            when(stack.getEnchantments()).thenReturn(Collections.singletonMap(null, 1));
        }
        else {
            when(stack.getEnchantments()).thenReturn(Map.of());
        }
        return stack;
    }

    private static FarmControlConfig enforceConfig() {
        return FarmControlConfig.defaults().toBuilder().mode(Mode.ENFORCE).build();
    }

    @Test
    void defaultObserveModeLogsAllMobFarmKillsAndDropsWhileReportingHotspots() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        FarmControlEngine engine = new FarmControlEngine(FarmControlConfig.defaults(), clock::get);
        assertTrue(engine.config().isObserveOnly());

        for (int i = 0; i < 40; i++) {
            assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("GoldAFK", "world_nether",
                    120, 128, -40, "ZOMBIFIED_PIGLIN", DamageCause.ENTITY_ATTACK, false));
            assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("#lava", "world",
                    32, 70, -18, "IRON_GOLEM", DamageCause.LAVA, false));
            assertEquals(Decision.ALLOW, engine.evaluateMobFarmDropPickup("GoldAFK", "world_nether",
                    120, 128, -40, mockItem(Material.GOLD_NUGGET, false, false)));
        }

        List<HotspotSnapshot> top = engine.getTopHotspots(10);
        assertEquals(3, top.size(), "All 3 mob-farm hotspots must still be reported in observe mode");
        assertTrue(top.stream().anyMatch(h -> h.ruleKey().equals("mob-farm-kills:piglin")));
        assertTrue(top.stream().anyMatch(h -> h.ruleKey().equals("entity-kills-environmental:iron_golem")));
        assertTrue(top.stream().anyMatch(h -> h.ruleKey().equals("mob-farm-drops-pickup:piglin")));
    }

    @Test
    void piglinEndermanAndIronFarmThrottlingWithPeriodicSampling() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        FarmControlEngine engine = new FarmControlEngine(enforceConfig(), clock::get);

        // 1. Piglin Farm (AFK player killing Zombified Piglins in 8x8x8 kill chamber):
        // Default rule: window=120s, burst-allow=16, action=SAMPLE, sample-interval=300s
        int piglinAllowed = 0;
        int piglinSuppressed = 0;
        for (int i = 0; i < 60; i++) {
            clock.addAndGet(1); // 60 seconds total
            Decision d = engine.evaluateMobFarmKill("AFKGoldFarmer", "world_nether",
                    120 + (i % 4), 128, -40 + (i % 4), "ZOMBIFIED_PIGLIN", DamageCause.ENTITY_ATTACK, false);
            if (d == Decision.ALLOW) {
                piglinAllowed++;
            }
            else {
                piglinSuppressed++;
            }
        }
        assertEquals(16, piglinAllowed, "First 16 unnamed piglin kills in 8x8x8 must be allowed");
        assertEquals(44, piglinSuppressed, "Kills 17..60 within 300s sample window must be suppressed");
        assertTrue(engine.isMobFarmRegionHot("world_nether", 121, 128, -39));

        // After 300s sample interval elapses, exactly 1 summary sample kill is allowed, then suppressed again
        clock.addAndGet(245); // total elapsed since first kill = 305s >= 300s
        assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("AFKGoldFarmer", "world_nether",
                121, 128, -39, "ZOMBIFIED_PIGLIN", DamageCause.ENTITY_ATTACK, false),
                "Periodic 300s summary sample must be logged");
        clock.addAndGet(2);
        assertEquals(Decision.SUPPRESS_DROP, engine.evaluateMobFarmKill("AFKGoldFarmer", "world_nether",
                121, 128, -39, "ZOMBIFIED_PIGLIN", DamageCause.ENTITY_ATTACK, false),
                "Kills right after periodic sample must be suppressed again");

        // 2. Enderman Farm in The End (AFK player grinding Endermen)
        int endermanAllowed = 0;
        for (int i = 0; i < 40; i++) {
            if (engine.evaluateMobFarmKill("EndGrinder", "world_the_end", 0, 1, 0,
                    "ENDERMAN", DamageCause.ENTITY_SWEEP_ATTACK, false) == Decision.ALLOW) {
                endermanAllowed++;
            }
        }
        assertEquals(16, endermanAllowed, "Enderman farm must allow burst=16 then suppress");

        // 3. Iron Farm (environmental #lava kill chamber, default burst-allow=8)
        int ironAllowed = 0;
        int ironSuppressed = 0;
        for (int i = 0; i < 25; i++) {
            Decision d = engine.evaluateMobFarmKill("#lava", "world", 32, 70, -18,
                    "IRON_GOLEM", DamageCause.LAVA, false);
            if (d == Decision.ALLOW) {
                ironAllowed++;
            }
            else {
                ironSuppressed++;
            }
        }
        assertEquals(8, ironAllowed, "Iron farm environmental lava killer must allow burst=8");
        assertEquals(17, ironSuppressed, "Iron farm kills 9..25 must be suppressed");

        // Verify all 3 farms appear as distinct hotspots with correct category keys
        List<HotspotSnapshot> top = engine.getTopHotspots(10);
        assertEquals(3, top.size());
        assertTrue(top.stream().anyMatch(h -> h.ruleKey().equals("mob-farm-kills:piglin")));
        assertTrue(top.stream().anyMatch(h -> h.ruleKey().equals("mob-farm-kills:enderman")));
        assertTrue(top.stream().anyMatch(h -> h.ruleKey().equals("entity-kills-environmental:iron_golem")));
    }

    @Test
    void environmentalKillCausesAndLayer1SwitchWorkForAllTrapTypes() {
        // Verify all environmental trap actors & causes are recognized
        String[] envActors = {
                "#fall", "#cramming", "#suffocation", "#lava", "#magma_block", "#hot_floor",
                "#campfire", "#wither_rose", "#wither_effect", "#sweet_berry_bush", "#contact",
                "#trident", "#fire", "#drowning", "#freeze"
        };
        for (String actor : envActors) {
            assertTrue(FarmControlEngine.isEnvironmentalKill(actor, null),
                    "Expected environmental kill actor: " + actor);
        }
        assertFalse(FarmControlEngine.isEnvironmentalKill("#command", DamageCause.VOID));
        assertFalse(FarmControlEngine.isEnvironmentalKill("Steve", DamageCause.ENTITY_ATTACK));

        // When Layer 1 logging.mob-farms.entity-kills-environmental is false:
        // Unnamed environmental kills are dropped immediately (even on 1st kill), while protected mobs remain 100% logged!
        FarmControlConfig envOff = enforceConfig().toBuilder()
                .entityKillsEnvironmental(false)
                .build();
        FarmControlEngine engine = new FarmControlEngine(envOff, () -> 1_750_000_000L);

        assertEquals(Decision.SUPPRESS_DROP, engine.evaluateMobFarmKill("#fall", "world", 10, 64, 10,
                "ZOMBIFIED_PIGLIN", DamageCause.FALL, false));
        assertEquals(Decision.SUPPRESS_DROP, engine.evaluateMobFarmKill("#cramming", "world", 10, 64, 10,
                "COW", DamageCause.CRAMMING, false));
        // Single stray environmental kills below burst-allow must NOT falsely appear as a /hp farmtop hotspot!
        assertTrue(engine.getTopHotspots(10).isEmpty(),
                "Stray environmental deaths below burst-allow must not pollute /hp farmtop");
        // Once kills in the same 8x8x8 box exceed burst-allow (8), it IS recorded as a hotspot
        for (int i = 0; i < 8; i++) {
            assertEquals(Decision.SUPPRESS_DROP, engine.evaluateMobFarmKill("#fall", "world", 10, 64, 10,
                    "ZOMBIFIED_PIGLIN", DamageCause.FALL, false));
        }
        assertFalse(engine.getTopHotspots(10).isEmpty(),
                "Repeated environmental kills exceeding burst-allow must be recorded as a hotspot");
        // Protected mob dying to lava is STILL 100% ALLOW even with entity-kills-environmental: false
        assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("#lava", "world", 10, 64, 10,
                "VILLAGER", DamageCause.LAVA, false));
        assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("#fall", "world", 10, 64, 10,
                "ZOMBIFIED_PIGLIN", DamageCause.FALL, true));
    }

    @Test
    void zeroFalsePositiveGuardrailsProtectNamedVillagersPetsMountsHappyGhastCopperGolemBossesAndEquipment() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        FarmControlEngine engine = new FarmControlEngine(enforceConfig(), clock::get);
        World world = mockWorld("world");

        // Pre-heat a Piglin farm kill chamber at (100, 64, 100) so unnamed mobs there ARE suppressed
        for (int i = 0; i < 30; i++) {
            engine.evaluateMobFarmKill("AFKFarmer", "world", 100, 64, 100, "ZOMBIFIED_PIGLIN", DamageCause.ENTITY_ATTACK, false);
        }
        assertEquals(Decision.SUPPRESS_DROP,
                engine.evaluateMobFarmKill("AFKFarmer", "world", 100, 64, 100, "ZOMBIFIED_PIGLIN", DamageCause.ENTITY_ATTACK, false));

        // 1. Named Zombified Piglin (Paper Adventure customName) in the EXACT same hot kill chamber -> 100% ALLOW!
        LivingEntity namedPiglin = mockMob(EntityType.ZOMBIFIED_PIGLIN, world, 100, 64, 100);
        when(namedPiglin.customName()).thenReturn(Component.text("Piggy Boss"));
        assertFalse(EntityDeathListener.shouldSuppressMobFarmKill("AFKFarmer", namedPiglin, DamageCause.ENTITY_ATTACK, engine));

        // 2. Villager -> 100% ALLOW
        Villager villager = mock(Villager.class);
        when(villager.getType()).thenReturn(EntityType.VILLAGER);
        when(villager.getLocation()).thenReturn(new Location(world, 100, 64, 100));
        assertFalse(EntityDeathListener.shouldSuppressMobFarmKill("Griefer", villager, DamageCause.ENTITY_ATTACK, engine));

        // 3. Tamed Wolf -> 100% ALLOW
        Wolf tamedWolf = mock(Wolf.class);
        when(tamedWolf.getType()).thenReturn(EntityType.WOLF);
        when(tamedWolf.isTamed()).thenReturn(true);
        when(tamedWolf.getLocation()).thenReturn(new Location(world, 100, 64, 100));
        assertFalse(EntityDeathListener.shouldSuppressMobFarmKill("Griefer", tamedWolf, DamageCause.ENTITY_ATTACK, engine));

        // 4. Player-created Iron Golem -> 100% ALLOW (vs village iron-farm golem -> suppressed)
        for (int i = 0; i < 15; i++) {
            engine.evaluateMobFarmKill("#lava", "world", 100, 64, 100, "IRON_GOLEM", DamageCause.LAVA, false);
        }
        IronGolem playerGolem = mock(IronGolem.class);
        when(playerGolem.getType()).thenReturn(EntityType.IRON_GOLEM);
        when(playerGolem.isPlayerCreated()).thenReturn(true);
        when(playerGolem.getLocation()).thenReturn(new Location(world, 100, 64, 100));
        assertFalse(EntityDeathListener.shouldSuppressMobFarmKill("#lava", playerGolem, DamageCause.LAVA, engine));

        IronGolem villageGolem = mock(IronGolem.class);
        when(villageGolem.getType()).thenReturn(EntityType.IRON_GOLEM);
        when(villageGolem.isPlayerCreated()).thenReturn(false);
        when(villageGolem.getLocation()).thenReturn(new Location(world, 100, 64, 100));
        assertTrue(EntityDeathListener.shouldSuppressMobFarmKill("#lava", villageGolem, DamageCause.LAVA, engine));

        // 5. Protected entity type names (1.21.1–26.3 string-safe, zero NoSuchFieldError!)
        String[] protectedTypes = {
                "VILLAGER", "WANDERING_TRADER", "ALLAY", "COPPER_GOLEM",
                "HORSE", "DONKEY", "MULE", "LLAMA", "CAMEL", "STRIDER", "HAPPY_GHAST",
                "SNIFFER", "PANDA", "AXOLOTL", "DOLPHIN",
                "ARMOR_STAND", "ITEM_FRAME", "GLOW_ITEM_FRAME", "PAINTING", "CUSHION",
                "ENDER_DRAGON", "WITHER", "WARDEN", "ELDER_GUARDIAN", "ZOMBIE_VILLAGER"
        };
        for (String typeName : protectedTypes) {
            assertTrue(FarmControlEngine.isProtectedEntityTypeName(typeName), "Must protect " + typeName);
            assertNull(FarmControlEngine.classifyMobFarmCategory(typeName), "Must never classify protected " + typeName + " as farm mob");
            assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("Griefer", "world", 100, 64, 100,
                    typeName, DamageCause.ENTITY_ATTACK, false), "Must never suppress " + typeName);
            assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("#lava", "world", 100, 64, 100,
                    typeName, DamageCause.LAVA, false), "Must never environmentally suppress " + typeName);
        }

        // Unknown future 26.x+ entity type fails safe -> NEVER suppressed
        assertNull(FarmControlEngine.classifyMobFarmCategory("FUTURE_27_MYSTERY_MOB"));
        assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("Alice", "world", 100, 64, 100,
                "FUTURE_27_MYSTERY_MOB", DamageCause.ENTITY_ATTACK, false));

        // 6. Mob wearing custom/valuable player equipment (Diamond Sword or Named Gear) -> 100% ALLOW
        Zombie gearedZombie = mock(Zombie.class);
        when(gearedZombie.getType()).thenReturn(EntityType.ZOMBIE);
        when(gearedZombie.getLocation()).thenReturn(new Location(world, 100, 64, 100));
        EntityEquipment eq = mock(EntityEquipment.class);
        ItemStack diamondSword = mockItem(Material.DIAMOND_SWORD, false, false);
        when(eq.getItemInMainHand()).thenReturn(diamondSword);
        when(gearedZombie.getEquipment()).thenReturn(eq);
        assertTrue(FarmControlEngine.isProtectedEntity(gearedZombie, FarmControlConfig.defaults()));

        Zombie namedSwordZombie = mock(Zombie.class);
        when(namedSwordZombie.getType()).thenReturn(EntityType.ZOMBIE);
        when(namedSwordZombie.getLocation()).thenReturn(new Location(world, 100, 64, 100));
        EntityEquipment eq2 = mock(EntityEquipment.class);
        ItemStack namedIronSword = mockItem(Material.IRON_SWORD, true, false);
        ItemMeta meta = mock(ItemMeta.class);
        when(meta.hasDisplayName()).thenReturn(true);
        when(namedIronSword.getItemMeta()).thenReturn(meta);
        when(eq2.getItemInMainHand()).thenReturn(namedIronSword);
        when(namedSwordZombie.getEquipment()).thenReturn(eq2);
        assertTrue(FarmControlEngine.isProtectedEntity(namedSwordZombie, FarmControlConfig.defaults()));

        // Natural Zombified Piglin holding default GOLDEN_SWORD (even enchanted without display name) -> NOT protected
        LivingEntity naturalPiglin = mockMob(EntityType.ZOMBIFIED_PIGLIN, world, 100, 64, 100);
        EntityEquipment pigEq = mock(EntityEquipment.class);
        ItemStack goldSword = mockItem(Material.GOLDEN_SWORD, true, true);
        ItemMeta plainEnchMeta = mock(ItemMeta.class);
        when(plainEnchMeta.hasDisplayName()).thenReturn(false);
        when(plainEnchMeta.hasLore()).thenReturn(false);
        when(goldSword.getItemMeta()).thenReturn(plainEnchMeta);
        when(pigEq.getItemInMainHand()).thenReturn(goldSword);
        when(naturalPiglin.getEquipment()).thenReturn(pigEq);
        assertFalse(FarmControlEngine.isProtectedEntity(naturalPiglin, FarmControlConfig.defaults()));

        // 7. Manual player slaughter of livestock (e.g. griefer killing 30 sheep) -> 100% ALLOW!
        for (int i = 0; i < 30; i++) {
            assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("Griefer", "world", 10, 64, 10,
                    "SHEEP", DamageCause.ENTITY_ATTACK, false));
        }
    }

    @Test
    void creatureSpawnListenerSkipsUnnamedMobFarmSpawnsButPreservesPlayerSpawnsAndNamedEntities() {
        FarmControlConfig defaults = FarmControlConfig.defaults(); // mob-farm-spawns = false
        World world = mockWorld("world_nether");

        LivingEntity unnamedPiglin = mockMob(EntityType.ZOMBIFIED_PIGLIN, world, 10, 128, 10);
        assertTrue(CreatureSpawnListener.shouldSkipMobFarmSpawn(unnamedPiglin, SpawnReason.NETHER_PORTAL, defaults));
        assertTrue(CreatureSpawnListener.shouldSkipMobFarmSpawn(unnamedPiglin, SpawnReason.SPAWNER, defaults));
        assertTrue(CreatureSpawnListener.shouldSkipMobFarmSpawn(unnamedPiglin, SpawnReason.VILLAGE_DEFENSE, defaults));
        assertTrue(CreatureSpawnListener.shouldSkipMobFarmSpawn(unnamedPiglin, SpawnReason.RAID, defaults));
        assertTrue(CreatureSpawnListener.shouldSkipMobFarmSpawn(unnamedPiglin, SpawnReason.SLIME_SPLIT, defaults));
        assertTrue(CreatureSpawnListener.shouldSkipMobFarmSpawn(unnamedPiglin, SpawnReason.DROWNED, defaults));
        assertTrue(CreatureSpawnListener.shouldSkipMobFarmSpawn(unnamedPiglin, SpawnReason.REINFORCEMENTS, defaults));
        assertTrue(CreatureSpawnListener.isMobFarmSpawnReasonName("TRIAL_SPAWNER"));

        // Player spawn eggs & breeding are NEVER skipped
        assertFalse(CreatureSpawnListener.shouldSkipMobFarmSpawn(unnamedPiglin, SpawnReason.SPAWNER_EGG, defaults));
        assertFalse(CreatureSpawnListener.shouldSkipMobFarmSpawn(unnamedPiglin, SpawnReason.BREEDING, defaults));

        // Custom-named entity even from SPAWNER / NETHER_PORTAL is NEVER skipped
        LivingEntity namedMob = mockMob(EntityType.ZOMBIE, world, 10, 64, 10);
        when(namedMob.customName()).thenReturn(Component.text("NamedGuard"));
        assertFalse(CreatureSpawnListener.shouldSkipMobFarmSpawn(namedMob, SpawnReason.SPAWNER, defaults));

        // Explicit opt-in logging.mob-farms.mob-farm-spawns: true disables skipping
        FarmControlConfig spawnsOn = defaults.toBuilder().mobFarmSpawns(true).build();
        assertFalse(CreatureSpawnListener.shouldSkipMobFarmSpawn(unnamedPiglin, SpawnReason.NETHER_PORTAL, spawnsOn));
    }

    @Test
    void mobFarmDropsPickupThrottlesPlainBulkDropsAndAlwaysPreservesEnchantedNbtAndValuables() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        FarmControlEngine engine = new FarmControlEngine(enforceConfig(), clock::get);
        World world = mockWorld("world_nether");
        Player player = mock(Player.class);
        when(player.getName()).thenReturn("AFKFarmer");
        Location farmLoc = new Location(world, 120, 128, -40);

        ItemStack plainGoldNugget = mockItem(Material.GOLD_NUGGET, false, false);
        ItemStack enchantedGoldSword = mockItem(Material.GOLDEN_SWORD, true, true);
        ItemStack namedRottenFlesh = mockItem(Material.ROTTEN_FLESH, true, false);
        ItemStack diamond = mockItem(Material.DIAMOND, false, false);
        ItemStack witherSkull = mockItem(Material.WITHER_SKELETON_SKULL, false, false);
        ItemStack shulkerBox = mockItem(Material.SHULKER_BOX, false, false);

        // Default burst-allow = 24 pickups in 60s for plain bulk drops
        int allowed = 0;
        int suppressed = 0;
        for (int i = 0; i < 40; i++) {
            if (EntityPickupItemListener.shouldLogItemPickup(player, farmLoc, plainGoldNugget, engine)) {
                allowed++;
            }
            else {
                suppressed++;
            }
        }
        assertEquals(24, allowed, "First 24 plain bulk drop pickups in 8x8x8 must be allowed");
        assertEquals(16, suppressed, "Subsequent plain bulk drop pickups must be suppressed");

        // Enchanted, custom NBT/ItemMeta, diamond, wither skull, and shulker box are ALWAYS 100% preserved!
        assertTrue(EntityPickupItemListener.shouldLogItemPickup(player, farmLoc, enchantedGoldSword, engine));
        assertTrue(EntityPickupItemListener.shouldLogItemPickup(player, farmLoc, namedRottenFlesh, engine));
        assertTrue(EntityPickupItemListener.shouldLogItemPickup(player, farmLoc, diamond, engine));
        assertTrue(EntityPickupItemListener.shouldLogItemPickup(player, farmLoc, witherSkull, engine));
        assertTrue(EntityPickupItemListener.shouldLogItemPickup(player, farmLoc, shulkerBox, engine));
    }

    @Test
    void farmTopCommandRendersChineseMobFarmClassificationsAndConfigParsesMobFarmYaml() {
        LanguageService.loadLocal(null, "zh-cn", null);

        // Verify all major mob-farm Chinese classification labels
        assertEquals("猪人塔 (僵尸猪灵)", FarmControlEngine.formatRuleDisplay("mob-farm-kills:piglin", true));
        assertEquals("小黑塔 (末影人)", FarmControlEngine.formatRuleDisplay("mob-farm-kills:enderman", true));
        assertEquals("刷铁机 (铁傀儡) · 环境处死", FarmControlEngine.formatRuleDisplay("entity-kills-environmental:iron_golem", true));
        assertEquals("守卫者塔", FarmControlEngine.formatRuleDisplay("mob-farm-kills:guardian", true));
        assertEquals("凋灵骷髅塔", FarmControlEngine.formatRuleDisplay("mob-farm-kills:wither_skeleton", true));
        assertEquals("烈焰人塔", FarmControlEngine.formatRuleDisplay("mob-farm-kills:blaze", true));
        assertEquals("女巫塔", FarmControlEngine.formatRuleDisplay("mob-farm-kills:witch", true));
        assertEquals("史莱姆塔", FarmControlEngine.formatRuleDisplay("mob-farm-kills:slime", true));
        assertEquals("袭击塔", FarmControlEngine.formatRuleDisplay("mob-farm-kills:raid", true));
        assertEquals("恶魂塔", FarmControlEngine.formatRuleDisplay("mob-farm-kills:ghast", true));
        assertEquals("溺尸塔", FarmControlEngine.formatRuleDisplay("mob-farm-kills:drowned", true));
        assertEquals("刷怪笼/通用刷怪塔", FarmControlEngine.formatRuleDisplay("mob-farm-kills:generic", true));
        assertEquals("猪人塔 (僵尸猪灵) · 大宗掉落", FarmControlEngine.formatRuleDisplay("mob-farm-drops-pickup:piglin", true));

        // Verify YAML parsing of logging.mob-farms and farm-control.rules.*
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("logging.mob-farms.entity-kills-environmental", false);
        yaml.set("logging.mob-farms.mob-farm-kills", true);
        yaml.set("logging.mob-farms.mob-farm-spawns", false);
        yaml.set("logging.mob-farms.mob-farm-drops-pickup", false);
        yaml.set("logging.mob-farms.protect-equipped-mobs", true);
        yaml.set("logging.mob-farms.throttle-player-afk-kills", false);
        yaml.set("farm-control.rules.mob-farm-kills.burst-allow", 20);
        yaml.set("farm-control.rules.entity-kills-environmental.burst-allow", 12);
        yaml.set("farm-control.rules.mob-farm-drops-pickup.window-seconds", 45);

        FarmControlConfig cfg = FarmControlConfig.fromYaml(yaml);
        assertFalse(cfg.isEntityKillsEnvironmental());
        assertTrue(cfg.isMobFarmKills());
        assertFalse(cfg.isMobFarmSpawns());
        assertFalse(cfg.isMobFarmDropsPickup());
        assertTrue(cfg.isProtectEquippedMobs());
        assertFalse(cfg.isThrottlePlayerAfkKills());
        assertEquals(20, cfg.getRule(RuleId.MOB_FARM_KILLS).burstAllow());
        assertEquals(12, cfg.getRule(RuleId.ENTITY_KILLS_ENVIRONMENTAL).burstAllow());
        assertEquals(45, cfg.getRule(RuleId.MOB_FARM_DROPS_PICKUP).windowSeconds());

        // Verify MobFarmCategory configKey roundtrip (underscore and hyphen keys)
        for (MobFarmCategory cat : MobFarmCategory.values()) {
            assertEquals(cat, MobFarmCategory.fromConfigKey(cat.configKey()));
            assertEquals(cat, MobFarmCategory.fromConfigKey(cat.configKey().replace('_', '-')));
        }
    }

    @Test
    void explicitMobFarmSwitchesAndPerTypeTogglesTakeEffectEvenInObserveModeWhileProtectingIronLawMobs() {
        AtomicLong clock = new AtomicLong(1_750_000_000L);
        World world = mockWorld("world_nether");

        // Configure global mode: OBSERVE, with explicit hard switches turned off
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("farm-control.enabled", true);
        yaml.set("farm-control.mode", "observe");
        yaml.set("logging.mob-farms.entity-kills-environmental", false);
        yaml.set("logging.mob-farms.mob-farm-kills", true);
        yaml.set("logging.mob-farms.mob-farm-drops-pickup", false);
        yaml.set("logging.mob-farms.types.piglin", false);
        yaml.set("logging.mob-farms.types.iron-golem", false);
        yaml.set("logging.mob-farms.types.wither_skeleton", false);

        FarmControlConfig cfg = FarmControlConfig.fromYaml(yaml);
        assertTrue(cfg.isObserveOnly());
        assertFalse(cfg.isEntityKillsEnvironmental());
        assertFalse(cfg.isMobFarmDropsPickup());
        assertFalse(cfg.isMobFarmTypeEnabled(MobFarmCategory.PIGLIN));
        assertFalse(cfg.isMobFarmTypeEnabled(MobFarmCategory.IRON_GOLEM));
        assertFalse(cfg.isMobFarmTypeEnabled(MobFarmCategory.WITHER_SKELETON));
        assertTrue(cfg.isMobFarmTypeEnabled(MobFarmCategory.ENDERMAN));

        FarmControlEngine engine = new FarmControlEngine(cfg, clock::get);

        // 1. entity-kills-environmental: false -> SUPPRESS_DROP even in mode: observe
        assertEquals(Decision.SUPPRESS_DROP, engine.evaluateMobFarmKill("#fall", "world_the_end",
                0, 1, 0, "ENDERMAN", DamageCause.FALL, false));
        // 2. types.piglin: false -> SUPPRESS_DROP for unnamed piglin even in mode: observe (both player kill & env kill)
        for (int i = 0; i < 20; i++) {
            assertEquals(Decision.SUPPRESS_DROP, engine.evaluateMobFarmKill("GoldAFK", "world_nether",
                    120, 128, -40, "ZOMBIFIED_PIGLIN", DamageCause.ENTITY_ATTACK, false));
        }
        // 3. types.enderman is still true + mode: observe -> dynamic threshold still returns ALLOW (observe-only)
        for (int i = 0; i < 25; i++) {
            assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("EndGrinder", "world_the_end",
                    0, 1, 0, "ENDERMAN", DamageCause.ENTITY_ATTACK, false));
        }
        // 4. mob-farm-drops-pickup: false in hot piglin kill chamber -> SUPPRESS_DROP even in mode: observe
        assertTrue(engine.isMobFarmRegionHot("world_nether", 120, 128, -40));
        assertEquals(Decision.SUPPRESS_DROP, engine.evaluateMobFarmDropPickup("GoldAFK", "world_nether",
                120, 128, -40, mockItem(Material.GOLD_NUGGET, false, false)));
        // Valuable / enchanted item in same hot kill chamber -> STILL 100% ALLOW
        assertEquals(Decision.ALLOW, engine.evaluateMobFarmDropPickup("GoldAFK", "world_nether",
                120, 128, -40, mockItem(Material.GOLDEN_SWORD, true, true)));

        // 5. Protected mobs are NEVER suppressed even when entity-kills-environmental=false and types.*=false
        LivingEntity namedPiglin = mockMob(EntityType.ZOMBIFIED_PIGLIN, world, 120, 128, -40);
        when(namedPiglin.customName()).thenReturn(Component.text("NamedPiggy"));
        assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("GoldAFK", namedPiglin, DamageCause.ENTITY_ATTACK));
        assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("#lava", "world", 10, 64, 10, "VILLAGER", DamageCause.LAVA, false));
        assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("#lava", "world", 10, 64, 10, "COPPER_GOLEM", DamageCause.LAVA, false));
        assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("#fall", "world", 10, 64, 10, "WITHER", DamageCause.FALL, false));
        IronGolem playerGolem = mock(IronGolem.class);
        when(playerGolem.getType()).thenReturn(EntityType.IRON_GOLEM);
        when(playerGolem.isPlayerCreated()).thenReturn(true);
        when(playerGolem.getLocation()).thenReturn(new Location(world, 120, 128, -40));
        assertEquals(Decision.ALLOW, engine.evaluateMobFarmKill("#lava", playerGolem, DamageCause.LAVA));

        // 6. mob-farm-kills: false in observe mode -> SUPPRESS_DROP for unnamed non-environmental kills
        FarmControlConfig killsOffObserve = FarmControlConfig.defaults().toBuilder()
                .mode(Mode.OBSERVE)
                .mobFarmKills(false)
                .build();
        FarmControlEngine killsOffEngine = new FarmControlEngine(killsOffObserve, clock::get);
        assertEquals(Decision.SUPPRESS_DROP, killsOffEngine.evaluateMobFarmKill("EndGrinder", "world_the_end",
                0, 1, 0, "ENDERMAN", DamageCause.ENTITY_ATTACK, false));
        assertEquals(Decision.ALLOW, killsOffEngine.evaluateMobFarmKill("Griefer", "world",
                0, 64, 0, "VILLAGER", DamageCause.ENTITY_ATTACK, false));
    }
}
