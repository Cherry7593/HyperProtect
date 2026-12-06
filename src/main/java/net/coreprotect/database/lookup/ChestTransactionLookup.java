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

import net.coreprotect.command.TeleportCommand;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.rollback.RollbackUtil;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.listener.channel.PluginChannelListener;
import net.coreprotect.model.entity.EntitySpawnRecord;
import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.DatabaseUtils;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.ItemUtils;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

public class ChestTransactionLookup {

    public static List<String> performLookup(String command, Statement statement, Location l, CommandSender commandSender, int page, int limit, boolean exact) {
        return performLookup(command, statement, l, commandSender, page, limit, exact, null);
    }

    public static List<String> performLookup(String command, Statement statement, Location l, CommandSender commandSender, int page, int limit, boolean exact, Integer entitySpawnRowId) {
        return performLookup(command, statement, l, commandSender, page, limit, exact, entitySpawnRowId, ConfigHandler.inspectSessionStore().generation());
    }

    public static List<String> performLookup(String command, Statement statement, Location l, CommandSender commandSender, int page, int limit, boolean exact, Integer entitySpawnRowId, long inspectGeneration) {
        List<String> result = new ArrayList<>();
        String name = ConfigHandler.sessionIdentity(commandSender);
        if (entitySpawnRowId == null) {
            LookupThrottle.publish(name, () -> {
                if (ConfigHandler.inspectSessionStore().isCurrentGeneration(inspectGeneration)) {
                    ConfigHandler.lookupEntityContainer.remove(name);
                }
            });
        }

        try {
            if (l == null || l.getWorld() == null) {
                return result;
            }

            command = InspectorLookup.resolveCommand(command, commandSender);
            int safePage = InspectorLookup.clampPage(page);
            int safeLimit = InspectorLookup.clampLimit(limit);
            DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;

            boolean found = false;
            int x = (int) Math.floor(l.getX());
            int y = (int) Math.floor(l.getY());
            int z = (int) Math.floor(l.getZ());
            int x2 = (int) Math.ceil(l.getX());
            int y2 = (int) Math.ceil(l.getY());
            int z2 = (int) Math.ceil(l.getZ());
            long time = (System.currentTimeMillis() / 1000L);
            int worldId = WorldUtils.getWorldId(l.getWorld().getName());
            int displayWorldId = worldId;
            int displayX = l.getBlockX();
            int displayY = l.getBlockY();
            int displayZ = l.getBlockZ();

            String baseTable = "container";
            String index = WorldUtils.getWidIndex("container");
            String order = InspectorLookup.descendingEventOrder(type);
            LookupRaw.BoundSql where;

            if (entitySpawnRowId != null) {
                baseTable = "entity_container";
                LookupRaw.SqlBuilder entityWhere = new LookupRaw.SqlBuilder();
                entityWhere.append("entity_spawn_rowid = ?").addInt(entitySpawnRowId.intValue());
                where = entityWhere.build();
                index = "";
                order = type.isPostgreSQL() ? InspectorLookup.PG_DESCENDING_EVENT_ORDER : "time DESC,rowid DESC";

                EntitySpawnRecord record = EntitySpawnStatement.loadLocationRecords(statement.getConnection(), Collections.singleton(entitySpawnRowId)).get(entitySpawnRowId);
                if (record != null) {
                    displayWorldId = record.getWorldId();
                    displayX = (int) Math.floor(record.getX());
                    displayY = (int) Math.floor(record.getY());
                    displayZ = (int) Math.floor(record.getZ());
                    Map<UUID, Location> loadedLocations = EntitySpawnTracking.findLoadedLocations(Collections.singleton(record.getUuid()));
                    Location loadedLocation = loadedLocations.get(record.getUuid());
                    if (loadedLocation != null && loadedLocation.getWorld() != null) {
                        displayWorldId = WorldUtils.getWorldId(loadedLocation.getWorld().getName());
                        displayX = loadedLocation.getBlockX();
                        displayY = loadedLocation.getBlockY();
                        displayZ = loadedLocation.getBlockZ();
                    }
                }
            }
            else if (exact) {
                where = buildSpatialWhere(baseTable, worldId, l.getBlockX(), l.getBlockX(), y, l.getBlockZ(), l.getBlockZ(), true, type);
            }
            else {
                where = buildSpatialWhere(baseTable, worldId, x, x2, y, z, z2, false, type);
            }

            boolean resolveItemMeta = type.isPostgreSQL();
            String columns = resolveItemMeta
                    ? "rowid as id,time," + type.getUserColumn() + ",wid,x,y,z,action,type,data,amount,meta_id,metadata as raw_metadata,rolled_back"
                    : "rowid as id,time," + type.getUserColumn() + ",wid,x,y,z,action,type,data,amount,metadata,rolled_back";
            InspectorLookup.PreparedPage pageQuery = InspectorLookup.preparePage(baseTable, index, where, columns, order, true, resolveItemMeta, safePage, safeLimit);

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
                    int resultAction = results.getInt("action");
                    int resultType = results.getInt("type");
                    int resultData = results.getInt("data");
                    long resultTime = results.getLong("time");
                    int resultAmount = results.getInt("amount");
                    int resultRolledBack = InspectorLookup.readRolledBack(results, pageQuery);
                    int resultWorldId = results.getInt("wid");
                    int resultX = results.getInt("x");
                    int resultY = results.getInt("y");
                    int resultZ = results.getInt("z");
                    byte[] resultMetadata = DatabaseUtils.getBytes(results, "metadata");
                    String itemTooltip = ItemUtils.getEnchantments(resultMetadata, resultType, resultAmount);
                    RollbackUtil.ContainerItem containerItem = ItemUtils.decodeContainerItem(resultMetadata, resultType, resultAmount);
                    Integer slot = (containerItem != null && containerItem.armorStand() && containerItem.slot() >= 0) ? Integer.valueOf(containerItem.slot()) : null;
                    String faceData = containerItem != null ? containerItem.faceData() : null;
                    String dataText = (faceData != null && !faceData.isEmpty()) ? faceData : (resultData != 0 ? Integer.toString(resultData) : null);

                    String resultUser = UserStatement.getName(statement.getConnection(), resultUserId);
                    String timeAgo = ChatUtils.getTimeSince(resultTime, time, true);

                    if (!found) {
                        TeleportCommand.recordLookupCoordinate(commandSender, displayWorldId, displayX, displayY, displayZ);
                        result.add(Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.CONTAINER_HEADER) + Color.WHITE + " ----- " + ChatUtils.getCoordinates(command, displayWorldId, displayX, displayY, displayZ, false, false));
                    }
                    found = true;

                    String selector = (resultAction != 0 ? Selector.FIRST : Selector.SECOND);
                    String tag = (resultAction != 0 ? Color.GREEN + "+" : Color.RED + "-");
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
                    String tooltip = ChatUtils.buildDetailsTooltip(itemTooltip, tooltipType, slot, dataText, rbFormat.length() > 0);

                    String coordinateInfo = "";
                    if (entitySpawnRowId != null && (displayWorldId != resultWorldId || displayX != resultX || displayY != resultY || displayZ != resultZ)) {
                        coordinateInfo = ChatUtils.getCoordinateTooltip(resultWorldId, resultX, resultY, resultZ, Phrase.build(Phrase.LOOKUP_ENTITY_ORIGIN), true);
                    }
                    String actorDisplay = LocalizedNames.formatActorComponent(resultUser, command);
                    String targetIdentifier = (tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType)) ? tooltipType : target;
                    String targetComponent = LocalizedNames.formatMaterialComponent(targetIdentifier, tooltip, true);
                    result.add(timeAgo + " " + tag + " " + Phrase.build(Phrase.LOOKUP_CONTAINER, Color.DARK_AQUA + rbFormat + actorDisplay + Color.WHITE + rbFormat, "x" + resultAmount, Color.DARK_AQUA + rbFormat + targetComponent + coordinateInfo + Color.WHITE, selector));
                    PluginChannelListener.getInstance().sendData(commandSender, resultTime, Phrase.LOOKUP_CONTAINER, selector, resultUser, target, resultAmount, displayX, displayY, displayZ, displayWorldId, rbFormat, true, tag.contains("+"));
                }
            }
            long count = InspectorLookup.resolveTotalCount(statement, pageQuery, rowsRead, hasMore);
            int totalPages = InspectorLookup.totalPages(count, safeLimit);

            if (found) {
                if (count > safeLimit) {
                    result.add(Color.WHITE + "-----");
                    result.add(ChatUtils.getPageNavigation(command, safePage, totalPages));
                }
            }
            else {
                if (pageQuery.end > count && count > 0) {
                    result.add(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.SECOND));
                }
                else {
                    result.add(Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.SECOND));
                }
            }

            String history = entitySpawnRowId == null && !exact
                    ? x + "." + y + "." + z + "." + worldId + "." + x2 + "." + y2 + "." + z2 + "." + safeLimit
                    : displayX + "." + displayY + "." + displayZ + "." + displayWorldId + "." + displayX + "." + displayY + "." + displayZ + "." + safeLimit;
            int scopeX = entitySpawnRowId == null && !exact ? x : displayX;
            int scopeY = entitySpawnRowId == null && !exact ? y : displayY;
            int scopeZ = entitySpawnRowId == null && !exact ? z : displayZ;
            int scopeWorldId = entitySpawnRowId == null && !exact ? worldId : displayWorldId;
            int scopeX2 = entitySpawnRowId == null && !exact ? x2 : displayX;
            int scopeY2 = entitySpawnRowId == null && !exact ? y2 : displayY;
            int scopeZ2 = entitySpawnRowId == null && !exact ? z2 : displayZ;
            long updatedAt = ConfigHandler.nextSessionTimestamp();
            InspectSessionStore.InspectSession inspectSession = new InspectSessionStore.InspectSession(
                    1, scopeX, scopeY, scopeZ, scopeWorldId, scopeX2, scopeY2, scopeZ2, safePage, safeLimit, entitySpawnRowId, history, updatedAt);
            LookupThrottle.publish(name, () -> {
                if (!ConfigHandler.inspectSessionStore().putIfCurrent(inspectGeneration, name, inspectSession)) {
                    return;
                }
                ConfigHandler.lookupType.put(name, 1);
                ConfigHandler.lookupPage.put(name, safePage);
                ConfigHandler.lookupCommand.put(name, history);
                if (entitySpawnRowId != null) {
                    ConfigHandler.lookupEntityContainer.put(name, entitySpawnRowId);
                }
                else {
                    ConfigHandler.lookupEntityContainer.remove(name);
                }
            });
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }

        return result;
    }

    /**
     * Builds the container spatial WHERE clause with exact equality on single axes and
     * TimescaleDB Hypercore {@code grid_x}/{@code grid_z} equality pushdown (falling back to
     * {@code BETWEEN} only when a double chest straddles a 128-block grid boundary).
     */
    public static LookupRaw.BoundSql buildSpatialWhere(String baseTable, int worldId, int x, int x2, int y,
            int z, int z2, boolean exact, DatabaseType type) {
        LookupRaw.SqlBuilder where = new LookupRaw.SqlBuilder();
        where.append("wid = ?").addInt(worldId);
        if (exact || x == x2) {
            where.append(" AND x = ?").addInt(x);
        }
        else {
            where.append(" AND x IN (?, ?)").addInt(x).addInt(x2);
        }
        if (exact || z == z2) {
            where.append(" AND z = ?").addInt(z);
        }
        else {
            where.append(" AND z IN (?, ?)").addInt(z).addInt(z2);
        }
        where.append(" AND y = ?").addInt(y);

        if (LookupRaw.supportsGridPruning(type, baseTable)) {
            int minGridX = exact ? (x >> 7) : (Math.min(x, x2) >> 7);
            int maxGridX = exact ? (x >> 7) : (Math.max(x, x2) >> 7);
            int minGridZ = exact ? (z >> 7) : (Math.min(z, z2) >> 7);
            int maxGridZ = exact ? (z >> 7) : (Math.max(z, z2) >> 7);
            if (minGridX == maxGridX) {
                where.append(" AND grid_x = ?").addInt(minGridX);
            }
            else {
                where.append(" AND grid_x BETWEEN ? AND ?").addInt(minGridX).addInt(maxGridX);
            }
            if (minGridZ == maxGridZ) {
                where.append(" AND grid_z = ?").addInt(minGridZ);
            }
            else {
                where.append(" AND grid_z BETWEEN ? AND ?").addInt(minGridZ).addInt(maxGridZ);
            }
        }
        return where.build();
    }
}
