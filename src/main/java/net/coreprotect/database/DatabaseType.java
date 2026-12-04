package net.coreprotect.database;

import java.util.Locale;

public enum DatabaseType {

    MYSQL("MySQL", "mysql"),
    POSTGRESQL("PostgreSQL", "postgresql"),
    POSTGRESQL_TIMESCALEDB("PostgreSQL + TimescaleDB", "timescaledb");

    private final String displayName;
    private final String configKey;

    DatabaseType(String displayName, String configKey) {
        this.displayName = displayName;
        this.configKey = configKey;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getConfigKey() {
        return configKey;
    }

    public String getUserColumn() {
        return isPostgreSQL() ? "\"user\"" : "user";
    }

    public boolean isMySQL() {
        return this == MYSQL;
    }

    public boolean isPostgreSQL() {
        return this == POSTGRESQL || this == POSTGRESQL_TIMESCALEDB;
    }

    public boolean isTimescaleDB() {
        return this == POSTGRESQL_TIMESCALEDB;
    }

    public static DatabaseType parse(String value, boolean legacyMySQL) {
        if (value == null) {
            if (legacyMySQL) {
                return MYSQL;
            }
            throw new IllegalArgumentException(
                    "Legacy embedded storage (SQLite) has been removed in HyperProtect. "
                            + "Please set 'database-type' to 'postgresql', 'timescaledb', or 'mysql' in config.yml.");
        }

        String normalized = value.trim();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Database engine cannot be empty. Supported values: mysql, postgresql, timescaledb.");
        }

        String key = normalized.toLowerCase(Locale.ROOT);
        switch (key) {
            case "mysql":
            case "mariadb":
                return MYSQL;
            case "postgresql":
            case "postgres":
            case "pg":
                return POSTGRESQL;
            case "timescaledb":
            case "pg-timescaledb":
            case "pg_timescaledb":
            case "postgresql-timescaledb":
            case "postgresql_timescaledb":
            case "tsdb":
                return POSTGRESQL_TIMESCALEDB;
            case "sqlite":
            case "duckdb":
            case "clickhouse":
                throw new IllegalArgumentException(
                        "Database engine '" + value + "' has been removed in HyperProtect. "
                                + "Supported engines are: mysql, postgresql (pg), timescaledb (pg-timescaledb).");
            default:
                throw new IllegalArgumentException(
                        "Unsupported database engine: '" + value + "'. "
                                + "Supported engines are: mysql, postgresql (pg), timescaledb (pg-timescaledb).");
        }
    }

}
