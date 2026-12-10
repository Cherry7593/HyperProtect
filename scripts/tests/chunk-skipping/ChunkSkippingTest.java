package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;

/**
 * Opt-in, isolated JVM: set HP_SKIP_TEST_PORT and HYPERPROTECT_PG_PASSWORD for a local test cluster.
 * mvn -Dcoreprotect.testSourceDirectory=scripts/tests/chunk-skipping -Dtest=ChunkSkippingTest test
 * Uses the local postgres role and a new disposable database, never an existing plugin database.
 */
class ChunkSkippingTest {
    private static final DatabaseType TS = DatabaseType.POSTGRESQL_TIMESCALEDB;

    @Test
    void unsafeCatalogOverridesServerDefaultOnlyForSupportedTimescale() {
        try {
            ConfigHandler.postgresInitResult = new PostgresSchema.InitializationResult(TS, TS, true, false,
                    0, PostgresSchema.CHUNK_SKIPPING_MIN_VERSION, false, PostgresSchema.FallbackReason.NONE, false);
            String off = "timescaledb.enable_chunk_skipping=off";
            assertTrue(ConfigHandler.buildPostgresWriteOptions(false, TS).contains(off));
            assertTrue(ConfigHandler.buildPostgresReadOnlyOptions(TS).contains(off));
            assertTrue(ConfigHandler.buildPostgresMaintenanceOptions(TS).contains(off));
            assertFalse(ConfigHandler.buildPostgresWriteOptions(true, DatabaseType.POSTGRESQL).contains("timescaledb"));
            ConfigHandler.postgresInitResult = new PostgresSchema.InitializationResult(TS, TS, true, false,
                    0, PostgresSchema.TimescaleVersion.parse("2.17.0"), false);
            assertFalse(ConfigHandler.buildPostgresReadOnlyOptions(TS).contains("timescaledb"));
        }
        finally {
            ConfigHandler.postgresInitResult = null;
        }
    }

    @Test
    void upgradeRepairsMissingRangesAndConfiguresAllConnections() throws Exception {
        String port = System.getenv("HP_SKIP_TEST_PORT");
        assumeTrue(port != null && !port.isBlank());
        ConfigHandler.postgresPort = Integer.parseInt(port);
        String db = "skip_" + UUID.randomUUID().toString().replace("-", "");
        ConfigHandler.postgresDatabase = db;
        ConfigHandler.databaseType = TS;
        ConfigHandler.prefix = "hp_";
        Config.getGlobal().DATABASE_LOCK = true;
        Config.getGlobal().TIMESCALE_HOT_WINDOW_SECONDS = 43200;
        try (Connection admin = DriverManager.getConnection(ConfigHandler.postgresJdbcUrl("127.0.0.1",
                ConfigHandler.postgresPort, "postgres"), ConfigHandler.postgresConnectionProperties());
                Statement ddl = admin.createStatement()) {
            ddl.execute("CREATE DATABASE " + db);
            try {
                exercise();
            }
            finally {
                Database.closeConnection();
                ddl.execute("DROP DATABASE " + db);
            }
        }
    }

    private static void exercise() throws Exception {
        long hotTime = System.currentTimeMillis() / 1000L + 86400L;
        ConfigHandler.loadDatabase();
        assertEquals(TS, ConfigHandler.databaseType);
        assertTrue(ConfigHandler.postgresInitResult.chunkSkippingEnabled());
        try (Connection w = ConfigHandler.hikariDataSource.getConnection(); Statement s = w.createStatement()) {
            var diagnostics = PostgresMaintenance.checkStartupTuningDiagnostics(w, TS);
            assertEquals(Long.parseLong(scalar(s, "SELECT pg_size_bytes(current_setting('shared_buffers'))")),
                    diagnostics.sharedBuffersBytes().longValue());
            s.execute("SELECT alter_job(job_id, schedule_interval => INTERVAL '6 hours', scheduled => false) "
                    + "FROM timescaledb_information.jobs WHERE hypertable_name='hp_block' AND proc_name='policy_compression'");
            // A pre-upgrade policy has no ownership receipt, even if its interval matches a tier.
            s.execute("DELETE FROM hp_compression_schedule WHERE table_name='hp_chat'");
            PostgresSchema.refreshHotWindow(w, "hp_", 7 * 86400);
            assertSchedule(s, "hp_chat", "1 hour", true);
            assertSchedule(s, "hp_block", "6 hours", false);
            assertSchedule(s, "hp_item", "1 day", true);
            PostgresSchema.refreshHotWindow(w, "hp_", 43200);
            assertSchedule(s, "hp_item", "1 hour", true);
            s.execute("INSERT INTO hp_block(time,\"user\",wid,x,y,z,action,type) VALUES (1690000000,7,2,0,64,0,1,6)");
            s.execute("SELECT compress_chunk(show_chunks('hp_block'))");
            s.execute("CREATE TABLE other_block(time bigint NOT NULL, wid smallint)");
            s.execute("SELECT create_hypertable('other_block',by_range('time',86400::bigint))");
            s.execute("ALTER TABLE other_block SET (timescaledb.compress)");
            s.execute("SELECT enable_chunk_skipping('other_block','wid')");
        }
        Database.closeConnection();
        try (Connection old = DriverManager.getConnection(ConfigHandler.postgresJdbcUrl(), ConfigHandler.postgresConnectionProperties());
                Statement s = old.createStatement()) {
            s.execute("SET timescaledb.enable_chunk_skipping = off");
            insert(s, hotTime);
            s.execute("INSERT INTO other_block VALUES(1700000000,1)");
        }
        try (Connection old = DriverManager.getConnection(ConfigHandler.postgresJdbcUrl(), ConfigHandler.postgresConnectionProperties());
                Statement s = old.createStatement()) {
            s.execute("SET timescaledb.enable_chunk_skipping = on");
            assertEquals("0", scalar(s, "SELECT count(*) FROM hp_block WHERE wid=1"));
            assertEquals(10, PostgresChunkSkipping.gaps(old, "hp_").stream().mapToLong(PostgresChunkSkipping.Gap::missing).sum());
            // An unrepairable gap must not abort the caller's transaction or leave skipping on.
            old.setReadOnly(true);
            old.setAutoCommit(false);
            var version = PostgresSchema.TimescaleVersion.parse(scalar(s, "SELECT extversion FROM pg_extension WHERE extname='timescaledb'"));
            assertFalse(PostgresSchema.applyTimescaleChunkSkipping(old, s, "hp_", version, false));
            assertEquals("off", scalar(s, "SHOW timescaledb.enable_chunk_skipping"));
            assertEquals("1", scalar(s, "SELECT count(*) FROM hp_block WHERE wid=1"));
            old.rollback();
        }
        ConfigHandler.loadDatabase();
        assertTrue(ConfigHandler.postgresInitResult.chunkSkippingEnabled());
        String snapshot;
        try (Connection w = ConfigHandler.hikariDataSource.getConnection(); Statement write = w.createStatement();
                Connection r = ConfigHandler.readOnlyHikariDataSource.getConnection(); Statement read = r.createStatement();
                Connection m = Database.openMaintenanceConnection(true); Statement maintenance = m.createStatement()) {
            for (Statement session : new Statement[]{write, read, maintenance}) {
                assertEquals("on", scalar(session, "SHOW timescaledb.enable_chunk_skipping"));
            }
            assertEquals("off", scalar(write, "SHOW synchronous_commit"));
            assertTrue(PostgresChunkSkipping.gaps(r, "hp_").isEmpty());
            assertEquals(1, PostgresChunkSkipping.gaps(r, "other_").size());
            assertEquals("1", scalar(read, "SELECT count(*) FROM hp_block WHERE wid=2"));
            assertEquals("1", scalar(read, "SELECT count(*) FROM timescaledb_information.chunks WHERE hypertable_name='hp_block' AND range_start_integer <= 1690000000 AND range_end_integer > 1690000000 AND is_compressed"));
            assertSchedule(read, "hp_block", "6 hours", false);
            assertEquals("0", scalar(read, "SELECT count(*) FROM hp_compression_schedule WHERE table_name IN ('hp_block','hp_chat')"));
            assertRows(read, 1);
            insert(write, hotTime + 1000000L);
            assertRows(read, 2);
            snapshot = scalar(read, "SELECT string_agg(id::text, ',' ORDER BY id) FROM _timescaledb_catalog.chunk_column_stats");
        }
        Database.closeConnection();
        ConfigHandler.loadDatabase();
        try (Connection r = ConfigHandler.readOnlyHikariDataSource.getConnection(); Statement read = r.createStatement()) {
            assertEquals(snapshot, scalar(read, "SELECT string_agg(id::text, ',' ORDER BY id) FROM _timescaledb_catalog.chunk_column_stats"));
            assertRows(read, 2);
        }
    }

    private static void assertSchedule(Statement s, String table, String interval, boolean scheduled) throws Exception {
        assertEquals("1", scalar(s, "SELECT count(*) FROM timescaledb_information.jobs WHERE proc_name='policy_compression'"
                + " AND hypertable_name='" + table + "' AND schedule_interval=INTERVAL '" + interval + "' AND scheduled=" + scheduled));
    }

    private static void insert(Statement s, long time) throws Exception {
        String base = " (time,\"user\",wid,x,y,z,action";
        String values = ") VALUES (" + time + ",42,1,0,64,0,1";
        s.execute("INSERT INTO hp_block" + base + ",type" + values + ",5)");
        s.execute("INSERT INTO hp_item" + base + ",type,amount" + values + ",5,1)");
        s.execute("INSERT INTO hp_session" + base + values + ")");
    }

    private static void assertRows(Statement s, int expected) throws Exception {
        for (String table : new String[]{"hp_block", "hp_item", "hp_session"}) {
            assertEquals(Integer.toString(expected), scalar(s, "SELECT count(*) FROM " + table + " WHERE wid=1 AND \"user\"=42"), table);
        }
    }

    private static String scalar(Statement s, String sql) throws Exception {
        try (var rs = s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }
}
