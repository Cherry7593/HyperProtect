package top.minesunshineone.hyperprotect.integration.craftengine;

import java.util.Collection;
import java.util.Collections;
import java.util.List;

import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.inventory.ItemStack;
import org.bukkit.material.MaterialData;
import org.bukkit.metadata.MetadataValue;
import org.bukkit.plugin.Plugin;

/**
 * Lightweight {@link BlockState} wrapper carrying pre-captured CraftEngine metadata
 * (such as stripped {@code FurniturePersistentData} bytes) through CoreProtect's existing
 * {@code Queue.queueBlockPlace} / {@code Queue.queueBlockBreak} -> {@code BlockUtils.processMeta}
 * pipeline with zero changes to consumer queue payloads.
 */
public final class CraftEngineMetaBlockState implements BlockState {

    private final Location location;
    private Material material;
    private BlockData blockData;
    private final List<Object> capturedMetadata;

    public CraftEngineMetaBlockState(Location location, Material material, BlockData blockData, List<Object> capturedMetadata) {
        this.location = location.clone();
        this.material = material;
        this.blockData = blockData;
        this.capturedMetadata = capturedMetadata == null || capturedMetadata.isEmpty() ? null : List.copyOf(capturedMetadata);
    }

    public List<Object> getCapturedMetadata() {
        return capturedMetadata;
    }

    @Override
    public Block getBlock() {
        return location.getWorld() == null ? null : location.getBlock();
    }

    @Override
    public MaterialData getData() {
        return null;
    }

    @Override
    public BlockData getBlockData() {
        return blockData;
    }

    @Override
    public Material getType() {
        return material;
    }

    @Override
    public byte getLightLevel() {
        return 0;
    }

    @Override
    public World getWorld() {
        return location.getWorld();
    }

    @Override
    public int getX() {
        return location.getBlockX();
    }

    @Override
    public int getY() {
        return location.getBlockY();
    }

    @Override
    public int getZ() {
        return location.getBlockZ();
    }

    @Override
    public Location getLocation() {
        return location.clone();
    }

    @Override
    public Location getLocation(Location loc) {
        if (loc != null) {
            loc.setWorld(location.getWorld());
            loc.setX(location.getX());
            loc.setY(location.getY());
            loc.setZ(location.getZ());
            loc.setYaw(location.getYaw());
            loc.setPitch(location.getPitch());
        }
        return loc;
    }

    @Override
    public Chunk getChunk() {
        return location.getWorld() == null ? null : location.getChunk();
    }

    @Override
    public void setData(MaterialData data) {
    }

    @Override
    public void setBlockData(BlockData data) {
        this.blockData = data;
    }

    @Override
    public void setType(Material type) {
        this.material = type;
    }

    @Override
    public boolean update() {
        return false;
    }

    @Override
    public boolean update(boolean force) {
        return false;
    }

    @Override
    public boolean update(boolean force, boolean applyPhysics) {
        return false;
    }

    @Override
    public byte getRawData() {
        return 0;
    }

    @Override
    public void setRawData(byte data) {
    }

    @Override
    public boolean isPlaced() {
        return false;
    }

    @Override
    public boolean isCollidable() {
        return false;
    }

    @Override
    public Collection<ItemStack> getDrops() {
        return Collections.emptyList();
    }

    @Override
    public Collection<ItemStack> getDrops(ItemStack tool) {
        return Collections.emptyList();
    }

    @Override
    public Collection<ItemStack> getDrops(ItemStack tool, Entity entity) {
        return Collections.emptyList();
    }

    @Override
    public BlockState copy() {
        return new CraftEngineMetaBlockState(location, material, blockData, capturedMetadata);
    }

    @Override
    public BlockState copy(Location loc) {
        return new CraftEngineMetaBlockState(loc, material, blockData, capturedMetadata);
    }

    @Override
    public boolean isSuffocating() {
        return false;
    }

    @Override
    public void setMetadata(String metadataKey, MetadataValue newMetadataValue) {
    }

    @Override
    public List<MetadataValue> getMetadata(String metadataKey) {
        return Collections.emptyList();
    }

    @Override
    public boolean hasMetadata(String metadataKey) {
        return false;
    }

    @Override
    public void removeMetadata(String metadataKey, Plugin owningPlugin) {
    }
}
