package net.coreprotect.listener.block;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.FaceAttachable;
import org.bukkit.block.data.MultipleFacing;
import org.bukkit.block.data.Rail;
import org.bukkit.block.data.Rail.Shape;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.Bell;
import org.bukkit.block.data.type.Lantern;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.CoreProtect;
import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.Database;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.model.SignState;
import net.coreprotect.model.action.SignActions;
import net.coreprotect.paper.PaperAdapter;
import net.coreprotect.thread.CacheHandler;
import net.coreprotect.thread.Scheduler;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.WorldUtils;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.ItemUtils;

public final class BlockBreakListener extends Queue implements Listener {

    static boolean isAttached(Block block, Block scanBlock, int scanMin) {
        return isAttached(block, scanBlock, scanBlock.getBlockData(), scanMin, null, false);
    }

    static boolean isAttached(Block block, Block scanBlock, int scanMin, Set<Block> recordedBlocks, boolean confirmMultiface) {
        return isAttached(block, scanBlock, scanBlock.getBlockData(), scanMin, recordedBlocks, confirmMultiface);
    }

    static boolean isAttached(Block block, Block scanBlock, BlockData blockData, int scanMin) {
        return isAttached(block, scanBlock, blockData, scanMin, null, false);
    }

    static boolean isAttached(Block block, Block scanBlock, BlockData blockData, int scanMin, Set<Block> recordedBlocks, boolean confirmMultiface) {
        if (blockData instanceof Bell) {
            Bell bell = (Bell) blockData;
            switch (bell.getAttachment()) {
                case SINGLE_WALL:
                    return scanMin < BlockUtil.TOP && scanBlock.getRelative(bell.getFacing()).getLocation().equals(block.getLocation());
                case FLOOR:
                    return scanMin == BlockUtil.TOP;
                case CEILING:
                    return scanMin == BlockUtil.BOTTOM;
                default:
                    return false;
            }
        }
        if (blockData instanceof Rail && scanMin < BlockUtil.TOP) {
            Shape shape = ((Rail) blockData).getShape();
            return (scanMin == 1 && shape == Shape.ASCENDING_WEST)
                    || (scanMin == 2 && shape == Shape.ASCENDING_EAST)
                    || (scanMin == 3 && shape == Shape.ASCENDING_NORTH)
                    || (scanMin == 4 && shape == Shape.ASCENDING_SOUTH);
        }
        if (blockData instanceof Directional && !(blockData instanceof Bisected || blockData instanceof FaceAttachable) && scanMin < BlockUtil.TOP) {
            Directional directional = (Directional) blockData;
            BlockFace blockFace = directional.getFacing();
            if (blockData instanceof Bed) {
                if (block.getType() != scanBlock.getType()) {
                    return false;
                }
                blockFace = ((Bed) blockData).getPart() == Bed.Part.FOOT ? blockFace.getOppositeFace() : blockFace;
            }
            return scanBlock.getRelative(blockFace.getOppositeFace()).getLocation().equals(block.getLocation());
        }
        else if (blockData instanceof MultipleFacing) {
            MultipleFacing multipleFacing = (MultipleFacing) blockData;
            Set<BlockFace> faces = multipleFacing.getFaces();
            if (confirmMultiface && BlockGroup.MULTIFACE.contains(scanBlock.getType())) {
                if (faces.isEmpty()) {
                    return false;
                }
                for (BlockFace blockFace : faces) {
                    Block attachedTo = scanBlock.getRelative(blockFace);
                    if (!attachedTo.getLocation().equals(block.getLocation())
                            && (recordedBlocks == null || !recordedBlocks.contains(attachedTo))) {
                        return false;
                    }
                }
                return true;
            }
            for (BlockFace blockFace : faces) {
                boolean adjacent = scanBlock.getRelative(blockFace).getLocation().equals(block.getLocation());
                if (adjacent) {
                    return true;
                }
            }

            return false;
        }
        else if (blockData instanceof Lantern) {
            boolean scan = false;
            switch (scanMin) {
                case BlockUtil.TOP:
                    scan = !((Lantern) blockData).isHanging();
                    break;
                case BlockUtil.BOTTOM:
                    scan = ((Lantern) blockData).isHanging();
                    break;
                default:
                    break;
            }

            return scan;
        }
        else if (!BukkitAdapter.ADAPTER.isAttached(block, scanBlock, blockData, scanMin)
                || !PaperAdapter.ADAPTER.isAttached(block, scanBlock, blockData, scanMin)) {
            return false;
        }

        return true;
    }

    private static boolean isPiston(Material type) {
        return type == Material.PISTON || type == Material.STICKY_PISTON;
    }

    public static void processBlockBreak(Player player, String user, Block block, boolean logBreak, int skipScan) {
        processBlockBreak(player, user, block, logBreak, skipScan, null);
    }

    static void processBlockBreak(Player player, String user, Block block, boolean logBreak, int skipScan, Set<Block> recordedBlocks) {
        CoreProtect plugin = CoreProtect.getInstance();
        List<PendingAdjacentBreak> pendingAdjacent = plugin != null ? new ArrayList<>() : null;
        processBlockBreak(player, user, block, logBreak, skipScan, recordedBlocks, pendingAdjacent, true);
        if (pendingAdjacent != null && !pendingAdjacent.isEmpty()) {
            scheduleAdjacentBreakVerification(plugin, pendingAdjacent);
        }
    }

    private static final int[] SCAN_DX = { 1, -1, 0, 0, 0, 0 };
    private static final int[] SCAN_DY = { 0, 0, 0, 0, 1, -1 };
    private static final int[] SCAN_DZ = { 0, 0, 1, -1, 0, 0 };

    static void processBlockBreak(Player player, String user, Block block, boolean logBreak, int skipScan, Set<Block> recordedBlocks, List<PendingAdjacentBreak> pendingAdjacent, boolean isRoot) {
        Material type = block.getType();
        World world = block.getWorld();
        int x = block.getX();
        int y = block.getY();
        int z = block.getZ();

        int scanMin = 1;
        int scanMax = 8;
        if (!Config.getConfig(world).NATURAL_BREAK) {
            scanMin = 7;
        }
        if (!logBreak) { // log base block breakage
            scanMax = 7;
        }
        while (scanMin < scanMax) {
            Block blockLog = block;
            boolean log = true;

            if (scanMin == skipScan) {
                scanMin++;
                continue;
            }

            if (scanMin < 7) {
                int idx = scanMin - 1;
                int sx = x + SCAN_DX[idx];
                int sy = y + SCAN_DY[idx];
                int sz = z + SCAN_DZ[idx];
                if (sy < world.getMinHeight() || sy >= world.getMaxHeight() || !WorldUtils.ownsBlock(world, sx, sz)) {
                    scanMin++;
                    continue;
                }
                Block scanBlock = world.getBlockAt(sx, sy, sz);
                if (recordedBlocks != null && recordedBlocks.contains(scanBlock)) {
                    scanMin++;
                    continue;
                }
                Material scanType = scanBlock.getType();
                if (scanType == Material.SCAFFOLDING) {
                    if (scanMin == BlockUtil.TOP || (type == Material.SCAFFOLDING && scanMin < BlockUtil.TOP)) {
                        BlockFadeListener.trackScaffoldingBreak(user, world, sx, sy, sz);
                    }
                    scanMin++;
                    continue;
                }
                if (scanMin == BlockUtil.TOP && (scanType.hasGravity() || BukkitAdapter.ADAPTER.isSuspiciousBlock(scanType)) && Config.getConfig(world).BLOCK_MOVEMENT) {
                    seedGravityFallAttribution(user, world, x, z, y + 1, scanType);
                }
                if (BlockGroup.TRACK_ANY.contains(scanType)) {
                    log = scanType == Material.PISTON_HEAD ? isPiston(type) : isAttached(block, scanBlock, scanMin, recordedBlocks, true);
                }
                else if (scanMin < BlockUtil.TOP) {
                    log = BlockGroup.TRACK_SIDE.contains(scanType) && isAttached(block, scanBlock, scanMin, recordedBlocks, true);
                }
                else if (BlockUtil.verticalBreakScan(player, user, block, scanBlock, scanType, scanMin, recordedBlocks, pendingAdjacent)) {
                    log = false;
                }
                else {
                    Set<Material> tracked = scanMin == BlockUtil.TOP ? BlockGroup.TRACK_TOP : BlockGroup.TRACK_BOTTOM;
                    log = (tracked.contains(scanType) || BlockGroup.TRACK_TOP_BOTTOM.contains(scanType)) && isAttached(block, scanBlock, scanMin, recordedBlocks, true);
                }
                if (!log && type == Material.PISTON_HEAD && isPiston(scanType)) {
                    log = true;
                }
                if (log) {
                    blockLog = scanBlock;
                    if (recordedBlocks != null) {
                        recordedBlocks.add(blockLog);
                    }
                }
            }

            if (!log) {
                scanMin++;
                continue;
            }

            Material blockType = blockLog.getType();
            BlockState blockState = blockLog.getState();
            SignState signState = null;
            if (blockState instanceof Sign && Config.getConfig(world).SIGN_TEXT) {
                try {
                    signState = SignState.capture((Sign) blockState);
                }
                catch (Exception e) {
                    ErrorReporter.report(e);
                }
            }

            boolean iceBreak = false;
            if (player != null && BlockUtils.iceBreakCheck(blockState, user, blockType)) {
                ItemStack handItem = player.getInventory().getItemInMainHand();
                if (!(player.getGameMode().equals(GameMode.CREATIVE)) && !(handItem != null && handItem.containsEnchantment(Enchantment.SILK_TOUCH))) {
                    iceBreak = true;
                }
            }

            BlockData blockDataB1 = blockState.getBlockData();
            boolean waterlogged = blockDataB1 instanceof Waterlogged && ((Waterlogged) blockDataB1).isWaterlogged();
            String customBlockState = CraftEngineBridge.getCustomBlockStateString(blockLog);
            String blockDataString = customBlockState != null ? customBlockState : blockDataB1.getAsString();
            Material logBlockType = customBlockState != null ? null : blockType;

            if (pendingAdjacent != null && (!isRoot || scanMin < 7)) {
                ItemStack[] containerContents = customBlockState != null
                        ? CraftEngineBridge.getCustomBlockStorageContents(blockLog)
                        : (BlockGroup.CONTAINERS.contains(blockType) ? ItemUtils.getContainerContents(blockType, blockLog, blockLog.getLocation()) : null);
                pendingAdjacent.add(new PendingAdjacentBreak(user, blockLog, blockState, logBlockType, blockDataString, type, scanMin, signState, containerContents, iceBreak, waterlogged, customBlockState != null));
            }
            else {
                if (signState != null) {
                    Queue.queueSignText(user, blockState.getLocation(), SignActions.BREAK, signState, true, 5);
                }
                if (customBlockState != null) {
                    if (Config.getConfig(world).CONTAINER_TRANSACTIONS) {
                        ItemStack[] ceContents = CraftEngineBridge.getCustomBlockStorageContents(blockLog);
                        if (hasNonEmptyItem(ceContents)) {
                            InventoryChangeListener.queueContainerBreak(user, blockLog.getLocation(), Material.CHEST, ceContents);
                        }
                    }
                }
                else {
                    Database.containerBreakCheck(user, blockType, blockLog, null, blockLog.getLocation());
                }
                Queue.queueBlockBreak(user, blockState, logBlockType, blockDataString, type, 0, scanMin);
                if (iceBreak) {
                    Queue.queueBlockPlaceValidate(user, blockState, blockLog, null, Material.WATER, -1, 0, null, 0);
                }
                if (waterlogged) {
                    Queue.queueBlockPlace(user, blockState, blockType, null, Material.WATER, -1, 0, null);
                }
            }

            scanMin++;
        }
    }

    private static void scheduleAdjacentBreakVerification(CoreProtect plugin, List<PendingAdjacentBreak> pendingAdjacent) {
        Map<Long, List<PendingAdjacentBreak>> byChunk = new LinkedHashMap<>();
        for (PendingAdjacentBreak candidate : pendingAdjacent) {
            long chunkKey = ((long) (candidate.block.getX() >> 4) << 32) | (candidate.block.getZ() >> 4 & 0xFFFFFFFFL);
            byChunk.computeIfAbsent(chunkKey, unused -> new ArrayList<>()).add(candidate);
        }
        for (List<PendingAdjacentBreak> group : byChunk.values()) {
            Location regionLocation = group.get(0).block.getLocation();
            Scheduler.runTask(plugin, () -> {
                for (PendingAdjacentBreak candidate : group) {
                    try {
                        boolean broken = candidate.customBlock
                                ? !Objects.equals(CraftEngineBridge.getCustomBlockStateString(candidate.block), candidate.blockData)
                                : !Objects.equals(candidate.block.getType(), candidate.type);
                        if (broken) {
                            logConfirmedBreak(candidate);
                        }
                    }
                    catch (Exception e) {
                        ErrorReporter.report(e);
                    }
                }
            }, regionLocation);
        }
    }

    private static void logConfirmedBreak(PendingAdjacentBreak candidate) {
        if (candidate.signState != null) {
            Queue.queueSignText(candidate.user, candidate.blockState.getLocation(), SignActions.BREAK, candidate.signState, true, 5);
        }
        if (candidate.containerContents != null) {
            if (candidate.type == null) {
                if (hasNonEmptyItem(candidate.containerContents)) {
                    InventoryChangeListener.queueContainerBreak(candidate.user, candidate.block.getLocation(), Material.CHEST, candidate.containerContents);
                }
            }
            else {
                Database.containerBreakCheck(candidate.user, candidate.type, candidate.block, candidate.containerContents, candidate.block.getLocation());
            }
        }
        Queue.queueBlockBreak(candidate.user, candidate.blockState, candidate.type, candidate.blockData, candidate.breakType, 0, candidate.scanMin);
        if (candidate.iceBreak) {
            Queue.queueBlockPlaceValidate(candidate.user, candidate.blockState, candidate.block, null, Material.WATER, -1, 0, null, 0);
        }
        if (candidate.waterlogged) {
            Queue.queueBlockPlace(candidate.user, candidate.blockState, candidate.type, null, Material.WATER, -1, 0, null);
        }
    }

    private static boolean hasNonEmptyItem(ItemStack[] items) {
        if (items == null) {
            return false;
        }
        for (ItemStack item : items) {
            if (item != null && !BlockUtils.isAir(item.getType()) && item.getAmount() > 0) {
                return true;
            }
        }
        return false;
    }

    static final class PendingAdjacentBreak {
        final String user;
        final Block block;
        final BlockState blockState;
        final Material type;
        final String blockData;
        final Material breakType;
        final int scanMin;
        final SignState signState;
        final ItemStack[] containerContents;
        final boolean iceBreak;
        final boolean waterlogged;
        final boolean customBlock;

        PendingAdjacentBreak(String user, Block block, BlockState blockState, Material type, String blockData, Material breakType, int scanMin,
                SignState signState, ItemStack[] containerContents, boolean iceBreak, boolean waterlogged, boolean customBlock) {
            this.user = user;
            this.block = block;
            this.blockState = blockState;
            this.type = type;
            this.blockData = blockData;
            this.breakType = breakType;
            this.scanMin = scanMin;
            this.signState = signState;
            this.containerContents = containerContents;
            this.iceBreak = iceBreak;
            this.waterlogged = waterlogged;
            this.customBlock = customBlock;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onBlockBreak(BlockBreakEvent event) {
        if (!event.isCancelled()) {
            Block block = event.getBlock();
            if (CraftEngineBridge.isCustomBlock(block)) {
                return;
            }
            String user = event.getPlayer().getName();
            // Anti-pollution: player modifying this coordinate resets any farm suppression slot immediately
            FarmControlEngine.active().onPlayerBlockMutation(block.getWorld(), block.getX(), block.getY(), block.getZ());
            processBlockBreak(event.getPlayer(), user, block, Config.getConfig(block.getWorld()).BLOCK_BREAK, BlockUtil.NONE);
        }
    }

    private static void seedGravityFallAttribution(String user, World world, int x, int z, int startY, Material startType) {
        int worldMax = world.getMaxHeight();
        Material currentType = startType;
        int scanY = startY;
        while (scanY < worldMax) {
            CacheHandler.recordBlockSource(world, x, scanY, z, user, currentType);
            scanY++;
            if (scanY >= worldMax) {
                break;
            }
            currentType = world.getBlockAt(x, scanY, z).getType();
            if (!currentType.hasGravity() && !BukkitAdapter.ADAPTER.isSuspiciousBlock(currentType)) {
                break;
            }
        }
    }

}
