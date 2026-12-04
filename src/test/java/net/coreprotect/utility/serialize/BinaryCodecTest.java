package net.coreprotect.utility.serialize;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class BinaryCodecTest {

    @Test
    void blockMetaRoundTripPreservesTypes() {
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("name", "HyperProtect");
        nested.put("count", 42);
        nested.put("flag", true);
        nested.put("ratio", 1.5d);

        List<Object> metadata = new ArrayList<>();
        metadata.add("hello");
        metadata.add(12345);
        metadata.add(nested);
        metadata.add(List.of("a", "b", "c"));

        byte[] encoded = BlockMetaCodec.encode(metadata);
        assertNotNull(encoded);
        assertTrue(BlockMetaCodec.isEncoded(encoded));

        List<Object> decoded = BlockMetaCodec.decode(encoded);
        assertNotNull(decoded);
        assertEquals(4, decoded.size());
        assertEquals("hello", decoded.get(0));
        assertEquals(12345, decoded.get(1));
        assertEquals(nested, decoded.get(2));
        assertEquals(List.of("a", "b", "c"), decoded.get(3));
    }

    @Test
    void legacyJavaSerializationBytesAreRejected() {
        // Java ObjectOutputStream header: AC ED 00 05
        byte[] legacyBytes = new byte[] { (byte) 0xAC, (byte) 0xED, 0x00, 0x05, 0x73, 0x72 };
        assertFalse(BlockMetaCodec.isEncoded(legacyBytes));
        assertThrows(IllegalArgumentException.class, () -> BlockMetaCodec.decode(legacyBytes));
        assertFalse(EntityDataCodec.isEncoded(legacyBytes));
        assertThrows(IllegalArgumentException.class, () -> EntityDataCodec.decode(EntityDataCodec.Kind.ENTITY, legacyBytes));
    }

    @Test
    void excessiveNestingDepthIsRejected() {
        List<Object> root = new ArrayList<>();
        List<Object> current = root;
        for (int i = 0; i < BinaryCodecSupport.MAX_DEPTH + 4; i++) {
            List<Object> next = new ArrayList<>();
            current.add(next);
            current = next;
        }
        assertThrows(IllegalArgumentException.class, () -> BlockMetaCodec.encode(root));
    }

    @Test
    void oversizedPayloadIsRejected() {
        byte[] oversized = new byte[BinaryCodecSupport.MAX_ENCODED_LENGTH + 16];
        oversized[0] = 'C';
        oversized[1] = 'B';
        oversized[2] = 1;
        assertThrows(IllegalArgumentException.class, () -> BlockMetaCodec.decode(oversized));
    }
}
