package net.coreprotect.bukkit;

import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.type.PointedDripstone;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.model.BlockGroup;

/**
 * Bukkit adapter implementation for Minecraft 26.4 (Deep Freeze).
 */
public class Bukkit_v26_4 extends Bukkit_v26_3 {

    private static final String ICICLE_NAME = "ICICLE";
    private static final String ICE_CRYSTAL_NAME = "ICE_CRYSTAL";
    private static final String BRITTLE_ICE_NAME = "BRITTLE_ICE";

    public Bukkit_v26_4() {
        initializeBlockGroups();
    }

    private void initializeBlockGroups() {
        // Speleothem-like hanging/standing ice spikes that break and fall when their support breaks.
        Material icicle = Material.getMaterial(ICICLE_NAME);
        if (icicle != null) {
            BlockGroup.TRACK_TOP_BOTTOM.add(icicle);
            BlockGroup.VERTICAL_TOP_BOTTOM.add(icicle);
            BlockGroup.NON_ATTACHABLE.add(icicle);
            BlockGroup.NATURAL_BLOCKS.add(icicle);
        }

        // 6-face directional crystal cluster emitting low light; breaks when its supporting face breaks.
        Material iceCrystal = Material.getMaterial(ICE_CRYSTAL_NAME);
        if (iceCrystal != null) {
            BlockGroup.TRACK_ANY.add(iceCrystal);
            BlockGroup.UPDATE_STATE.add(iceCrystal);
            BlockGroup.NON_ATTACHABLE.add(iceCrystal);
            BlockGroup.NATURAL_BLOCKS.add(iceCrystal);
        }

        // Natural fragile ice block in Ice Caves (also formed by water flowing onto blue ice).
        Material brittleIce = Material.getMaterial(BRITTLE_ICE_NAME);
        if (brittleIce != null) {
            BlockGroup.NATURAL_BLOCKS.add(brittleIce);
        }
    }

    @Override
    public boolean isAttached(Block block, Block scanBlock, BlockData blockData, int scanMin) {
        return isAttached(block, scanBlock, blockData, scanMin, ConfigHandler.isPaper);
    }

    boolean isAttached(Block block, Block scanBlock, BlockData blockData, int scanMin, boolean paper) {
        if (blockData == null || blockData.getMaterial() == null) {
            return super.isAttached(block, scanBlock, blockData, scanMin, paper);
        }

        String materialName = blockData.getMaterial().name();
        if (ICE_CRYSTAL_NAME.equals(materialName) && blockData instanceof Directional directional) {
            org.bukkit.block.BlockFace facing = directional.getFacing();
            return block != null && scanBlock != null && facing != null
                    && scanBlock.getRelative(facing.getOppositeFace()).getLocation().equals(block.getLocation());
        }

        if (!paper && ICICLE_NAME.equals(materialName) && !(blockData instanceof PointedDripstone)) {
            return Bukkit_v26_2.isVerticalDirectionAttached(block, scanBlock, blockData);
        }

        return super.isAttached(block, scanBlock, blockData, scanMin, paper);
    }

}
