package net.coreprotect.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import net.coreprotect.config.ConfigHandler;

class DatabaseTypeTest {

    @Test
    void parseSupportedEngines() {
        assertEquals(DatabaseType.MYSQL, DatabaseType.parse("mysql", false));
        assertEquals(DatabaseType.MYSQL, DatabaseType.parse("MariaDB", false));
        assertEquals(DatabaseType.MYSQL, DatabaseType.parse(null, true));

        assertEquals(DatabaseType.POSTGRESQL, DatabaseType.parse("postgresql", false));
        assertEquals(DatabaseType.POSTGRESQL, DatabaseType.parse("postgres", false));
        assertEquals(DatabaseType.POSTGRESQL, DatabaseType.parse("PG", false));

        assertEquals(DatabaseType.POSTGRESQL_TIMESCALEDB, DatabaseType.parse("timescaledb", false));
        assertEquals(DatabaseType.POSTGRESQL_TIMESCALEDB, DatabaseType.parse("pg-timescaledb", false));
        assertEquals(DatabaseType.POSTGRESQL_TIMESCALEDB, DatabaseType.parse("postgresql_timescaledb", false));
        assertEquals(DatabaseType.POSTGRESQL_TIMESCALEDB, DatabaseType.parse("tsdb", false));
    }

    @ParameterizedTest
    @ValueSource(strings = { "sqlite", "SQLite", "duckdb", "DuckDB", "clickhouse", "ClickHouse", "", "   ", "oracle" })
    void parseRejectsRemovedOrUnknownEngines(String engine) {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> DatabaseType.parse(engine, false));
        assertFalse(ex.getMessage().isBlank());
    }

    @Test
    void parseRejectsNullWithoutLegacyMySql() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> DatabaseType.parse(null, false));
        assertTrue(ex.getMessage().contains("SQLite"));
    }

    @Test
    void dialectPropertiesAndConfigKeys() {
        assertTrue(DatabaseType.MYSQL.isMySQL());
        assertFalse(DatabaseType.MYSQL.isPostgreSQL());
        assertFalse(DatabaseType.MYSQL.isTimescaleDB());
        assertEquals("user", DatabaseType.MYSQL.getUserColumn());
        assertEquals("mysql", DatabaseType.MYSQL.getConfigKey());

        assertFalse(DatabaseType.POSTGRESQL.isMySQL());
        assertTrue(DatabaseType.POSTGRESQL.isPostgreSQL());
        assertFalse(DatabaseType.POSTGRESQL.isTimescaleDB());
        assertEquals("\"user\"", DatabaseType.POSTGRESQL.getUserColumn());
        assertEquals("postgresql", DatabaseType.POSTGRESQL.getConfigKey());

        assertFalse(DatabaseType.POSTGRESQL_TIMESCALEDB.isMySQL());
        assertTrue(DatabaseType.POSTGRESQL_TIMESCALEDB.isPostgreSQL());
        assertTrue(DatabaseType.POSTGRESQL_TIMESCALEDB.isTimescaleDB());
        assertEquals("\"user\"", DatabaseType.POSTGRESQL_TIMESCALEDB.getUserColumn());
        assertEquals("timescaledb", DatabaseType.POSTGRESQL_TIMESCALEDB.getConfigKey());
    }

    @Test
    void jdbcUrlFormattingAndValidation() {
        assertEquals("jdbc:postgresql://127.0.0.1:5432/hyperprotect",
                ConfigHandler.postgresJdbcUrl("127.0.0.1", 5432, "hyperprotect"));
        assertEquals("jdbc:postgresql://[::1]:5432/hyperprotect",
                ConfigHandler.postgresJdbcUrl("::1", 5432, "hyperprotect"));
        assertThrows(IllegalArgumentException.class, () -> ConfigHandler.postgresJdbcUrl("127.0.0.1", 0, "hyperprotect"));
        assertThrows(IllegalArgumentException.class, () -> ConfigHandler.postgresJdbcUrl("127.0.0.1", 5432, ""));

        assertEquals("jdbc:mysql://localhost:3306/coreprotect",
                ConfigHandler.mysqlJdbcUrl("localhost", 3306, "coreprotect"));
    }
}
