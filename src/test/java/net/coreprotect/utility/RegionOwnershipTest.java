package net.coreprotect.utility;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

class RegionOwnershipTest {
    @Test
    void negativeBlockCoordinatesUseSignedChunkCoordinatesOnFolia() {
        World world = mock(World.class);
        try (var server = mockStatic(Bukkit.class)) {
            server.when(() -> Bukkit.isOwnedByCurrentRegion(world, -1, -2)).thenReturn(true);
            assertTrue(WorldUtils.ownsBlock(world, -1, -17, true));
            assertFalse(WorldUtils.ownsBlock(world, 0, -17, true));
            assertTrue(WorldUtils.ownsBlock(world, 0, -17, false));
        }
    }
}
