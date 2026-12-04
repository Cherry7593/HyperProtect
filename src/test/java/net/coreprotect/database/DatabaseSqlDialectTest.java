package net.coreprotect.database;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class DatabaseSqlDialectTest {

    @Test
    void mysqlPassesSqlThroughUnchanged() {
        String sql = "SELECT time, user, wid FROM co_block WHERE user = ? ORDER BY rowid DESC";
        assertEquals(sql, DatabaseSqlDialect.rewrite(sql, DatabaseType.MYSQL));
    }

    @Test
    void postgresqlQuotesUnquotedUserIdentifierOnly() {
        String sql = "SELECT time, user, wid FROM co_user WHERE user = 1 AND message = 'user' AND \"user\" > 0 AND user_id = 2";
        String expected = "SELECT time, \"user\", wid FROM co_user WHERE \"user\" = 1 AND message = 'user' AND \"user\" > 0 AND user_id = 2";
        assertEquals(expected, DatabaseSqlDialect.rewrite(sql, DatabaseType.POSTGRESQL));
        assertEquals(expected, DatabaseSqlDialect.rewrite(sql, DatabaseType.POSTGRESQL_TIMESCALEDB));
    }

    @Test
    void postgresqlQuotesUserInInsertColumnListAndGroupBy() {
        String sql = "INSERT INTO co_block (time,user,wid,x,y,z) VALUES (?,?,?,?,?,?)";
        String expected = "INSERT INTO co_block (time,\"user\",wid,x,y,z) VALUES (?,?,?,?,?,?)";
        assertEquals(expected, DatabaseSqlDialect.rewrite(sql, DatabaseType.POSTGRESQL));

        String grouped = "SELECT user, type, COUNT(*) FROM co_block GROUP BY user, type ORDER BY user ASC";
        String expectedGrouped = "SELECT \"user\", type, COUNT(*) FROM co_block GROUP BY \"user\", type ORDER BY \"user\" ASC";
        assertEquals(expectedGrouped, DatabaseSqlDialect.rewrite(grouped, DatabaseType.POSTGRESQL_TIMESCALEDB));
    }
}
