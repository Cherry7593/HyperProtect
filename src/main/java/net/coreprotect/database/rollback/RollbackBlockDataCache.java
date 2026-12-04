package net.coreprotect.database.rollback;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.block.data.BlockData;

import net.coreprotect.utility.BlockUtils;

/**
 * Thread-safe rollback-scoped {@link BlockData} cache supporting concurrent Folia Region execution.
 * Avoids unnecessary {@link BlockData#clone()} allocations on read-only comparisons.
 */
public final class RollbackBlockDataCache {

    private static final BlockData NULL_SENTINEL = null;

    private final Map<String, BlockData> parsedBlockData = new ConcurrentHashMap<>();
    private final Map<String, Boolean> parsedPresent = new ConcurrentHashMap<>();
    private final Map<Integer, BlockData> defaultBlockData = new ConcurrentHashMap<>();
    private final Map<Integer, Boolean> defaultPresent = new ConcurrentHashMap<>();

    /**
     * Returns a read-only cached parsed {@link BlockData} instance without cloning.
     * Callers MUST clone only if they mutate properties (e.g. waterlogged, note block powered).
     */
    BlockData getSharedParsedBlockData(String blockDataString) {
        if (blockDataString == null || !blockDataString.contains(":")) {
            return null;
        }
        if (parsedPresent.containsKey(blockDataString)) {
            return parsedBlockData.get(blockDataString);
        }
        BlockData blockData = null;
        try {
            blockData = BlockUtils.parseBlockDataFromString(blockDataString);
        }
        catch (Exception ignored) {
            // Corrupt BlockData; fall back to default material state.
        }
        if (blockData != null) {
            parsedBlockData.putIfAbsent(blockDataString, blockData);
        }
        parsedPresent.put(blockDataString, Boolean.TRUE);
        return parsedBlockData.get(blockDataString);
    }

    /**
     * Returns a read-only cached default {@link BlockData} instance without cloning.
     */
    BlockData getSharedDefaultBlockData(int rowTypeRaw) {
        if (defaultPresent.containsKey(rowTypeRaw)) {
            return defaultBlockData.get(rowTypeRaw);
        }
        BlockData blockData = BlockUtils.createBlockData(rowTypeRaw);
        if (blockData != null) {
            defaultBlockData.putIfAbsent(rowTypeRaw, blockData);
        }
        defaultPresent.put(rowTypeRaw, Boolean.TRUE);
        return defaultBlockData.get(rowTypeRaw);
    }

    BlockData getParsedBlockData(String blockDataString) {
        return cloneBlockData(getSharedParsedBlockData(blockDataString));
    }

    BlockData getDefaultBlockData(int rowTypeRaw) {
        return cloneBlockData(getSharedDefaultBlockData(rowTypeRaw));
    }

    private static BlockData cloneBlockData(BlockData blockData) {
        return blockData != null ? blockData.clone() : NULL_SENTINEL;
    }
}
