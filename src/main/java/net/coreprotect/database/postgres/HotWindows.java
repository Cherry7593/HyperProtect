package net.coreprotect.database.postgres;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.StringJoiner;

/** Age of a closed chunk before compression, not a chunk interval or deletion policy. */
record HotWindows(long large, long small) {
    static HotWindows resolve(Connection connection, String prefix, int configured) throws SQLException {
        if (configured > 0) return new HotWindows(configured, configured);
        StringJoiner tables = new StringJoiner(",");
        String p = PostgresSchema.validatePrefix(prefix).toLowerCase(Locale.ROOT);
        for (String table : PostgresSchema.LARGE_EVENT_TABLES) tables.add("'" + p + table + "'");
        // Approximate 24h intake from physical sizes of recent rowstore chunks (including indexes).
        // Prorate the oldest partial chunk; never read/count event rows or measure unrelated databases.
        String sql = """
                WITH clock AS (SELECT extract(epoch FROM now())::bigint AS t)
                SELECT pg_size_bytes(current_setting('shared_buffers')), COALESCE(sum(
                    pg_total_relation_size(format('%I.%I', chunk_schema, chunk_name)::regclass)::numeric
                    * (least(t, range_end_integer) - greatest(t-86400, range_start_integer))
                    / greatest(1, least(t, range_end_integer) - range_start_integer)), 0)::bigint
                FROM timescaledb_information.chunks CROSS JOIN clock
                WHERE hypertable_schema=current_schema() AND NOT is_compressed
                  AND range_end_integer > t-86400 AND range_start_integer < t AND hypertable_name IN (
                """ + tables + ")";
        try (Statement s = connection.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return new HotWindows(chooseLarge(rs.getLong(1), rs.getLong(2)), PostgresSchema.DEFAULT_SMALL_CHUNK_SECONDS);
        }
    }

    static long chooseLarge(long sharedBuffersBytes, long estimatedDailyBytes) {
        // Reserve half the DB cache for other working sets. Discrete tiers avoid tiny policy rewrites.
        long budget = sharedBuffersBytes / 2;
        if (estimatedDailyBytes <= 0) return 43200;
        if (estimatedDailyBytes <= budget / 7) return 7 * 86400L;
        if (estimatedDailyBytes <= budget / 3) return 3 * 86400L;
        if (estimatedDailyBytes <= budget) return 86400;
        return 43200;
    }

    String reconcileSql(String prefix) {
        String p = PostgresSchema.validatePrefix(prefix).toLowerCase(Locale.ROOT);
        StringJoiner targets = new StringJoiner(",");
        for (String table : PostgresSchema.ALL_EVENT_TABLES) {
            targets.add("('" + p + table + "'," + (PostgresSchema.LARGE_EVENT_TABLES.contains(table) ? large : small) + "::bigint)");
        }
        // Keep the original job ID, schedule, disabled flag and unrelated config keys on restart.
        return "SELECT alter_job(j.job_id, config => jsonb_set(j.config, '{compress_after}', to_jsonb(w.seconds))) "
                + "FROM timescaledb_information.jobs j JOIN (VALUES " + targets + ") w(name,seconds) ON j.hypertable_name=w.name "
                + "WHERE j.hypertable_schema=current_schema() AND j.proc_name='policy_compression' "
                + "AND j.config ? 'compress_after' AND j.config->>'compress_after' IS DISTINCT FROM w.seconds::text";
    }
}
