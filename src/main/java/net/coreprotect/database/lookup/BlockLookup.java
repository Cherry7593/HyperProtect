package net.coreprotect.database.lookup;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import org.bukkit.block.BlockState;
import org.bukkit.command.CommandSender;

import net.coreprotect.command.TeleportCommand;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.statement.EntitySpawnStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.listener.channel.PluginChannelListener;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.InspectSessionStore;
import net.coreprotect.model.lookup.LookupSession;
import net.coreprotect.utility.BlockTypeUtils;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.EntitySpawnTracking;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;

public class BlockLookup {

    public static String performLookup(String command, Statement statement, BlockState block, CommandSender commandSender, int offset, int page, int limit) {
        return performLookup(command, statement, block, commandSender, offset, page, limit, null);
    }

    public static String performEntityLookup(String command, Statement statement, BlockState block, CommandSender commandSender, int page, int limit, UUID entityUuid) throws SQLException {
        return performEntityLookup(command, statement, block, commandSender, page, limit, entityUuid, ConfigHandler.inspectSessionStore().generation());
    }

    public static String performEntityLookup(String command, Statement statement, BlockState block, CommandSender commandSender, int page, int limit, UUID entityUuid, long inspectGeneration) throws SQLException {
        Integer entitySpawnRowId = EntitySpawnStatement.findRowIdByUuid(statement.getConnection(), entityUuid);
        if (entitySpawnRowId == null) {
            String name = ConfigHandler.sessionIdentity(commandSender);
            LookupThrottle.publish(name, () -> {
                if (!ConfigHandler.inspectSessionStore().removeIfCurrent(inspectGeneration, name)) {
                    return;
                }
                if (!Integer.valueOf(LookupSession.STANDARD_LOOKUP).equals(ConfigHandler.lookupType.get(name))) {
                    ConfigHandler.lookupType.remove(name);
                }
                ConfigHandler.lookupCommand.remove(name);
                ConfigHandler.lookupPage.remove(name);
            });
            return Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.FIRST);
        }
        return performLookup(command, statement, block, commandSender, 0, page, limit, entitySpawnRowId, inspectGeneration);
    }

    public static String performLookup(String command, Statement statement, BlockState block, CommandSender commandSender, int offset, int page, int limit, Integer entitySpawnRowId) {
        return performLookup(command, statement, block, commandSender, offset, page, limit, entitySpawnRowId, ConfigHandler.inspectSessionStore().generation());
    }

    public static String performLookup(String command, Statement statement, BlockState block, CommandSender commandSender, int offset, int page, int limit, Integer entitySpawnRowId, long inspectGeneration) {
        if (block == null || block.getWorld() == null) {
            return "";
        }
        int worldId = WorldUtils.getWorldId(block.getWorld().getName());
        String blockName = block.getType().name().toLowerCase(Locale.ROOT);
        return performCoordinateLookup(command, statement, worldId, block.getX(), block.getY(), block.getZ(), blockName,
                commandSender, offset, page, limit, entitySpawnRowId, inspectGeneration);
    }

    /**
     * Folia-safe coordinate-only block lookup that never touches {@code World.getBlockAt().getState()}.
     */
    public static String performCoordinateLookup(String command, Statement statement, int worldId, int x, int y, int z,
            String blockName, CommandSender commandSender, int offset, int page, int limit, Integer entitySpawnRowId, long inspectGeneration) {
        String resultText = "";

        try {
            command = InspectorLookup.resolveCommand(command, commandSender);
            int safePage = InspectorLookup.clampPage(page);
            int safeLimit = InspectorLookup.clampLimit(limit);

            DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
            boolean found = false;
            long time = (System.currentTimeMillis() / 1000L);
            long checkTime = offset > 0 ? time - offset : 0L;

            LookupRaw.SqlBuilder where = new LookupRaw.SqlBuilder();
            String index;
            if (entitySpawnRowId == null) {
                int[] placedEntityTypes = placedEntityTypeIds();
                where.append("wid = ? AND x = ? AND z = ? AND y = ?").addInt(worldId).addInt(x).addInt(z).addInt(y);
                if (LookupRaw.supportsGridPruning(type, "block")) {
                    where.append(" AND grid_x = ? AND grid_z = ?").addInt(x >> 7).addInt(z >> 7);
                }
                where.append(" AND (");
                where.appendIntList("action", new int[] { LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE, LookupActions.ENTITY_SPAWN }, false, type);
                where.append(" OR (action = ? AND ").addInt(LookupActions.ENTITY_KILL);
                where.appendIntList("type", placedEntityTypes, false, type);
                where.append(")) AND time >= ?").addLong(checkTime);
                index = WorldUtils.getWidIndex("block");
            }
            else {
                long[] rowIds = entityBlockRowIds(statement, entitySpawnRowId, checkTime, type);
                where.appendLongList("rowid", rowIds, false, type);
                where.append(" AND ");
                where.appendIntList("action", new int[] { LookupActions.ENTITY_SPAWN, LookupActions.ENTITY_KILL }, false, type);
                where.append(" AND time >= ?").addLong(checkTime);
                index = "";
            }

            String rolledBackExpr = LookupRaw.useRollbackStateTable(type) ? "0 as rolled_back" : "rolled_back";
            String columns = "rowid as id,time," + type.getUserColumn() + ",action,type,data," + rolledBackExpr
                    + (entitySpawnRowId == null ? "" : ",wid,x,y,z");
            InspectorLookup.Page pageQuery = InspectorLookup.queryPage(statement, "block", index, where.build(),
                    columns, ConfigHandler.getDescendingEventOrder(), true, safePage, safeLimit);
            long count = pageQuery.count;

            StringBuilder resultTextBuilder = new StringBuilder();

            try (QueryGuard.Permit ignored = QueryGuard.acquire();
                    PreparedStatement ps = pageQuery.query.prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                    ResultSet results = ps.executeQuery()) {
                while (results.next()) {
                    int resultUserId = results.getInt("user");
                    int resultAction = results.getInt("action");
                    int resultType = results.getInt("type");
                    int resultData = results.getInt("data");
                    long resultTime = results.getLong("time");
                    int resultRolledBack = InspectorLookup.readRolledBack(results, pageQuery);

                    String resultUser = UserStatement.getName(statement.getConnection(), resultUserId);
                    String timeAgo = ChatUtils.getTimeSince(resultTime, time, true);

                    if (!found) {
                        TeleportCommand.recordLookupCoordinate(commandSender, worldId, x, y, z);
                        resultTextBuilder = new StringBuilder(Color.WHITE + "----- " + Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "----- " + ChatUtils.getCoordinates(command, worldId, x, y, z, false, false) + "\n");
                    }
                    found = true;

                    Phrase phrase = Phrase.LOOKUP_BLOCK;
                    String selector = Selector.FIRST;
                    String tag = Color.WHITE + "-";
                    if (resultAction == LookupActions.ENTITY_SPAWN) {
                        phrase = EntitySpawnTracking.isPlacedEntityType(EntityUtils.getEntityType(resultType)) ? Phrase.LOOKUP_BLOCK : Phrase.LOOKUP_ENTITY_SPAWN;
                        selector = Selector.FIRST;
                        tag = Color.GREEN + "+";
                    }
                    else if (resultAction == LookupActions.ENTITY_KILL && EntitySpawnTracking.isPlacedEntityType(EntityUtils.getEntityType(resultType))) {
                        phrase = Phrase.LOOKUP_BLOCK;
                        selector = Selector.SECOND;
                        tag = Color.RED + "-";
                    }
                    else if (resultAction == LookupActions.INTERACTION || resultAction == LookupActions.ENTITY_KILL) {
                        phrase = Phrase.LOOKUP_INTERACTION;
                        selector = (resultAction != LookupActions.ENTITY_KILL ? Selector.FIRST : Selector.SECOND);
                        tag = (resultAction != LookupActions.ENTITY_KILL ? Color.WHITE + "-" : Color.RED + "-");
                    }
                    else {
                        phrase = Phrase.LOOKUP_BLOCK;
                        selector = (resultAction != LookupActions.BLOCK_BREAK ? Selector.FIRST : Selector.SECOND);
                        tag = (resultAction != LookupActions.BLOCK_BREAK ? Color.GREEN + "+" : Color.RED + "-");
                    }

                    String rbFormat = "";
                    if (resultRolledBack == 1 || resultRolledBack == 3) {
                        rbFormat = Color.STRIKETHROUGH;
                    }

                    String target;
                    String tooltipType;
                    boolean entityRow = resultAction == LookupActions.ENTITY_KILL || resultAction == LookupActions.ENTITY_SPAWN;
                    if (entityRow) {
                        target = EntityInteractionLookup.entityName(resultType);
                        tooltipType = EntityInteractionLookup.entityTooltipType(resultType);
                    }
                    else {
                        target = MaterialUtils.getBlockDisplayName(resultType, resultData);
                        if (target.length() > 0 && !target.contains(":")) {
                            target = "minecraft:" + target.toLowerCase(Locale.ROOT);
                        }
                        String storedBlockName = MaterialUtils.getBlockName(resultType);
                        tooltipType = ChatUtils.normalizeTooltipType(storedBlockName != null && !storedBlockName.isEmpty() ? storedBlockName : target);
                    }

                    target = InspectorLookup.displayTarget(target);
                    String dataText = (!entityRow && resultData > 0) ? Integer.toString(resultData) : null;
                    String tooltip = ChatUtils.buildDetailsTooltip(null, tooltipType, null, dataText, rbFormat.length() > 0);

                    String coordinateInfo = "";
                    if (entitySpawnRowId != null) {
                        int originWorldId = results.getInt("wid");
                        int originX = results.getInt("x");
                        int originY = results.getInt("y");
                        int originZ = results.getInt("z");
                        if (originWorldId != worldId || originX != x || originY != y || originZ != z) {
                            coordinateInfo = ChatUtils.getCoordinateTooltip(originWorldId, originX, originY, originZ, Phrase.build(Phrase.LOOKUP_ENTITY_ORIGIN), true);
                        }
                    }
                    String actorDisplay = LocalizedNames.formatActorComponent(resultUser, command);
                    String targetIdentifier = (tooltipType != null && !tooltipType.isEmpty() && !"unknown".equals(tooltipType)) ? tooltipType : target;
                    String targetComponent = entityRow
                            ? LocalizedNames.formatEntityComponent(targetIdentifier, tooltip)
                            : LocalizedNames.formatMaterialComponent(targetIdentifier, tooltip);
                    resultTextBuilder.append(timeAgo + " " + tag + " ")
                            .append(Phrase.build(phrase, Color.DARK_AQUA + rbFormat + actorDisplay + Color.WHITE + rbFormat, Color.DARK_AQUA + rbFormat + targetComponent + Color.WHITE + coordinateInfo, selector))
                            .append("\n");
                    PluginChannelListener.getInstance().sendData(commandSender, resultTime, phrase, selector, resultUser, target, -1, x, y, z, worldId, rbFormat, false, tag.contains("+"));
                }
            }

            resultText = resultTextBuilder.toString();
            int totalPages = InspectorLookup.totalPages(count, safeLimit);

            if (found) {
                if (count > safeLimit) {
                    String pageInfo = Color.WHITE + "-----\n";
                    pageInfo = pageInfo + ChatUtils.getPageNavigation(command, safePage, totalPages) + "\n";
                    resultText = resultText + pageInfo;
                }
            }
            else {
                if (pageQuery.end > count && count > 0) {
                    resultText = Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_RESULTS_PAGE, Selector.SECOND);
                }
                else {
                    resultText = Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA_LOCATION, Selector.FIRST);
                    if (entitySpawnRowId == null && blockName != null && !blockName.isEmpty() && !BlockTypeUtils.isAir(blockName)) {
                        resultText = Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_DATA, Color.ITALIC + LocalizedNames.formatMaterialPlain(blockName) + Color.WHITE) + "\n";
                    }
                }
            }

            String name = ConfigHandler.sessionIdentity(commandSender);
            String history = x + "." + y + "." + z + "." + worldId + ".0." + safeLimit + (entitySpawnRowId == null ? "" : "." + entitySpawnRowId);
            long updatedAt = ConfigHandler.nextSessionTimestamp();
            InspectSessionStore.InspectSession inspectSession = new InspectSessionStore.InspectSession(2, x, y, z, worldId, x, y, z, safePage, safeLimit, entitySpawnRowId, history, updatedAt);
            LookupThrottle.publish(name, () -> {
                if (!ConfigHandler.inspectSessionStore().putIfCurrent(inspectGeneration, name, inspectSession)) {
                    return;
                }
                ConfigHandler.lookupPage.put(name, safePage);
                ConfigHandler.lookupType.put(name, 2);
                ConfigHandler.lookupCommand.put(name, history);
            });
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }
        return resultText;
    }

    private static long[] entityBlockRowIds(Statement statement, int entitySpawnRowId, long minimumTime, DatabaseType type) throws SQLException {
        List<Long> ids = new ArrayList<>();
        TablePrefix prefix = TablePrefix.current();
        long blockRowId = 0L;
        long killRowId = 0L;
        long spawnTime = 0L;

        LookupRaw.SqlBuilder spawnSql = new LookupRaw.SqlBuilder();
        spawnSql.append("SELECT block_rowid,kill_rowid,time FROM ").append(prefix.table("entity_spawn"))
                .append(" WHERE rowid = ?").addInt(entitySpawnRowId);
        try (PreparedStatement ps = spawnSql.build().prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                ResultSet results = ps.executeQuery()) {
            if (results.next()) {
                blockRowId = results.getLong("block_rowid");
                killRowId = results.getLong("kill_rowid");
                spawnTime = results.getLong("time");
                if (blockRowId > 0L) {
                    ids.add(Long.valueOf(blockRowId));
                }
            }
        }

        if (killRowId > 0L) {
            long candidateTime = Math.max(minimumTime, spawnTime);
            LookupRaw.SqlBuilder candidateSql = new LookupRaw.SqlBuilder();
            candidateSql.append("SELECT rowid AS id FROM ").append(prefix.table("block"))
                    .append(" WHERE action = ? AND data = ? AND time >= ?")
                    .addInt(LookupActions.ENTITY_KILL).addLong(killRowId).addLong(candidateTime);
            if (blockRowId > 0L) {
                candidateSql.append(" AND rowid > ?").addLong(blockRowId);
            }
            boolean foundCandidate = appendBlockRowIds(statement, candidateSql.build(), ids);
            if (!foundCandidate && (blockRowId > 0L || candidateTime > minimumTime)) {
                LookupRaw.SqlBuilder fallbackSql = new LookupRaw.SqlBuilder();
                fallbackSql.append("SELECT rowid AS id FROM ").append(prefix.table("block"))
                        .append(" WHERE action = ? AND data = ? AND time >= ?")
                        .addInt(LookupActions.ENTITY_KILL).addLong(killRowId).addLong(minimumTime);
                appendBlockRowIds(statement, fallbackSql.build(), ids);
            }
        }
        if (ids.isEmpty()) {
            return new long[] { 0L };
        }
        long[] result = new long[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            result[i] = ids.get(i).longValue();
        }
        return result;
    }

    private static boolean appendBlockRowIds(Statement statement, LookupRaw.BoundSql query, List<Long> ids) throws SQLException {
        try (PreparedStatement ps = query.prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                ResultSet results = ps.executeQuery()) {
            boolean found = false;
            while (results.next()) {
                found = true;
                ids.add(Long.valueOf(results.getLong("id")));
            }
            return found;
        }
    }

    private static int[] placedEntityTypeIds() {
        Set<Integer> ids = EntitySpawnTracking.getPlacedEntityTypeIds();
        if (ids.isEmpty()) {
            return new int[] { 0 };
        }
        int[] result = new int[ids.size()];
        int index = 0;
        for (Integer id : ids) {
            result[index++] = id.intValue();
        }
        return result;
    }
}
