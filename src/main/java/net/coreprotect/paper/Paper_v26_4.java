package net.coreprotect.paper;

import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Speleothem;

import net.coreprotect.bukkit.Bukkit_v26_2;

/**
 * Paper / Folia adapter implementation for Minecraft 26.4 (Deep Freeze).
 */
public class Paper_v26_4 extends Paper_v26_2 {

    private static final String ICICLE_NAME = "ICICLE";

    @Override
    public boolean isAttached(Block block, Block scanBlock, BlockData blockData, int scanMin) {
        if (blockData instanceof Speleothem) {
            return super.isAttached(block, scanBlock, blockData, scanMin);
        }
        if (blockData != null && blockData.getMaterial() != null && ICICLE_NAME.equals(blockData.getMaterial().name())) {
            return Bukkit_v26_2.isVerticalDirectionAttached(block, scanBlock, blockData);
        }

        return super.isAttached(block, scanBlock, blockData, scanMin);
    }

}
