package net.coreprotect.database;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.command.CommandSender;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.utility.MaterialUtils;
import net.coreprotect.utility.WorldUtils;
import net.coreprotect.utility.ErrorReporter;

public class BlockLookup {

    public static String whoPlaced(Statement statement, BlockState block) {
        String result = "";

        try {
            if (block == null) {
                return result;
            }

            int x = block.getX();
            int y = block.getY();
            int z = block.getZ();
            long cacheTimeMillis = System.currentTimeMillis();
            int worldId = WorldUtils.getWorldId(block.getWorld().getName());
            DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
            TablePrefix prefix = TablePrefix.current();
            LookupRaw.BoundSql query = buildWhoPlacedSql(worldId, x, y, z, prefix, type);

            try (QueryGuard.Permit ignored = QueryGuard.acquire();
                    PreparedStatement prepared = query.prepare(statement.getConnection(), QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                    ResultSet results = prepared.executeQuery()) {
                while (results.next()) {
                    int resultUserId = results.getInt("user");
                    int resultType = results.getInt("type");

                    result = UserStatement.getName(statement.getConnection(), resultUserId);
                    if (result.length() > 0) {
                        Material resultMaterial = MaterialUtils.getType(resultType);
                        CacheHandler.lookupCache.put("" + x + "." + y + "." + z + "." + worldId + "", new Object[] { cacheTimeMillis, result, resultMaterial });
                    }
                }
            }
        }
        catch (Exception e) {
            Database.reportDatabaseFailure(e);
        }

        return result;
    }

    public static LookupRaw.BoundSql buildWhoPlacedSql(int worldId, int x, int y, int z, TablePrefix prefix, DatabaseType type) {
        DatabaseType resolvedType = type != null ? type : DatabaseType.MYSQL;
        String table = prefix.table("block");
        String index = resolvedType.isPostgreSQL() ? "" : WorldUtils.getWidIndex("block");
        LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
        sb.append("SELECT ").append(resolvedType.getUserColumn()).append(",type FROM ").append(table).append(' ').append(index)
                .append("WHERE wid = ? AND x = ? AND z = ? AND y = ? AND ")
                .addInt(worldId).addInt(x).addInt(z).addInt(y);
        if (LookupRaw.supportsGridPruning(resolvedType, "block")) {
            sb.append("grid_x = ? AND grid_z = ? AND ").addInt(x >> 7).addInt(z >> 7);
        }
        LookupRaw.appendRollbackStatePredicate(sb, "block", "", LookupRollbackState.NOT_ROLLED_BACK, false, prefix, resolvedType);
        sb.append(" AND action = ? ORDER BY ").append(InspectorLookup.descendingEventOrder(resolvedType)).append(" LIMIT 1 OFFSET 0")
                .addInt(LookupActions.BLOCK_PLACE);
        return sb.build();
    }

    public static List<Object[]> performRollbackLookupRaw(Statement statement, CommandSender user, List<String> checkUuids,
            List<String> checkUsers, List<Object> restrictList, Map<Object, Boolean> excludeList,
            List<String> excludeUserList, List<Integer> actionList, EntityActionFilter entityActionFilter,
            EntityLookupContext entityContext, Location location, Integer[] radius, Long[] rowData,
            long startTime, long endTime, int limitOffset, int limitCount, boolean restrictWorld,
            boolean lookup, Integer entityContainerId, LookupRollbackState rollbackState) {
        return LookupRaw.performLookupRaw(statement, user, checkUuids, checkUsers, restrictList, excludeList,
                excludeUserList, actionList, entityActionFilter, Collections.emptyList(), entityContext,
                location, radius, rowData, startTime, endTime, limitOffset, limitCount, restrictWorld,
                lookup, entityContainerId, rollbackState);
    }

    public static String whoPlacedCache(Block block) {
        if (block == null) {
            return "";
        }

        return whoPlacedCache(block.getState());
    }

    public static String whoPlacedCache(BlockState block) {
        String result = "";

        try {
            if (block == null) {
                return result;
            }

            World world = block.getWorld();
            String worldName = world == null ? null : world.getName();
            Integer worldId = worldName == null ? null : ConfigHandler.worlds.get(worldName);
            if (worldId == null) {
                return result;
            }

            int x = block.getX();
            int y = block.getY();
            int z = block.getZ();

            String cords = "" + x + "." + y + "." + z + "." + worldId + "";
            Object[] data = CacheHandler.lookupCache.get(cords);

            if (data != null && data[1] instanceof String) {
                result = (String) data[1];
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }

        return result;
    }

    public static String whoRemovedCache(BlockState block) {
        /*
         * Performs a lookup on who removed a block, from memory. Only searches through the last 30 seconds of block removal data.
         */
        String result = "";

        try {
            if (block != null) {
                int x = block.getX();
                int y = block.getY();
                int z = block.getZ();
                int worldId = WorldUtils.getWorldId(block.getWorld().getName());

                String cords = "" + x + "." + y + "." + z + "." + worldId + "";
                Object[] data = CacheHandler.breakCache.get(cords);

                if (data != null) {
                    result = (String) data[1];
                }
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }

        return result;
    }
}
