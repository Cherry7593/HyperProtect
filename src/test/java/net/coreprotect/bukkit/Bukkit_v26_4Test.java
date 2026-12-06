package net.coreprotect.bukkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.junit.jupiter.api.Test;

import net.coreprotect.config.ConfigHandler;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.utility.MinecraftVersion;

class Bukkit_v26_4Test {

    @Test
    void bukkitAdapterDispatches264AndLatestVersionAccepts264() {
        assertEquals(260400, BukkitAdapter.BUKKIT_V26_4);
        assertEquals(Bukkit_v26_4.class, BukkitAdapter.resolveAdapter(BukkitAdapter.BUKKIT_V26_4).getClass());
        assertEquals(Bukkit_v26_3.class, BukkitAdapter.resolveAdapter(BukkitAdapter.BUKKIT_V26_3).getClass());
        assertEquals(Bukkit_v26_2.class, BukkitAdapter.resolveAdapter(BukkitAdapter.BUKKIT_V26_2).getClass());

        MinecraftVersion latest = MinecraftVersion.parse(ConfigHandler.LATEST_VERSION);
        assertTrue(MinecraftVersion.parse("26.4").compareTo(latest) <= 0);
        assertTrue(MinecraftVersion.parse("26.4-rc-1").compareTo(latest) <= 0);
        assertTrue(MinecraftVersion.parse("26.4.build.1-stable").compareTo(latest) <= 0);
    }

    @Test
    void missingBlockDataFallsBackWithoutReenteringThe264Adapter() {
        var adapter = new Bukkit_v26_4();
        for (boolean paper : new boolean[] {false, true}) {
            assertTrue(adapter.isAttached(null, null, null, 0, paper));
            assertTrue(adapter.isAttached(null, null, mock(BlockData.class), 0, paper));
        }
    }

    @Test
    void verticalDirectionHelperMatchesHangingAndStandingSpikes() {
        World world = mock(World.class);
        Location ceilingLoc = new Location(world, 0, 70, 0);
        Location floorLoc = new Location(world, 0, 68, 0);

        Block ceiling = mock(Block.class);
        when(ceiling.getLocation()).thenReturn(ceilingLoc);
        Block floor = mock(Block.class);
        when(floor.getLocation()).thenReturn(floorLoc);

        Block spike = mock(Block.class);
        when(spike.getRelative(BlockFace.UP)).thenReturn(ceiling);
        when(spike.getRelative(BlockFace.DOWN)).thenReturn(floor);

        BlockData hanging = mock(BlockData.class);
        when(hanging.getAsString()).thenReturn("minecraft:icicle[thickness=tip,vertical_direction=down,waterlogged=false]");
        assertTrue(Bukkit_v26_2.isVerticalDirectionAttached(ceiling, spike, hanging));
        assertFalse(Bukkit_v26_2.isVerticalDirectionAttached(floor, spike, hanging));

        BlockData standing = mock(BlockData.class);
        when(standing.getAsString()).thenReturn("minecraft:icicle[thickness=base,vertical_direction=up,waterlogged=false]");
        assertTrue(Bukkit_v26_2.isVerticalDirectionAttached(floor, spike, standing));
        assertFalse(Bukkit_v26_2.isVerticalDirectionAttached(ceiling, spike, standing));
    }

    @Test
    void minecraft264MobClassificationAndZhCnLocalizationPresent() {
        assertEquals(FarmControlEngine.MobFarmCategory.GENERIC_MOB, FarmControlEngine.classifyMobFarmCategory("FROSTBITE"));

        assertEquals("脆冰", LocalizedNames.getMaterialChineseName("brittle_ice"));
        assertEquals("冰锥", LocalizedNames.getMaterialChineseName("icicle"));
        assertEquals("冰晶", LocalizedNames.getMaterialChineseName("ice_crystal"));
        assertEquals("方解石柱", LocalizedNames.getMaterialChineseName("calcite_pillar"));
        assertEquals("雕纹灵魂页岩", LocalizedNames.getMaterialChineseName("chiseled_soulshale"));
        assertEquals("浮冰砖", LocalizedNames.getMaterialChineseName("packed_ice_bricks"));
        assertEquals("雪砖", LocalizedNames.getMaterialChineseName("snow_bricks"));
        assertEquals("音乐唱片", LocalizedNames.getMaterialChineseName("music_disc_flurry"));
        assertEquals("冻尸", LocalizedNames.getEntityChineseName("frostbite"));
        assertEquals("冰球", LocalizedNames.getEntityChineseName("ice_ball"));
    }

}
