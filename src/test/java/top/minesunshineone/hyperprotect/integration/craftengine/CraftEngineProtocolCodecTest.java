package top.minesunshineone.hyperprotect.integration.craftengine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.statement.BlockStatement;
import net.coreprotect.utility.BlockUtils;
import net.coreprotect.utility.serialize.BinaryCodecSupport;
import net.coreprotect.utility.serialize.BlockMetaCodec;
import net.coreprotect.utility.serialize.ItemMetaCodec;
import net.coreprotect.utility.serialize.ItemMetaHandler;

/**
 * Protocol and codec round-trip tests for CraftEngine furniture markers, PDC metadata,
 * custom block state properties, and lossless {@code hp:raw_item} item serialization.
 */
class CraftEngineProtocolCodecTest {

    @BeforeEach
    void setupMaps() {
        ConfigHandler.materials.clear();
        ConfigHandler.materialsReversed.clear();
        ConfigHandler.blockdata.clear();
        ConfigHandler.blockdataReversed.clear();
        BlockUtils.invalidateBlockDataCache();
    }

    @AfterEach
    void cleanupMaps() {
        ConfigHandler.materials.clear();
        ConfigHandler.materialsReversed.clear();
        ConfigHandler.blockdata.clear();
        ConfigHandler.blockdataReversed.clear();
        BlockUtils.invalidateBlockDataCache();
    }

    @Test
    void furniture7SegmentMarkerRoundTripsWithSpecialCharsAndPitch() {
        String id = "my_pack:furniture/sakura_chair.v2";
        String variant = "wall|mounted[special]";
        String encoded = CraftEngineFurnitureData.encode(id, variant, -123.75, 64.5, 987.25, 135.5f, -15.25f);

        assertTrue(CraftEngineFurnitureData.isFurnitureMarker(encoded));
        assertEquals(id, CraftEngineFurnitureData.extractId(encoded));

        CraftEngineFurnitureData.ParsedFurniture parsed = CraftEngineFurnitureData.parse(encoded);
        assertNotNull(parsed);
        assertEquals(id, parsed.id());
        assertEquals(variant, parsed.variant());
        assertEquals(-123.75, parsed.x(), 1e-6);
        assertEquals(64.5, parsed.y(), 1e-6);
        assertEquals(987.25, parsed.z(), 1e-6);
        assertEquals(135.5f, parsed.yaw(), 1e-6f);
        assertEquals(-15.25f, parsed.pitch(), 1e-6f);
    }

    @Test
    void furnitureRejectsTruncatedSixSegmentMarker() {
        String idB64 = Base64.getUrlEncoder().withoutPadding().encodeToString("demo:oak_stool".getBytes(StandardCharsets.UTF_8));
        String variantB64 = Base64.getUrlEncoder().withoutPadding().encodeToString("ground".getBytes(StandardCharsets.UTF_8));
        String legacy6Seg = "craftengine:furniture[" + idB64 + "|" + variantB64 + "|10.5|65.0|-4.25|90.0]";

        assertNull(CraftEngineFurnitureData.parse(legacy6Seg));
    }

    @Test
    void malformedFurnitureMarkersAreRejectedSafely() {
        assertFalse(CraftEngineFurnitureData.isFurnitureMarker(null));
        assertFalse(CraftEngineFurnitureData.isFurnitureMarker("minecraft:oak_stairs[facing=north]"));
        assertNull(CraftEngineFurnitureData.parse("craftengine:furniture[only|three|parts]"));
        assertNull(CraftEngineFurnitureData.parse("craftengine:furniture[a|b|NaN|64|0|0|0]"));
    }

    @Test
    void furniturePdcMetaRoundTripsThroughBlockMetaCodec() {
        byte[] pdcPayload = new byte[] { 10, 0, 0, 8, 0, 7, 'v', 'a', 'r', 'i', 'a', 'n', 't', 0, 6, 'g', 'r', 'o', 'u', 'n', 'd', 0 };
        List<Object> wrapped = CraftEngineFurnitureData.wrapPdcMeta(pdcPayload);
        assertNotNull(wrapped);

        byte[] encoded = BlockMetaCodec.encode(wrapped);
        List<Object> decoded = BlockMetaCodec.decode(encoded);
        byte[] restored = CraftEngineFurnitureData.extractPdcMeta(decoded);
        assertArrayEquals(pdcPayload, restored);
    }

    @Test
    void blockUtilsPreservesCustomBlockPropertiesAndPassesThroughFurnitureMarkers() {
        int customBlockTypeId = 5001;
        String customBlockId = "my_pack:ruby_stairs";
        ConfigHandler.materials.put(customBlockId, customBlockTypeId);
        ConfigHandler.materialsReversed.put(customBlockTypeId, customBlockId);
        ConfigHandler.blockdata.put("facing=north", 10);
        ConfigHandler.blockdataReversed.put(10, "facing=north");
        ConfigHandler.blockdata.put("half=bottom", 11);
        ConfigHandler.blockdataReversed.put(11, "half=bottom");
        ConfigHandler.blockdata.put("waterlogged=true", 12);
        ConfigHandler.blockdataReversed.put(12, "waterlogged=true");

        String originalState = "my_pack:ruby_stairs[facing=north,half=bottom,waterlogged=true]";
        byte[] bytes = BlockUtils.stringToByteData(originalState, customBlockTypeId);
        assertNotNull(bytes);
        assertEquals("10,11,12", new String(bytes, StandardCharsets.UTF_8));
        assertEquals(originalState, BlockUtils.byteDataToString(bytes, customBlockTypeId));

        // Single property custom block
        String singleProp = "my_pack:ruby_stairs[facing=north]";
        byte[] singleBytes = BlockUtils.stringToByteData(singleProp, customBlockTypeId);
        assertNotNull(singleBytes);
        assertEquals(singleProp, BlockUtils.byteDataToString(singleBytes, customBlockTypeId));

        // Furniture 7-segment marker direct UTF-8 passthrough
        int furnitureTypeId = 5002;
        ConfigHandler.materials.put("my_pack:sakura_chair", furnitureTypeId);
        ConfigHandler.materialsReversed.put(furnitureTypeId, "my_pack:sakura_chair");
        String marker = CraftEngineFurnitureData.encode("my_pack:sakura_chair", "floor", 1.5, 64.0, -2.5, 180.0f, 5.0f);
        byte[] markerBytes = BlockUtils.stringToByteData(marker, furnitureTypeId);
        assertNotNull(markerBytes);
        assertEquals(marker, new String(markerBytes, StandardCharsets.UTF_8));
        assertEquals(marker, BlockUtils.byteDataToString(markerBytes, furnitureTypeId));
    }

    @Test
    void itemMetaCodecRoundTripsCraftEngineRawItemWithLz4AndDeterministicSha256() throws Exception {
        byte[] rawItemPayload = ("DATA_VERSION:4189|craftengine:id=my:ruby_sword|custom_components=" + "X".repeat(256))
                .getBytes(StandardCharsets.UTF_8);

        Map<String, Object> ceEntry = new LinkedHashMap<>();
        ceEntry.put(ItemMetaHandler.KEY_CE_ID, "my:ruby_sword");
        ceEntry.put(ItemMetaHandler.KEY_BASE_MAT, "minecraft:paper");
        ceEntry.put(ItemMetaHandler.KEY_RAW_ITEM, rawItemPayload);

        List<List<Map<String, Object>>> metaStructure = List.of(List.of(ceEntry));
        byte[] encoded1 = ItemMetaCodec.encode(metaStructure);
        byte[] encoded2 = ItemMetaCodec.encode(metaStructure);

        assertTrue(ItemMetaCodec.isEncoded(encoded1));
        assertEquals(BinaryCodecSupport.HEADER_LZ4, encoded1[0], "Large repetitive raw item payload should use LZ4 compression");
        assertArrayEquals(encoded1, encoded2, "Encoding must be deterministic for PostgreSQL co_item_meta_map SHA-256 deduplication");

        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        assertArrayEquals(sha.digest(encoded1), sha.digest(encoded2));

        List<Object> decoded = BlockStatement.deserializeMetadata(encoded1);
        assertEquals(1, decoded.size());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> inner = (List<Map<String, Object>>) decoded.get(0);
        Map<String, Object> restoredMap = inner.get(0);
        assertEquals("my:ruby_sword", restoredMap.get(ItemMetaHandler.KEY_CE_ID));
        assertEquals("minecraft:paper", restoredMap.get(ItemMetaHandler.KEY_BASE_MAT));
        assertArrayEquals(rawItemPayload, (byte[]) restoredMap.get(ItemMetaHandler.KEY_RAW_ITEM));
    }
}
