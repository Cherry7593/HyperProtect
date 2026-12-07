package net.coreprotect.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.coreprotect.command.lookup.StandardLookupThread;
import net.coreprotect.database.lookup.BlockLookup;
import net.coreprotect.database.lookup.ChestTransactionLookup;
import net.coreprotect.database.lookup.InspectorLookup;
import net.coreprotect.language.Language;
import net.coreprotect.language.Phrase;
import net.coreprotect.model.action.EntityActionFilter;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.lookup.EntityLookupContext;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupRollbackState;
import net.coreprotect.model.lookup.LookupSummaryRow;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatUtils;

class UnifiedPaginationCountTest {

    @AfterEach
    void tearDown() {
        InspectorLookup.clearCountCacheForTesting();
        StandardLookupThread.clearSummaryCacheForTesting();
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

    @Test
    void inspectorSteppedProbingEnabledForPage2PlusOnPostgresOnly() {
        long now = 1_750_000_000L;
        // Page 1, Page 2, and Page 10 all probe stepped recent windows on PostgreSQL
        assertTrue(InspectorLookup.shouldProbeRecentWindow(DatabaseType.POSTGRESQL_TIMESCALEDB, 1, 0L, now));
        assertTrue(InspectorLookup.shouldProbeRecentWindow(DatabaseType.POSTGRESQL_TIMESCALEDB, 2, 0L, now));
        assertTrue(InspectorLookup.shouldProbeRecentWindow(DatabaseType.POSTGRESQL_TIMESCALEDB, 10, 0L, now));
        assertTrue(InspectorLookup.shouldProbeRecentWindow(DatabaseType.POSTGRESQL, 3, now - 7L * 86_400L, now));
        // Already inside 24h window -> no need to probe 24h
        assertFalse(InspectorLookup.shouldProbeRecentWindow(DatabaseType.POSTGRESQL_TIMESCALEDB, 2, now - 3_600L, now));
        // MySQL / SQLite never use PG stepped probing
        assertFalse(InspectorLookup.shouldProbeRecentWindow(DatabaseType.MYSQL, 1, 0L, now));
        assertFalse(InspectorLookup.shouldProbeRecentWindow(DatabaseType.MYSQL, 2, 0L, now));
    }

    @Test
    void summarySessionCacheServesPage2PlusWithZeroSqlAndRespectsCapAndInvalidation() {
        String scope = StandardLookupThread.buildSummaryScopeKey(
                1, true, new Integer[] { 50, -50, 50, 0, 255, -50, 50 }, 1_750_000_000L, 0L,
                LookupRollbackState.ANY, null, List.of(), EntityActionFilter.DEFAULT,
                List.of(), List.of(), List.of(), Collections.emptyMap());

        // Populate 500 cached groups out of 700 total groups
        List<LookupSummaryRow> top500 = new ArrayList<>(500);
        for (int i = 0; i < 500; i++) {
            top500.add(new LookupSummaryRow(1000 + i, 1, i, 1000 - i, 1000 - 2L * i));
        }
        StandardLookupThread.putCachedSummaryResult("player-sum", 42L, scope, top500, 700L, 50_000L);

        // Page 2 (offset 7, size 7) -> cache hit with exact slice and totals
        StandardLookupThread.SummaryCacheSlice page2 = StandardLookupThread.resolveCachedSummarySlice(
                "player-sum", 42L, true, scope, 7, 7);
        assertNotNull(page2);
        assertEquals(700L, page2.totalGroups());
        assertEquals(50_000L, page2.totalRecordRows());
        assertEquals(7, page2.pageRows().size());
        assertEquals(1007, page2.pageRows().get(0).getUserId());
        assertEquals(1013, page2.pageRows().get(6).getUserId());

        // Deep page past 500 cached groups (offset 497, size 7 -> ends at 504 > 500) -> cache miss (falls back to SQL)
        assertNull(StandardLookupThread.resolveCachedSummarySlice("player-sum", 42L, true, scope, 497, 7));

        // Out-of-range page (>= 700 total groups) -> cache hit returning empty list with 0 SQL
        StandardLookupThread.SummaryCacheSlice oob = StandardLookupThread.resolveCachedSummarySlice(
                "player-sum", 42L, true, scope, 700, 7);
        assertNotNull(oob);
        assertTrue(oob.pageRows().isEmpty());
        assertEquals(700L, oob.totalGroups());

        // New command (allowCacheHit = false) or bumped generation invalidates hit
        assertNull(StandardLookupThread.resolveCachedSummarySlice("player-sum", 42L, false, scope, 7, 7));
        assertNull(StandardLookupThread.resolveCachedSummarySlice("player-sum", 43L, true, scope, 7, 7));
        assertNull(StandardLookupThread.resolveCachedSummarySlice("player-sum", 42L, true, scope + "|other", 7, 7));
    }

    @Test
    void standardLookupFrontierAutoAdvanceExpandsResolvesExactFallsBackAndRespectsMaxOffset() {
        String originalLookupPage = Language.getTranslatedPhrase(Phrase.LOOKUP_PAGE);
        Language.setTranslatedPhrase(Phrase.LOOKUP_PAGE, "第 {0} 页");
        try {
            AtomicInteger initialCalls = new AtomicInteger();
            AtomicInteger frontierCalls = new AtomicInteger();
            AtomicInteger observedCap = new AtomicInteger();

            // Page 1250 (pageSize=8 -> pageEndRows=10,000, pageFloor=10,001, cachedTotal=10,000, lowerBound=true)
            // >= 10,001 older rows -> expands to 20,000+ (2500+ pages) with 1250 centered!
            StandardLookupThread.DetailTotalResolution expanded = StandardLookupThread.resolveDetailTotalCount(
                    true, true, false, 10_001L, 10_000L, 10_000L, true,
                    () -> {
                        initialCalls.incrementAndGet();
                        return new Lookup.CountResult(0L, false);
                    },
                    remainingCap -> {
                        frontierCalls.incrementAndGet();
                        observedCap.set(remainingCap);
                        return new Lookup.CountResult(remainingCap, true);
                    });
            assertEquals(0, initialCalls.get());
            assertEquals(1, frontierCalls.get());
            assertEquals(LookupRaw.COUNT_CAP, observedCap.get());
            assertEquals(20_000L, expanded.rows());
            assertTrue(expanded.lowerBound());
            int expandedPages = (int) Math.ceil(expanded.rows() / 8.0);
            assertEquals(2_500, expandedPages);
            assertEquals(List.of(1, 625, 1250, 1875, 2500), ChatUtils.buildPageNumbers(1250, expandedPages));
            assertEquals("◀ 第 1250/2500+ 页 ▶ (1 ... 625 ... 1250 ... 1875 ... 2500)",
                    Chat.toPlainText(ChatUtils.getPageNavigation("co", 1250, expandedPages, expanded.lowerBound())));

            // Clicking 1875 (pageEndRows=15,000 < cached 20,000) reuses cached 20,000+ with ZERO repeat SQL
            StandardLookupThread.DetailTotalResolution midReuse = StandardLookupThread.resolveDetailTotalCount(
                    true, true, false, 15_001L, 15_000L, expanded.rows(), expanded.lowerBound(),
                    () -> {
                        initialCalls.incrementAndGet();
                        return new Lookup.CountResult(0L, false);
                    },
                    remainingCap -> {
                        frontierCalls.incrementAndGet();
                        return new Lookup.CountResult(remainingCap, true);
                    });
            assertEquals(20_000L, midReuse.rows());
            assertTrue(midReuse.lowerBound());
            assertEquals(1, frontierCalls.get());

            // Page 1250 when only 3,200 older rows remain -> resolves exact 13,200 (1650 pages, no '+')
            StandardLookupThread.DetailTotalResolution exact = StandardLookupThread.resolveDetailTotalCount(
                    true, true, false, 10_001L, 10_000L, 10_000L, true,
                    () -> new Lookup.CountResult(0L, false),
                    remainingCap -> {
                        frontierCalls.incrementAndGet();
                        return new Lookup.CountResult(3_200L, false);
                    });
            assertEquals(13_200L, exact.rows());
            assertFalse(exact.lowerBound());
            int exactPages = (int) Math.ceil(exact.rows() / 8.0);
            assertEquals(1_650, exactPages);
            assertEquals(List.of(1, 625, 1250, 1450, 1650), ChatUtils.buildPageNumbers(1250, exactPages));
            assertEquals("◀ 第 1250/1650 页 ▶ (1 ... 625 ... 1250 ... 1450 ... 1650)",
                    Chat.toPlainText(ChatUtils.getPageNavigation("co", 1250, exactPages, exact.lowerBound())));

            // Frontier recount timeout (0 partial rows, lowerBound=true) -> graceful fallback to 10,001+ (1251+ pages)
            StandardLookupThread.DetailTotalResolution timeoutFallback = StandardLookupThread.resolveDetailTotalCount(
                    true, true, false, 10_001L, 10_000L, 10_000L, true,
                    () -> new Lookup.CountResult(0L, false),
                    remainingCap -> new Lookup.CountResult(0L, true));
            assertEquals(10_001L, timeoutFallback.rows());
            assertTrue(timeoutFallback.lowerBound());
            assertEquals(1_251, (int) Math.ceil(timeoutFallback.rows() / 8.0));

            // Near MAX_OFFSET_ROWS (45,000 of 50,000) clamps remainingCap to 5,000 -> expands to 50,000+
            AtomicInteger clampedCap = new AtomicInteger();
            StandardLookupThread.DetailTotalResolution nearCeiling = StandardLookupThread.resolveDetailTotalCount(
                    true, true, false, 45_001L, 45_000L, 40_000L, true,
                    () -> new Lookup.CountResult(0L, false),
                    remainingCap -> {
                        clampedCap.set(remainingCap);
                        return new Lookup.CountResult(remainingCap, true);
                    });
            assertEquals(5_000, clampedCap.get());
            assertEquals(LookupRaw.MAX_OFFSET_ROWS, nearCeiling.rows());
            assertTrue(nearCeiling.lowerBound());

            // At MAX_OFFSET_ROWS (50,000) does NOT run frontier recount
            AtomicInteger atCeilingCalls = new AtomicInteger();
            StandardLookupThread.DetailTotalResolution atCeiling = StandardLookupThread.resolveDetailTotalCount(
                    true, true, false, 50_001L, 50_000L, 50_000L, true,
                    () -> new Lookup.CountResult(0L, false),
                    remainingCap -> {
                        atCeilingCalls.incrementAndGet();
                        return new Lookup.CountResult(remainingCap, true);
                    });
            assertEquals(0, atCeilingCalls.get());
            assertEquals(50_001L, atCeiling.rows());
            assertTrue(atCeiling.lowerBound());
        }
        finally {
            if (originalLookupPage != null) {
                Language.setTranslatedPhrase(Phrase.LOOKUP_PAGE, originalLookupPage);
            }
        }
    }

    @Test
    void standardLookupFormatCountDoesNotClampAboveCountCap() {
        assertEquals("20,000+", StandardLookupThread.formatCountLowerBound(20_000L));
        assertEquals("13,200", StandardLookupThread.formatCount(13_200L));
        assertEquals("10,000+", StandardLookupThread.formatCountLowerBound(10_000L));
        assertEquals("50,000", StandardLookupThread.formatCount(50_000L));
    }

    @Test
    void lookupRawCursorCountSqlAppliesSingleTableAndUnionArmPredicates() throws SQLException {
        TablePrefix prefix = TablePrefix.of("hp_");
        DatabaseType pg = DatabaseType.POSTGRESQL_TIMESCALEDB;
        LookupCursor cursor = new LookupCursor(1250, 8, 1_750_000_000L, 1, 987_654L, true, 10_000L, 0);

        // Single-table block count with cursor -> time <= ? AND (time, rowid) < (?, ?)
        LookupRaw.QueryOptions singleOptions = LookupRaw.QueryOptions.rows(
                LookupRaw.QueryMode.COUNT, -1, 10_001, false, true, null, LookupRollbackState.ANY, cursor, 0);
        LookupRaw.BoundSql singleSql = LookupRaw.buildLookupSql(
                null, null, Collections.emptyList(), Collections.emptyList(),
                Collections.emptyList(), Collections.emptyMap(), Collections.emptyList(),
                List.of(LookupActions.BLOCK_BREAK), EntityActionFilter.DEFAULT, Collections.emptyList(),
                EntityLookupContext.legacy(Collections.emptySet(), Collections.emptySet()),
                null, null, 0L, 1_750_000_000L, singleOptions, prefix, pg);
        assertTrue(singleSql.sql().contains("time <= ? AND (time, rowid) < (?, ?)"),
                "Expected keyset cursor predicate in single-table COUNT SQL: " + singleSql.sql());
        assertTrue(singleSql.sql().contains("LIMIT ? ) AS capped"), singleSql.sql());
        assertEquals(10_001, singleSql.parameters().get(singleSql.parameters().size() - 1));

        // Multi-arm UNION count (default lookup across block=0, container=1, entity_container=3, item=2)
        // cursor.source == 1 -> arm 0 uses time <= ?, arm 1 uses (time, rowid) < (?, ?), arms 2/3 use time < ?
        LookupRaw.QueryOptions unionOptions = LookupRaw.QueryOptions.rows(
                LookupRaw.QueryMode.COUNT, -1, 5_001, false, true, null, LookupRollbackState.ANY, cursor, 0);
        LookupRaw.BoundSql unionSql = LookupRaw.buildLookupSql(
                null, null, Collections.emptyList(), Collections.emptyList(),
                Collections.emptyList(), Collections.emptyMap(), Collections.emptyList(),
                Collections.emptyList(), EntityActionFilter.DEFAULT, Collections.emptyList(),
                EntityLookupContext.legacy(Collections.emptySet(), Collections.emptySet()),
                null, null, 0L, 1_750_000_000L, unionOptions, prefix, pg);
        assertTrue(unionSql.sql().contains("UNION ALL"), unionSql.sql());
        assertTrue(unionSql.sql().contains("time <= ? AND (time, rowid) < (?, ?)"), unionSql.sql());
        assertTrue(unionSql.sql().contains("time < ?"), unionSql.sql());
        assertEquals(5_001, unionSql.parameters().get(unionSql.parameters().size() - 1));
    }

    @Test
    void inspectorFrontierAutoAdvanceExpandsResolvesExactFallsBackAndUpdatesCache() throws SQLException {
        TablePrefix prefix = TablePrefix.of("hp_");
        DatabaseType pg = DatabaseType.POSTGRESQL_TIMESCALEDB;
        long anchor = 1_750_000_000L;
        long cursorTime = 1_749_900_000L;
        long cursorRowId = 444_555L;
        InspectorLookup.PageCursor page1250Cursor = new InspectorLookup.PageCursor(cursorTime, cursorRowId);

        // Verify cursor count SQL for single-table block and 2-arm double-chest UNION
        LookupRaw.BoundSql blockWhere = BlockLookup.buildBlockWhere(1, 10, 64, 20, 0L, 0L, new int[0], pg);
        LookupRaw.BoundSql blockCursorCount = InspectorLookup.buildCountSql("block", "", blockWhere, 10_001, page1250Cursor, prefix, pg);
        assertTrue(blockCursorCount.sql().contains("AND time <= ? AND (time, rowid) < (?, ?) LIMIT ?) AS capped"), blockCursorCount.sql());

        LookupRaw.BoundSql doubleChestCursorCount = ChestTransactionLookup.buildContainerCountSql(
                "container", "", null, cursorTime - 86_400L, null, true, false,
                1, 10, 10, 11, 64, 20, 20, 20, 10_001, page1250Cursor, prefix, pg);
        assertTrue(doubleChestCursorCount.sql().contains("UNION ALL"), doubleChestCursorCount.sql());
        assertTrue(doubleChestCursorCount.sql().contains("AND time <= ? AND (time, rowid) < (?, ?) LIMIT ?)"), doubleChestCursorCount.sql());

        // Step 1: Page 1 (limit=8) caches 10,000+ lowerBound
        InspectorLookup.PreparedPage page1 = InspectorLookup.buildPage("block", "", blockWhere,
                "rowid as id,time,\"user\",action,type,data,rolled_back", InspectorLookup.PG_DESCENDING_EVENT_ORDER,
                true, false, 1, 8, prefix, pg);
        InspectorLookup.CountResolution res1 = InspectorLookup.resolveTotalCountWithCursorExecutor(
                page1, 8, true, "insp-player", "block:1:10:64:20:0", anchor, 0L, true, 2_000L,
                new InspectorLookup.PageCursor(anchor - 10L, 999_999L),
                (slice, cursor, remainingCap, timeoutSeconds) -> remainingCap);
        assertEquals(10_000L, res1.count());
        assertTrue(res1.lowerBound());

        // Step 2: Landing on Page 1250 (pageEndRows=10,000) triggers frontier auto-advance -> 20,000+
        InspectorLookup.PreparedPage page1250 = InspectorLookup.buildPage("block", "", blockWhere,
                "rowid as id,time,\"user\",action,type,data,rolled_back", InspectorLookup.PG_DESCENDING_EVENT_ORDER,
                true, false, 1250, 8, prefix, pg);
        AtomicInteger frontierCalls = new AtomicInteger();
        AtomicReference<InspectorLookup.PageCursor> firstSliceCursor = new AtomicReference<>();
        InspectorLookup.CountResolution res1250 = InspectorLookup.resolveTotalCountWithCursorExecutor(
                page1250, 8, true, "insp-player", "block:1:10:64:20:0", anchor, 0L, true, 2_000L, page1250Cursor,
                (slice, cursor, remainingCap, timeoutSeconds) -> {
                    if (frontierCalls.incrementAndGet() == 1) {
                        firstSliceCursor.set(cursor);
                        assertEquals(LookupRaw.COUNT_CAP + 1, remainingCap);
                    }
                    return remainingCap;
                });
        assertEquals(1, frontierCalls.get());
        assertEquals(page1250Cursor, firstSliceCursor.get());
        assertEquals(20_000L, res1250.count());
        assertTrue(res1250.lowerBound());

        // Step 3: Subsequent flip to Page 1875 reuses expanded cached 20,000+ with ZERO SQL
        InspectorLookup.PreparedPage page1875 = InspectorLookup.buildPage("block", "", blockWhere,
                "rowid as id,time,\"user\",action,type,data,rolled_back", InspectorLookup.PG_DESCENDING_EVENT_ORDER,
                true, false, 1875, 8, prefix, pg);
        InspectorLookup.CountResolution res1875 = InspectorLookup.resolveTotalCountWithCursorExecutor(
                page1875, 8, true, "insp-player", "block:1:10:64:20:0", anchor, 0L, true, 2_000L,
                new InspectorLookup.PageCursor(cursorTime - 500L, 123_456L),
                (slice, cursor, remainingCap, timeoutSeconds) -> {
                    frontierCalls.incrementAndGet();
                    return 0L;
                });
        assertEquals(1, frontierCalls.get());
        assertEquals(20_000L, res1875.count());
        assertTrue(res1875.lowerBound());

        // Step 4: Landing on Page 1250 when only 3,200 older rows remain -> resolves exact 13,200 (no '+')
        InspectorLookup.resolveTotalCountWithCursorExecutor(
                page1, 8, true, "insp-exact", "block:1:20:64:20:0", anchor, 0L, true, 2_000L,
                new InspectorLookup.PageCursor(anchor - 10L, 999_999L),
                (slice, cursor, remainingCap, timeoutSeconds) -> remainingCap);
        AtomicInteger sliceIndex = new AtomicInteger();
        InspectorLookup.CountResolution exact1250 = InspectorLookup.resolveTotalCountWithCursorExecutor(
                page1250, 8, true, "insp-exact", "block:1:20:64:20:0", anchor, 0L, true, 2_000L, page1250Cursor,
                (slice, cursor, remainingCap, timeoutSeconds) -> {
                    int idx = sliceIndex.incrementAndGet();
                    if (idx == 1) {
                        assertEquals(page1250Cursor, cursor);
                        return 2_000L;
                    }
                    assertNull(cursor);
                    return idx == 2 ? 1_200L : 0L;
                });
        assertEquals(13_200L, exact1250.count());
        assertFalse(exact1250.lowerBound());

        // Step 5: Frontier timeout on Page 1250 falls back gracefully to 10,001+ (1251+ pages)
        InspectorLookup.resolveTotalCountWithCursorExecutor(
                page1, 8, true, "insp-timeout", "block:1:30:64:20:0", anchor, 0L, true, 2_000L,
                new InspectorLookup.PageCursor(anchor - 10L, 999_999L),
                (slice, cursor, remainingCap, timeoutSeconds) -> remainingCap);
        InspectorLookup.CountResolution timeout1250 = InspectorLookup.resolveTotalCountWithCursorExecutor(
                page1250, 8, true, "insp-timeout", "block:1:30:64:20:0", anchor, 0L, true, 2_000L, page1250Cursor,
                (slice, cursor, remainingCap, timeoutSeconds) -> {
                    throw new SQLTimeoutException("statement timeout");
                });
        assertEquals(10_001L, timeout1250.count());
        assertTrue(timeout1250.lowerBound());
    }
}
