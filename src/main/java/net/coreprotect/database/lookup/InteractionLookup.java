package net.coreprotect.database.lookup;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Locale;

import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;

import net.coreprotect.command.TeleportCommand;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.listener.channel.PluginChannelListener;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

public class InteractionLookup {

    public static String performLookup(String command, Statement statement, Block block, CommandSender commandSender, int offset, int page, int limit) {
        return performLookup(command, statement, block, commandSender, offset, page, limit, ConfigHandler.inspectSessionStore().generation());
    }

    public static String performLookup(String command, Statement statement, Block block, CommandSender commandSender, int offset, int page, int limit, long inspectGeneration) {
        if (block == null || block.getWorld() == null) {
            return "";
        }
        int worldId = WorldUtils.getWorldId(block.getWorld().getName());
        return performCoordinateLookup(command, statement, worldId, block.getX(), block.getY(), block.getZ(),
                commandSender, offset, page, limit, inspectGeneration);
    }

    /**
     * Folia-safe coordinate-only interaction lookup that never reads {@code World.getBlockAt()}.
     */
    public static String performCoordinateLookup(String command, Statement statement, int worldId, int x, int y, int z,
            CommandSender commandSender, int offset, int page, int limit, long inspectGeneration) {
        String result = "";

        try {
            command = InspectorLookup.resolveCommand(command, commandSender);
            int safePage = InspectorLookup.clampPage(page);
            int safeLimit = InspectorLookup.clampLimit(limit);
            DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;

            boolean found = false;
            long time = System.currentTimeMillis() / 1000L;
            long checkTime = offset > 0 ? time - offset : 0L;

            LookupRaw.BoundSql where = buildInteractionWhere(worldId, x, y, z, checkTime, type);

            String columns = "rowid as id,time," + type.getUserColumn() + ",action,type,data,rolled_back";
            InspectorLookup.PreparedPage pageQuery = InspectorLookup.preparePage("block", WorldUtils.getWidIndex("block"),
                    where, columns, InspectorLookup.descendingEventOrder(type), true, safePage, safeLimit);

            StringBuilder resultBuilder = new StringBuilder();
            int rowsRead = 0;
            boolean hasMore = false;
            try (QueryGuard.Permit ignored = QueryGuard.acquire();
                    PreparedStatement ps = pageQuery.query.prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                    ResultSet results = ps.executeQuery()) {
                while (results.next()) {
                    if (rowsRead >= safeLimit) {
                        hasMore = true;
                        break;
                    }
                    rowsRead++;
                    int resultUserId = results.getInt("user");
                    int resultType = results.getInt("type");
                    int resultData = results.getInt("data");
                    long resultTime = results.getLong("time");
                    int resultRolledBack = InspectorLookup.readRolledBack(results, pageQuery);

                    String resultUser = UserStatement.getName(statement.getConnection(), resultUserId);
                    String timeAgo = ChatUtils.getTimeSince(resultTime, time, true);

                    if (!found) {
                        TeleportCommand.recordLookupCoordinate(commandSender, worldId, x, y, z);
                        resultBuilder = new StringBuilder(Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.INTERACTIONS_HEADER) + Color.WHITE + " ----- " + ChatUtils.getCoordinates(command, worldId, x, y, z, false, false) + "\n");
                    }
                    found = true;

                    String rbFormat = "";
                    if (resultRolledBack == 1 || resultRolledBack == 3) {
                        rbFormat = Color.STRIKETHROUGH;
                    }

                    String target = MaterialUtils.getBlockDisplayName(resultType, resultData);
                    if (target.length() > 0 && !target.contains(":")) {
                        target = "minecraft:" + target.toLowerCase(Locale.ROOT);
                    }
                    String storedBlockName = MaterialUtils.getBlockName(resultType);
                    String tooltipType = ChatUtils.normalizeTooltipType(storedBlockName != null && !storedBlockName.isEmpty() ? storedBlockName : target);

                    target = InspectorLookup.displayTarget(target);
                    String dataText = resultData > 0 ? Integer.toString(resultData) : null;
                    String tooltip = ChatUtils.buildDetailsTooltip(null, tooltipType, null, dataText, rbFormat.length() > 0);

                    String actorDisplay = LocalizedNames.formatActorComponent(resultUser, command);
                    String targetIdentifier = (tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType)) ? tooltipType : target;
                    String targetComponent = LocalizedNames.formatMaterialComponent(targetIdentifier, tooltip);
                    resultBuilder.append(timeAgo + " " + Color.WHITE + "- ")
                            .append(Phrase.build(Phrase.LOOKUP_INTERACTION, Color.DARK_AQUA + rbFormat + actorDisplay + Color.WHITE + rbFormat, Color.DARK_AQUA + rbFormat + targetComponent + Color.WHITE, Selector.FIRST))
                            .append("\n");
                    PluginChannelListener.getInstance().sendData(commandSender, resultTime, Phrase.LOOKUP_INTERACTION, Selector.FIRST, resultUser, target, -1, x, y, z, worldId, rbFormat, false, false);
                }
            }
            long count = InspectorLookup.resolveTotalCount(statement, pageQuery, rowsRead, hasMore);
            result = resultBuilder.toString();
            int totalPages = InspectorLookup.totalPages(count, safeLimit);

            if (found) {
                if (count > safeLimit) {
                    String pageInfo = Color.WHITE + "-----\n";
                    pageInfo = pageInfo + ChatUtils.getPageNavigation(command, safePage, totalPages, InspectorLookup.isLowerBoundCount(pageQuery, hasMore)) + "\n";
                    result = result + pageInfo;
                }
            }
            else {
                if (pageQuery.end > count && count > 0) {
                    result = Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.SECOND);
                }
                else {
                    result = Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.THIRD);
                }
            }

            String name = ConfigHandler.sessionIdentity(commandSender);
            String history = x + "." + y + "." + z + "." + worldId + ".2." + safeLimit;
            long updatedAt = ConfigHandler.nextSessionTimestamp();
            InspectSessionStore.InspectSession inspectSession = new InspectSessionStore.InspectSession(
                    7, x, y, z, worldId, x, y, z, safePage, safeLimit, null, history, updatedAt);
            LookupThrottle.publish(name, () -> {
                if (!ConfigHandler.inspectSessionStore().putIfCurrent(inspectGeneration, name, inspectSession)) {
                    return;
                }
                ConfigHandler.lookupPage.put(name, safePage);
                ConfigHandler.lookupType.put(name, 7);
                ConfigHandler.lookupCommand.put(name, history);
            });
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }

        return result;
    }

    public static LookupRaw.BoundSql buildInteractionWhere(int worldId, int x, int y, int z, long checkTime, DatabaseType type) {
        LookupRaw.SqlBuilder where = new LookupRaw.SqlBuilder();
        where.append("wid = ? AND x = ? AND z = ? AND y = ?").addInt(worldId).addInt(x).addInt(z).addInt(y);
        if (LookupRaw.supportsGridPruning(type, "block")) {
            where.append(" AND grid_x = ? AND grid_z = ?").addInt(x >> 7).addInt(z >> 7);
        }
        where.append(" AND action = ? AND time >= ?").addInt(LookupActions.INTERACTION).addLong(checkTime);
        return where.build();
    }
}
