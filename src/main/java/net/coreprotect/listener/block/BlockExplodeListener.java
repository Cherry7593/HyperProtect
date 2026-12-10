package net.coreprotect.listener.block;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.Bisected.Half;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.MultipleFacing;
import org.bukkit.block.BlockFace;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.inventory.ItemStack;

import net.coreprotect.bukkit.BukkitAdapter;
import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;
import net.coreprotect.database.Database;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.listener.player.InventoryChangeListener;
import net.coreprotect.model.BlockGroup;
import net.coreprotect.model.SignState;
import net.coreprotect.model.action.SignActions;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.WorldUtils;

public final class BlockExplodeListener extends Queue implements Listener {

    // (dx, dy, dz) in BlockBreakListener's scan order.
    private static final int[] SCAN_OFFSETS = { 1, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, -1, 0, 1, 0, 0, -1, 0 };

    // Packs block coordinates into one long, so the scan keys its map without a Location per block
    private static long positionKey(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | ((long) y & 0xFFFL);
    }

    public static void processBlockExplode(String user, World world, List<Block> blockList) {
        processBlockExplode(user, world, blockList, null);
    }

    public static void processBlockExplode(String user, World world, List<Block> blockList, UUID witherUuid) {
        HashMap<Long, Block> blockMap = new HashMap<>();
        boolean witherExplode = "#wither".equals(user);
        FarmControlEngine farmEngine = witherExplode ? FarmControlEngine.active() : null;
        String worldName = world.getName();

        for (Block block : blockList) {
            if (!WorldUtils.ownsBlock(world, block.getX(), block.getZ())) {
                continue;
            }
            if (witherExplode && farmEngine.evaluateBlockEvent(
                    FarmControlConfig.RuleId.WITHER_CAGE, user, worldName,
                    block.getX(), block.getY(), block.getZ(), block.getType(),
                    CraftEngineBridge.getCustomBlockStateString(block), witherUuid) != FarmControlEngine.Decision.ALLOW) {
                continue;
            }
            blockMap.put(positionKey(block.getX(), block.getY(), block.getZ()), block);
        }
        if (blockMap.isEmpty()) {
            return;
        }

        if (Config.getConfig(world).NATURAL_BREAK) {
            int worldMaxHeight = world.getMaxHeight();
            int worldMinHeight = BukkitAdapter.ADAPTER.getMinHeight(world);
            for (Block block : new ArrayList<>(blockMap.values())) {
                int x = block.getX();
                int y = block.getY();
                int z = block.getZ();

                for (int offset = 0; offset < SCAN_OFFSETS.length; offset += 3) {
                    int scan = offset / 3 + 1;
                    int scanY = y + SCAN_OFFSETS[offset + 1];
                    if (scanY < worldMinHeight || scanY >= worldMaxHeight) {
                        continue;
                    }

                    int scanX = x + SCAN_OFFSETS[offset];
                    int scanZ = z + SCAN_OFFSETS[offset + 2];
                    long key = positionKey(scanX, scanY, scanZ);
                    if (blockMap.containsKey(key) || !WorldUtils.ownsBlock(world, scanX, scanZ)) {
                        continue;
                    }

                    Block scanBlock = world.getBlockAt(scanX, scanY, scanZ);
                    Material scanType = scanBlock.getType();
                    if (scanType == Material.SCAFFOLDING) {
                        if (scan == BlockUtil.TOP || (scan < BlockUtil.TOP && block.getType() == Material.SCAFFOLDING)) {
                            BlockFadeListener.trackScaffoldingBreak(user, world, scanX, scanY, scanZ);
                        }
                        continue;
                    }
                    if (!tracksAttachment(scanType, scan) && !followsColumn(block.getType(), scanType, scan)) {
                        continue;
                    }

                    BlockData blockData = scanBlock.getBlockData();
                    if (scanType == Material.PISTON_HEAD && block.getType() != Material.PISTON && block.getType() != Material.STICKY_PISTON) {
                        continue;
                    }
                    if (!BlockBreakListener.isAttached(block, scanBlock, blockData, scan) || !allFacesLoseSupport(blockMap, scanBlock, blockData)) {
                        continue;
                    }
                    blockMap.put(key, scanBlock);
                    if (extendsColumn(scanType, scan)) {
                        appendColumn(blockMap, scanBlock, scan, worldMinHeight, worldMaxHeight);
                    }

                    if (blockData instanceof Bisected && !BukkitAdapter.ADAPTER.isSingleBlockPitcherCrop(blockData)) {
                        Half half = ((Bisected) blockData).getHalf();
                        int bisectY = half == Half.TOP ? scanY - 1 : scanY + 1;
                        long bisectKey = positionKey(scanX, bisectY, scanZ);
                        if (bisectY >= worldMinHeight && bisectY < worldMaxHeight && !blockMap.containsKey(bisectKey)) {
                            Block partner = world.getBlockAt(scanX, bisectY, scanZ);
                            BlockData partnerData = partner.getType() == scanType ? partner.getBlockData() : null;
                            if (partnerData instanceof Bisected && ((Bisected) partnerData).getHalf() != half) {
                                blockMap.put(bisectKey, partner);
                            }
                        }
                    }
                }
            }
        }

        for (Map.Entry<Long, Block> entry : blockMap.entrySet()) {
            Block block = entry.getValue();
            Material blockType = block.getType();
            BlockState blockState = block.getState();
            String customBlockState = CraftEngineBridge.getCustomBlockStateString(block);
            if (customBlockState != null) {
                if (Config.getConfig(world).CONTAINER_TRANSACTIONS) {
                    ItemStack[] ceContents = CraftEngineBridge.getCustomBlockStorageContents(block);
                    if (ceContents != null) {
                        for (ItemStack stack : ceContents) {
                            if (stack != null && !BlockUtils.isAir(stack.getType()) && stack.getAmount() > 0) {
                                InventoryChangeListener.queueContainerBreak(user, block.getLocation(), Material.CHEST, ceContents);
                                break;
                            }
                        }
                    }
                }
                Queue.queueBlockBreak(user, blockState, null, customBlockState, 0);
                continue;
            }
            if (blockState instanceof Sign && Config.getConfig(world).SIGN_TEXT) {
                try {
                    Queue.queueSignText(user, blockState.getLocation(), SignActions.BREAK, SignState.capture((Sign) blockState), true, 5);
                }
                catch (Exception e) {
                    ErrorReporter.report(e);
                }
            }

            Database.containerBreakCheck(user, blockType, block, null, block.getLocation());
            Queue.queueBlockBreak(user, blockState, blockType, blockState.getBlockData().getAsString(), 0);
        }
    }

    private static boolean allFacesLoseSupport(Map<Long, Block> blockMap, Block block, BlockData data) {
        if (!(data instanceof MultipleFacing)) {
            return true;
        }
        for (BlockFace face : ((MultipleFacing) data).getFaces()) {
            if (!blockMap.containsKey(positionKey(block.getX() + face.getModX(), block.getY() + face.getModY(), block.getZ() + face.getModZ()))) {
                return false;
            }
        }
        return true;
    }

    private static boolean extendsColumn(Material material, int scan) {
        if (scan == BlockUtil.TOP) {
            return BlockGroup.VERTICAL_TOP.contains(material) || BlockGroup.VERTICAL_TOP_BOTTOM.contains(material);
        }
        if (scan == BlockUtil.BOTTOM) {
            return BlockGroup.VERTICAL_BOTTOM.contains(material) || BlockGroup.VERTICAL_TOP_BOTTOM.contains(material);
        }
        return false;
    }

    private static boolean followsColumn(Material support, Material candidate, int scan) {
        return extendsColumn(candidate, scan) && (support == candidate || tracksAttachment(candidate, scan));
    }

    private static void appendColumn(Map<Long, Block> blockMap, Block support, int scan, int minHeight, int maxHeight) {
        World world = support.getWorld();
        int step = scan == BlockUtil.TOP ? 1 : -1;
        int x = support.getX();
        int z = support.getZ();
        for (int y = support.getY() + step; y >= minHeight && y < maxHeight; y += step) {
            long key = positionKey(x, y, z);
            if (blockMap.containsKey(key)) {
                break;
            }
            Block next = world.getBlockAt(x, y, z);
            if (!followsColumn(support.getType(), next.getType(), scan) || !BlockBreakListener.isAttached(support, next, scan)) {
                break;
            }
            blockMap.put(key, next);
            support = next;
        }
    }

    private static boolean tracksAttachment(Material type, int scan) {
        if (BlockGroup.TRACK_ANY.contains(type)) {
            return true;
        }
        switch (scan) {
            case BlockUtil.TOP:
                return BlockGroup.TRACK_TOP.contains(type) || BlockGroup.TRACK_TOP_BOTTOM.contains(type);
            case BlockUtil.BOTTOM:
                return BlockGroup.TRACK_BOTTOM.contains(type) || BlockGroup.TRACK_TOP_BOTTOM.contains(type);
            default:
                return BlockGroup.TRACK_SIDE.contains(type);
        }
    }

    private record DetonatorKey(UUID world, int x, int y, int z, Material type) {}
    private record Detonator(long tick, String actor, BlockState anchor) {}

    private static final com.github.benmanes.caffeine.cache.Cache<DetonatorKey, Detonator> BLOCK_DETONATORS = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
            .maximumSize(4096)
            .expireAfterWrite(10, java.util.concurrent.TimeUnit.SECONDS)
            .build();

    private static boolean shouldAttributeExplosionToPlayer() {
        FarmControlConfig cfg = FarmControlConfig.active();
        return cfg.isIndirectPlayerAttribution() && cfg.isExplosionPlayerAttribution();
    }

    public static void recordBlockDetonator(Block block, String playerName) {
        if (block == null || block.getWorld() == null || playerName == null || playerName.isEmpty()) {
            return;
        }
        Material type = block.getType();
        if (!isDetonatingType(type) || (type != Material.RESPAWN_ANCHOR && !shouldAttributeExplosionToPlayer())) return;
        World world = block.getWorld();
        BLOCK_DETONATORS.put(detonatorKey(world, block.getX(), block.getY(), block.getZ(), type, block.getBlockData()),
                new Detonator(world.getGameTime(), playerName, type == Material.RESPAWN_ANCHOR ? block.getState() : null));
    }

    static String consumeBlockDetonator(BlockState exploded) {
        if (exploded == null || !isDetonatingType(exploded.getType())) return null;
        World world = exploded.getWorld();
        Detonator hit = BLOCK_DETONATORS.asMap().remove(detonatorKey(world, exploded.getX(), exploded.getY(),
                exploded.getZ(), exploded.getType(), exploded.getBlockData()));
        return hit != null && hit.tick() == world.getGameTime() ? hit.actor() : null;
    }

    private static boolean isDetonatingType(Material type) {
        return type == Material.RESPAWN_ANCHOR || (type != null && type.name().endsWith("_BED"));
    }

    // Both halves identify the head; never consume an unrelated adjacent bed/anchor.
    private static DetonatorKey detonatorKey(World world, int x, int y, int z, Material type, BlockData data) {
        if (data instanceof Bed bed && bed.getPart() == Bed.Part.FOOT) {
            x += bed.getFacing().getModX();
            z += bed.getFacing().getModZ();
        }
        return new DetonatorKey(world.getUID(), x, y, z, type);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    protected void onBlockExplode(BlockExplodeEvent event) {
        if (event.isCancelled()) {
            return;
        }
        World world = event.getBlock().getWorld();
        if (!Config.getConfig(world).EXPLOSIONS || !BukkitAdapter.ADAPTER.shouldLogExplosion(event)) {
            return;
        }
        BlockState explodedState;
        try {
            explodedState = event.getExplodedBlockState();
        }
        catch (LinkageError | UnsupportedOperationException unavailable) {
            explodedState = event.getBlock().getState();
        }
        if (explodedState == null || BlockUtils.isAir(explodedState.getType())) {
            Block origin = event.getBlock();
            DetonatorKey key = new DetonatorKey(world.getUID(), origin.getX(), origin.getY(), origin.getZ(), Material.RESPAWN_ANCHOR);
            Detonator cached = BLOCK_DETONATORS.getIfPresent(key);
            if (cached != null && cached.tick() == world.getGameTime()) {
                explodedState = cached.anchor();
            }
        }
        Material eventMaterial = explodedState == null ? null : explodedState.getType();
        String detonator = consumeBlockDetonator(explodedState);
        String user = shouldAttributeExplosionToPlayer() ? detonator : null;
        if (user == null || user.isEmpty()) {
            user = "#explosion";
            if (eventMaterial != null && !BlockUtils.isAir(eventMaterial)) {
                String name = eventMaterial.name().toLowerCase(Locale.ROOT);
                if (eventMaterial == Material.RESPAWN_ANCHOR) {
                    user = "#respawn_anchor";
                }
                else if (name.endsWith("_bed")) {
                    user = "#bed";
                }
            }
        }
        // Vanilla removes the exploded Bed / Respawn Anchor before firing BlockExplodeEvent,
        // so log its pre-explosion BlockState if it is not already present in blockList().
        try {
            if (explodedState != null && !BlockUtils.isAir(explodedState.getType())) {
                Block explodedBlock = event.getBlock();
                boolean alreadyInList = false;
                for (Block b : event.blockList()) {
                    if (b.getX() == explodedBlock.getX() && b.getY() == explodedBlock.getY() && b.getZ() == explodedBlock.getZ()) {
                        alreadyInList = true;
                        break;
                    }
                }
                if (!alreadyInList) {
                    Queue.queueBlockBreak(user, explodedState, explodedState.getType(), explodedState.getBlockData().getAsString(), 0);
                }
            }
        }
        catch (NoSuchMethodError | UnsupportedOperationException ignored) {
        }
        processBlockExplode(user, world, event.blockList());
    }

}
