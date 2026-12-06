package net.coreprotect.database.lookup;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;

import net.coreprotect.command.TeleportCommand;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.listener.channel.PluginChannelListener;
import net.coreprotect.model.entity.EntityInteractionAction;
import net.coreprotect.model.entity.EntitySpawnRecord;
import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.model.lookup.LookupSession;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.WorldUtils;

public final class EntityInteractionLookup {

    private EntityInteractionLookup() {
        throw new IllegalStateException("Lookup class");
    }

    public static List<String> performLookup(String command, Statement statement, CommandSender commandSender, int page, int limit, Integer entitySpawnRowId) {
        return performLookup(command, statement, commandSender, page, limit, entitySpawnRowId, null);
    }

    public static List<String> performLookup(String command, Statement statement, CommandSender commandSender, int page, int limit, Integer entitySpawnRowId, Location liveLocation) {
        return performLookup(command, statement, commandSender, page, limit, entitySpawnRowId, liveLocation, ConfigHandler.inspectSessionStore().generation());
    }

    public static List<String> performLookup(String command, Statement statement, CommandSender commandSender, int page, int limit, Integer entitySpawnRowId, Location liveLocation, long inspectGeneration) {
        List<String> result = new ArrayList<>();
        if (entitySpawnRowId == null) {
            clearLookup(commandSender, inspectGeneration);
            result.add(noData());
            return result;
        }

        try {
            String resolvedCommand = InspectorLookup.resolveCommand(command, commandSender);
            int safePage = InspectorLookup.clampPage(page);
            int safeLimit = InspectorLookup.clampLimit(limit);
            DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
            long currentTime = System.currentTimeMillis() / 1000L;

            LookupRaw.SqlBuilder where = new LookupRaw.SqlBuilder();
            where.append("entity_spawn_rowid = ?").addInt(entitySpawnRowId.intValue());

            EntitySpawnRecord record = EntitySpawnStatement.loadLocationRecords(statement.getConnection(), Collections.singleton(entitySpawnRowId)).get(entitySpawnRowId);
            DisplayLocation displayLocation = resolveDisplayLocation(record, liveLocation);
            boolean found = false;
            String columns = "rowid as id,time," + type.getUserColumn() + ",wid,x,y,z,type,action,rolled_back";
            InspectorLookup.PreparedPage pageQuery = InspectorLookup.preparePage("entity_interaction", "", where.build(), columns,
                    type.isPostgreSQL() ? InspectorLookup.PG_DESCENDING_EVENT_ORDER : "time DESC,rowid DESC", true, safePage, safeLimit);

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
                    int userId = results.getInt("user");
                    String resultUser = UserStatement.getName(statement.getConnection(), userId);

                    int originWorldId = results.getInt("wid");
                    int originX = results.getInt("x");
                    int originY = results.getInt("y");
                    int originZ = results.getInt("z");
                    int displayWorldId = displayLocation == null ? originWorldId : displayLocation.worldId;
                    int displayX = displayLocation == null ? originX : displayLocation.x;
                    int displayY = displayLocation == null ? originY : displayLocation.y;
                    int displayZ = displayLocation == null ? originZ : displayLocation.z;
                    if (!found) {
                        TeleportCommand.recordLookupCoordinate(commandSender, displayWorldId, displayX, displayY, displayZ);
                        result.add(Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.INTERACTIONS_HEADER) + Color.WHITE + " ----- " + ChatUtils.getCoordinates(resolvedCommand, displayWorldId, displayX, displayY, displayZ, false, false));
                    }
                    found = true;

                    int actionId = results.getInt("action");
                    int typeId = results.getInt("type");
                    int rolledBack = InspectorLookup.readRolledBack(results, pageQuery);
                    long resultTime = results.getLong("time");
                    String rollbackFormat = rolledBack == 1 || rolledBack == 3 ? Color.STRIKETHROUGH : "";
                    String target = entityName(typeId);
                    String tooltipType = entityTooltipType(typeId);
                    String tooltip = ChatUtils.buildDetailsTooltip(null, tooltipType, null, null, rollbackFormat.length() > 0);
                    String coordinateInfo = displayWorldId == originWorldId && displayX == originX && displayY == originY && displayZ == originZ ? "" : ChatUtils.getCoordinateTooltip(originWorldId, originX, originY, originZ, Phrase.build(Phrase.LOOKUP_ENTITY_INTERACTION_ORIGIN), true);
                    String selector = actionSelector(actionId);
                    String timeAgo = ChatUtils.getTimeSince(resultTime, currentTime, true);
                    String actorDisplay = LocalizedNames.formatActorComponent(resultUser, resolvedCommand);
                    String targetIdentifier = (tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType)) ? tooltipType : target;
                    String targetComponent = LocalizedNames.formatEntityComponent(targetIdentifier, tooltip);
                    result.add(timeAgo + " " + Color.WHITE + "- " + Phrase.build(Phrase.LOOKUP_ENTITY_INTERACTION, Color.DARK_AQUA + rollbackFormat + actorDisplay + Color.WHITE + rollbackFormat, Color.DARK_AQUA + rollbackFormat + targetComponent + Color.WHITE + coordinateInfo, selector));
                    PluginChannelListener.getInstance().sendData(commandSender, resultTime, Phrase.LOOKUP_ENTITY_INTERACTION, selector, resultUser, target, -1, displayX, displayY, displayZ, displayWorldId, rollbackFormat, false, false);
                }
            }

            long count = InspectorLookup.resolveTotalCount(statement, pageQuery, rowsRead, hasMore);
            if (found && count > safeLimit) {
                int totalPages = InspectorLookup.totalPages(count, safeLimit);
                result.add(Color.WHITE + "-----");
                result.add(ChatUtils.getPageNavigation(resolvedCommand, safePage, totalPages));
            }
            else if (!found) {
                result.add(pageQuery.end > count && count > 0 ? Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.SECOND) : noData());
            }

            String name = ConfigHandler.sessionIdentity(commandSender);
            String history = displayLocation == null ? "0.0.0.0.9." + safeLimit : displayLocation.x + "." + displayLocation.y + "." + displayLocation.z + "." + displayLocation.worldId + ".9." + safeLimit;
            int scopeX = displayLocation == null ? 0 : displayLocation.x;
            int scopeY = displayLocation == null ? 0 : displayLocation.y;
            int scopeZ = displayLocation == null ? 0 : displayLocation.z;
            int scopeWorldId = displayLocation == null ? 0 : displayLocation.worldId;
            long updatedAt = ConfigHandler.nextSessionTimestamp();
            InspectSessionStore.InspectSession inspectSession = new InspectSessionStore.InspectSession(
                    9, scopeX, scopeY, scopeZ, scopeWorldId, scopeX, scopeY, scopeZ, safePage, safeLimit, entitySpawnRowId, history, updatedAt);
            LookupThrottle.publish(name, () -> {
                if (!ConfigHandler.inspectSessionStore().putIfCurrent(inspectGeneration, name, inspectSession)) {
                    return;
                }
                ConfigHandler.lookupEntityInteraction.put(name, entitySpawnRowId);
                ConfigHandler.lookupType.put(name, 9);
                ConfigHandler.lookupPage.put(name, safePage);
                ConfigHandler.lookupCommand.put(name, history);
            });
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }
        return result;
    }

    public static String actionSelector(int actionId) {
        switch (EntityInteractionAction.fromId(actionId)) {
            case SHEAR:
                return Selector.SECOND;
            case LEASH:
                return Selector.THIRD;
            case UNLEASH:
                return Selector.FOURTH;
            case GENERIC:
            default:
                return Selector.FIRST;
        }
    }

    public static String entityName(int typeId) {
        EntityType type = EntityUtils.getEntityType(typeId);
        return type == null ? "unknown" : type.name().toLowerCase(Locale.ROOT);
    }

    public static String entityTooltipType(int typeId) {
        EntityType type = EntityUtils.getEntityType(typeId);
        if (type != null && type != EntityType.UNKNOWN) {
            try {
                if (type.getKey() != null) {
                    return type.getKey().toString().toLowerCase(Locale.ROOT);
                }
            }
            catch (RuntimeException ignored) {
            }
            return "minecraft:" + type.name().toLowerCase(Locale.ROOT);
        }
        String storedName = EntityUtils.getEntityName(typeId);
        if (storedName != null && !storedName.isEmpty()) {
            return ChatUtils.normalizeTooltipType(storedName);
        }
        return "unknown";
    }

    private static DisplayLocation resolveDisplayLocation(EntitySpawnRecord record, Location liveLocation) throws Exception {
        if (liveLocation != null && liveLocation.getWorld() != null) {
            return new DisplayLocation(WorldUtils.getWorldId(liveLocation.getWorld().getName()), liveLocation.getBlockX(), liveLocation.getBlockY(), liveLocation.getBlockZ());
        }
        if (record == null) {
            return null;
        }

        int worldId = record.getWorldId();
        int x = (int) Math.floor(record.getX());
        int y = (int) Math.floor(record.getY());
        int z = (int) Math.floor(record.getZ());
        Map<UUID, Location> loadedLocations = EntitySpawnTracking.findLoadedLocations(Collections.singleton(record.getUuid()));
        Location loaded = loadedLocations.get(record.getUuid());
        if (loaded != null && loaded.getWorld() != null) {
            worldId = WorldUtils.getWorldId(loaded.getWorld().getName());
            x = loaded.getBlockX();
            y = loaded.getBlockY();
            z = loaded.getBlockZ();
        }
        return new DisplayLocation(worldId, x, y, z);
    }

    private static String noData() {
        return Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.THIRD);
    }

    private static void clearLookup(CommandSender commandSender, long inspectGeneration) {
        String name = ConfigHandler.sessionIdentity(commandSender);
        LookupThrottle.publish(name, () -> {
            if (!ConfigHandler.inspectSessionStore().removeIfCurrent(inspectGeneration, name)) {
                return;
            }
            ConfigHandler.lookupEntityInteraction.remove(name);
            if (!Integer.valueOf(LookupSession.STANDARD_LOOKUP).equals(ConfigHandler.lookupType.get(name))) {
                ConfigHandler.lookupType.remove(name);
            }
            ConfigHandler.lookupCommand.remove(name);
        });
    }

    private static final class DisplayLocation {
        private final int worldId;
        private final int x;
        private final int y;
        private final int z;

        private DisplayLocation(int worldId, int x, int y, int z) {
            this.worldId = worldId;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }
}
