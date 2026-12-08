package net.coreprotect.utility.serialize;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import net.coreprotect.api.LookupOptions;
import net.coreprotect.database.LookupRaw;
import net.coreprotect.command.parser.MessageFilterParser;
import net.coreprotect.database.DatabaseType;

class AuditCodecRegressionTest {
    @Test void expandedAndStoredBudgetsAreIndependent() {
        byte[] raw = new byte[300_000]; Arrays.fill(raw,(byte)88);
        byte[] stored = BinaryCodecSupport.compressIfBeneficial(raw);
        assertTrue(stored.length < BinaryCodecSupport.MAX_ENCODED_LENGTH);
        assertArrayEquals(raw,BinaryCodecSupport.decompress(stored));
        assertEquals("a\ufffdb",BinaryCodecSupport.sanitizeMetadataText("a\ud800b"));
        assertThrows(IllegalArgumentException.class, () -> BinaryCodecSupport.compress(new byte[BinaryCodecSupport.MAX_RAW_LENGTH+1]));
    }
    @Test void commandAndApiUseDistinctFilterContracts() {
        assertTrue(MessageFilterParser.parse(new String[]{"lookup","f:*a*"}).hasInvalidLength());
        assertFalse(MessageFilterParser.parse(new String[]{"lookup","f:*abc*"}).hasInvalidLength());
        for (String table : List.of("chat","sign")) {
            var bindings=new ArrayList<String>();
            LookupRaw.appendMessageFilters("",List.of("*abc*"),List.of(),table,bindings,DatabaseType.POSTGRESQL,false);
            assertFalse(bindings.isEmpty()); assertTrue(bindings.stream().allMatch("*abc*%"::equals));
        }
        assertThrows(IllegalArgumentException.class, () -> LookupOptions.builder().limit(LookupRaw.MAX_OFFSET_ROWS+1,1));
    }
}
