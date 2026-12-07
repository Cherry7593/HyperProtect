package net.coreprotect.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.coreprotect.command.lookup.StandardLookupThread;
import net.coreprotect.database.lookup.BlockLookup;
import net.coreprotect.database.lookup.ChestTransactionLookup;
import net.coreprotect.database.lookup.InspectorLookup;

class UnifiedPaginationCountTest {

    @AfterEach
    void tearDown() {
        InspectorLookup.clearCountCacheForTesting();
    }

    @Test
    void standardLookupResolveDetailTotalUnifiesPgPage1CacheAndTimeoutFallback() {
        AtomicInteger countCalls = new AtomicInteger();

        // PG Page 1 exact small result (42 rows, pageSize=10 -> pageFloor=11)
        StandardLookupThread.DetailTotalResolution exactPg = StandardLookupThread.resolveDetailTotalCount(
                true, true, false, 11L, 0L, false, () -> {
                    countCalls.incrementAndGet();
                    return new Lookup.CountResult(42L, false);
                });
        assertEquals(42L, exactPg.rows());
        assertFalse(exactPg.lowerBound());
        assertEquals(1, countCalls.get());

        // PG Page 2 reuses cached exact total with ZERO extra SQL
        StandardLookupThread.DetailTotalResolution page2Exact = StandardLookupThread.resolveDetailTotalCount(
                true, true, false, 21L, exactPg.rows(), exactPg.lowerBound(), () -> {
                    countCalls.incrementAndGet();
                    return new Lookup.CountResult(999L, false);
                });
        assertEquals(42L, page2Exact.rows());
        assertFalse(page2Exact.lowerBound());
        assertEquals(1, countCalls.get());

        // PG Page 1 large result (> COUNT_CAP) returns COUNT_CAP with lowerBound=true
        StandardLookupThread.DetailTotalResolution cappedPg = StandardLookupThread.resolveDetailTotal(
                true, true, false, 21L, 0L, false, () -> {
                    countCalls.incrementAndGet();
                    return (long) LookupRaw.COUNT_CAP + 1L;
                });
        assertEquals(LookupRaw.COUNT_CAP, cappedPg.rows());
        assertTrue(cappedPg.lowerBound());
        assertEquals(2, countCalls.get());

        // PG Page 250 and Page 501 reuse cached lowerBound total with ZERO extra SQL
        StandardLookupThread.DetailTotalResolution page250 = StandardLookupThread.resolveDetailTotal(
                true, true, false, 5_001L, cappedPg.rows(), cappedPg.lowerBound(), () -> {
                    countCalls.incrementAndGet();
                    return 0L;
                });
        assertEquals(LookupRaw.COUNT_CAP, page250.rows());
        assertTrue(page250.lowerBound());
        assertEquals(2, countCalls.get());

        StandardLookupThread.DetailTotalResolution page501 = StandardLookupThread.resolveDetailTotal(
                true, true, false, 10_021L, cappedPg.rows(), cappedPg.lowerBound(), () -> {
                    countCalls.incrementAndGet();
                    return 0L;
                });
        assertEquals(10_021L, page501.rows());
        assertTrue(page501.lowerBound());
        assertEquals(2, countCalls.get());

        // PG Page 1 timeout fallback (0 partial rows) -> falls back to pageFloor with lowerBound=true
        StandardLookupThread.DetailTotalResolution timedOutZero = StandardLookupThread.resolveDetailTotalCount(
                true, true, false, 11L, 0L, false, () -> new Lookup.CountResult(0L, true));
        assertEquals(11L, timedOutZero.rows());
        assertTrue(timedOutZero.lowerBound());

        // PG Page 1 timeout after hot slices accumulated 600 rows -> preserves 600+ lowerBound
        StandardLookupThread.DetailTotalResolution timedOutPartial = StandardLookupThread.resolveDetailTotalCount(
                true, true, false, 11L, 0L, false, () -> new Lookup.CountResult(600L, true));
        assertEquals(600L, timedOutPartial.rows());
        assertTrue(timedOutPartial.lowerBound());

        // PG Page 2 after timeout fallback reuses cached lowerBound without re-triggering timeout
        StandardLookupThread.DetailTotalResolution page2AfterTimeout = StandardLookupThread.resolveDetailTotalCount(
                true, true, false, 21L, timedOutZero.rows(), timedOutZero.lowerBound(), () -> {
                    countCalls.incrementAndGet();
                    return new Lookup.CountResult(999L, false);
                });
        assertEquals(21L, page2AfterTimeout.rows());
        assertTrue(page2AfterTimeout.lowerBound());
        assertEquals(2, countCalls.get());
    }

    @Test
    void steppedCountSlicesPartitionDisjointlyAndShortCircuitOnHotWindow() throws SQLException {
        long anchor = 1_750_000_000L;

        // Unbounded default slices: 24h -> 7d -> 30d -> 180d -> full (5 disjoint slices)
        List<Lookup.TimeSlice> defaultSlices = Lookup.steppedCountSlices(0L, 0L, anchor, false);
        assertEquals(5, defaultSlices.size());
        assertEquals(anchor - 86_400L, defaultSlices.get(0).startTime());
        assertEquals(0L, defaultSlices.get(0).endTime());
        for (int i = 1; i < defaultSlices.size(); i++) {
            assertEquals(defaultSlices.get(i - 1).startTime(), defaultSlices.get(i).endTime());
            assertTrue(defaultSlices.get(i).startTime() < defaultSlices.get(i).endTime());
        }
        assertEquals(0L, defaultSlices.get(defaultSlices.size() - 1).startTime());

        // Global unfiltered adds leading 5m slice (6 disjoint slices)
        List<Lookup.TimeSlice> globalSlices = Lookup.steppedCountSlices(0L, 0L, anchor, true);
        assertEquals(6, globalSlices.size());
        assertEquals(anchor - 300L, globalSlices.get(0).startTime());

        // Narrow bounded range (<= 24h) collapses to a single direct slice
        long boundedStart = anchor - 3_600L;
        List<Lookup.TimeSlice> narrowSlices = Lookup.steppedCountSlices(boundedStart, anchor, anchor, false);
        assertEquals(1, narrowSlices.size());
        assertEquals(new Lookup.TimeSlice(boundedStart, anchor), narrowSlices.get(0));

        // Short-circuits immediately on hot slice 1 without touching cold slices
        AtomicInteger hotCalls = new AtomicInteger();
        Lookup.CountResult hotHit = Lookup.executeSteppedCount(defaultSlices, LookupRaw.COUNT_CAP, 2_000L,
                (slice, remainingCap, timeoutSeconds) -> {
                    hotCalls.incrementAndGet();
                    assertEquals(LookupRaw.COUNT_CAP + 1, remainingCap);
                    assertTrue(timeoutSeconds >= 1 && timeoutSeconds <= 2);
                    return remainingCap;
                }, true);
        assertEquals(1, hotCalls.get());
        assertEquals(LookupRaw.COUNT_CAP, hotHit.rows());
        assertTrue(hotHit.lowerBound());

        // Decrements remainingCap across slices and stops immediately once cap is crossed
        List<Integer> observedCaps = new ArrayList<>();
        Lookup.CountResult twoSliceCap = Lookup.executeSteppedCount(defaultSlices, LookupRaw.COUNT_CAP, 2_000L,
                (slice, remainingCap, timeoutSeconds) -> {
                    observedCaps.add(remainingCap);
                    return observedCaps.size() == 1 ? 6_000L : remainingCap;
                }, true);
        assertEquals(List.of(10_001, 4_001), observedCaps);
        assertEquals(LookupRaw.COUNT_CAP, twoSliceCap.rows());
        assertTrue(twoSliceCap.lowerBound());

        // Timeout on cold slice returns accumulated partial count as lowerBound cleanly
        AtomicInteger timeoutCalls = new AtomicInteger();
        Lookup.CountResult timeoutFallback = Lookup.executeSteppedCount(defaultSlices, LookupRaw.COUNT_CAP, 2_000L,
                (slice, remainingCap, timeoutSeconds) -> {
                    if (timeoutCalls.incrementAndGet() == 1) {
                        return 250L;
                    }
                    throw new SQLException("ERROR: canceling statement due to statement timeout", "57014");
                }, true);
        assertEquals(2, timeoutCalls.get());
        assertEquals(250L, timeoutFallback.rows());
        assertTrue(timeoutFallback.lowerBound());
    }

    @Test
    void inspectorLookupResolvesExactVsLowerBoundCachesPagesAndBuildsUnionCountSql() throws SQLException {
        TablePrefix prefix = TablePrefix.of("hp_");
        DatabaseType pg = DatabaseType.POSTGRESQL_TIMESCALEDB;
        long anchor = 1_750_000_000L;

        // PG buildCountSql now uses COUNT_CAP + 1 by default (no longer hardcoded to 1)
        LookupRaw.BoundSql blockWhere = BlockLookup.buildBlockWhere(1, 10, 64, 20, 0L, 0L, new int[0], pg);
        LookupRaw.BoundSql pgCountSql = InspectorLookup.buildCountSql("block", "", blockWhere, prefix, pg);
        assertTrue(pgCountSql.sql().contains("LIMIT ?) AS capped"));
        assertEquals(LookupRaw.COUNT_CAP + 1, pgCountSql.parameters().get(pgCountSql.parameters().size() - 1));

        // Double-chest 2-arm PG union count has per-arm AND outer LIMIT ? plus time slice bounds
        LookupRaw.BoundSql doubleChestCount = ChestTransactionLookup.buildContainerCountSql(
                "container", "", null, anchor - 86_400L, anchor, true, false,
                1, 10, 10, 11, 64, 20, 20, 20, 4_001, prefix, pg);
        assertTrue(doubleChestCount.sql().contains("UNION ALL"));
        assertTrue(doubleChestCount.sql().contains(") AS arms LIMIT ?) AS capped"));
        assertTrue(doubleChestCount.sql().contains("time >= ? AND time < ?"));
        assertEquals(4_001, doubleChestCount.parameters().get(doubleChestCount.parameters().size() - 1));

        // Exact small block (12 rows across slices, limit=7) -> exact 12, lowerBound=false (1/2 without '+')
        InspectorLookup.PreparedPage page1 = InspectorLookup.buildPage("block", "", blockWhere,
                "rowid as id,time,\"user\",action,type,data,rolled_back", InspectorLookup.PG_DESCENDING_EVENT_ORDER,
                true, false, 1, 7, prefix, pg);
        AtomicInteger exactCalls = new AtomicInteger();
        InspectorLookup.CountResolution exactRes = InspectorLookup.resolveTotalCountWithExecutor(
                page1, 7, true, "player-1", "block:1:10:64:20:0", anchor, 0L, true, 2_000L,
                (slice, remainingCap, timeoutSeconds) -> exactCalls.incrementAndGet() == 1 ? 8L : (exactCalls.get() == 2 ? 4L : 0L));
        assertEquals(12L, exactRes.count());
        assertFalse(InspectorLookup.isLowerBoundCount(exactRes));
        assertEquals(5, exactCalls.get());

        // Busy chest (> COUNT_CAP in hot 24h slice) -> stops in 1 call, lowerBound=true, cached for Page 2+
        AtomicInteger chestCalls = new AtomicInteger();
        InspectorLookup.CountResolution busyPage1 = InspectorLookup.resolveTotalCountWithExecutor(
                page1, 7, true, "player-1", "container:1:10:64:20:11:20", anchor, 0L, true, 2_000L,
                (slice, remainingCap, timeoutSeconds) -> {
                    chestCalls.incrementAndGet();
                    return remainingCap;
                });
        assertEquals(LookupRaw.COUNT_CAP, busyPage1.count());
        assertTrue(InspectorLookup.isLowerBoundCount(busyPage1));
        assertEquals(1, chestCalls.get());

        // Flipping to Page 2 on same chest hits session count cache with ZERO repeat SQL
        InspectorLookup.PreparedPage page2 = InspectorLookup.buildPage("block", "", blockWhere,
                "rowid as id,time,\"user\",action,type,data,rolled_back", InspectorLookup.PG_DESCENDING_EVENT_ORDER,
                true, false, 2, 7, prefix, pg);
        InspectorLookup.CountResolution busyPage2 = InspectorLookup.resolveTotalCountWithExecutor(
                page2, 7, true, "player-1", "container:1:10:64:20:11:20", anchor, 0L, true, 2_000L,
                (slice, remainingCap, timeoutSeconds) -> {
                    chestCalls.incrementAndGet();
                    return 0L;
                });
        assertEquals(LookupRaw.COUNT_CAP, busyPage2.count());
        assertTrue(InspectorLookup.isLowerBoundCount(busyPage2));
        assertEquals(1, chestCalls.get());

        // Timeout on Page 1 falls back cleanly to pageFloor (8) with lowerBound=true
        InspectorLookup.CountResolution timeoutRes = InspectorLookup.resolveTotalCountWithExecutor(
                page1, 7, true, "player-2", "block:1:99:64:99:0", anchor, 0L, true, 2_000L,
                (slice, remainingCap, timeoutSeconds) -> {
                    throw new SQLTimeoutException("query timed out");
                });
        assertEquals(8L, timeoutRes.count());
        assertTrue(InspectorLookup.isLowerBoundCount(timeoutRes));
    }

    @Test
    void queryGuardTimeoutDetectionRecognizesPgAndJdbcTimeoutsOnly() {
        assertTrue(QueryGuard.isTimeoutException(new SQLTimeoutException("timeout")));
        assertTrue(QueryGuard.isTimeoutException(new SQLException("canceling statement due to user request", "57014")));
        assertTrue(QueryGuard.isTimeoutException(new RuntimeException(new SQLException("statement timeout", "XX000"))));
        assertFalse(QueryGuard.isTimeoutException(new SQLException("relation does not exist", "42P01")));
        assertFalse(QueryGuard.isTimeoutException(null));
    }
}
