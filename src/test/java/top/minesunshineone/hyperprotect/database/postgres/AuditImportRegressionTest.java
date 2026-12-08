package top.minesunshineone.hyperprotect.database.postgres;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AuditImportRegressionTest {
    @Test void legacyCheckpointNeverAdoptsLiveTables(@TempDir Path dir) throws Exception {
        var file = Files.createFile(dir.resolve("checkpoint")).toFile();
        Connection pg = mock(Connection.class);
        assertThrows(IOException.class, () -> MysqlToPostgresMigrator.stagingPrefix(pg,file,new Properties(),"src",0));
        verifyNoInteractions(pg);
    }
    @Test void resumeRequiresSameSourceAndDatabaseMarker(@TempDir Path dir) throws Exception {
        var cp = new Properties(); cp.setProperty("import.id","fe561345-2254-4498-ac61-3df144646731"); cp.setProperty("source","src");
        Connection pg = mock(Connection.class); var file = dir.resolve("checkpoint").toFile();
        assertThrows(IOException.class, () -> MysqlToPostgresMigrator.stagingPrefix(pg,file,cp,"other",0));
        PreparedStatement ps = mock(PreparedStatement.class); ResultSet rows = mock(ResultSet.class);
        when(pg.prepareStatement(anyString())).thenReturn(ps); when(ps.executeQuery()).thenReturn(rows);
        assertThrows(SQLException.class, () -> MysqlToPostgresMigrator.stagingPrefix(pg,file,cp,"src",0));
        when(rows.next()).thenReturn(true);
        assertEquals("hpi_fe561345225444_",MysqlToPostgresMigrator.stagingPrefix(pg,file,cp,"src",0));
    }
}
