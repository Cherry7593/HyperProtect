package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;

class MysqlToPostgresMigratorYClampTest {

    @Test
    void readClampedYHandlesOutOfRangeLegacyCoordinates() throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getShort(6)).thenThrow(new SQLException("outside valid range for SHORT", "22003"));
        when(rs.getLong(6)).thenReturn(188946L, -50000L, 64L);

        assertEquals(Short.MAX_VALUE, MysqlToPostgresMigrator.readClampedY(rs, 6));
        assertEquals(Short.MIN_VALUE, MysqlToPostgresMigrator.readClampedY(rs, 6));
        assertEquals((short) 64, MysqlToPostgresMigrator.readClampedY(rs, 6));
    }
}
