package net.coreprotect.command;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;

import net.coreprotect.command.lookup.BlockLookupThread;
import net.coreprotect.command.lookup.ChestTransactionLookupThread;
import net.coreprotect.command.lookup.EntityInteractionLookupThread;
import net.coreprotect.command.lookup.LookupWorker;
import net.coreprotect.command.lookup.StandardLookupThread;
import net.coreprotect.command.parser.ActionParser;
import net.coreprotect.command.parser.LocationParser;
import net.coreprotect.command.parser.MessageFilterParser;
import net.coreprotect.command.parser.ParserUtils;
import net.coreprotect.command.parser.RollbackStateParser;
import net.coreprotect.command.parser.TimeParser;
import net.coreprotect.command.parser.UserParser;
import net.coreprotect.command.parser.WorldParser;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.model.lookup.LookupOutputMode;
import net.coreprotect.model.lookup.LookupSession;
import net.coreprotect.model.lookup.LookupSessionStore;
import net.coreprotect.model.lookup.PageRequest;
import net.coreprotect.model.lookup.StandardLookupRequest;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatMessage;
import net.coreprotect.utility.Color;
import top.minesunshineone.hyperprotect.lookup.LookupPaginationGuidance;
import net.coreprotect.utility.Util;
import net.coreprotect.utility.WorldUtils;
import net.coreprotect.utility.ErrorReporter;

public class LookupCommand {
    private static final String PAGE_PREFIX = "page:";
    private static final Map<Integer, String> LOOKUP_ACTION_PERMISSIONS = Map.of(
            LookupActions.INTERACTION, "coreprotect.lookup.click",
            LookupActions.ENTITY_KILL, "coreprotect.lookup.kill",
            LookupActions.ENTITY_SPAWN, "coreprotect.lookup.spawn",
            LookupActions.CHAT, "coreprotect.lookup.chat",
            LookupActions.COMMAND, "coreprotect.lookup.command",
            LookupActions.SESSION, "coreprotect.lookup.session",
            LookupActions.USERNAME, "coreprotect.lookup.username",
            LookupActions.SIGN, "coreprotect.lookup.sign");

    protected static void runPage(CommandSender player, Command command, String label, boolean permission, String[] subArgs) {
        String[] safeSubArgs = subArgs == null ? new String[0] : subArgs;
        String[] fullArgs = new String[safeSubArgs.length + 1];
        fullArgs[0] = "page";
        System.arraycopy(safeSubArgs, 0, fullArgs, 1, safeSubArgs.length);
        runCommand(player, command, label, permission, fullArgs);
    }

    public static void runCommand(CommandSender player, Command command, boolean permission, String[] args) {
        runCommand(player, command, resolveLabel(null, command), permission, args);
    }

    public static void runCommand(CommandSender player, Command command, String label, boolean permission, String[] args) {
        String safeLabel = resolveLabel(label, command);
        if (args == null || args.length == 0) {
            if (!permission) {
                sendNoPermission(player);
                return;
            }
            sendLookupUsage(player, safeLabel);
            return;
        }
        int resultc = args.length;
        if (handlePagination(player, command, safeLabel, permission, args)) {
            return;
        }
        // M1 & M3: Strictly enforce permission BEFORE any argument parsing, world lookup, or maintenance check.
        // Inspect permission only allows paginating an existing inspect session (handled in handlePagination above).
        if (!permission) {
            sendNoPermission(player);
            return;
        }
        // H5: Reject oversized command payloads and user-list bombs early.
        if (ParserUtils.isCommandLengthExceeded(args)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_TOO_LONG, Integer.toString(ParserUtils.MAX_COMMAND_TOTAL_LENGTH)));
            return;
        }
        if (UserParser.exceedsUserLimit(args)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.USER_LIMIT_EXCEEDED, Integer.toString(UserParser.MAX_USERS)));
            return;
        }
        MessageFilterParser.ParseResult messageFilterResult = CommandParser.parseMessageFilters(args);
        args = messageFilterResult.getArguments();
        List<String> argFilters = messageFilterResult.getFilters();
        net.coreprotect.model.lookup.RowAmountRange amountRange = null;
        List<String> remaining = new java.util.ArrayList<>();
        for (String arg : args) {
            String token = ParserUtils.normalize(arg);
            // The existing c:x,z and c:x,y,z coordinate syntax remains unchanged.
            if (token.startsWith("count:") || (token.startsWith("c:") && token.length() > 2 && !token.contains(","))) {
                try {
                    if (amountRange != null) throw new IllegalArgumentException();
                    amountRange = net.coreprotect.model.lookup.RowAmountRange.parse(token.substring(token.indexOf(':') + 1));
                }
                catch (IllegalArgumentException invalid) {
                    Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, arg));
                    return;
                }
            }
            else remaining.add(arg);
        }
        args = remaining.toArray(String[]::new);
        String unknownArgument = CommandParser.findUnknownKeyValueArgument(args, true, true);
        if (unknownArgument != null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, unknownArgument));
            return;
        }
        if (!CommandParser.validateCoordinates(player, args)) {
            return;
        }
        TimeParser.ParsedTime requestedTime = TimeParser.parseDurationArguments(args);
        if (requestedTime.invalidArgument() != null) {
            if (requestedTime.isInvalidTimeRange()) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_TIME_RANGE, Phrase.build(Phrase.TIME_RANGE_EXAMPLE)));
            }
            else {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, requestedTime.invalidArgument()));
            }
            return;
        }
        String worldFilterName = WorldParser.parseWorldFilterName(args, true);
        int argWid = 0;
        String pendingWorldName = null;
        if (worldFilterName != null && !worldFilterName.isEmpty()) {
            argWid = ConfigHandler.worlds.getOrDefault(worldFilterName, -1);
            if (argWid <= 0 && (!CoreProtectRuntime.hasBoundActiveRuntime() || CoreProtectRuntime.active().isReadyForCommand())) {
                argWid = WorldUtils.matchWorld("#" + worldFilterName);
                if (argWid <= 0) {
                    pendingWorldName = worldFilterName;
                }
            }
        }
        Location lo = LocationParser.parseLocation(player, args, argWid);
        // List<String> arg_uuids = new ArrayList<String>();
        List<String> argUsers = CommandParser.parseUsers(args);
        Integer[] argRadius = CommandParser.parseRadius(args, player, lo);
        ActionParser.ParseResult actionResult = CommandParser.parseActions(args, true);
        String incompatibleAction = actionResult.getIncompatibleAction();
        if (incompatibleAction != null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, "a:" + incompatibleAction));
            return;
        }
        List<Integer> argAction = actionResult.getActions();
        EntityActionFilter argEntityActionFilter = actionResult.getEntityActionFilter();
        List<Object> argBlocks = CommandParser.parseRestricted(player, args, argAction);
        Map<Object, Boolean> argExclude = CommandParser.parseExcluded(player, args, argAction);
        List<String> argExcludeUsers = CommandParser.parseExcludedUsers(player, args);
        long[] argTime = requestedTime.sortedSeconds();
        long startTime = argTime[0];
        long endTime = argTime[1];
        PageRequest filteredPage = PageRequest.extractFilteredPage(args.length > 1 ? Arrays.asList(args).subList(1, args.length) : Collections.emptyList());
        if (filteredPage == null) {
            sendPageUsage(player, safeLabel);
            return;
        }
        int parseRows = filteredPage.rows;
        boolean summary = CommandParser.parseSummary(args);
        LookupOutputMode outputMode = summary ? LookupOutputMode.SUMMARY
                : CommandParser.parseCount(args) ? LookupOutputMode.COUNT : LookupOutputMode.DETAIL;
        RollbackStateParser.ParseResult rollbackStateResult = CommandParser.parseRollbackState(args);
        LookupRollbackState rollbackState = rollbackStateResult.getState();
        boolean worldedit = CommandParser.parseWorldEdit(args);
        boolean forceglobal = worldFilterName != null || CommandParser.parseForceGlobal(args);

        if (argBlocks == null || argExclude == null || argExcludeUsers == null) {
            return;
        }

        if (rollbackStateResult.isConflicting()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_PARAMETER, "#rolledback + #restored"));
            return;
        }

        if (!CommandParser.validateTargetCombination(player, argBlocks, argExclude.keySet(), argAction, argEntityActionFilter, true)) {
            return;
        }

        if ("".equals(worldFilterName)) {
            Chat.sendMessage(player, new ChatMessage(Phrase.build(Phrase.WORLD_NOT_FOUND, worldFilterName)).build());
            return;
        }

        boolean pageLookup = isTextOrSessionLookup(argAction);

        if (!checkMaintenance(player)) {
            return;
        }
        if (resultc < 2) {
            sendLookupUsage(player, safeLabel);
            return;
        }
        if (argAction.contains(-1)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_ACTION));
            return;
        }
        if (rollbackState != LookupRollbackState.ANY && (argAction.contains(LookupActions.CHAT) || argAction.contains(LookupActions.COMMAND) || argAction.contains(LookupActions.SESSION) || argAction.contains(LookupActions.USERNAME))) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, rollbackState == LookupRollbackState.ROLLED_BACK ? "#rolledback" : "#restored"));
            return;
        }
        if (messageFilterResult.isSpecified()) {
            if (messageFilterResult.exceedsFilterLimit()) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.FILTER_LIMIT_EXCEEDED, Integer.toString(MessageFilterParser.MAX_FILTER_COUNT), Integer.toString(MessageFilterParser.MAX_FILTER_LENGTH)));
                return;
            }
            if (messageFilterResult.hasInvalidLength()) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MESSAGE_FILTER_TOO_SHORT, Integer.toString(MessageFilterParser.MINIMUM_FILTER_CODE_POINTS)));
                return;
            }
            boolean messageLookup = !argAction.isEmpty() && argAction.stream().allMatch(action -> action == LookupActions.CHAT || action == LookupActions.COMMAND);
            boolean signLookup = !argAction.isEmpty() && argAction.stream().allMatch(action -> action == LookupActions.SIGN);
            if (!messageLookup && !signLookup) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, "f:<filter>"));
                return;
            }
        }
        if (worldedit && argRadius == null) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_SELECTION, "WorldEdit"));
            return;
        }
        if (argRadius != null && argRadius[0] == -1) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_RADIUS));
            return;
        }
        if (!checkLookupThrottle(player)) {
            return;
        }
        boolean nearCommand = args[0].equalsIgnoreCase("near");
        if (nearCommand && !player.hasPermission("coreprotect.lookup.near")) {
            sendNoPermission(player);
            return;
        }
        boolean hasContainer = argUsers.contains("#container");
        boolean customNearScope = nearCommand && (hasCoordinateFlag(args) || hasContainer
                || worldFilterName != null || worldedit || forceglobal
                || argRadius == null || !isExactNearDefaultRadius(lo, argRadius));
        if (customNearScope && !player.hasPermission("coreprotect.lookup")) {
            sendNoPermission(player);
            return;
        }
        boolean boundedNear = nearCommand && !customNearScope;
        // An empty action list is a multi-table query, not a block-only query. Keep the
        // default useful for restricted senders without passing that wildcard to SQL.
        boolean implicitNearBlocks = false;
        if (!hasContainer && argAction.isEmpty() && !hasDefaultLookupPermissions(player)) {
            if (!player.hasPermission("coreprotect.lookup.block") && (!boundedNear || player.isPermissionSet("coreprotect.lookup.block"))) {
                sendNoPermission(player);
                return;
            }
            implicitNearBlocks = boundedNear;
            argAction.add(LookupActions.BLOCK_BREAK);
            argAction.add(LookupActions.BLOCK_PLACE);
        }
        if (hasContainer && argAction.isEmpty() ? !player.hasPermission("coreprotect.lookup.block")
                : !hasResolvedActionPermissions(player, argAction, implicitNearBlocks)) {
            sendNoPermission(player);
            return;
        }
        if (nearCommand && !hasContainer && (lo == null || lo.getWorld() == null)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_PLAYERS));
            return;
        }
        if (pageLookup) {
            if (argAction.contains(LookupActions.USERNAME) && (argRadius != null || worldFilterName != null || worldedit)) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, "r:"));
                return;
            }
            if (argBlocks.size() > 0) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, "i:"));
                return;
            }
            if (argExclude.size() > 0) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, "e:"));
                return;
            }
        }

        if (amountRange != null && (pageLookup || args[0].equalsIgnoreCase("near"))) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INCOMPATIBLE_ACTION, "count:"));
            return;
        }
        if (startTime <= 0 && argRadius == null && !pageLookup && (argBlocks.size() > 0 || argUsers.size() > 0 || amountRange != null)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_LOOKUP_TIME, Selector.FIRST));
            return;
        }

        if (LookupActions.isInventoryLookup(argAction)) {
            if (argUsers.size() == 0) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_ACTION_USER));
                return;
            }

            argExclude.put(Material.FIRE, false);
            argExclude.put(Material.WATER, false);
            argExclude.put(Material.FARMLAND, false);
            argExcludeUsers.add("#hopper");
        }

        int defaultRows = outputMode == LookupOutputMode.SUMMARY ? 8 : defaultLookupRows(player, lo, worldFilterName, argWid, pendingWorldName);
        int rows = limitRows(player, parseRows > 0 ? parseRows : defaultRows);
        int requestedPage = filteredPage.page;
        if (exceedsDirectOffsetLimit(requestedPage, rows)) {
            sendOffsetLimitMessage(player, rows);
            return;
        }

        int g = 1;
        if (argUsers.contains("#global")) {
            if (argRadius == null) {
                g = 0;
            }
        }

        if (g == 1 && (pageLookup || amountRange != null || argBlocks.size() > 0 || argUsers.size() > 0 || (argUsers.size() == 0 && argRadius != null))) {
            Integer MAX_RADIUS = Config.getGlobal().MAX_RADIUS;
            if (argRadius != null) {
                int radiusValue = argRadius[0];
                if (radiusValue > MAX_RADIUS && MAX_RADIUS > 0) {
                    Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MAXIMUM_RADIUS, MAX_RADIUS.toString(), Selector.FIRST));
                    Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.GLOBAL_LOOKUP));
                    return;
                }
            }

            if (argUsers.size() == 0) {
                argUsers.add("#global");
            }
            List<String> rollbackusers = argUsers;
            int c = 0;
            for (String ruser : rollbackusers) {
                if (Bukkit.getServer() != null) {
                    Player exactMatch = Bukkit.getServer().getPlayerExact(ruser);
                    if (exactMatch != null) {
                        rollbackusers.set(c, exactMatch.getName());
                    }
                }
                c++;

                if (LookupActions.isInventoryLookup(argAction)) {
                    if (ruser.startsWith("#")) {
                        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_USERNAME, ruser));
                        return;
                    }
                }
            }

            int x = 0;
            int y = 0;
            int z = 0;
            int wid = 0;

            if (lo != null) {
                x = lo.getBlockX();
                z = lo.getBlockZ();
                if (lo.getWorld() != null && pendingWorldName == null) {
                    wid = WorldUtils.getWorldId(lo.getWorld().getName());
                }
            }

            if (rollbackusers.size() == 1 && rollbackusers.contains("#global") && argAction.contains(LookupActions.USERNAME)) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_PARAMETERS, Phrase.build(Phrase.USAGE_LOOKUP_USERNAME, "/" + safeLabel)));
                return;
            }

            if (rollbackusers.contains("#container")) {
                if (argAction.contains(LookupActions.CHAT) || argAction.contains(LookupActions.COMMAND) || argAction.contains(LookupActions.SESSION) || argAction.contains(LookupActions.USERNAME) || argAction.contains(LookupActions.SIGN) || argAction.contains(LookupActions.ITEM)) {
                    Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_USERNAME, "#container"));
                    return;
                }

                StandardLookupRequest.Scope container = containerScope(player.getName());
                if (container != null) {
                    if (!player.hasPermission("coreprotect.lookup.container")) {
                        sendNoPermission(player);
                        return;
                    }
                    x = container.x;
                    y = container.y;
                    z = container.z;
                    wid = container.worldId;
                    lo = container.location();
                    if (lo == null) {
                        lo = new Location(null, x, y, z);
                    }
                    argAction.add(LookupActions.INSPECT_CONTAINER);
                    argRadius = null;
                    argWid = 0;
                    pendingWorldName = null;
                }
                else {
                    Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.INVALID_CONTAINER));
                    return;
                }
            }

            try {
                long now = System.currentTimeMillis() / 1000L;
                long timeStart = startTime > 0 ? now - startTime : 0;
                long timeEnd = endTime > 0 ? now - endTime : 0;
                if (amountRange != null) {
                    argBlocks = new java.util.ArrayList<>(argBlocks);
                    argBlocks.add(amountRange);
                }
                StandardLookupRequest.Filters filters = new StandardLookupRequest.Filters(rollbackusers, argBlocks, argExclude, argExcludeUsers, argAction, argEntityActionFilter, argFilters, implicitNearBlocks);
                StandardLookupRequest.Scope scope = new StandardLookupRequest.Scope(lo, x, y, z, wid, argWid, pendingWorldName, timeStart, timeEnd, argRadius);
                StandardLookupRequest.Origin origin = nearCommand ? StandardLookupRequest.Origin.NEAR
                        : permission ? StandardLookupRequest.Origin.LOOKUP : StandardLookupRequest.Origin.INSPECT;
                boolean requiresLookupPermission = origin == StandardLookupRequest.Origin.LOOKUP || customNearScope;
                startStandardLookup(player, command, new StandardLookupRequest(filters, scope, requestedPage, rows, outputMode, rollbackState, origin, requiresLookupPermission), null);
            }
            catch (Exception e) {
                ErrorReporter.report(e);
            }
        }
        else {
            // Functions.sendMessage(player, ChatColors.RED + "You did not specify a lookup radius.");
            if (argUsers.size() == 0 && argBlocks.size() == 0 && (argWid > 0 || forceglobal)) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_LOOKUP_USER, Selector.FIRST));
                return;
            }
            else if (argUsers.size() == 0 && argBlocks.size() == 0 && argRadius == null) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_LOOKUP_USER, Selector.SECOND));
                return;
            }
            else {
                sendLookupUsage(player, safeLabel);
            }
        }
    }

    private static boolean isTextOrSessionLookup(List<Integer> actions) {
        return actions.contains(LookupActions.CHAT) || actions.contains(LookupActions.COMMAND)
                || actions.contains(LookupActions.SESSION) || actions.contains(LookupActions.USERNAME) || actions.contains(LookupActions.SIGN);
    }

    private static boolean hasDefaultLookupPermissions(CommandSender player) {
        return player.hasPermission("coreprotect.lookup.block") && player.hasPermission("coreprotect.lookup.container")
                && player.hasPermission("coreprotect.lookup.item") && player.hasPermission("coreprotect.lookup.click")
                && player.hasPermission("coreprotect.lookup.kill") && player.hasPermission("coreprotect.lookup.spawn");
    }

    static boolean hasResolvedActionPermissions(CommandSender sender, List<Integer> actions, boolean implicitNearBlocks) {
        if (sender == null || actions == null) return false;
        if (actions.isEmpty()) return hasDefaultLookupPermissions(sender);
        if (implicitNearBlocks && !sender.isPermissionSet("coreprotect.lookup.block") && actions.size() == 2
                && actions.contains(LookupActions.BLOCK_BREAK) && actions.contains(LookupActions.BLOCK_PLACE)) return true;
        return hasLookupActionPermissions(sender, actions);
    }

    private static boolean hasLookupActionPermissions(CommandSender player, List<Integer> actions) {
        boolean inspectedContainer = actions.contains(LookupActions.INSPECT_CONTAINER);
        boolean blocks = !isTextOrSessionLookup(actions) && ((inspectedContainer && actions.size() == 1)
                || actions.contains(LookupActions.BLOCK_BREAK) || actions.contains(LookupActions.BLOCK_PLACE));
        if (blocks && !player.hasPermission("coreprotect.lookup.block")) {
            return false;
        }

        boolean container = actions.contains(LookupActions.CONTAINER);
        boolean item = actions.contains(LookupActions.ITEM);
        if ((inspectedContainer || (container && !item)) && !player.hasPermission("coreprotect.lookup.container")) {
            return false;
        }
        if (item && !player.hasPermission(container ? "coreprotect.lookup.inventory" : "coreprotect.lookup.item")) {
            return false;
        }

        for (Map.Entry<Integer, String> permission : LOOKUP_ACTION_PERMISSIONS.entrySet()) {
            if (actions.contains(permission.getKey()) && !player.hasPermission(permission.getValue())) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasCoordinateFlag(String[] args) {
        if (args == null) {
            return false;
        }
        for (int index = 1; index < args.length; index++) {
            if (LocationParser.stripCoordinatePrefix(ParserUtils.normalize(args[index])) != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExactNearDefaultRadius(Location lo, Integer[] radius) {
        return lo != null && lo.getWorld() != null && radius != null && radius.length >= 7 && radius[0] == 5
                && Objects.equals(radius[1], Util.clampCoordinate((long) lo.getBlockX() - 5))
                && Objects.equals(radius[2], Util.clampCoordinate((long) lo.getBlockX() + 5))
                && Objects.equals(radius[3], Util.clampCoordinate((long) lo.getBlockY() - 5))
                && Objects.equals(radius[4], Util.clampCoordinate((long) lo.getBlockY() + 5))
                && Objects.equals(radius[5], Util.clampCoordinate((long) lo.getBlockZ() - 5))
                && Objects.equals(radius[6], Util.clampCoordinate((long) lo.getBlockZ() + 5));
    }

    private static boolean canResumeStandardLookup(CommandSender player, StandardLookupRequest request) {
        if (request.origin == StandardLookupRequest.Origin.NEAR) {
            if (!player.hasPermission("coreprotect.lookup.near")) {
                return false;
            }
            if (request.requiresLookupPermission) {
                return player.hasPermission("coreprotect.lookup") && hasResolvedActionPermissions(player, request.filters.actions, false);
            }
            return hasResolvedActionPermissions(player, request.filters.actions, request.filters.implicitNearBlocks);
        }
        String permission = request.origin == StandardLookupRequest.Origin.INSPECT ? "coreprotect.inspect" : "coreprotect.lookup";
        return player.hasPermission(permission) && hasResolvedActionPermissions(player, request.filters.actions, false);
    }

    private static boolean requireInspectPermission(CommandSender player) {
        if (player.hasPermission("coreprotect.inspect")) {
            return true;
        }
        sendNoPermission(player);
        return false;
    }

    private static void sendNoPermission(CommandSender player) {
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
    }

    static boolean hasPaginationPermission(CommandSender sender) {
        return hasPaginationPermission(sender, sender.hasPermission("coreprotect.lookup"));
    }

    static boolean hasPaginationPermission(CommandSender sender, boolean lookupPermission) {
        return lookupPermission
                || sender.hasPermission("coreprotect.inspect")
                || sender.hasPermission("coreprotect.lookup.near");
    }

    static boolean isPaginationRequest(String[] args) {
        if (args == null || args.length == 0) {
            return false;
        }
        List<String> subArgs = args.length > 1 ? Arrays.asList(args).subList(1, args.length) : Collections.emptyList();
        return isPaginationRequest(args, subArgs, PageRequest.fromArgs(subArgs));
    }

    private static boolean isPaginationRequest(String[] args, List<String> subArgs, PageRequest page) {
        String commandKey = args[0] == null ? "" : args[0];
        String argument = args.length > 1 && args[1] != null ? args[1].trim() : "";
        boolean explicitPage = (args.length == 2 || isPaginationOnlyTokens(subArgs))
                && argument.regionMatches(true, 0, PAGE_PREFIX, 0, PAGE_PREFIX.length());
        return commandKey.equalsIgnoreCase("page")
                || commandKey.equalsIgnoreCase("pg")
                || explicitPage
                || page.pageOnly
                || (args.length == 2 && looksLikePage(argument));
    }

    private static boolean handlePagination(CommandSender player, Command command, String label, boolean permission, String[] args) {
        List<String> subArgs = args.length > 1 ? Arrays.asList(args).subList(1, args.length) : Collections.emptyList();
        PageRequest page = PageRequest.fromArgs(subArgs);
        if (!isPaginationRequest(args, subArgs, page)) {
            return false;
        }

        if (!hasPaginationPermission(player, permission)) {
            sendNoPermission(player);
            return true;
        }
        if (!page.pageOnly) {
            sendPageUsage(player, label);
        }
        else if (checkMaintenance(player) && checkLookupThrottle(player)) {
            String commandKey = args[0] == null ? "" : args[0];
            resumeLookup(player, command, label, page, "near".equalsIgnoreCase(commandKey));
        }
        return true;
    }

    private static boolean isPaginationOnlyTokens(List<String> subArgs) {
        if (subArgs.isEmpty()) {
            return false;
        }
        List<String> merged = CommandArguments.mergeSeparatedValues(subArgs);
        if (merged.isEmpty()) {
            return false;
        }
        for (String raw : merged) {
            String lower = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
            if (lower.isEmpty()) {
                continue;
            }
            if (!lower.startsWith(PAGE_PREFIX) && !lower.startsWith("rows:") && !lower.startsWith("row:") && !lower.startsWith("limit:")) {
                return false;
            }
        }
        return true;
    }

    private static boolean looksLikePage(String argument) {
        if (argument.isEmpty()) {
            return true;
        }
        int separator = argument.indexOf(':');
        if (separator >= 0 && Character.isDigit(argument.charAt(0))) {
            return true;
        }
        int end = separator >= 0 ? separator : argument.length();
        for (int i = 0; i < end; i++) {
            char c = argument.charAt(i);
            if (Character.isLetter(c) || c == '_') {
                return false;
            }
        }
        return true;
    }

    private static void resumeLookup(CommandSender player, Command command, String label, PageRequest page, boolean suppressInspect) {
        String name = ConfigHandler.sessionIdentity(player);
        LookupSessionStore.Session lookupSession = ConfigHandler.resolveLookupSession(name);
        InspectSessionStore.InspectSession inspectSession = suppressInspect ? null : ConfigHandler.resolveInspectSession(name);
        if (lookupSession == null && inspectSession == null) {
            if (page.page <= 0) {
                sendPageUsage(player, label);
            }
            else {
                sendNoSavedLookup(player);
            }
            return;
        }

        if (page.older) {
            if (lookupSession == null || (inspectSession != null && shouldUseInspect(lookupSession, inspectSession, name))) {
                sendNoSavedLookup(player);
                return;
            }
            LookupSession session = lookupSession.session();
            if (!canResumeStandardLookup(player, session.request)) {
                sendNoPermission(player);
                return;
            }
            int rows = pageRows(player, page, session.request.pageSize);
            if (rows == 0) {
                return;
            }
            if (session.request.outputMode != LookupOutputMode.DETAIL || session.cursor == null || session.cursor.getTime() <= 0L) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.FIRST));
                return;
            }
            long nextEndTime = LookupPaginationGuidance.resolveOlderWindowEndTime(
                    session.request.scope.startTime, session.request.scope.endTime, session.cursor.getTime());
            if (nextEndTime <= 0L) {
                Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.FIRST));
                return;
            }
            startStandardLookup(player, command, LookupPaginationGuidance.olderWindow(session.request, session.cursor, rows), null);
            return;
        }

        if (inspectSession != null && (lookupSession == null || shouldUseInspect(lookupSession, inspectSession, name))) {
            int type = inspectSession.type();
            if (type == 9) {
                resumeEntityInteractionLookup(player, command, page, name, inspectSession);
            }
            else if (type == 1 || type == 2 || type == 3 || type == 7 || type == 8) {
                resumeBlockLookup(player, command, page, inspectSession, name);
            }
            else {
                sendNoSavedLookup(player);
            }
            return;
        }

        LookupSession session = lookupSession.session();
        if (!canResumeStandardLookup(player, session.request)) {
            sendNoPermission(player);
            return;
        }
        int targetPage = page.page > 0 ? page.page : Math.max(1, session.request.page);
        int rows = pageRows(player, page, session.request.pageSize);
        if (rows == 0) {
            return;
        }
        boolean sequentialNext = session.cursor != null && targetPage == session.cursor.getNextPage() && rows == session.cursor.getPageSize();
        if ((!sequentialNext && exceedsDirectOffsetLimit(targetPage, rows)) || (long) targetPage * rows > Integer.MAX_VALUE) {
            sendOffsetLimitMessage(player, resolveLabel(label, command), rows, session);
            return;
        }
        startStandardLookup(player, command, session.request.forPage(targetPage, rows), session);
    }

    private static boolean shouldUseInspect(LookupSessionStore.Session lookupSession, InspectSessionStore.InspectSession inspectSession, String name) {
        if (inspectSession.updatedAt() > lookupSession.updatedAt()) {
            return true;
        }
        if (inspectSession.updatedAt() < lookupSession.updatedAt()) {
            return false;
        }
        return !Integer.valueOf(LookupSession.STANDARD_LOOKUP).equals(ConfigHandler.lookupType.get(name));
    }

    private static void resumeEntityInteractionLookup(CommandSender player, Command command, PageRequest page, String name, InspectSessionStore.InspectSession inspectSession) {
        Integer entity = inspectSession.entitySpawnRowId() != null ? inspectSession.entitySpawnRowId() : ConfigHandler.lookupEntityInteraction.get(name);
        if (entity == null) {
            sendNoSavedLookup(player);
            return;
        }
        if (!requireInspectPermission(player)) {
            return;
        }

        String history = inspectSession.history() != null ? inspectSession.history() : ConfigHandler.lookupCommand.get(name);
        String[] data = history != null ? history.split("\\.", -1) : null;
        int defaultRows = 0;
        if (data != null && data.length == 6 && "9".equals(data[4])) {
            defaultRows = parsePositiveInt(data[5]);
        }
        if (defaultRows <= 0) {
            defaultRows = fallbackEntityInteractionRows(player, data);
        }

        int rows = pageRows(player, page, defaultRows);
        if (rows <= 0) {
            return;
        }
        int savedPage = inspectSession.page() > 0 ? inspectSession.page() : ConfigHandler.lookupPage.getOrDefault(name, 1);
        int targetPage = page.page > 0 ? page.page : Math.max(1, savedPage);
        if (exceedsDirectOffsetLimit(targetPage, rows)) {
            sendOffsetLimitMessage(player, rows);
            return;
        }
        long inspectGeneration = ConfigHandler.inspectSessionStore().generation();
        boolean fromStore = ConfigHandler.inspectSessionStore().get(name) == inspectSession;

        LookupWorker lookup;
        synchronized (ConfigHandler.lookupThrottle) {
            if (inspectGeneration != ConfigHandler.inspectSessionStore().generation()) {
                return;
            }
            if (fromStore) {
                if (ConfigHandler.inspectSessionStore().get(name) != inspectSession) {
                    return;
                }
            }
            else if (!entity.equals(ConfigHandler.lookupEntityInteraction.get(name))
                    || !Objects.equals(history, ConfigHandler.lookupCommand.get(name))) {
                return;
            }
            String updatedHistory;
            if (data != null && data.length == 6 && "9".equals(data[4])) {
                data[5] = Integer.toString(rows);
                updatedHistory = String.join(".", data);
            }
            else {
                updatedHistory = "0.0.0.0.9." + rows;
            }
            InspectSessionStore.InspectSession updatedInspect = inspectSession.withPageAndRows(targetPage, rows, updatedHistory, ConfigHandler.nextSessionTimestamp());
            if (fromStore) {
                if (!ConfigHandler.inspectSessionStore().replaceIfCurrent(inspectGeneration, name, inspectSession, updatedInspect)) {
                    return;
                }
            }
            else if (!ConfigHandler.inspectSessionStore().putIfCurrent(inspectGeneration, name, updatedInspect)) {
                return;
            }
            ConfigHandler.lookupType.put(name, 9);
            ConfigHandler.lookupPage.put(name, targetPage);
            ConfigHandler.lookupCommand.put(name, updatedHistory);
            ConfigHandler.lookupEntityInteraction.put(name, entity);
            lookup = new EntityInteractionLookupThread(player, command, targetPage, rows);
        }
        lookup.start();
    }

    private static int fallbackEntityInteractionRows(CommandSender player, String[] data) {
        int rows = 0;
        if (data != null && data.length >= 4) {
            int wid = parsePositiveInt(data[3]);
            if (wid > 0) {
                String worldName = WorldUtils.getWorldName(wid);
                if (worldName != null && !worldName.isEmpty()) {
                    rows = lookupRowsForWorldName(worldName);
                }
            }
        }
        if (rows <= 0) {
            rows = Config.lookupRows(player instanceof Player ? ((Player) player).getWorld() : null);
        }
        return rows > 0 ? rows : Config.DEFAULT_LOOKUP_ROWS;
    }

    private static int defaultLookupRows(CommandSender player, Location lo, String worldFilterName, int argWid, String pendingWorldName) {
        int rows;
        if (pendingWorldName == null && lo != null && lo.getWorld() != null && (worldFilterName == null || worldFilterName.isEmpty())) {
            rows = Config.lookupRows(lo.getWorld());
        }
        else if (worldFilterName != null && !worldFilterName.isEmpty()) {
            String resolvedWorldName = argWid > 0 ? WorldUtils.getWorldName(argWid) : null;
            if (resolvedWorldName == null || resolvedWorldName.isEmpty()) {
                resolvedWorldName = pendingWorldName != null ? pendingWorldName : worldFilterName;
            }
            rows = lookupRowsForWorldName(resolvedWorldName);
        }
        else {
            rows = Config.lookupRows(player instanceof Player ? ((Player) player).getWorld() : null);
        }
        return rows > 0 ? rows : Config.DEFAULT_LOOKUP_ROWS;
    }

    private static int lookupRowsForWorldName(String worldName) {
        if (worldName == null || worldName.isEmpty()) {
            return Config.lookupRows((World) null);
        }
        World targetWorld = Bukkit.getServer() != null ? Bukkit.getServer().getWorld(worldName) : null;
        if (targetWorld != null) {
            return Config.lookupRows(targetWorld);
        }
        return Config.lookupRows(Config.getConfig(worldName));
    }

    private static void resumeBlockLookup(CommandSender player, Command command, PageRequest page, InspectSessionStore.InspectSession inspectSession, String name) {
        int type = inspectSession.type();
        String history = inspectSession.history() != null ? inspectSession.history() : ConfigHandler.lookupCommand.get(name);
        if (history == null) {
            sendNoSavedLookup(player);
            return;
        }
        if (!requireInspectPermission(player)) {
            return;
        }

        String[] data = history.split("\\.", -1);
        int rowIndex = type == 1 ? 7 : 5;
        if (data.length <= rowIndex) {
            sendNoSavedLookup(player);
            return;
        }

        try {
            int x = Integer.parseInt(data[0]);
            int y = Integer.parseInt(data[1]);
            int z = Integer.parseInt(data[2]);
            String worldName = WorldUtils.getWorldName(Integer.parseInt(data[3]));
            int rows = pageRows(player, page, Integer.parseInt(data[rowIndex]));
            if (rows == 0) {
                return;
            }
            int savedPage = inspectSession.page() > 0 ? inspectSession.page() : ConfigHandler.lookupPage.getOrDefault(name, 1);
            int targetPage = page.page > 0 ? page.page : Math.max(1, savedPage);
            if (exceedsDirectOffsetLimit(targetPage, rows)) {
                sendOffsetLimitMessage(player, rows);
                return;
            }

            int worldId = Integer.parseInt(data[3]);
            World world = Bukkit.getServer().getWorld(worldName);
            if (world == null) {
                Chat.sendMessage(player, new ChatMessage(Phrase.build(Phrase.WORLD_NOT_FOUND, worldName)).build());
                return;
            }

            Supplier<LookupWorker> worker;
            if (type == 1) {
                Location location = containerHistoryLocation(world, x, y, z, data);
                worker = () -> new ChestTransactionLookupThread(player, command, location, targetPage, rows);
            }
            else {
                // C3 (Folia): Never call world.getBlockAt(x, y, z).getState() across Regions!
                // Pass pure numeric coordinates from the saved inspect session.
                Integer entitySpawnRowId = type == 2 && data.length > 6 ? Integer.valueOf(data[6]) : null;
                worker = () -> new BlockLookupThread(player, command, worldId, x, y, z, targetPage, rows, type, entitySpawnRowId);
            }

            long inspectGeneration = ConfigHandler.inspectSessionStore().generation();
            boolean fromStore = ConfigHandler.inspectSessionStore().get(name) == inspectSession;
            LookupWorker lookup;
            synchronized (ConfigHandler.lookupThrottle) {
                if (inspectGeneration != ConfigHandler.inspectSessionStore().generation()) {
                    return;
                }
                if (fromStore) {
                    if (ConfigHandler.inspectSessionStore().get(name) != inspectSession) {
                        return;
                    }
                }
                else if (!history.equals(ConfigHandler.lookupCommand.get(name))) {
                    return;
                }
                data[rowIndex] = Integer.toString(rows);
                String updatedHistory = String.join(".", data);
                InspectSessionStore.InspectSession updatedInspect = inspectSession.withPageAndRows(targetPage, rows, updatedHistory, ConfigHandler.nextSessionTimestamp());
                if (fromStore) {
                    if (!ConfigHandler.inspectSessionStore().replaceIfCurrent(inspectGeneration, name, inspectSession, updatedInspect)) {
                        return;
                    }
                }
                else if (!ConfigHandler.inspectSessionStore().putIfCurrent(inspectGeneration, name, updatedInspect)) {
                    return;
                }
                ConfigHandler.lookupType.put(name, type);
                ConfigHandler.lookupPage.put(name, targetPage);
                ConfigHandler.lookupCommand.put(name, updatedHistory);
                if (type == 1 && inspectSession.entitySpawnRowId() != null) {
                    ConfigHandler.lookupEntityContainer.put(name, inspectSession.entitySpawnRowId());
                }
                lookup = worker.get();
            }
            lookup.start();
        }
        catch (NumberFormatException e) {
            sendNoSavedLookup(player);
        }
    }

    private static boolean checkMaintenance(CommandSender player) {
        if (ConfigHandler.converterRunning || ConfigHandler.migrationRunning) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.UPGRADE_IN_PROGRESS));
            return false;
        }
        if (ConfigHandler.purgeRunning) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.PURGE_IN_PROGRESS));
            return false;
        }
        if (!CoreProtectRuntime.checkCommandReadiness(player, false)) {
            return false;
        }
        return true;
    }

    private static boolean checkLookupThrottle(CommandSender player) {
        if (CommandThrottle.isThrottled(player, CommandThrottle.LOOKUP_COMMAND_MILLIS)) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
            return false;
        }
        return true;
    }

    private static void sendLookupUsage(CommandSender player, String label) {
        String usage = Phrase.build(Phrase.USAGE_LOOKUP, "/" + label);
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_PARAMETERS, usage));
    }

    static boolean exceedsDirectOffsetLimit(int page, int rows) {
        if (page <= 1 || rows <= 0) {
            return false;
        }
        long offset = (long) (page - 1) * rows;
        return offset > LookupRaw.MAX_OFFSET_ROWS || (long) page * rows > Integer.MAX_VALUE;
    }

    private static void sendPageUsage(CommandSender player, String label) {
        String usage = Phrase.build(Phrase.USAGE_PAGE, "/" + label);
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.MISSING_PARAMETERS, Color.WHITE, usage));
    }

    private static void sendOffsetLimitMessage(CommandSender player, int rows) {
        sendOffsetLimitMessage(player, null, rows, null);
    }

    private static void sendOffsetLimitMessage(CommandSender player, String label, int rows, LookupSession session) {
        int maxPage = 1 + (LookupRaw.MAX_OFFSET_ROWS / Math.max(1, rows));
        String message = Phrase.build(Phrase.LOOKUP_OFFSET_LIMIT, Integer.toString(LookupRaw.MAX_OFFSET_ROWS), Integer.toString(maxPage), Integer.toString(rows));
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + message);
        if (label != null && session != null
                && session.request.outputMode == LookupOutputMode.DETAIL
                && session.cursor != null && session.cursor.getTime() > 0L) {
            Chat.sendComponent(player, LookupPaginationGuidance.formatOlderWindowHint(label, LookupRaw.MAX_OFFSET_ROWS,
                    session.cursor.getTime(), System.currentTimeMillis() / 1000L));
        }
    }

    private static String resolveLabel(String label, Command command) {
        if (label != null && !label.trim().isEmpty()) {
            return label.trim();
        }
        if (command != null && command.getName() != null && !command.getName().trim().isEmpty()) {
            return command.getName().trim();
        }
        return "hp";
    }

    private static void sendNoSavedLookup(CommandSender player) {
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.LOOKUP_PREVIOUS_MISSING));
    }

    static boolean hasContainerHistory(String name) {
        LookupSessionStore.Session lookupSession = ConfigHandler.resolveLookupSession(name);
        InspectSessionStore.InspectSession inspectSession = ConfigHandler.resolveInspectSession(name);
        boolean lookupHasContainer = lookupSession != null && lookupSession.targetsContainer();
        boolean inspectHasContainer = inspectSession != null && inspectSession.type() == 1;
        return lookupHasContainer || inspectHasContainer;
    }

    static StandardLookupRequest.Scope containerScope(String name) {
        LookupSessionStore.Session lookupSession = ConfigHandler.resolveLookupSession(name);
        InspectSessionStore.InspectSession inspectSession = ConfigHandler.resolveInspectSession(name);
        boolean lookupHasContainer = lookupSession != null && lookupSession.targetsContainer();
        boolean inspectHasContainer = inspectSession != null && inspectSession.type() == 1;
        if (!lookupHasContainer && !inspectHasContainer) {
            return null;
        }
        if (lookupHasContainer && (!inspectHasContainer || lookupSession.updatedAt() > inspectSession.updatedAt())) {
            return lookupSession.request().scope;
        }
        String input = inspectSession.history() != null ? inspectSession.history() : ConfigHandler.lookupCommand.get(name);
        if (input == null) {
            return null;
        }
        String[] coordinates = input.split("\\.");
        if (coordinates.length < 4) {
            return null;
        }
        int x = Integer.parseInt(coordinates[0]);
        int y = Integer.parseInt(coordinates[1]);
        int z = Integer.parseInt(coordinates[2]);
        Location location = containerHistoryLocation(null, x, y, z, coordinates);
        return new StandardLookupRequest.Scope(location, x, y, z, Integer.parseInt(coordinates[3]), 0, null, 0, 0, null);
    }

    public static Integer resolveContainerEntityId(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        LookupSessionStore.Session lookupSession = ConfigHandler.resolveLookupSession(name);
        InspectSessionStore.InspectSession inspectSession = ConfigHandler.resolveInspectSession(name);
        boolean lookupHasContainer = lookupSession != null && lookupSession.targetsContainer();
        boolean inspectHasContainer = inspectSession != null && inspectSession.type() == 1;
        if (lookupHasContainer && (!inspectHasContainer || lookupSession.updatedAt() > inspectSession.updatedAt())) {
            return lookupSession.entityContainerId();
        }
        if (inspectHasContainer) {
            return inspectSession.entitySpawnRowId();
        }
        return ConfigHandler.lookupEntityContainer.get(name);
    }

    private static Location containerHistoryLocation(World world, int x, int y, int z, String[] coordinates) {
        if (coordinates.length < 7) {
            return new Location(world, x, y, z);
        }
        double centerX = (x + (long) Integer.parseInt(coordinates[4])) / 2.0;
        double centerY = (y + (long) Integer.parseInt(coordinates[5])) / 2.0;
        double centerZ = (z + (long) Integer.parseInt(coordinates[6])) / 2.0;
        return new Location(world, centerX, centerY, centerZ);
    }

    private static void startStandardLookup(CommandSender player, Command command, StandardLookupRequest request, LookupSession session) {
        if (!canResumeStandardLookup(player, request)) {
            sendNoPermission(player);
            return;
        }
        StandardLookupThread lookup = new StandardLookupThread(player, command, request, session);
        if (!CommandExecutorPool.submitLookup(player, lookup)) {
            lookup.cancel();
            return;
        }
        Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Color.ITALIC + Phrase.build(Phrase.LOOKUP_SEARCHING));
    }

    private static boolean isAsciiDigits(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    static int parsePositiveInt(String input) {
        if (!isAsciiDigits(input)) {
            return 0;
        }
        try {
            return Integer.parseInt(input);
        }
        catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int limitRows(CommandSender player, int rows) {
        return Math.min(rows, LookupRaw.MAX_PAGE_SIZE);
    }

    private static int pageRows(CommandSender player, PageRequest page, int defaultRows) {
        int rows = limitRows(player, page.rows > 0 ? page.rows : defaultRows);
        if (rows <= 0) {
            sendNoSavedLookup(player);
            return 0;
        }
        return rows;
    }
}
