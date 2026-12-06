package net.coreprotect.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.coreprotect.CoreProtectAPI;
import net.coreprotect.command.ApplyCommand;
import net.coreprotect.command.CommandRouter;
import net.coreprotect.command.GiveCommand;
import net.coreprotect.command.TabHandler;
import net.coreprotect.command.TeleportCommand;
import net.coreprotect.command.parser.GivableItemIdParser;
import net.coreprotect.command.parser.MaterialParser;
import net.coreprotect.command.parser.MessageFilterParser;
import net.coreprotect.command.parser.ParserUtils;
import net.coreprotect.command.parser.UserParser;
import net.coreprotect.database.LookupRaw;

class CommandSecurityTest {

    @AfterEach
    void cleanStores() {
        TeleportCommand.clearSessionCoordinatesForTesting();
        GiveCommand.clearTokensForTesting();
    }

    @Test
    void parameterBombCeilingsRejectOversizedInputs() {
        // Total command length > 512 chars
        String longArg = "u:" + "a".repeat(520);
        assertTrue(ParserUtils.isCommandLengthExceeded(new String[] { "l", longArg }));
        assertFalse(ParserUtils.isCommandLengthExceeded(new String[] { "l", "u:Alice", "t:1h" }));

        // u: > 16 distinct users
        StringBuilder userBomb = new StringBuilder("u:");
        for (int i = 0; i < 20; i++) {
            if (i > 0) {
                userBomb.append(',');
            }
            userBomb.append("player").append(i);
        }
        String[] userBombArgs = new String[] { "l", userBomb.toString() };
        assertTrue(UserParser.exceedsUserLimit(userBombArgs));
        assertEquals(UserParser.MAX_USERS, UserParser.parseUsers(userBombArgs).size());

        // Deduplicated users <= 16 are allowed
        String[] dupUsers = new String[] { "l", "u:Alice,alice,ALICE,Bob" };
        assertFalse(UserParser.exceedsUserLimit(dupUsers));
        assertEquals(2, UserParser.parseUsers(dupUsers).size());

        // f: > 5 filters or filter > 64 chars
        MessageFilterParser.ParseResult tooManyFilters = MessageFilterParser.parse(
                new String[] { "l", "a:chat", "f:aaa,bbb,ccc,ddd,eee,fff" });
        assertTrue(tooManyFilters.exceedsFilterLimit());

        MessageFilterParser.ParseResult tooLongFilter = MessageFilterParser.parse(
                new String[] { "l", "a:chat", "f:" + "x".repeat(65) });
        assertTrue(tooLongFilter.exceedsFilterLimit());
        assertTrue(tooLongFilter.hasInvalidLength());

        MessageFilterParser.ParseResult validFilters = MessageFilterParser.parse(
                new String[] { "l", "a:chat", "f:hello,world" });
        assertFalse(validFilters.exceedsFilterLimit());
        assertFalse(validFilters.hasInvalidLength());

        // i: > 64 tokens rejected
        StringBuilder matBomb = new StringBuilder("i:");
        for (int i = 0; i < 70; i++) {
            if (i > 0) {
                matBomb.append(',');
            }
            matBomb.append("#natural");
        }
        CommandSender silentSender = mockSender("tester", Set.of());
        assertNull(MaterialParser.parseRestricted(silentSender, new String[] { "l", matBomb.toString() }, List.of()));
    }

    @Test
    void teleportEnforcesCoordinateBoundsAndPerPlayerSessionTokens() {
        // H2: Reject extreme coordinates that would trigger ±2.1B chunk generation DoS
        assertTrue(Double.isNaN(TeleportCommand.parseCoordinate("2147483647")));
        assertTrue(Double.isNaN(TeleportCommand.parseCoordinate("-30000000")));
        assertEquals(29_999_984.0D, TeleportCommand.parseCoordinate("29999984"));

        // Border and vertical height bounds
        assertTrue(TeleportCommand.validateCoordinateBounds(100, 64, -100, 0, 0, 1000, -64, 320));
        assertFalse(TeleportCommand.validateCoordinateBounds(1500, 64, 0, 0, 0, 1000, -64, 320));
        assertFalse(TeleportCommand.validateCoordinateBounds(0, 400, 0, 0, 0, 1000, -64, 320));
        assertFalse(TeleportCommand.validateCoordinateBounds(0, -100, 0, 0, 0, 1000, -64, 320));
        assertFalse(TeleportCommand.validateCoordinateBounds(Double.NaN, 64, 0, 0, 0, 1000, -64, 320));

        // Per-player session coordinate authorization
        UUID aliceUuid = UUID.randomUUID();
        UUID bobUuid = UUID.randomUUID();
        World overworld = mockWorld("world", UUID.randomUUID());
        Player alice = mockPlayer("Alice", aliceUuid, overworld, Set.of("coreprotect.teleport"), Set.of());
        Player bob = mockPlayer("Bob", bobUuid, overworld, Set.of("coreprotect.teleport"), Set.of());
        Player admin = mockPlayer("Admin", UUID.randomUUID(), overworld,
                Set.of("coreprotect.teleport", TeleportCommand.ARBITRARY_TELEPORT_PERMISSION), Set.of());

        TeleportCommand.recordLookupCoordinate(aliceUuid, 1, 120, 65, -340);

        assertTrue(TeleportCommand.isAuthorizedDestination(alice, overworld, 1, 120, 65, -340));
        assertFalse(TeleportCommand.isAuthorizedDestination(alice, overworld, 1, 999, 65, 999));
        assertFalse(TeleportCommand.isAuthorizedDestination(bob, overworld, 1, 120, 65, -340));
        assertTrue(TeleportCommand.isAuthorizedDestination(admin, overworld, 1, 999, 65, 999));
    }

    @Test
    void giveTokenStoreIsolatesItemsPerPlayerAndBlocksIdor() {
        UUID ownerUuid = UUID.randomUUID();
        UUID attackerUuid = UUID.randomUUID();
        ItemStack dummyItem = new TestItemStack(Material.DIAMOND, 3);

        String token1 = GiveCommand.registerGivableItem(ownerUuid, "OwnerMod", dummyItem, "lookup:1:10,64,20");
        String token2 = GiveCommand.registerGivableItem(ownerUuid, "OwnerMod", dummyItem, "lookup:1:10,64,20");
        assertNotNull(token1);
        assertNotNull(token2);
        assertNotEquals(token1, token2);

        // Token parser accepts random short tokens
        assertEquals(token1, GivableItemIdParser.parseStrictGivableToken(new String[] { "give", "#" + token1 }));
        assertNull(GivableItemIdParser.parseStrictGivableToken(new String[] { "give", token1 }));
        assertNull(GivableItemIdParser.parseStrictGivableToken(new String[] { "give", "#" + token1, "extra" }));

        // Owner can resolve, attacker CANNOT (H3 IDOR fixed)
        assertNotNull(GiveCommand.resolveOwnedEntry(ownerUuid, token1));
        assertNull(GiveCommand.resolveOwnedEntry(attackerUuid, token1));
        assertNull(GiveCommand.resolveOwnedItem(attackerUuid, token1));
    }

    @Test
    void commandRouterEnforcesPermissionBeforeParsingAndTabFiltersVanishedPlayers() {
        // M1: Zero-permission sender receives NO_PERMISSION before parsing invalid args / hidden worlds
        List<String> messages = new ArrayList<>();
        CommandSender unprivileged = mockSenderWithCapture("guest", Set.of(), messages);
        CommandRouter router = CommandRouter.createDefault();
        router.execute(unprivileged, null, "co", new String[] { "rollback", "r:#secret_admin_world", "t:1h" });
        assertEquals(1, messages.size());
        assertFalse(messages.get(0).contains("secret_admin_world"));

        // M2: Apply/Undo exact target action permission mapping
        assertEquals("coreprotect.rollback", ApplyCommand.requiredPermissionForAction("rollback"));
        assertEquals("coreprotect.rollback", ApplyCommand.requiredPermissionForAction("rb"));
        assertEquals("coreprotect.restore", ApplyCommand.requiredPermissionForAction("restore"));
        assertEquals("coreprotect.restore", ApplyCommand.requiredPermissionForAction("rs"));
        assertNull(ApplyCommand.requiredPermissionForAction("lookup"));

        // M4: Vanished admin filtered from Tab completion
        World world = mockWorld("world", UUID.randomUUID());
        UUID vanishedId = UUID.randomUUID();
        Player vanishedAdmin = mockPlayer("HiddenAdmin", vanishedId, world, Set.of(), Set.of());
        Player visiblePlayer = mockPlayer("VisibleSteve", UUID.randomUUID(), world, Set.of(), Set.of());
        Player viewer = mockPlayer("Viewer", UUID.randomUUID(), world, Set.of("coreprotect.lookup.near"), Set.of(vanishedId));
        CommandSender console = mockSender("CONSOLE", Set.of());

        List<Player> viewerList = TabHandler.filterVisibleOnlinePlayers(viewer, List.of(vanishedAdmin, visiblePlayer));
        assertEquals(1, viewerList.size());
        assertEquals("VisibleSteve", viewerList.get(0).getName());

        List<Player> consoleList = TabHandler.filterVisibleOnlinePlayers(console, List.of(vanishedAdmin, visiblePlayer));
        assertEquals(2, consoleList.size());
    }

    @Test
    void paginationConstantsAndFoliaThreadDetectionAreEnforced() {
        assertEquals(Integer.MAX_VALUE, LookupRaw.MAX_OFFSET_PAGE);
        assertEquals(50, LookupRaw.MAX_PAGE_SIZE);
        // C3: Folia region thread name/class detection helper
        assertFalse(CoreProtectAPI.isServerTickOrRegionThread(null));
    }

    private static final class TestItemStack extends ItemStack {
        private final Material mat;
        private final int amt;

        private TestItemStack(Material mat, int amt) {
            this.mat = mat;
            this.amt = amt;
        }

        @Override
        public Material getType() {
            return mat;
        }

        @Override
        public int getAmount() {
            return amt;
        }

        @Override
        public ItemStack clone() {
            return new TestItemStack(mat, amt);
        }
    }

    private static CommandSender mockSender(String name, Set<String> permissions) {
        return mockSenderWithCapture(name, permissions, new ArrayList<>());
    }

    private static CommandSender mockSenderWithCapture(String name, Set<String> permissions, List<String> messages) {
        return (CommandSender) Proxy.newProxyInstance(
                CommandSender.class.getClassLoader(),
                new Class<?>[] { CommandSender.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getName":
                            return name;
                        case "hasPermission":
                            return args != null && args.length > 0 && permissions.contains(String.valueOf(args[0]));
                        case "sendMessage":
                            if (args != null && args.length > 0 && args[0] != null) {
                                messages.add(String.valueOf(args[0]));
                            }
                            return null;
                        default:
                            return defaultReturn(method.getReturnType());
                    }
                });
    }

    private static World mockWorld(String name, UUID uid) {
        return (World) Proxy.newProxyInstance(
                World.class.getClassLoader(),
                new Class<?>[] { World.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getName":
                            return name;
                        case "getUID":
                            return uid;
                        case "getMinHeight":
                            return -64;
                        case "getMaxHeight":
                            return 320;
                        case "equals":
                            return proxy == args[0];
                        case "hashCode":
                            return uid.hashCode();
                        default:
                            return defaultReturn(method.getReturnType());
                    }
                });
    }

    private static Player mockPlayer(String name, UUID uuid, World world, Set<String> permissions, Set<UUID> hiddenPlayers) {
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[] { Player.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getName":
                            return name;
                        case "getUniqueId":
                            return uuid;
                        case "getWorld":
                            return world;
                        case "isOnline":
                            return Boolean.TRUE;
                        case "hasPermission":
                            return args != null && args.length > 0 && permissions.contains(String.valueOf(args[0]));
                        case "canSee":
                            if (args != null && args.length == 1 && args[0] instanceof Player) {
                                return !hiddenPlayers.contains(((Player) args[0]).getUniqueId());
                            }
                            return Boolean.TRUE;
                        case "equals":
                            return proxy == args[0];
                        case "hashCode":
                            return uuid.hashCode();
                        default:
                            return defaultReturn(method.getReturnType());
                    }
                });
    }

    private static Object defaultReturn(Class<?> type) {
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0.0D;
        }
        return null;
    }
}
