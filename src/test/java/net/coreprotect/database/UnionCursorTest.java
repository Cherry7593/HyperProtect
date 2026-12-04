package net.coreprotect.database;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import net.coreprotect.model.lookup.LookupCursor;
import org.junit.jupiter.api.Test;

class UnionCursorTest {
    @Test
    void everyArmSkipsExactlyTheRowsAlreadySeenBeforeItsLimit() {
        LookupCursor cursor = new LookupCursor(2, 10, 123L, 1, 41L, true);
        for (DatabaseType type : List.of(DatabaseType.MYSQL, DatabaseType.POSTGRESQL, DatabaseType.POSTGRESQL_TIMESCALEDB)) {
            for (int arm = 0; arm <= 2; arm++) {
                var sql = new LookupRaw.SqlBuilder();
                LookupRaw.appendUnionArmCursor(sql, arm, "rowid", cursor, type);
                assertEquals(arm == 0 ? "time <= ?" : arm == 2 ? "time < ?" : type.isMySQL()
                        ? "(time < ? OR (time = ? AND rowid < ?))" : "(time, rowid) < (?, ?)", sql.rawSql());
                assertEquals(arm != 1 ? List.of(123L) : type.isMySQL() ? List.of(123L, 123L, 41L) : List.of(123L, 41L), sql.rawParams());
            }
        }
    }
}
