package net.coreprotect.listener.entity;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Snowman;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.EntityBlockFormEvent;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;

public final class EntityBlockFormListener implements Listener {

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    protected void onEntityBlockForm(EntityBlockFormEvent event) {
        if (event.isCancelled()) {
            return;
        }
        Block block = event.getBlock();
        World world = block.getWorld();
        Config config = Config.getConfig(world);
        if (!config.BLOCK_PLACE) {
            return;
        }

        Entity entity = event.getEntity();
        BlockState newState = event.getNewState();
        if (entity instanceof Player) {
            // Frost Walker (FROSTED_ICE) or other player-caused block formation
            if (newState.getType() == Material.FROSTED_ICE && FarmControlConfig.active().isFrostWalker()) {
                Queue.queueBlockPlace(entity.getName(), block.getState(), block.getType(), block.getState(),
                        newState.getType(), -1, 0, newState.getBlockData().getAsString());
            }
            return;
        }

        // Fix B7: Snowman trail formation must respect both ENTITY_CHANGE and BLOCK_PLACE plus snowman-snow toggle
        if (!config.ENTITY_CHANGE) {
            return;
        }
        if (!(entity instanceof Snowman)) {
            return;
        }
        if (!FarmControlConfig.active().isSnowmanSnow()) {
            return;
        }

        if (FarmControlEngine.active().evaluateBlockEvent(
                FarmControlConfig.RuleId.MOB_FARMING, "#snowman", world,
                block.getX(), block.getY(), block.getZ(), newState.getType()) != FarmControlEngine.Decision.ALLOW) {
            return;
        }

        Queue.queueBlockPlace("#snowman", block.getState(), block.getType(), null, newState.getType(), -1, 0, newState.getBlockData().getAsString());
    }
}
