package net.coreprotect.model.rollback;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class RollbackRowSnapshot {

    public static final int DEFAULT_BATCH_SIZE = 500;
    public static final RollbackRowSnapshot EMPTY = new RollbackRowSnapshot(
            TableRows.EMPTY, TableRows.EMPTY, TableRows.EMPTY, TableRows.EMPTY, TableRows.EMPTY, 0L, 0L, false);

    private final TableRows blockRows;
    private final TableRows containerRows;
    private final TableRows itemRows;
    private final TableRows entityContainerRows;
    private final TableRows signRows;
    private final long minTime;
    private final long maxTime;
    private final boolean hasTimeBounds;

    private RollbackRowSnapshot(TableRows blockRows, TableRows containerRows, TableRows itemRows,
            TableRows entityContainerRows, TableRows signRows, long minTime, long maxTime, boolean hasTimeBounds) {
        this.blockRows = blockRows;
        this.containerRows = containerRows;
        this.itemRows = itemRows;
        this.entityContainerRows = entityContainerRows;
        this.signRows = signRows;
        this.minTime = minTime;
        this.maxTime = maxTime;
        this.hasTimeBounds = hasTimeBounds;
    }

    public boolean isEmpty() {
        return blockRows.isEmpty()
                && containerRows.isEmpty()
                && itemRows.isEmpty()
                && entityContainerRows.isEmpty()
                && signRows.isEmpty();
    }

    public int totalRowCount() {
        return blockRows.size()
                + containerRows.size()
                + itemRows.size()
                + entityContainerRows.size()
                + signRows.size();
    }

    public long[] blockRowIds() {
        return blockRows.rowIds();
    }

    public long[] containerRowIds() {
        return containerRows.rowIds();
    }

    public long[] itemRowIds() {
        return itemRows.rowIds();
    }

    public long[] entityContainerRowIds() {
        return entityContainerRows.rowIds();
    }

    public long[] signRowIds() {
        return signRows.rowIds();
    }

    public TableRows blockRows() {
        return blockRows;
    }

    public TableRows containerRows() {
        return containerRows;
    }

    public TableRows itemRows() {
        return itemRows;
    }

    public TableRows entityContainerRows() {
        return entityContainerRows;
    }

    public TableRows signRows() {
        return signRows;
    }

    public boolean hasTimeBounds() {
        return hasTimeBounds;
    }

    public long minTime() {
        return minTime;
    }

    public long maxTime() {
        return maxTime;
    }

    public List<String> batchedBlockIds() {
        return batchIdLists(blockRows.allRowIds, DEFAULT_BATCH_SIZE);
    }

    public List<String> batchedContainerIds() {
        return batchIdLists(containerRows.allRowIds, DEFAULT_BATCH_SIZE);
    }

    public List<String> batchedItemIds() {
        return batchIdLists(itemRows.allRowIds, DEFAULT_BATCH_SIZE);
    }

    public List<String> batchedEntityContainerIds() {
        return batchIdLists(entityContainerRows.allRowIds, DEFAULT_BATCH_SIZE);
    }

    public List<String> batchedSignIds() {
        return batchIdLists(signRows.allRowIds, DEFAULT_BATCH_SIZE);
    }

    public static final class TableRows {
        public static final TableRows EMPTY = new TableRows(new long[0], new long[0], new long[0], new long[0]);

        private final long[] allRowIds;
        private final long[] timedRowIds;
        private final long[] timedRowTimes;
        private final long[] untimedRowIds;

        private TableRows(long[] allRowIds, long[] timedRowIds, long[] timedRowTimes, long[] untimedRowIds) {
            this.allRowIds = allRowIds;
            this.timedRowIds = timedRowIds;
            this.timedRowTimes = timedRowTimes;
            this.untimedRowIds = untimedRowIds;
        }

        public boolean isEmpty() {
            return allRowIds.length == 0;
        }

        public int size() {
            return allRowIds.length;
        }

        public long[] rowIds() {
            return allRowIds.clone();
        }

        public boolean hasTimedPairs() {
            return timedRowIds.length > 0;
        }

        public long[] timedRowIds() {
            return timedRowIds.clone();
        }

        public long[] timedRowTimes() {
            return timedRowTimes.clone();
        }

        public long[] untimedRowIds() {
            return untimedRowIds.clone();
        }
    }

    public static List<String> batchIdLists(long[] ids, int batchSize) {
        if (ids == null || ids.length == 0) {
            return Collections.emptyList();
        }
        int effectiveBatchSize = Math.max(1, batchSize);
        List<String> batches = new ArrayList<>((ids.length + effectiveBatchSize - 1) / effectiveBatchSize);
        for (int start = 0; start < ids.length; start += effectiveBatchSize) {
            int end = Math.min(start + effectiveBatchSize, ids.length);
            StringJoiner joiner = new StringJoiner(",");
            for (int index = start; index < end; index++) {
                joiner.add(Long.toString(ids[index]));
            }
            batches.add(joiner.toString());
        }
        return batches;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private final ConcurrentHashMap<Long, Long> blockRows = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Long, Long> containerRows = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Long, Long> itemRows = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Long, Long> entityContainerRows = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<Long, Long> signRows = new ConcurrentHashMap<>();
        private final AtomicLong minTime = new AtomicLong(Long.MAX_VALUE);
        private final AtomicLong maxTime = new AtomicLong(Long.MIN_VALUE);

        public void record(int target, long rowId, long time) {
            if (rowId <= 0L) {
                return;
            }
            ConcurrentHashMap<Long, Long> targetMap;
            switch (target) {
                case RollbackUpdateTargets.BLOCK:
                case RollbackUpdateTargets.BLOCK_INVENTORY:
                    targetMap = blockRows;
                    break;
                case RollbackUpdateTargets.CONTAINER:
                case RollbackUpdateTargets.INVENTORY_CONTAINER:
                    targetMap = containerRows;
                    break;
                case RollbackUpdateTargets.INVENTORY_ITEM:
                    targetMap = itemRows;
                    break;
                case RollbackUpdateTargets.ENTITY_CONTAINER:
                    targetMap = entityContainerRows;
                    break;
                case RollbackUpdateTargets.SIGN:
                    targetMap = signRows;
                    break;
                default:
                    return;
            }
            long normalizedTime = time >= 0L ? time : -1L;
            targetMap.merge(rowId, normalizedTime, (prev, next) -> prev >= 0L ? prev : next);
            if (normalizedTime >= 0L) {
                minTime.accumulateAndGet(normalizedTime, Math::min);
                maxTime.accumulateAndGet(normalizedTime, Math::max);
            }
        }

        public void recordRow(int target, Object[] row) {
            if (row == null || row.length == 0 || !(row[0] instanceof Number)) {
                return;
            }
            long rowId = ((Number) row[0]).longValue();
            long time = row.length > 1 && row[1] instanceof Number ? ((Number) row[1]).longValue() : -1L;
            record(target, rowId, time);
        }

        public void recordRows(int target, Collection<Object[]> rows) {
            if (rows == null || rows.isEmpty()) {
                return;
            }
            for (Object[] row : rows) {
                recordRow(target, row);
            }
        }

        public RollbackRowSnapshot build() {
            TableRows blocks = toTableRows(blockRows);
            TableRows containers = toTableRows(containerRows);
            TableRows items = toTableRows(itemRows);
            TableRows entityContainers = toTableRows(entityContainerRows);
            TableRows signs = toTableRows(signRows);
            if (blocks.isEmpty() && containers.isEmpty() && items.isEmpty()
                    && entityContainers.isEmpty() && signs.isEmpty()) {
                return EMPTY;
            }
            long min = minTime.get();
            long max = maxTime.get();
            boolean hasBounds = min != Long.MAX_VALUE && max != Long.MIN_VALUE && min <= max;
            return new RollbackRowSnapshot(blocks, containers, items, entityContainers, signs,
                    hasBounds ? min : 0L, hasBounds ? max : 0L, hasBounds);
        }

        private static TableRows toTableRows(Map<Long, Long> rowMap) {
            if (rowMap.isEmpty()) {
                return TableRows.EMPTY;
            }
            List<long[]> timedEntries = new ArrayList<>();
            List<Long> untimedList = new ArrayList<>();
            List<Long> allList = new ArrayList<>(rowMap.size());
            for (Map.Entry<Long, Long> entry : rowMap.entrySet()) {
                Long idObj = entry.getKey();
                if (idObj == null) {
                    continue;
                }
                long id = idObj.longValue();
                long t = entry.getValue() != null ? entry.getValue().longValue() : -1L;
                allList.add(id);
                if (t >= 0L) {
                    timedEntries.add(new long[] { t, id });
                }
                else {
                    untimedList.add(id);
                }
            }
            if (allList.isEmpty()) {
                return TableRows.EMPTY;
            }
            long[] allRowIds = new long[allList.size()];
            for (int i = 0; i < allList.size(); i++) {
                allRowIds[i] = allList.get(i).longValue();
            }
            Arrays.sort(allRowIds);

            long[] timedRowIds;
            long[] timedRowTimes;
            if (timedEntries.isEmpty()) {
                timedRowIds = new long[0];
                timedRowTimes = new long[0];
            }
            else {
                timedEntries.sort(Comparator.comparingLong((long[] pair) -> pair[0])
                        .thenComparingLong(pair -> pair[1]));
                timedRowIds = new long[timedEntries.size()];
                timedRowTimes = new long[timedEntries.size()];
                for (int i = 0; i < timedEntries.size(); i++) {
                    timedRowTimes[i] = timedEntries.get(i)[0];
                    timedRowIds[i] = timedEntries.get(i)[1];
                }
            }

            long[] untimedRowIds;
            if (untimedList.isEmpty()) {
                untimedRowIds = new long[0];
            }
            else {
                untimedRowIds = new long[untimedList.size()];
                for (int i = 0; i < untimedList.size(); i++) {
                    untimedRowIds[i] = untimedList.get(i).longValue();
                }
                Arrays.sort(untimedRowIds);
            }
            return new TableRows(allRowIds, timedRowIds, timedRowTimes, untimedRowIds);
        }
    }
}
