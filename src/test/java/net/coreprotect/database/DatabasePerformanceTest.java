package net.coreprotect.database;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.*;
import java.util.*;
import net.coreprotect.config.ConfigHandler;
import top.minesunshineone.hyperprotect.database.postgres.*;
import net.coreprotect.model.action.*;
import net.coreprotect.model.lookup.*;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Opt-in real-server acceptance fixture; no planner switches, no mocks on the SQL path. */
@Tag("integration")
class DatabasePerformanceTest {
    private static Connection open() throws SQLException {
        String url = System.getenv("HYPERPROTECT_PG_INTEGRATION_URL");
        assumeTrue(url != null && !url.isBlank());
        return DriverManager.getConnection(url, System.getenv("HYPERPROTECT_PG_INTEGRATION_USER"), System.getenv("HYPERPROTECT_PG_INTEGRATION_PASSWORD"));
    }

    @ParameterizedTest
    @EnumSource(value=DatabaseType.class, names={"POSTGRESQL", "POSTGRESQL_TIMESCALEDB"})
    void millionRows(DatabaseType type) throws Exception {
        String schema = "hp_perf_" + UUID.randomUUID().toString().replace("-", "");
        long now = System.currentTimeMillis()/1000;
        var oldType = ConfigHandler.databaseType;
        String oldPrefix = ConfigHandler.prefix;
        try (Connection db = open(); Connection reader = open(); Statement st = db.createStatement(); Statement read = reader.createStatement()) {
            st.execute("CREATE SCHEMA " + schema);
            try {
                for (Statement s : List.of(st,read)) s.execute("SET search_path TO " + schema + ", public");
                ConfigHandler.databaseType = type;
                ConfigHandler.prefix = "co_";
                var init = PostgresSchema.initialize(db,"co_",type, PostgresSchema.SchemaOptions.defaults(true));
                assertEquals(type,init.effectiveMode());
                if (type.isTimescaleDB()) assertTrue(init.hypercoreSecondaryIndexSupported());
                // Deterministic mix of actors, heights, materials, positions and event times.
                st.execute("INSERT INTO co_block(rowid,time,\"user\",wid,x,y,z,type,action) SELECT g+10000000," + now
                        + "-g%86400,1+g%4096,1,g%256,64,(g/256)%256,1+g%13,g%2 FROM generate_series(1,1000000) g");
                st.execute("ANALYZE co_block");
                var sql = compile(db,type,now,false,false);
                var all = compile(db,type,now,true,false);
                var count = compile(db,type,now,true,true);
                try (var ps=count.prepare(reader,30); var rs=ps.executeQuery()) {
                    assertTrue(rs.next()); assertEquals(LookupRaw.COUNT_CAP+1,rs.getInt("count"));
                }
                long selective = measure(reader,sql,"combined",type);
                long broad = measure(reader,all,"first-page",type);
                if (type.isTimescaleDB()) {
                    st.execute("SELECT compress_chunk(c, if_not_compressed=>true) FROM show_chunks('co_block') c ORDER BY c::oid LIMIT 1");
                    measure(reader,sql,"mixed-columnstore",type);
                    // Warm the name cache so these numbers isolate the command detail-page data path.
                    for (int i = 1; i <= 4096; i++) ConfigHandler.playerIdCacheReversed.put(i, "hp_bench_" + i);
                    try {
                        measureDetailPage(read, type, LookupRollbackState.ANY);
                        measureDetailPage(read, type, LookupRollbackState.NOT_ROLLED_BACK);
                    } finally { for (int i = 1; i <= 4096; i++) ConfigHandler.playerIdCacheReversed.remove(i); }
                    verifyScheduledCompression(st, now);
                }
                long fullHistory = measure(reader, shape(db, type, now, 64), "raw-global-not-rolled-back", type);
                if (type.isTimescaleDB()) {
                    long anyHistory = measure(reader, all, "raw-global-any-mixed", type);
                    long excludeHistory = measure(reader, shape(db, type, now, 16), "raw-global-exclude-mixed", type);
                    long places = measure(reader, shape(db, type, now, 96), "raw-block-place-not-rolled-back", type);
                    assertEquals(pageKeys(shape(db, DatabaseType.POSTGRESQL, now, 96).prepare(reader, 30)),
                            pageKeys(shape(db, type, now, 96).prepare(reader, 30)));
                    assertEquals(pageKeys(shape(db, DatabaseType.POSTGRESQL, now, 16).prepare(reader, 30)),
                            pageKeys(shape(db, type, now, 16).prepare(reader, 30)), "Exclusion filters must also apply inside the boundary probe");
                    if (Boolean.getBoolean("hyperprotect.enforcePerf")) {
                        assertTrue(fullHistory < 50_000 && anyHistory < 50_000 && excludeHistory < 50_000 && places < 50_000, "Full-history first-page p95 must be below 50ms");
                    }
                }
                explainMatrix(reader, type, now);
                // Monitor database visibility from a *different* connection after a true COPY batch.
                var sequence = new PostgresHiLoSequence();
                long[] visible = new long[25];
                List<Long> ids = new ArrayList<>();
                byte[] meta = new byte[256]; Arrays.fill(meta,(byte)7);
                for (int r=0;r<visible.length;r++) {
                    long start=System.nanoTime();
                    try (var batch = new PostgresCopyWriteBatch(db,type,"co_",sequence,1000,64)) {
                        batch.begin();
                        for(int i=0;i<128;i++) batch.addBlock(i,(int)now+60+r,8192,1,i,64,0,1,0,meta,null,1,0);
                        assertTrue(batch.commit());
                    }
                    try(var rs=read.executeQuery("SELECT rowid FROM co_block WHERE time="+(now+60+r)+" AND \"user\"=8192")) {
                        int n=0; while(rs.next()){ids.add(rs.getLong(1));n++;} assertEquals(128,n);
                    }
                    visible[r]=(System.nanoTime()-start)/1000;
                }
                long start=System.nanoTime();
                db.setAutoCommit(false);
                PostgresRollbackState.applyByRowIds(db,"co_",PostgresRollbackState.TABLE_BLOCK,1,ids,now);
                db.commit(); db.setAutoCommit(true);
                try(var rs=read.executeQuery("SELECT count(*) FROM co_rollback_state WHERE rolled_back=1")) {assertTrue(rs.next());assertEquals(ids.size(),rs.getInt(1));}
                Arrays.sort(visible);
                System.out.printf(Locale.ROOT,"PERF %s db-visible-128 p50=%.2fms p95=%.2fms rollback-markers-%d=%.2fms%n",type,visible[12]/1000.,visible[23]/1000.,ids.size(),(System.nanoTime()-start)/1e6);
                if(Boolean.getBoolean("hyperprotect.enforcePerf")) {
                    assertTrue(selective<50_000 && broad<50_000 && visible[23]<200_000,"Database p95 SLO");
                }
                if (type.isTimescaleDB()) verifyFullHistoryPage(db, st, now);
                verifyNear(db, reader, st, type, now);
            } finally {
                if (!db.getAutoCommit()) { db.rollback(); db.setAutoCommit(true); }
                st.execute("DROP SCHEMA " + schema + " CASCADE");
                ConfigHandler.databaseType=oldType;
                ConfigHandler.prefix=oldPrefix;
            }
        }
    }

    private record EventKey(long time, int source, long id, int state) {}

    private static List<EventKey> pageKeys(PreparedStatement ps) throws SQLException {
        try (ps; var rs = ps.executeQuery()) {
            List<EventKey> rows = new ArrayList<>();
            while (rs.next()) rows.add(new EventKey(rs.getLong("time"), rs.getInt("tbl"), rs.getLong("id"), rs.getInt("effective_rolled_back")));
            return rows;
        }
    }

    private static LookupRaw.BoundSql near(Connection db, DatabaseType type, EntityLookupContext context, long start,
            LookupRaw.QueryMode mode, LookupCursor cursor) throws Exception {
        return LookupRaw.buildLookupSql(db, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(), List.of(),
                EntityActionFilter.DEFAULT, List.of(), context, null, new Integer[]{5, 3995, 4005, 60, 70, 3995, 4005}, start, 0,
                LookupRaw.QueryOptions.rows(mode, 0, 21, true, true, null, LookupRollbackState.ANY, cursor, 1), TablePrefix.of("co_"), type);
    }

    private static void verifyNear(Connection db, Connection reader, Statement st, DatabaseType type, long now) throws Exception {
        var empty = EntityLookupContext.legacy(Set.of(), Set.of());
        var preResolvedEmpty = near(reader, type, empty, 0, LookupRaw.QueryMode.ROWS, null);
        assertFalse(preResolvedEmpty.sql().contains("FROM co_entity_spawn"), "0-entity pre-resolve skips entity_spawn");
        assertEquals(2, preResolvedEmpty.sql().split("FROM co_block_read", -1).length, "0-entity pre-resolve emits single block arm");
        var cteFallback = near(null, type, empty, 0, LookupRaw.QueryMode.ROWS, null);
        assertTrue(cteFallback.sql().startsWith("WITH hp_near_candidates AS MATERIALIZED ("), "Null-connection fallback uses single materialized CTE");
        st.execute("INSERT INTO co_block(rowid,time,\"user\",wid,x,y,z,type,action) VALUES (40000001," + now + ",1,1,4000,64,4000,1,1), (40000002," + now + ",1,1,2000,64,2000,1," + LookupActions.ENTITY_SPAWN + ")");
        assertEquals(1, pageKeys(preResolvedEmpty.prepare(reader, 30)).size());
        assertEquals(1, pageKeys(cteFallback.prepare(reader, 30)).size());
        if (type.isTimescaleDB()) {
            for (String table : List.of("entity_container", "entity_interaction")) {
                String amount = table.equals("entity_container") ? ",amount" : "";
                st.execute("INSERT INTO co_" + table + "(time,\"user\",wid,x,y,z,type,action,entity_spawn_rowid" + amount + ") SELECT "
                        + (now - 30 * 86400L) + ",1,1,g,64,g,1,1,99" + (amount.isEmpty() ? "" : ",1") + " FROM generate_series(1,3000) g");
                st.execute("SELECT compress_chunk(c) FROM show_chunks('co_" + table + "') c");
            }
        }
        long nearMicros = measure(reader, preResolvedEmpty, "near-empty-candidates", type);
        if (Boolean.getBoolean("hyperprotect.enforcePerf")) assertTrue(nearMicros < 50000, "Sparse near page p95 >=50ms");
        UUID uuid = UUID.randomUUID();
        db.setAutoCommit(false);
        try {
            st.execute("INSERT INTO co_entity_spawn(rowid,time,block_rowid,uuid,wid,current_wid,origin_x,origin_y,origin_z,x,y,z,yaw,pitch) VALUES (1," + now + ",40000002,'" + uuid + "',1,1,2000,64,2000,4000,64,4000,0,0)");
            for (String table : List.of("entity_container", "entity_interaction")) {
                String amount = table.equals("entity_container") ? ",amount" : "";
                st.execute("INSERT INTO co_" + table + "(rowid,time,\"user\",wid,x,y,z,type,action,entity_spawn_rowid" + amount + ") SELECT 40000000+x," + (now + 1) + ",1,1,x,64,x,1,1,1" + (amount.isEmpty() ? "" : ",1") + " FROM (VALUES (2000),(4000)) e(x)");
            }
            assertEquals(1, pageKeys(near(reader, type, empty, 0, LookupRaw.QueryMode.ROWS, null).prepare(reader, 30)).size(), "Uncommitted histories must stay invisible");
            assertEquals(1, pageKeys(cteFallback.prepare(reader, 30)).size(), "Uncommitted histories must stay invisible on CTE fallback");
            db.commit();
        } finally { db.rollback(); db.setAutoCommit(true); }
        assertEquals(6, pageKeys(near(reader, type, empty, 0, LookupRaw.QueryMode.ROWS, null).prepare(reader, 30)).size(), "Committed moved events visible on fresh pre-resolve");
        assertEquals(6, pageKeys(cteFallback.prepare(reader, 30)).size(), "Committed moved events visible on CTE fallback");
        var inside = Set.of(uuid);
        var loaded = Set.of(uuid, UUID.randomUUID());
        var liveInside = EntityLookupContext.legacy(inside, loaded);
        var liveOutside = EntityLookupContext.legacy(Set.of(), loaded);
        for (long start : new long[]{0, now}) {
            var fast = near(reader, type, liveInside, start, LookupRaw.QueryMode.ROWS, null);
            var keys = pageKeys(fast.prepare(reader, 30));
            assertEquals(start == 0 ? 6 : 4, keys.size(), "Original and moved hits exactly once; old spawn can have recent events");
            assertEquals(keys.size(), new HashSet<>(keys).size());
            var fallback = near(null, type, liveInside, start, LookupRaw.QueryMode.ROWS, null);
            assertEquals(keys, pageKeys(fallback.prepare(reader, 30)), "Pre-resolved and CTE fallback must return identical keys");
            assertEquals(start == 0 ? 3 : 2, pageKeys(near(reader, type, liveOutside, start, LookupRaw.QueryMode.ROWS, null).prepare(reader, 30)).size(), "Live entity outside overrides stale stored position");
            assertEquals(start == 0 ? 3 : 2, pageKeys(near(null, type, liveOutside, start, LookupRaw.QueryMode.ROWS, null).prepare(reader, 30)).size());
            var next = keys.get(1);
            var cursor = new LookupCursor(2, 2, next.time(), next.source(), next.id(), true);
            for (Connection queryConn : new Connection[]{reader, null}) {
                assertEquals(keys.subList(2, keys.size()), pageKeys(near(queryConn, type, liveInside, start, LookupRaw.QueryMode.ROWS, cursor).prepare(reader, 30)));
                try (var ps = near(queryConn, type, liveInside, start, LookupRaw.QueryMode.COUNT, null).prepare(reader, 30); var rs = ps.executeQuery()) {
                    int count = 0; while (rs.next()) count += rs.getInt("count"); assertEquals(keys.size(), count);
                }
            }
        }
        // Current-position bounds are half-open and include world/Y. A live override still wins.
        for (String position : List.of("x=4006", "current_wid=2", "y=71")) {
            st.execute("UPDATE co_entity_spawn SET x=4000,current_wid=1,y=64 WHERE rowid=1");
            st.execute("UPDATE co_entity_spawn SET " + position + " WHERE rowid=1");
            assertEquals(3, pageKeys(near(reader, type, empty, 0, LookupRaw.QueryMode.ROWS, null).prepare(reader, 30)).size());
            assertEquals(6, pageKeys(near(reader, type, liveInside, 0, LookupRaw.QueryMode.ROWS, null).prepare(reader, 30)).size());
        }
        st.execute("UPDATE co_entity_spawn SET x=4000,current_wid=1,y=64 WHERE rowid=1");
        var spawnQuery = LookupRaw.buildLookupSql(reader, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(), List.of(LookupActions.ENTITY_SPAWN),
                EntityActionFilter.DEFAULT, List.of(), empty, null, new Integer[]{5, 3995, 4005, 60, 70, 3995, 4005}, 0, 0,
                LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, 0, 21, true, true, null, LookupRollbackState.ANY,
                        new LookupCursor(2, 20, now + 2, 0, 40000003, true), 1), TablePrefix.of("co_"), type);
        assertEquals(List.of(40000002L), pageKeys(spawnQuery.prepare(reader, 30)).stream().map(EventKey::id).toList());
        if (type.isTimescaleDB()) {
            st.execute("INSERT INTO co_block(rowid,time,\"user\",wid,x,y,z,type,action) SELECT 50000000+g,"
                    + now + "+g/20,1,1,4000+g%3,64,4000+g%3,1,1 FROM generate_series(1,500000) g");
            st.execute("ANALYZE co_block");
            var dense = near(reader, type, empty, 0, LookupRaw.QueryMode.ROWS, null);
            var keys = pageKeys(dense.prepare(reader, 30));
            assertEquals(21, keys.size());
            for (int i = 0; i < 21; i++) assertEquals(50500000L - i, keys.get(i).id());
            var tail = keys.get(19); // keyset ends inside the same-second tie
            var cursor = new LookupCursor(2, 20, tail.time(), tail.source(), tail.id(), true);
            var second = pageKeys(near(reader, type, empty, 0, LookupRaw.QueryMode.ROWS, cursor).prepare(reader, 30));
            assertEquals(21, second.size());
            for (int i = 0; i < 21; i++) assertEquals(50500000L - 20 - i, second.get(i).id());
            long p95 = measure(reader, dense, "near-dense-500k", type);
            if (Boolean.getBoolean("hyperprotect.enforcePerf")) assertTrue(p95 < 50000, "Dense near page p95 >=50ms");
        }
    }

    private static void verifyFullHistoryPage(Connection db, Statement st, long now) throws Exception {
        // The latest 3,200 block rows already carry state 1. Add a large tie and a short
        // container arm, including inventory-only and fully rolled back events at the same time.
        long tie = now + 1;
        st.execute("INSERT INTO co_block(rowid,time,\"user\",wid,x,y,z,type,action) SELECT 30000000+g," + tie
                + ",1,1,0,64,0,1,1 FROM generate_series(1,60) g");
        st.execute("INSERT INTO co_container(rowid,time,\"user\",wid,x,y,z,type,amount,action) SELECT 30000000+g," + tie
                + ",1,1,0,64,0,1,1,1 FROM generate_series(1,4) g");
        PostgresRollbackState.applyByRowIds(db,"co_",PostgresRollbackState.TABLE_CONTAINER,2,List.of(30000003L),tie);
        PostgresRollbackState.applyByRowIds(db,"co_",PostgresRollbackState.TABLE_CONTAINER,3,List.of(30000004L),tie);
        String reference = "SELECT e.*,coalesce(rs.rolled_back,0) AS effective_rolled_back FROM "
                + "(SELECT time,0 AS tbl,rowid AS id FROM co_block UNION ALL SELECT time,1,rowid FROM co_container) e "
                + "LEFT JOIN co_rollback_state rs ON rs.table_id=e.tbl AND rs.event_rowid=e.id ";
        for (var state : List.of(LookupRollbackState.ANY, LookupRollbackState.NOT_ROLLED_BACK)) {
            for (int offset : List.of(0, 11)) {
                var expected = pageKeys(db.prepareStatement(reference + (state == LookupRollbackState.ANY ? "" : "WHERE coalesce(rs.rolled_back,0) NOT IN (1,3) ")
                        + "ORDER BY time DESC,tbl DESC,id DESC LIMIT 21 OFFSET " + offset));
                var actualSql = LookupRaw.buildLookupSql(db, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(), List.of(),
                        EntityActionFilter.NONE, List.of(), EntityLookupContext.legacy(Set.of(), Set.of()), null, null, 0, 0,
                        LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS, offset, 21, false, true, null, state, null, 0),
                        TablePrefix.of("co_"), DatabaseType.POSTGRESQL_TIMESCALEDB);
                assertEquals(21, expected.size());
                assertEquals(expected, pageKeys(actualSql.prepare(db,30)), "IDs, order and displayed rollback state must match the unrestricted query");
            }
        }
    }

    private static void measureDetailPage(Statement read, DatabaseType type, LookupRollbackState state) {
        long[] samples = new long[25];
        for (int i = -3; i < samples.length; i++) {
            long start = System.nanoTime();
            var page = Lookup.detailPage(read, null, List.of(), List.of("#global"), List.of(), Map.of(), List.of(), List.of(),
                    EntityActionFilter.NONE, List.of(), EntityLookupContext.legacy(Set.of(), Set.of()), null, null,
                    new Long[5], 0, 0, 0, 20, false, null, state, null, 0, 1);
            assertEquals(20, page.getRows().size());
            assertNotNull(page.getNextCursor());
            if (i >= 0) samples[i] = (System.nanoTime() - start) / 1000;
        }
        Arrays.sort(samples);
        System.out.printf(Locale.ROOT, "PERF %s mixed-detail-%s p50=%.2fms p95=%.2fms%n", type, state,
                samples[12] / 1000., samples[23] / 1000.);
        if (Boolean.getBoolean("hyperprotect.enforcePerf")) assertTrue(samples[23] < 50_000, "Detail page " + state);
    }

    private static void verifyScheduledCompression(Statement st, long now) throws SQLException {
        st.execute("INSERT INTO co_chat(time,\"user\",wid,x,y,z,message) VALUES (" + (now - 30L * 86400) + ",1,1,0,64,0,'cold')");
        int id;
        try (var rs = st.executeQuery("SELECT job_id FROM timescaledb_information.jobs WHERE hypertable_schema=current_schema() "
                + "AND hypertable_name='co_chat' AND proc_name='policy_compression'")) {
            assertTrue(rs.next());
            id = rs.getInt(1);
        }
        st.execute("CALL run_job(" + id + ")");
        try (var rs = st.executeQuery("SELECT is_compressed FROM timescaledb_information.chunks WHERE hypertable_schema=current_schema() AND hypertable_name='co_chat'")) {
            assertTrue(rs.next());
            assertTrue(rs.getBoolean(1), "The policy job, not a manual compress_chunk call, must compress old data");
        }
    }

    private static LookupRaw.BoundSql compile(Connection db,DatabaseType type,long now,boolean broad,boolean count) throws Exception {
        TablePrefix prefix=TablePrefix.of("co_");
        if(broad) return LookupRaw.buildLookupSql(db,null,List.of(),List.of("#global"),List.of(),Map.of(),List.of(),List.of(),EntityActionFilter.NONE,List.of(),EntityLookupContext.legacy(Set.of(),Set.of()),null,null,0,0,
                LookupRaw.QueryOptions.rows(count?LookupRaw.QueryMode.COUNT:LookupRaw.QueryMode.ROWS,0,21,false,true,null,LookupRollbackState.ANY,null,0),prefix,type);
        return shape(db, type, now, 127);
    }

    // Bits select u/r/t/b/e/a/f; each bit toggles a real LookupRaw predicate.
    private static LookupRaw.BoundSql shape(Connection db, DatabaseType type, long now, int mask) throws Exception {
        TablePrefix prefix=TablePrefix.of("co_");
        // Resolve the same user and material names that the command parser supplies.
        ConfigHandler.playerIdCache.put("hp_bench_actor",8);
        ConfigHandler.materials.put("minecraft:hp_bench_include",8);
        ConfigHandler.materials.put("minecraft:hp_bench_exclude",12);
        try {
            return LookupRaw.buildLookupSql(db,null,List.of(),(mask&1)!=0 ? List.of("hp_bench_actor") : List.of("#global"),
                    (mask&8)!=0 ? List.of("hp_bench_include") : List.of(), (mask&16)!=0 ? Map.of("hp_bench_exclude",true) : Map.of(),
                    List.of(), (mask&32)!=0 ? List.of(LookupActions.BLOCK_PLACE) : List.of(), EntityActionFilter.NONE, List.of(),
                    EntityLookupContext.legacy(Set.of(),Set.of()),null,(mask&2)!=0 ? new Integer[]{8,0,15,60,70,0,31} : null,
                    (mask&4)!=0 ? now-86401 : 0,(mask&4)!=0 ? now : 0,
                    LookupRaw.QueryOptions.rows(LookupRaw.QueryMode.ROWS,0,21,(mask&2)!=0,true,null,
                            (mask&64)!=0 ? LookupRollbackState.NOT_ROLLED_BACK : LookupRollbackState.ANY,null,(mask&2)!=0 ? 1 : 0),prefix,type);
        } finally {
            ConfigHandler.playerIdCache.remove("hp_bench_actor"); ConfigHandler.materials.remove("minecraft:hp_bench_include"); ConfigHandler.materials.remove("minecraft:hp_bench_exclude");
        }
    }

    private static void explainMatrix(Connection db, DatabaseType type, long now) throws Exception {
        int scans = 0, worstMask = -1;
        double slowest = 0;
        for (int mask=0; mask<128; mask++) {
            var plan = new LookupRaw.SqlBuilder().append("EXPLAIN (ANALYZE, BUFFERS, COSTS OFF) ").append(shape(db,type,now,mask)).build();
            try (var ps=plan.prepare(db,30); var rs=ps.executeQuery()) {
                StringBuilder actualPlan = new StringBuilder();
                boolean seq=false;
                while(rs.next()) {
                    String line=rs.getString(1).trim();
                    actualPlan.append(line).append('\n');
                    if(line.contains("Seq Scan")) seq=true;
                    if(line.startsWith("Execution Time:")) {
                        double ms=Double.parseDouble(line.split("\\s+")[2]);
                        if(ms>slowest) {slowest=ms; worstMask=mask;}
                    }
                }
                if(seq) scans++;
                if (Boolean.getBoolean("hyperprotect.printAllPlans") || (worstMask==mask && slowest>30)) {
                    System.out.printf("MATRIX-PLAN %s mask=%d%n%s",type,mask,actualPlan);
                }
            }
        }
        System.out.printf(Locale.ROOT,"MATRIX %s 128 plans, %d with Seq Scan (includes tiny/empty tables); slowest executor %.2fms mask=%d%n",type,scans,slowest,worstMask);
    }

    private static long measure(Connection db,LookupRaw.BoundSql sql,String label,DatabaseType type)throws Exception {
        var explain=new LookupRaw.SqlBuilder().append("EXPLAIN (ANALYZE, BUFFERS, COSTS OFF) ").append(sql).build();
        try(var ps=explain.prepare(db,30);var result=ps.executeQuery()){while(result.next())System.out.println("PLAN "+label+" "+result.getString(1));}
        long[] samples=new long[25];
        for(int i=-3;i<samples.length;i++) {
            long start=System.nanoTime();int n=0;
            try(var ps=sql.prepare(db,30);var rs=ps.executeQuery()){while(rs.next()){rs.getLong("id");n++;}}
            assertTrue(n>0 && n<=21);
            if(i>=0)samples[i]=(System.nanoTime()-start)/1000;
        }
        Arrays.sort(samples);
        System.out.printf(Locale.ROOT,"PERF %s %s p50=%.2fms p95=%.2fms%n",type,label,samples[12]/1000.,samples[23]/1000.);
        return samples[23];
    }
}
