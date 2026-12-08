package net.coreprotect.services;

import static org.junit.jupiter.api.Assertions.*;
import java.io.*;
import java.nio.channels.ClosedByInterruptException;
import org.junit.jupiter.api.Test;

class AuditHttpRegressionTest {
    @Test void boundedResponseAndCancellation() throws Exception {
        byte[] data = new byte[HttpRequestClient.MAX_RESPONSE_BYTES + 1];
        try (var stream = HttpRequestClient.limitedStream(new ByteArrayInputStream(data), () -> false)) {
            assertEquals(data.length-1,stream.readNBytes(data.length-1).length);
            assertThrows(IOException.class, stream::read);
        }
        try (var stream = HttpRequestClient.limitedStream(new ByteArrayInputStream(data), () -> true)) {
            assertThrows(ClosedByInterruptException.class, stream::read);
        }
    }
}
