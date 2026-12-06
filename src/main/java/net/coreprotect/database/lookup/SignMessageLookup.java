package net.coreprotect.database.lookup;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.bukkit.Location;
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
import net.coreprotect.model.action.SignActions;
import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

public class SignMessageLookup {

    private static final Pattern HEX_FORMATTING = Pattern.compile("§x(§[a-fA-F0-9]){6}");

    public static String actorAndSeparator(String actorDisplay, int rolledBack) {
        String strike = MaterialUtils.rolledBack(rolledBack, false) == 1 ? Color.STRIKETHROUGH : "";
        return Color.DARK_AQUA + strike + actorDisplay + Color.WHITE + ": " + strike;
    }

    public static String stripHexFormatting(String message) {
        return message == null ? "" : HEX_FORMATTING.matcher(message).replaceAll("");
    }

    public static List<String> performLookup(String command, Statement statement, Location l, CommandSender commandSender, int page, int limit) {
        return performLookup(command, statement, l, commandSender, page, limit, ConfigHandler.inspectSessionStore().generation());
    }

    public static List<String> performLookup(String command, Statement statement, Location l, CommandSender commandSender, int page, int limit, long inspectGeneration) {
        List<String> result = new ArrayList<>();

        try {
            if (l == null || l.getWorld() == null) {
                return result;
            }

            command = InspectorLookup.resolveCommand(command, commandSender);
            int safePage = InspectorLookup.clampPage(page);
            int safeLimit = InspectorLookup.clampLimit(limit);
            DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;

            boolean found = false;
            int x = l.getBlockX();
            int y = l.getBlockY();
            int z = l.getBlockZ();
            long time = (System.currentTimeMillis() / 1000L);
            int worldId = WorldUtils.getWorldId(l.getWorld().getName());

            LookupRaw.BoundSql where = buildSignWhere(worldId, x, y, z, type);

            String columns = "rowid as id,time," + type.getUserColumn() + ",face,line_1,line_2,line_3,line_4,line_5,line_6,line_7,line_8,rolled_back";
            InspectorLookup.PreparedPage pageQuery = InspectorLookup.preparePage("sign", WorldUtils.getWidIndex("sign"),
                    where, columns, InspectorLookup.descendingEventOrder(type), true, safePage, safeLimit);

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
                    long resultTime = results.getLong("time");
                    int resultUserId = results.getInt("user");
                    boolean isFront = results.getInt("face") == 0;
                    String message = SignLookupText.read(results, isFront);
                    String parsedMessage = HEX_FORMATTING.matcher(message).replaceAll("");
                    String resultUser = UserStatement.getName(statement.getConnection(), resultUserId);
                    String timeAgo = ChatUtils.getTimeSince(resultTime, time, true);

                    if (!found) {
                        TeleportCommand.recordLookupCoordinate(commandSender, worldId, x, y, z);
                        result.add(Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.SIGN_HEADER) + Color.WHITE + " ----- " + ChatUtils.getCoordinates(command, worldId, x, y, z, false, false));
                    }
                    found = true;
                    String actorDisplay = LocalizedNames.formatActorComponent(resultUser, command);
                    result.add(timeAgo + Color.WHITE + " - " + actorAndSeparator(actorDisplay, InspectorLookup.readRolledBack(results, pageQuery)) + "\n" + parsedMessage);
                    PluginChannelListener.getInstance().sendMessageData(commandSender, resultTime, resultUser, message, true, x, y, z, worldId);
                }
            }
            long count = InspectorLookup.resolveTotalCount(statement, pageQuery, rowsRead, hasMore);
            int totalPages = InspectorLookup.totalPages(count, safeLimit);

            if (found) {
                if (count > safeLimit) {
                    result.add(Color.WHITE + "-----");
                    result.add(ChatUtils.getPageNavigation(command, safePage, totalPages, InspectorLookup.isLowerBoundCount(pageQuery, hasMore)));
                }
            }
            else {
                if (pageQuery.end > count && count > 0) {
                    result.add(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.SECOND));
                }
                else {
                    result.add(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.FOURTH));
                }
            }

            String name = ConfigHandler.sessionIdentity(commandSender);
            String history = x + "." + y + "." + z + "." + worldId + ".8." + safeLimit;
            long updatedAt = ConfigHandler.nextSessionTimestamp();
            InspectSessionStore.InspectSession inspectSession = new InspectSessionStore.InspectSession(
                    8, x, y, z, worldId, x, y, z, safePage, safeLimit, null, history, updatedAt);
            LookupThrottle.publish(name, () -> {
                if (!ConfigHandler.inspectSessionStore().putIfCurrent(inspectGeneration, name, inspectSession)) {
                    return;
                }
                ConfigHandler.lookupType.put(name, 8);
                ConfigHandler.lookupPage.put(name, safePage);
                ConfigHandler.lookupCommand.put(name, history);
            });
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }

        return result;
    }

    public static LookupRaw.BoundSql buildSignWhere(int worldId, int x, int y, int z, DatabaseType type) {
        LookupRaw.SqlBuilder where = new LookupRaw.SqlBuilder();
        where.append("wid = ? AND x = ? AND z = ? AND y = ? AND ")
                .addInt(worldId).addInt(x).addInt(z).addInt(y);
        where.appendIntList("action", new int[] { SignActions.PLACE, SignActions.EDIT }, false, type);
        where.append(" AND ").append(SignLookupText.HAS_VISIBLE_TEXT);
        return where.build();
    }
}
