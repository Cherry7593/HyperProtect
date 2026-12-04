package net.coreprotect.utility;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ErrorReporterTest {

    @Test
    void normalizeMessageRedactsCredentialsPgDetailsAndPii() {
        String raw = "Failed connecting to jdbc:postgresql://admin:supersecret@192.168.1.50:5432/hyperprotect "
                + "password=my_secret_pw api_key=abc123 "
                + "uuid=550e8400-e29b-41d4-a716-446655440000 "
                + "path=/srv/minecraft/plugins/HyperProtect/config.yml\n"
                + "DETAIL: Key (username)=(secret_user) already exists.";

        String sanitized = ErrorReporter.normalizeMessage(raw);
        assertFalse(sanitized.contains("supersecret"));
        assertFalse(sanitized.contains("my_secret_pw"));
        assertFalse(sanitized.contains("abc123"));
        assertFalse(sanitized.contains("192.168.1.50"));
        assertFalse(sanitized.contains("550e8400-e29b-41d4-a716-446655440000"));
        assertFalse(sanitized.contains("secret_user"));
        assertTrue(sanitized.contains("<uri>"));
        assertTrue(sanitized.contains("<redacted>"));
        assertTrue(sanitized.contains("<uuid>"));
        assertTrue(sanitized.contains("DETAIL: <redacted>"));
    }
}
