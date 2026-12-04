package net.coreprotect.utility.serialize;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.bukkit.entity.EntityType;
import org.junit.jupiter.api.Test;

import net.coreprotect.database.statement.BlockStatement;
import net.coreprotect.utility.AttributeUtils;
import net.coreprotect.utility.AttributeUtils.SpeciesAttributeDiff;

class Lz4AndItemCodecTest {

    @Test
    void lz4CompressesPayloadsAbove128BytesAndRoundTripsLosslessly() {
        byte[] small = "short-payload".getBytes(StandardCharsets.UTF_8);
        byte[] wrappedSmall = BinaryCodecSupport.compress(small);
        assertEquals(BinaryCodecSupport.HEADER_UNCOMPRESSED, wrappedSmall[0]);
        assertArrayEquals(small, BinaryCodecSupport.decompress(wrappedSmall));

        byte[] largeRepetitive = "minecraft:unbreaking,minecraft:mending,display-name,HyperProtect,".repeat(20)
                .getBytes(StandardCharsets.UTF_8);
        assertTrue(largeRepetitive.length > BinaryCodecSupport.LZ4_COMPRESS_THRESHOLD);

        byte[] compressed = BinaryCodecSupport.compress(largeRepetitive);
        assertEquals(BinaryCodecSupport.HEADER_LZ4, compressed[0]);
        assertTrue(compressed.length < largeRepetitive.length / 4,
                "Expected strong LZ4 compression ratio, got " + compressed.length + " vs " + largeRepetitive.length);
        assertArrayEquals(largeRepetitive, BinaryCodecSupport.decompress(compressed));
    }

    @Test
    void lz4DecompressionBombHeaderIsRejectedBeforeAllocation() {
        // Craft [HEADER_LZ4, varint(512_000) > MAX_ENCODED_LENGTH (262_144), dummy body]
        byte[] bomb = new byte[] {
                BinaryCodecSupport.HEADER_LZ4,
                (byte) 0x80, (byte) 0xA0, (byte) 0x1F, // 512_000 in varint
                0x00, 0x00
        };
        assertThrows(IllegalArgumentException.class, () -> BinaryCodecSupport.decompress(bomb));
    }

    @Test
    void sanitizePostgresTextStripsNulAndTruncatesUtf8Safely() {
        String clean = "Normal chat message without NUL";
        assertSame(clean, BinaryCodecSupport.sanitizePostgresText(clean));

        String poisoned = "Hello\u0000World\u0000!";
        assertEquals("HelloWorld!", BinaryCodecSupport.sanitizePostgresText(poisoned));

        // CJK characters are 3 UTF-8 bytes each: 10 bytes max fits 3 chars (9 bytes) cleanly
        String cjk = "你好世界\u0000测试";
        String truncated = BinaryCodecSupport.sanitizePostgresText(cjk, 10);
        assertEquals("你好世", truncated);
        assertTrue(truncated.getBytes(StandardCharsets.UTF_8).length <= 10);
    }

    @Test
    void itemMetaCodecRoundTripsCompressedNestedItemMetadataAndStripsNul() {
        Map<String, Object> itemMeta = new LinkedHashMap<>();
        itemMeta.put("meta-type", "UNSPECIFIC");
        itemMeta.put("display-name", "Dragon\u0000Sword");
        itemMeta.put("repair-cost", 7);
        itemMeta.put("unbreakable", true);
        Map<String, Object> enchants = new LinkedHashMap<>();
        enchants.put("minecraft:sharpness", 5);
        enchants.put("minecraft:unbreaking", 3);
        enchants.put("minecraft:mending", 1);
        itemMeta.put("enchants", enchants);
        List<String> lore = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            lore.add("HyperProtect legendary forged enchantment line #" + i);
        }
        itemMeta.put("lore", lore);

        List<Object> serializedStructure = List.of(List.of(itemMeta));
        byte[] encoded = ItemMetaCodec.encode(serializedStructure);

        assertTrue(ItemMetaCodec.isEncoded(encoded));
        // Payload is large enough to trigger transparent LZ4 header (0x01)
        assertEquals(BinaryCodecSupport.HEADER_LZ4, encoded[0]);

        List<Object> decoded = ItemMetaCodec.decode(encoded);
        assertEquals(1, decoded.size());
        @SuppressWarnings("unchecked")
        List<Object> inner = (List<Object>) decoded.get(0);
        @SuppressWarnings("unchecked")
        Map<Object, Object> restoredMeta = (Map<Object, Object>) inner.get(0);
        // NUL byte was stripped during encoding
        assertEquals("DragonSword", restoredMeta.get("display-name"));
        assertEquals(7, restoredMeta.get("repair-cost"));
        assertEquals(true, restoredMeta.get("unbreakable"));
        assertEquals(lore, restoredMeta.get("lore"));

        // BlockStatement.deserializeMetadata seamlessly decodes ItemMetaCodec blobs too!
        assertEquals(decoded, BlockStatement.deserializeMetadata(encoded));
    }

    @Test
    void itemMetaCodecRejectsExcessiveDepthAndOversizedContainers() {
        List<Object> deep = new ArrayList<>();
        List<Object> cursor = deep;
        for (int i = 0; i < BinaryCodecSupport.MAX_DEPTH + 3; i++) {
            List<Object> next = new ArrayList<>();
            cursor.add(next);
            cursor = next;
        }
        assertThrows(IllegalArgumentException.class, () -> ItemMetaCodec.encode(deep));

        List<Object> hugeList = new ArrayList<>(BinaryCodecSupport.MAX_CONTAINER_LENGTH + 10);
        for (int i = 0; i < BinaryCodecSupport.MAX_CONTAINER_LENGTH + 5; i++) {
            hugeList.add(i);
        }
        assertThrows(IllegalArgumentException.class, () -> ItemMetaCodec.encode(hugeList));

        // Legacy Java ObjectOutputStream bytes are rejected
        byte[] legacyOos = new byte[] { (byte) 0xAC, (byte) 0xED, 0x00, 0x05 };
        assertFalse(ItemMetaCodec.isEncoded(legacyOos));
    }

    @Test
    void attributeUtilsSpeciesBaselineDiffEliminatesDefaultMobAttributes() {
        Map<String, Double> vanillaZombie = Map.of(
                "max_health", 20.0,
                "follow_range", 35.0,
                "movement_speed", 0.23,
                "attack_damage", 3.0,
                "armor", 2.0
        );
        SpeciesAttributeDiff zombieDiff = AttributeUtils.diffAttributes(EntityType.ZOMBIE, vanillaZombie);
        // Every single vanilla zombie attribute matches the species baseline -> ZERO overrides stored!
        assertTrue(zombieDiff.overrides().isEmpty());
        assertTrue(zombieDiff.baselineBits() != 0L);
        assertEquals(vanillaZombie, AttributeUtils.expandDiff(EntityType.ZOMBIE, zombieDiff));

        // Custom boss Iron Golem with boosted health & speed: only non-default overrides are stored
        Map<String, Double> bossGolem = Map.of(
                "max_health", 250.0, // modified (default 100.0)
                "movement_speed", 0.25, // default
                "knockback_resistance", 1.0, // default
                "attack_damage", 15.0, // default
                "step_height", 1.0 // default
        );
        SpeciesAttributeDiff golemDiff = AttributeUtils.diffAttributes(EntityType.IRON_GOLEM, bossGolem);
        assertEquals(Map.of("max_health", 250.0), golemDiff.overrides());
        assertEquals(bossGolem, AttributeUtils.expandDiff(EntityType.IRON_GOLEM, golemDiff));
    }
}
