package top.minesunshineone.hyperprotect.farm;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.listener.block.BlockFertilizeListener;
import net.coreprotect.listener.block.BlockFromToListener;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.listener.player.PlayerCommandListener;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.MaterialUtils;

class ListenerBypassAndSecurityTest {

    private static ItemStack mockStack(Material mat, boolean hasMeta) {
        ItemStack s = mock(ItemStack.class);
        when(s.getType()).thenReturn(mat);
        when(s.hasItemMeta()).thenReturn(hasMeta);
        when(s.getAmount()).thenReturn(1);
        return s;
    }

    @Test
    void b1HopperPickupEnforcesSwitchesAndPreservesPlayerDropsAndValuables() {
        Config worldCfg = new Config();
        worldCfg.CONTAINER_TRANSACTIONS = true;
        worldCfg.HOPPER_TRANSACTIONS = true;
        worldCfg.HOPPER_FILTER_META = false;

        // Default farm config: hopper-pickup=false, keep-player-drops=true, keep-valuable-meta=true
        FarmControlConfig defaults = FarmControlConfig.defaults();
        ItemStack dirt = mockStack(Material.DIRT, false);
        ItemStack diamond = mockStack(Material.DIAMOND, false);
        ItemStack namedPaper = mockStack(Material.PAPER, true);

        // Ownerless ground dirt is BLOCKED (stops 293 GB co_entity_container #hopper spam!)
        assertFalse(InventoryChangeListener.shouldLogHopperPickup(worldCfg, defaults, null, dirt));
        // Player-dropped dirt is 100% PRESERVED
        assertTrue(InventoryChangeListener.shouldLogHopperPickup(worldCfg, defaults, "Alice", dirt));
        // Valuable material or ItemMeta item is 100% PRESERVED even when ownerless
        assertTrue(InventoryChangeListener.shouldLogHopperPickup(worldCfg, defaults, null, diamond));
        assertTrue(InventoryChangeListener.shouldLogHopperPickup(worldCfg, defaults, null, namedPaper));

        // When hopper-pickup=true, HOPPER_TRANSACTIONS=false still blocks ownerless plain dirt!
        FarmControlConfig pickupOn = defaults.toBuilder().hopperPickup(true).build();
        worldCfg.HOPPER_TRANSACTIONS = false;
        assertFalse(InventoryChangeListener.shouldLogHopperPickup(worldCfg, pickupOn, null, dirt));

        // When HOPPER_FILTER_META=true, ownerless non-meta dirt is filtered out
        worldCfg.HOPPER_TRANSACTIONS = true;
        worldCfg.HOPPER_FILTER_META = true;
        assertFalse(InventoryChangeListener.shouldLogHopperPickup(worldCfg, pickupOn, null, dirt));
        assertTrue(InventoryChangeListener.shouldLogHopperPickup(worldCfg, pickupOn, null, namedPaper));
    }

    @Test
    void b6LiquidAttributionEnforcesNonRenewableOriginTimestampCap() {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(world.getName()).thenReturn("world");

        long origin = System.currentTimeMillis() - 10_000L; // 10s ago
        CacheHandler.propagateBlockSource(world, 100, 64, 100, "Griefer", Material.WATER, origin);

        CacheHandler.BlockSourceEntry entry = CacheHandler.getBlockSourceEntry(world, 100, 64, 100);
        assertNotNull(entry);
        assertEquals(origin, entry.originTimestampMillis(), "Propagated liquid must preserve original originTimestamp");

        long maxAgeMillis = 120_000L;
        // Within 120s hard cap -> stays attributed to "Griefer"
        assertEquals("Griefer", BlockFromToListener.resolveLiquidActor(entry, Material.WATER, origin + 60_000L, maxAgeMillis));
        // Past 120s hard cap (even if flow kept propagating!) -> degrades to #water so farm control suppresses loops!
        assertEquals("#water", BlockFromToListener.resolveLiquidActor(entry, Material.WATER, origin + 121_000L, maxAgeMillis));
        assertEquals("#lava", BlockFromToListener.resolveLiquidActor(entry, Material.LAVA, origin + 150_000L, maxAgeMillis));
    }

    @Test
    void b7EntityChangeFineGrainedSwitchesWorkIndependently() {
        FarmControlConfig cfg = FarmControlConfig.defaults();
        assertTrue(cfg.isEntityChangeAllowed("#wither"));
        assertTrue(cfg.isEntityChangeAllowed("#enderdragon"));
        assertTrue(cfg.isEntityChangeAllowed("#enderman"));
        assertTrue(cfg.isEntityChangeAllowed("#ravager"));
        assertFalse(cfg.isEntityChangeAllowed("#villager"));
        assertFalse(cfg.isEntityChangeAllowed("#sheep"));
        assertFalse(cfg.isEntityChangeAllowed("#fox"));
        assertFalse(cfg.isEntityChangeAllowed("#snowman"));
        // Real players are always allowed
        assertTrue(cfg.isEntityChangeAllowed("Steve"));
    }

    @Test
    void h6SensitiveCommandRedactionCoversPlainAndNamespacedCommands() {
        assertEquals("/login <redacted>", PlayerCommandListener.sanitizeAndRedactCommand("/login MySecretPass123"));
        assertEquals("/l <redacted>", PlayerCommandListener.sanitizeAndRedactCommand("/l p@ssw0rd"));
        assertEquals("/register <redacted>", PlayerCommandListener.sanitizeAndRedactCommand("/register pass1 pass1"));
        assertEquals("/reg <redacted>", PlayerCommandListener.sanitizeAndRedactCommand("/reg secret secret"));
        assertEquals("/changepassword <redacted>", PlayerCommandListener.sanitizeAndRedactCommand("/changepassword old new"));
        assertEquals("/cp <redacted>", PlayerCommandListener.sanitizeAndRedactCommand("/cp old new"));
        assertEquals("/passwd <redacted>", PlayerCommandListener.sanitizeAndRedactCommand("/passwd secret"));
        assertEquals("/auth <redacted>", PlayerCommandListener.sanitizeAndRedactCommand("/auth token123"));
        assertEquals("/2fa <redacted>", PlayerCommandListener.sanitizeAndRedactCommand("/2fa 482910"));
        assertEquals("/email <redacted>", PlayerCommandListener.sanitizeAndRedactCommand("/email add alice@example.com"));
        // Namespaced plugin prefix bypasses MUST also be redacted!
        assertEquals("/authme:login <redacted>", PlayerCommandListener.sanitizeAndRedactCommand("/authme:login Hunter2"));
        assertEquals("/nlogin:REG <redacted>", PlayerCommandListener.sanitizeAndRedactCommand("/nlogin:REG a b"));
        assertEquals("/fastlogin:changepassword <redacted>", PlayerCommandListener.sanitizeAndRedactCommand("/fastlogin:changepassword a b"));
        // Non-sensitive commands remain untouched
        assertEquals("/home base", PlayerCommandListener.sanitizeAndRedactCommand("/home base"));
        assertEquals("/login", PlayerCommandListener.sanitizeAndRedactCommand("/login"));
    }

    @Test
    void l3AndPgNulSanitizationStripsNulBytesAndTruncatesUtf8SafelyAt1024Bytes() {
        // NUL byte injection (PG COPY DoS vector) must be completely stripped
        String injected = "hello\u0000world\u0000!";
        assertEquals("helloworld!", Queue.sanitizeTextForStorage(injected, Queue.MAX_TEXT_UTF8_BYTES));
        assertEquals("/home base", PlayerCommandListener.sanitizeAndRedactCommand("/home\u0000 base\u0000"));

        // Multi-byte UTF-8 truncation (3-byte CJK chars) must never exceed 1024 UTF-8 bytes or corrupt characters
        String longCjk = "测".repeat(500); // 1500 UTF-8 bytes
        String truncated = Queue.sanitizeTextForStorage(longCjk, Queue.MAX_TEXT_UTF8_BYTES);
        assertNotNull(truncated);
        byte[] utf8 = truncated.getBytes(StandardCharsets.UTF_8);
        assertTrue(utf8.length <= Queue.MAX_TEXT_UTF8_BYTES, "UTF-8 byte length must be <= 1024, was " + utf8.length);
        assertEquals(341, truncated.length(), "1024 / 3 = 341 complete CJK characters");
        assertEquals("测".repeat(341), truncated);

        // 4-byte emoji surrogate pair truncation must never split a surrogate pair
        String longEmoji = "\uD83D\uDE80".repeat(300); // 1200 UTF-8 bytes
        String truncatedEmoji = Queue.sanitizeTextForStorage(longEmoji, Queue.MAX_TEXT_UTF8_BYTES);
        assertEquals(256 * 2, truncatedEmoji.length());
        assertEquals(1024, truncatedEmoji.getBytes(StandardCharsets.UTF_8).length);
    }

    @Test
    void cacheHandlerPackedCoordinatesAndMaterialUtilsStandardTypesCache() {
        // Negative & extreme coordinates pack without collision
        long k1 = CacheHandler.packBlockPos(-29_999_900, -64, 29_999_900);
        long k2 = CacheHandler.packBlockPos(-29_999_900, -63, 29_999_900);
        long k3 = CacheHandler.packBlockPos(29_999_900, 319, -29_999_900);
        assertNotEquals(k1, k2);
        assertNotEquals(k1, k3);
        assertNotEquals(k2, k3);

        // MaterialUtils zero-allocation standardTypes cache
        assertEquals(Material.STONE, MaterialUtils.getTypeFromStoredName("minecraft:stone"));
        assertEquals(Material.DIAMOND_BLOCK, MaterialUtils.getTypeFromStoredName("DIAMOND_BLOCK"));
        assertEquals(Material.OAK_LOG, MaterialUtils.getType("oak_log"));
        assertFalse(MaterialUtils.standardTypes().isEmpty());
    }

    @Test
    void b3DispenserBonemealClaimWindowUsesMonotonicNanoTimeAgainstWallClockDrift() throws Exception {
        var method = BlockFertilizeListener.class.getDeclaredMethod("isWithinDispenserClaimWindow", Object[].class, long.class, long.class);
        method.setAccessible(true);

        long baseNanos = 10_000_000_000L;
        long staleWallMillis = 1_700_000_000_000L;
        Object[] entry = new Object[] { staleWallMillis, "#dispenser", baseNanos };

        // Even if wall-clock jumped 5 seconds (NTP / VM jitter) AND 120ms elapsed (> old 50ms bug),
        // monotonic nanoTime within 250ms STILL accurately attributes to #dispenser!
        boolean claimed = (boolean) method.invoke(null, entry, baseNanos + 120_000_000L, staleWallMillis + 5_000L);
        assertTrue(claimed, "Monotonic nanoTime claim must survive wall-clock jump and 120ms Folia jitter");

        // After 300ms monotonic -> expires cleanly
        boolean expired = (boolean) method.invoke(null, entry, baseNanos + 300_000_000L, staleWallMillis + 300L);
        assertFalse(expired, "Expired claim beyond 250ms must not match");
    }

    @Test
    void farmControlEngineResetClearsCountersCleanly() {
        FarmControlEngine testEngine = new FarmControlEngine(FarmControlConfig.defaults(), () -> 1_750_000_000L);
        for (int i = 0; i < 10; i++) {
            testEngine.evaluateBlockEvent(FarmControlConfig.RuleId.LIQUID_COBBLE_AND_FLUSH, "#lava", "world", 1, 64, 1, Material.COBBLESTONE, null);
        }
        assertTrue(testEngine.totalSuppressedCount() > 0L);
        testEngine.resetStats();
        assertEquals(0L, testEngine.totalSuppressedCount());
    }
}
