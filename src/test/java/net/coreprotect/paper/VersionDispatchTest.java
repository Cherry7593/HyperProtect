package net.coreprotect.paper;

import static org.junit.jupiter.api.Assertions.*;

import net.coreprotect.utility.MinecraftVersion;
import org.junit.jupiter.api.Test;

class VersionDispatchTest {
    @Test
    void adaptersFollowApiAvailabilityNotLexicalVersionOrder() {
        for (int patch = 0; patch <= 11; patch++) {
            var version = MinecraftVersion.parse("1.21." + patch + "-R0.1-SNAPSHOT");
            assertEquals(patch, version.patch());
            assertEquals(patch < 11 ? PaperHandler.class : Paper_v1_21_11.class,
                    PaperAdapter.resolveAdapter(true, version.toAdapterVersion()).getClass());
        }
        Class<?>[] expected = {Paper_v26_0.class, Paper_v26_1.class, Paper_v26_2.class, Paper_v26_2.class, Paper_v26_4.class};
        for (int minor = 0; minor < expected.length; minor++) {
            var version = MinecraftVersion.parse("26." + minor + ".build.243-stable");
            assertEquals(MinecraftVersion.of(26, minor), version);
            assertEquals(expected[minor], PaperAdapter.resolveAdapter(true, version.toAdapterVersion()).getClass());
        }
        // Verify Folia / Paper / custom fork (e.g. Shiroha) 26.3 & 26.4 version strings parse cleanly
        assertEquals(MinecraftVersion.of(26, 3), MinecraftVersion.parse("26.3.local-SNAPSHOT"));
        for (String raw : new String[] { "26.4", "26.4-rc-1", "26.4-pre-3", "26.4-R0.1-SNAPSHOT", "26.4.build.1-alpha", "26.4.local-SNAPSHOT" }) {
            var version = MinecraftVersion.parse(raw);
            assertEquals(MinecraftVersion.of(26, 4), version, "Failed parsing " + raw);
            assertEquals(PaperAdapter.PAPER_V26_4, version.toAdapterVersion());
            assertEquals(Paper_v26_4.class, PaperAdapter.resolveAdapter(true, version.toAdapterVersion()).getClass());
        }
        assertEquals(MinecraftVersion.of(1, 21), MinecraftVersion.parse("1.21"));
        assertTrue(MinecraftVersion.parse("1.invalid21").isUnknown());
        assertTrue(MinecraftVersion.parse("1.21.9999999999999999").isUnknown());
    }

    @Test
    void paper264SpeleothemAndIcicleFallbackAttachment() {
        Paper_v26_4 adapter = new Paper_v26_4();
        org.bukkit.World world = org.mockito.Mockito.mock(org.bukkit.World.class);
        org.bukkit.Location supportLoc = new org.bukkit.Location(world, 10, 65, 20);
        org.bukkit.Location otherLoc = new org.bukkit.Location(world, 10, 63, 20);
        org.bukkit.block.Block supportBlock = org.mockito.Mockito.mock(org.bukkit.block.Block.class);
        org.bukkit.block.Block scanBlock = org.mockito.Mockito.mock(org.bukkit.block.Block.class);
        org.mockito.Mockito.when(supportBlock.getLocation()).thenReturn(supportLoc);

        org.bukkit.block.Block aboveBlock = org.mockito.Mockito.mock(org.bukkit.block.Block.class);
        org.mockito.Mockito.when(aboveBlock.getLocation()).thenReturn(supportLoc);
        org.bukkit.block.Block belowBlock = org.mockito.Mockito.mock(org.bukkit.block.Block.class);
        org.mockito.Mockito.when(belowBlock.getLocation()).thenReturn(otherLoc);
        org.mockito.Mockito.when(scanBlock.getRelative(org.bukkit.block.BlockFace.UP)).thenReturn(aboveBlock);
        org.mockito.Mockito.when(scanBlock.getRelative(org.bukkit.block.BlockFace.DOWN)).thenReturn(belowBlock);

        // Speleothem hanging downward is attached to the block above it
        org.bukkit.block.data.type.Speleothem speleothem = org.mockito.Mockito.mock(org.bukkit.block.data.type.Speleothem.class);
        org.mockito.Mockito.when(speleothem.getVerticalDirection()).thenReturn(org.bukkit.block.BlockFace.DOWN);
        assertTrue(adapter.isAttached(supportBlock, scanBlock, speleothem, 6));

        org.mockito.Mockito.when(speleothem.getVerticalDirection()).thenReturn(org.bukkit.block.BlockFace.UP);
        assertFalse(adapter.isAttached(supportBlock, scanBlock, speleothem, 6));
    }
}
