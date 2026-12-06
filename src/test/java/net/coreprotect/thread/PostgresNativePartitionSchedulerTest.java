package net.coreprotect.thread;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.coreprotect.database.Database;
import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.database.postgres.PostgresSchema;

class PostgresNativePartitionSchedulerTest {

    @Test
    void cacheHandlerDispatchesNativePartitionMaintenanceEvery6HoursForPostgresOnly() {
        List<Runnable> dispatched = new ArrayList<>();

        // Non-multiples and tick 0 never dispatch
        CacheHandler.dispatchPeriodicPostgresMaintenance(0, DatabaseType.POSTGRESQL, dispatched::add);
        CacheHandler.dispatchPeriodicPostgresMaintenance(1, DatabaseType.POSTGRESQL, dispatched::add);
        CacheHandler.dispatchPeriodicPostgresMaintenance(21_599, DatabaseType.POSTGRESQL, dispatched::add);
        CacheHandler.dispatchPeriodicPostgresMaintenance(21_600, DatabaseType.MYSQL, dispatched::add);
        CacheHandler.dispatchPeriodicPostgresMaintenance(21_600, null, dispatched::add);
        assertEquals(0, dispatched.size());

        // Native PG17 dispatches on 6h interval
        CacheHandler.dispatchPeriodicPostgresMaintenance(21_600, DatabaseType.POSTGRESQL, dispatched::add);
        CacheHandler.dispatchPeriodicPostgresMaintenance(43_200, DatabaseType.POSTGRESQL, dispatched::add);
        assertEquals(2, dispatched.size());

        // TimescaleDB still dispatches refreshAutoHotWindow on 6h interval
        List<Runnable> tsDispatched = new ArrayList<>();
        CacheHandler.dispatchPeriodicPostgresMaintenance(21_600, DatabaseType.POSTGRESQL_TIMESCALEDB, tsDispatched::add);
        assertEquals(1, tsDispatched.size());
    }

    @Test
    void periodicEnsureNativePartitionsCoversBeyond7DayUptimeWithoutDefaultSpill() throws SQLException {
        long day0 = 1_700_000_000L;
        long day6 = day0 + 6L * 86_400L;
        long day10 = day0 + 10L * 86_400L;

        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        when(conn.createStatement()).thenReturn(stmt);
        Set<String> executedPartitions = new HashSet<>();
        when(stmt.execute(anyString())).thenAnswer(inv -> {
            executedPartitions.add(inv.getArgument(0));
            return false;
        });

        PostgresSchema.SchemaOptions defaults = PostgresSchema.SchemaOptions.defaults(true);

        // Startup at day 0 creates partitions up to day 7
        PostgresSchema.ensureNativePartitions(conn, "hp_", day0, defaults);
        long day10BlockBucket = Math.floorDiv(day10, PostgresSchema.DEFAULT_LARGE_CHUNK_SECONDS)
                * PostgresSchema.DEFAULT_LARGE_CHUNK_SECONDS;
        String day10BlockPartition = PostgresSchema.partitionName("hp_block", day10BlockBucket);
        assertTrue(executedPartitions.stream().noneMatch(sql -> sql.contains(day10BlockPartition)),
                "Day-10 partition does not exist yet at day 0");

        // Periodic maintenance at day 6 creates upcoming partitions covering day 10 (avoiding hp_block_default spill)
        int count = PostgresSchema.ensureNativePartitions(conn, "hp_", day6, defaults);
        assertTrue(count > 0);
        assertTrue(executedPartitions.stream().anyMatch(sql -> sql.contains(day10BlockPartition)),
                "Periodic maintenance at day 6 must pre-create day 10 partition: " + day10BlockPartition);

        // Also verify Database.ensureNativePartitions() safely no-ops when databaseType is not POSTGRESQL
        Database.ensureNativePartitions();
    }
}
