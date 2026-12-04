package net.coreprotect.api;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.EntityType;

import net.coreprotect.api.result.BlockResult;
import net.coreprotect.api.result.ContainerResult;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.database.statement.BlockStatement;
import net.coreprotect.database.statement.UserStatement;
import net.coreprotect.model.item.InventorySources;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.DatabaseUtils;
import net.coreprotect.utility.EntityUtils;
import net.coreprotect.utility.StringUtils;
import net.coreprotect.utility.WorldUtils;
import net.coreprotect.utility.ErrorReporter;

/**
 * Provides API methods for block-related lookups in the CoreProtect database.
 */
public class BlockAPI {

    /**
     * Private constructor to prevent instantiation.
     * This is a utility class with static methods only.
     */
    private BlockAPI() {
        throw new IllegalStateException("API class");
    }

    /**
     * Performs a lookup of block-related actions at the specified block.
     * 
     * @param block
     *            The block to look up
     * @param offset
     *            Time constraint in seconds (0 means no time constraint)
     * @return List of results in a String array format
     */
    public static List<String[]> performLookup(Block block, int offset) {
        List<String[]> result = new ArrayList<>();

        if (!Config.getGlobal().API_ENABLED) {
            return result;
        }

        World world = block == null ? null : block.getWorld();
        if (world == null) {
            return result;
        }

        if (CoreProtectRuntime.isReadGated() && !CoreProtectRuntime.active().canAcquireUnscopedRead()) {
            return result;
        }

        try (Connection connection = CoreProtectRuntime.acquirePostOpenReadConnection(Database.getReadOnlyConnection())) {
            if (connection == null) {
                return result;
            }

            int x = block.getX();
            int y = block.getY();
            int z = block.getZ();
            int worldId = WorldUtils.findWorldId(connection, world.getName());
            if (worldId < 0) {
                return result;
            }
            int checkTime = offset > 0 ? LookupFilter.clampToInt(Math.max(0L, System.currentTimeMillis() / 1000L - offset)) : 0;

            DatabaseType type = ConfigHandler.databaseType != null ? ConfigHandler.databaseType : DatabaseType.MYSQL;
            TablePrefix prefix = TablePrefix.current();
            LookupRaw.SqlBuilder sb = new LookupRaw.SqlBuilder();
            String rolledBackExpr = LookupRaw.useRollbackStateTable(type) ? "0 AS rolled_back" : "rolled_back";
            sb.append("SELECT rowid AS id,time,").append(type.getUserColumn()).append(",action,type,data,blockdata,")
                    .append(rolledBackExpr).append(" FROM ").append(prefix.table("block")).append(' ')
                    .append(WorldUtils.getWidIndex("block"))
                    .append("WHERE wid = ? AND x = ? AND z = ? AND y = ?")
                    .addInt(worldId).addInt(x).addInt(z).addInt(y);
            if (LookupRaw.supportsGridPruning(type, "block")) {
                sb.append(" AND grid_x = ? AND grid_z = ?").addInt(x >> 7).addInt(z >> 7);
            }
            sb.append(" AND time > ? ORDER BY ").append(ConfigHandler.getDescendingEventOrder())
                    .append(" LIMIT ?").addInt(checkTime).addInt(QueryGuard.DEFAULT_API_MAX_ROWS);

            LookupRaw.BoundSql bound = LookupRaw.useRollbackStateTable(type)
                    ? LookupRaw.wrapWithRollbackStateJoin(sb.build(), LookupRaw.ROLLBACK_TABLE_BLOCK,
                            " ORDER BY " + ConfigHandler.getDescendingEventOrder().replace("rowid", "q.id").replace("time", "q.time"), prefix, type)
                    : sb.build();

            try (QueryGuard.Permit ignored = QueryGuard.acquire();
                    PreparedStatement statement = bound.prepare(connection, QueryGuard.DEFAULT_QUERY_TIMEOUT_SECONDS);
                    ResultSet results = statement.executeQuery()) {
                QueryGuard.RowBudget budget = QueryGuard.newApiRowBudget();
                while (results.next() && budget.tryConsumeRow(256)) {
                    String resultTime = results.getString("time");
                    int resultUserId = results.getInt("user");
                    String resultAction = results.getString("action");
                    int resultType = results.getInt("type");
                    String resultData = results.getString("data");
                    byte[] resultBlockData = DatabaseUtils.getBytes(results, "blockdata");
                    String resultRolledBack = LookupRaw.useRollbackStateTable(type)
                            ? results.getString("effective_rolled_back")
                            : results.getString("rolled_back");

                    String resultUser = UserStatement.getName(connection, resultUserId);
                    String blockData = BlockUtils.byteDataToString(resultBlockData, resultType);

                    String[] lookupData = new String[] { resultTime, resultUser, String.valueOf(x), String.valueOf(y), String.valueOf(z), String.valueOf(resultType), resultData, resultAction, resultRolledBack, String.valueOf(worldId), blockData };

                    result.add(StringUtils.toStringArray(lookupData));
                }
            }
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }

        return result;
    }

    /**
     * Performs a typed lookup of block-related actions at the specified block.
     *
     * @param block
     *            The block to look up
     * @param options
     *            Lookup options. World, location, and radius are ignored because the block supplies the exact location.
     * @return List of results in a BlockResult format
     */
    public static List<BlockResult> performLookup(Block block, LookupOptions options) {
        if (!Config.getGlobal().API_ENABLED || block == null || block.getWorld() == null) {
            return new ArrayList<>();
        }

        if (options == null) {
            options = LookupOptions.builder().build();
        }

        return performLookup(LookupOptions.builder().location(block.getLocation())
                .user(options.getUser()).users(options.getUsers()).excludeUsers(options.getExcludeUsers())
                .timeRange(options.getTimeSeconds(), options.getEndTime()).rollbackState(options.getRollbackState())
                .limit(options.getLimitOffset(), options.getLimitCount())
                .includeMaterials(options.getIncludeMaterials()).excludeMaterials(options.getExcludeMaterials())
                .blockActions(options.getBlockActions()).build(), false);
    }

    /**
     * Performs a typed lookup of block-related actions using shared lookup options.
     *
     * @param options
     *            Lookup options
     * @return List of results in a BlockResult format
     */
    public static List<BlockResult> performLookup(LookupOptions options) {
        return performLookup(options, true);
    }

    private static List<BlockResult> performLookup(LookupOptions options, boolean blocksOnly) {
        return LookupFilter.execute(options, (connection, filter, selected, result) -> {
            StringBuilder query = new StringBuilder("SELECT time," + ConfigHandler.databaseType.getUserColumn() + ",action,type,data,blockdata,rolled_back,wid,x,y,z FROM ");
            query.append(filter.table(connection, "block", "")).append(' ');
            if (filter.hasLocation()) {
                query.append(WorldUtils.getWidIndex("block"));
            }
            filter.appendWhere(query);
            filter.appendRollbackWhere(query, "", false);
            filter.appendBlockMaterialWhere(query);
            int[] actions = blocksOnly && selected.getBlockActions().isEmpty()
                    ? new int[] { BlockAction.BREAK.id(), BlockAction.PLACE.id(), BlockAction.INTERACTION.id() }
                    : selected.getBlockActions().stream().mapToInt(BlockAction::id).toArray();
            LookupFilter.appendActionWhere(query, "", actions);
            query.append(" ORDER BY ").append(ConfigHandler.getDescendingEventOrder());
            filter.appendLimit(query);

            try (PreparedStatement statement = QueryGuard.prepareRead(connection, query.toString())) {
                filter.bind(statement);

                try (ResultSet results = statement.executeQuery()) {
                    while (results.next()) {
                        result.add(parseBlockResult(connection, results, WorldUtils.getWorldName(results.getInt("wid"))));
                    }
                }
            }
        });
    }

    /**
     * Performs a lookup of container transactions at the specified location.
     * 
     * @param location
     *            The location to look up
     * @param offset
     *            Time constraint in seconds (0 means no time constraint)
     * @return List of results in a ContainerResult format
     */
    public static List<ContainerResult> performContainerLookup(Location location, int offset) {
        if (location == null) {
            return new ArrayList<>();
        }

        return performContainerLookup(LookupOptions.builder().time(Math.max(0, offset)).location(location).build());
    }

    /**
     * Performs a lookup of container transactions using shared lookup options.
     *
     * @param options
     *            Lookup options. Tracked entity-container rows match their original or persisted current/final location and return the persisted
     *            current/final location.
     * @return List of results in a ContainerResult format
     */
    public static List<ContainerResult> performContainerLookup(LookupOptions options) {
        return LookupFilter.execute(options, (connection, filter, selected, result) -> {
            StringBuilder containerWhere = new StringBuilder();
                filter.appendWhere(containerWhere, "container_rows");
                filter.appendRollbackWhere(containerWhere, "container_rows", false);
                filter.appendMaterialWhere(containerWhere, "container_rows");
                int[] actions = selected.getContainerActions().stream().mapToInt(ContainerAction::id).toArray();
                LookupFilter.appendActionWhere(containerWhere, "container_rows", actions);
                StringBuilder entityWhere = new StringBuilder();
                filter.appendEntityContainerWhere(entityWhere, "entity_rows", "spawn_rows");
                filter.appendRollbackWhere(entityWhere, "entity_rows", false);
                filter.appendMaterialWhere(entityWhere, "entity_rows");
                LookupFilter.appendActionWhere(entityWhere, "entity_rows", actions);

                StringBuilder query = new StringBuilder("SELECT * FROM (");
                String userColumn = ConfigHandler.databaseType.getUserColumn();
                query.append("SELECT ").append(InventorySources.CONTAINER).append(" AS source,container_rows.rowid AS id,container_rows.time AS time,container_rows.")
                        .append(userColumn).append(" AS ").append(userColumn)
                        .append(",container_rows.wid AS wid,container_rows.x AS x,container_rows.y AS y,container_rows.z AS z,")
                        .append("container_rows.action AS action,container_rows.type AS type,container_rows.data AS data,container_rows.amount AS amount,")
                        .append("container_rows.metadata AS metadata,container_rows.rolled_back AS rolled_back,0 AS block_rowid FROM ")
                        .append(filter.table(connection, "container", "container_rows")).append(' ').append(containerWhere);
                query.append(" UNION ALL ");
                query.append("SELECT ").append(InventorySources.ENTITY_CONTAINER).append(" AS source,entity_rows.rowid AS id,entity_rows.time AS time,entity_rows.").append(userColumn).append(" AS ").append(userColumn)
                        .append(",spawn_rows.current_wid AS wid,spawn_rows.x AS x,spawn_rows.y AS y,spawn_rows.z AS z,")
                        .append("entity_rows.action AS action,entity_rows.type AS type,entity_rows.data AS data,entity_rows.amount AS amount,")
                        .append("entity_rows.metadata AS metadata,entity_rows.rolled_back AS rolled_back,COALESCE(spawn_rows.block_rowid,0) AS block_rowid FROM ")
                        .append(filter.entityContainerTable(connection, "entity_rows")).append(" JOIN ").append(ConfigHandler.prefix).append("entity_spawn spawn_rows ON spawn_rows.rowid=entity_rows.entity_spawn_rowid ").append(entityWhere);
                query.append(") AS container_lookup ORDER BY time DESC,source DESC,id DESC");
                filter.appendLimit(query);

                List<ContainerRow> rows = new ArrayList<>();
                Set<Long> blockRowIds = new LinkedHashSet<>();
                try (PreparedStatement statement = QueryGuard.prepareRead(connection, query.toString())) {
                    int parameterIndex = filter.bind(statement);
                    filter.bindEntityContainer(statement, parameterIndex);

                    try (ResultSet results = statement.executeQuery()) {
                        while (results.next()) {
                            ContainerRow row = readContainerRow(connection, results);
                            rows.add(row);
                            if (row.source == InventorySources.ENTITY_CONTAINER && row.blockRowId > 0L) {
                                blockRowIds.add(row.blockRowId);
                            }
                        }
                    }
                }
                Map<Long, Integer> entityBlockTypes = blockRowIds.isEmpty()
                        ? Collections.emptyMap()
                        : BlockStatement.loadTypesByRowIds(connection, blockRowIds);
                for (ContainerRow row : rows) {
                    String containerType = row.source == InventorySources.ENTITY_CONTAINER && row.blockRowId > 0L
                            ? resolveEntityContainerType(entityBlockTypes.get(row.blockRowId))
                            : null;
                    result.add(new ContainerResult(
                            row.time, row.username, row.worldName, row.x, row.y, row.z,
                            row.type, row.data, row.amount, row.metadata, row.action, row.rolledBack, containerType
                    ));
                }
        });
    }

    private static ContainerRow readContainerRow(Connection connection, ResultSet results) throws Exception {
        int resultUserId = results.getInt("user");
        String resultUser = UserStatement.getName(connection, resultUserId);
        return new ContainerRow(
                results.getInt("source"),
                results.getLong("block_rowid"),
                results.getLong("time"),
                resultUser,
                WorldUtils.getWorldName(results.getInt("wid")),
                (int) Math.floor(results.getDouble("x")),
                (int) Math.floor(results.getDouble("y")),
                (int) Math.floor(results.getDouble("z")),
                results.getInt("type"),
                results.getInt("data"),
                results.getInt("amount"),
                DatabaseUtils.getBytes(results, "metadata"),
                results.getInt("action"),
                results.getInt("rolled_back")
        );
    }

    private static String resolveEntityContainerType(Integer entityTypeId) {
        if (entityTypeId == null) {
            return null;
        }
        EntityType entityType = EntityUtils.getEntityType(entityTypeId);
        if (entityType == null || entityType == EntityType.UNKNOWN || entityType.getKey() == null) {
            return null;
        }
        return entityType.getKey().toString();
    }

    private static final class ContainerRow {
        private final int source;
        private final long blockRowId;
        private final long time;
        private final String username;
        private final String worldName;
        private final int x;
        private final int y;
        private final int z;
        private final int type;
        private final int data;
        private final int amount;
        private final byte[] metadata;
        private final int action;
        private final int rolledBack;

        private ContainerRow(int source, long blockRowId, long time, String username, String worldName, int x, int y, int z,
                             int type, int data, int amount, byte[] metadata, int action, int rolledBack) {
            this.source = source;
            this.blockRowId = blockRowId;
            this.time = time;
            this.username = username;
            this.worldName = worldName;
            this.x = x;
            this.y = y;
            this.z = z;
            this.type = type;
            this.data = data;
            this.amount = amount;
            this.metadata = metadata;
            this.action = action;
            this.rolledBack = rolledBack;
        }
    }

    private static BlockResult parseBlockResult(Connection connection, ResultSet results, String worldName) throws Exception {
        int resultUserId = results.getInt("user");
        String resultUser = UserStatement.getName(connection, resultUserId);

        int resultType = results.getInt("type");
        String blockData = BlockUtils.byteDataToString(DatabaseUtils.getBytes(results, "blockdata"), resultType);

        return new BlockResult(
                results.getLong("time"), resultUser, worldName, results.getInt("x"), results.getInt("y"), results.getInt("z"),
                resultType, results.getInt("data"), blockData, results.getInt("action"), results.getInt("rolled_back")
        );
    }

}
