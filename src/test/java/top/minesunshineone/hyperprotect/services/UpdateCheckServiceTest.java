package top.minesunshineone.hyperprotect.services;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.coreprotect.services.UpdateCheckService;

class UpdateCheckServiceTest {

    @Test
    void defaultEndpointsPointToModrinth() {
        assertEquals("https://api.modrinth.com/v2/project/6QK7S0oH/version", UpdateCheckService.DEFAULT_UPDATE_URL);
        assertEquals("https://modrinth.com/plugin/hyperprotect", UpdateCheckService.MODRINTH_PROJECT_URL);
        assertFalse(UpdateCheckService.DEFAULT_UPDATE_URL.contains("coreprotect.net"));
        assertTrue(UpdateCheckService.DEFAULT_EDGE_URL.isEmpty());
    }

    @Test
    void parsesHighestListedReleaseVersionFromModrinthJson() {
        String modrinthResponse = """
                [
                  {
                    "version_number": "26.12.3-beta.1",
                    "version_type": "beta",
                    "status": "listed"
                  },
                  {
                    "version_number": "26.12.1",
                    "version_type": "release",
                    "status": "listed"
                  },
                  {
                    "version_number": "26.12.2",
                    "version_type": "release",
                    "status": "listed"
                  },
                  {
                    "version_number": "27.0.0",
                    "version_type": "release",
                    "status": "archived"
                  }
                ]
                """;
        assertEquals("26.12.2", UpdateCheckService.parseRemoteVersion(modrinthResponse));
    }

    @Test
    void supportsPlainTextVersionFallbackAndRejectsInvalidPayloads() {
        assertEquals("26.12.5", UpdateCheckService.parseRemoteVersion("v26.12.5"));
        assertEquals("26.12.5", UpdateCheckService.parseRemoteVersion("26.12.5-hyperprotect"));
        assertNull(UpdateCheckService.parseRemoteVersion("[]"));
        assertNull(UpdateCheckService.parseRemoteVersion("[{\"version_number\":\"26.12.9\",\"version_type\":\"alpha\"}]"));
        assertNull(UpdateCheckService.parseRemoteVersion("<html>502 Bad Gateway</html>"));
    }
}
