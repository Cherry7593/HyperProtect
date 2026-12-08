package net.coreprotect.utility.serialize;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import io.airlift.compress.MalformedInputException;
import io.airlift.compress.lz4.Lz4Compressor;
import io.airlift.compress.lz4.Lz4Decompressor;
import org.bukkit.Keyed;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.configuration.serialization.ConfigurationSerializable;
import org.bukkit.configuration.serialization.ConfigurationSerialization;
import org.bukkit.potion.PotionEffectType;

import net.coreprotect.bukkit.BukkitAdapter;

public final class BinaryCodecSupport {

    enum CompactDoubleType {
        ZERO,
        ONE,
        INTEGER,
        FLOAT,
        RAW
    }

    public static final int MAX_ENCODED_LENGTH = 256 * 1024;
    static final int MAX_RAW_LENGTH = 2 * 1024 * 1024;
    public static final int MAX_CONTAINER_LENGTH = 4096;
    public static final int MAX_DEPTH = 16;
    public static final int LZ4_COMPRESS_THRESHOLD = 128;
    public static final byte HEADER_UNCOMPRESSED = 0x00;
    public static final byte HEADER_LZ4 = 0x01;
    public static final int DEFAULT_MAX_TEXT_UTF8_BYTES = 1024;

    private static final ThreadLocal<Lz4Compressor> LZ4_COMPRESSOR = ThreadLocal.withInitial(Lz4Compressor::new);
    private static final ThreadLocal<Lz4Decompressor> LZ4_DECOMPRESSOR = ThreadLocal.withInitial(Lz4Decompressor::new);
    private static final String BUKKIT_PACKAGE = "org.bukkit.";
    private static final String PAPER_PACKAGE = "io.papermc.paper.";

    record ConfigurationValue(String alias, Map<String, Object> values) {
    }

    private BinaryCodecSupport() {
        throw new IllegalStateException("Support class");
    }

    static boolean isPlatformConfigurationType(Class<?> type) {
        String name = type.getName();
        return ConfigurationSerializable.class.isAssignableFrom(type)
                && type.getClassLoader() == ConfigurationSerializable.class.getClassLoader()
                && (name.startsWith("org.bukkit.") || name.startsWith("io.papermc.paper.") || name.startsWith("com.destroystokyo.paper."));
    }

    static ConfigurationValue configurationValue(ConfigurationSerializable value, String description) {
        Class<? extends ConfigurationSerializable> type = value.getClass();
        if (!isPlatformConfigurationType(type)) {
            throw new IllegalArgumentException("Disallowed configuration-serializable " + description + " type " + type.getName());
        }
        String alias = ConfigurationSerialization.getAlias(type);
        Map<String, Object> serialized = value.serialize();
        if (serialized == null) {
            throw new IllegalArgumentException("Configuration-serializable " + description + " value is null " + alias);
        }
        return new ConfigurationValue(alias, serialized);
    }

    static Object restoreConfiguration(String alias, Map<String, Object> serialized) {
        Class<? extends ConfigurationSerializable> type = ConfigurationSerialization.getClassByAlias(alias);
        if (type != null && isPlatformConfigurationType(type)) {
            try {
                Object value = ConfigurationSerialization.deserializeObject(serialized, type);
                if (value != null) {
                    return value;
                }
            }
            catch (RuntimeException | LinkageError ignored) {
            }
        }
        return serialized;
    }

    static EnumValue enumValue(Enum<?> value, String description) {
        Class<?> type = value.getDeclaringClass();
        if (!isPlatformEnumType(type)) {
            throw new IllegalArgumentException("Disallowed " + description + " enum " + type.getName());
        }
        String name = type.getName();
        return new EnumValue(name.startsWith(BUKKIT_PACKAGE) ? name.substring(BUKKIT_PACKAGE.length()) : name, value.name());
    }

    private static boolean isPlatformEnumType(Class<?> type) {
        String name = type.getName();
        return type.getClassLoader() == ConfigurationSerializable.class.getClassLoader()
                && (name.startsWith(PAPER_PACKAGE) || (name.startsWith(BUKKIT_PACKAGE) && !name.startsWith("org.bukkit.craftbukkit.")));
    }

    static final class EnumValue {
        final String typeName;
        final String constant;

        EnumValue(String typeName, String constant) {
            this.typeName = typeName;
            this.constant = constant;
            if (typeName.isEmpty() || constant.isEmpty() || qualifiedType().startsWith("org.bukkit.craftbukkit.")) {
                throw new IllegalArgumentException("Invalid metadata enum " + typeName + "." + constant);
            }
        }

        private String qualifiedType() {
            return typeName.startsWith(PAPER_PACKAGE) ? typeName : BUKKIT_PACKAGE + typeName;
        }

        Object restore() {
            String qualifiedType = qualifiedType();
            try {
                Class<?> type = Class.forName(qualifiedType, false, ConfigurationSerializable.class.getClassLoader());
                if (isPlatformEnumType(type)) {
                    if (type.isEnum()) {
                        Object value = BukkitAdapter.getLegacyEnumValue(type, constant);
                        if (value != null) {
                            return value;
                        }
                    }
                    else if (Keyed.class.isAssignableFrom(type)) {
                        String key = "minecraft:" + constant.toLowerCase(Locale.ROOT);
                        Object value = BukkitAdapter.resolveRegistryValue(BukkitAdapter.ADAPTER, key, type);
                        if (value != null) {
                            return value;
                        }
                    }
                }
            }
            catch (ClassNotFoundException | RuntimeException | LinkageError ignored) {
            }
            return constant;
        }
    }

    static List<Object> restoreValues(List<Object> values) {
        return restoreValues(values, 0);
    }

    private static List<Object> restoreValues(List<Object> values, int depth) {
        requireDepth("Metadata", depth);
        List<Object> restored = new ArrayList<>(values.size());
        for (Object value : values) {
            restored.add(restoreValue(value, depth + 1));
        }
        return restored;
    }

    @SuppressWarnings("unchecked")
    private static Object restoreValue(Object value, int depth) {
        requireDepth("Metadata", depth);
        if (value instanceof EnumValue) {
            return ((EnumValue) value).restore();
        }
        if (value instanceof ConfigurationValue) {
            ConfigurationValue configuration = (ConfigurationValue) value;
            Map<String, Object> fields = new LinkedHashMap<>(configuration.values());
            fields.replaceAll((key, fieldValue) -> restoreValue(fieldValue, depth + 1));
            return restoreConfiguration(configuration.alias(), fields);
        }
        if (value instanceof List<?>) {
            return restoreValues((List<Object>) value, depth + 1);
        }
        if (value instanceof Map<?, ?>) {
            Map<?, ?> fields = (Map<?, ?>) value;
            Map<Object, Object> restored = new LinkedHashMap<>();
            fields.forEach((key, fieldValue) -> {
                Object resolved = restoreValue(key, depth + 1);
                if (resolved != key && (fields.containsKey(resolved) || restored.containsKey(resolved))) {
                    resolved = key;
                }
                restored.put(resolved, restoreValue(fieldValue, depth + 1));
            });
            return restored;
        }
        if (value instanceof Set<?>) {
            Set<?> elements = (Set<?>) value;
            Set<Object> restored = new LinkedHashSet<>();
            for (Object element : elements) {
                Object resolved = restoreValue(element, depth + 1);
                if (resolved != element && (elements.contains(resolved) || restored.contains(resolved))) {
                    resolved = element;
                }
                restored.add(resolved);
            }
            return restored;
        }
        return value;
    }

    static String mapKey(Object value, String description) {
        if (value instanceof String || value instanceof NamespacedKey) {
            return value.toString();
        }
        if (value instanceof Keyed || value instanceof Sound || value instanceof PotionEffectType) {
            return registryKey(value, description);
        }
        throw new IllegalArgumentException("Unsupported " + description + " map key " + (value == null ? "null" : value.getClass().getName()));
    }

    static String registryKey(Object value, String description) {
        try {
            Object key = BukkitAdapter.ADAPTER.getRegistryKey(value);
            if (key instanceof String) {
                return requireKey((String) key);
            }
        }
        catch (RuntimeException | LinkageError ignored) {
        }
        if (value instanceof Keyed) {
            NamespacedKey key = ((Keyed) value).getKey();
            if (key != null) {
                return key.toString();
            }
        }
        if (value instanceof Sound && value instanceof Enum<?>) {
            return requireKey("minecraft:" + ((Enum<?>) value).name().toLowerCase(Locale.ROOT).replace('_', '.'));
        }
        if (value instanceof PotionEffectType) {
            @SuppressWarnings({ "deprecation", "removal" })
            String name = ((PotionEffectType) value).getName();
            if (name != null && !name.isEmpty()) {
                return requireKey("minecraft:" + name.toLowerCase(Locale.ROOT));
            }
        }
        throw new IllegalArgumentException("Unable to determine registry key for " + description + " type " + value.getClass().getName());
    }

    @SuppressWarnings({ "deprecation", "removal" })
    static NamespacedKey parseNamespacedKey(String value) {
        int separator = value.indexOf(':');
        if (separator <= 0 || separator == value.length() - 1 || value.indexOf(':', separator + 1) >= 0) {
            throw new IllegalArgumentException("Invalid namespaced key " + value);
        }
        return new NamespacedKey(value.substring(0, separator), value.substring(separator + 1));
    }

    static String requireKey(String value) {
        parseNamespacedKey(value);
        return value;
    }

    static Map<String, Integer> stringIdentifiers(String description, String[] dictionary) {
        Map<String, Integer> identifiers = new HashMap<>();
        for (int index = 0; index < dictionary.length; index++) {
            if (identifiers.put(dictionary[index], index) != null) {
                throw new IllegalStateException("Duplicate " + description + " dictionary value " + dictionary[index]);
            }
        }
        return Collections.unmodifiableMap(identifiers);
    }

    static int compareBytes(byte[] first, byte[] second) {
        int length = Math.min(first.length, second.length);
        for (int index = 0; index < length; index++) {
            int difference = Byte.toUnsignedInt(first[index]) - Byte.toUnsignedInt(second[index]);
            if (difference != 0) {
                return difference;
            }
        }
        return Integer.compare(first.length, second.length);
    }

    static CompactDoubleType compactDoubleType(double value) {
        long bits = Double.doubleToLongBits(value);
        if (bits == Double.doubleToLongBits(0.0)) {
            return CompactDoubleType.ZERO;
        }
        if (bits == Double.doubleToLongBits(1.0)) {
            return CompactDoubleType.ONE;
        }
        if (value != 0.0 && value >= Long.MIN_VALUE && value <= Long.MAX_VALUE && (double) (long) value == value) {
            return CompactDoubleType.INTEGER;
        }
        if ((double) (float) value == value) {
            return CompactDoubleType.FLOAT;
        }
        return CompactDoubleType.RAW;
    }

    static void requireDepth(String description, int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException(description + " exceeds the maximum nesting depth");
        }
    }

    static int unsignedVarSize(long value) {
        int size = 1;
        while ((value & ~0x7fL) != 0) {
            size++;
            value >>>= 7;
        }
        return size;
    }

    static int requireIdentifier(int id) {
        if (id < 0) throw new IllegalArgumentException("Unsupported metadata enum value");
        return id;
    }

    static String sanitizeMetadataText(String raw) {
        String text = sanitizePostgresText(raw);
        StringBuilder repaired = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isSurrogate(c)) continue;
            if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) { i++; continue; }
            if (repaired == null) repaired = new StringBuilder(text);
            repaired.setCharAt(i, '\uFFFD');
        }
        return repaired == null ? text : repaired.toString();
    }

    static void validateUnicode(String description, String value) {
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (Character.isHighSurrogate(character)) {
                if (++index >= value.length() || !Character.isLowSurrogate(value.charAt(index))) {
                    throw new IllegalArgumentException(description + " contains an unpaired Unicode surrogate");
                }
            }
            else if (Character.isLowSurrogate(character)) {
                throw new IllegalArgumentException(description + " contains an unpaired Unicode surrogate");
            }
        }
    }

    /**
     * Strips all NUL ({@code \u0000}) characters from text before PostgreSQL persistence or codec encoding.
     * PostgreSQL {@code TEXT}/{@code VARCHAR} rejects NUL bytes and aborts the entire transaction/COPY batch.
     */
    public static String sanitizePostgresText(String text) {
        if (text == null || text.indexOf('\0') < 0) {
            return text;
        }
        StringBuilder cleaned = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '\0') {
                cleaned.append(c);
            }
        }
        return cleaned.toString();
    }

    /**
     * Strips NUL characters and enforces a UTF-8 byte length ceiling without splitting surrogate pairs or multi-byte
     * code points.
     */
    public static String sanitizePostgresText(String text, int maxUtf8Bytes) {
        String sanitized = sanitizePostgresText(text);
        if (sanitized == null || maxUtf8Bytes <= 0) {
            return sanitized;
        }
        if (sanitized.length() * 3 <= maxUtf8Bytes) {
            return sanitized;
        }
        int utf8Bytes = 0;
        int i = 0;
        while (i < sanitized.length()) {
            int cp = sanitized.codePointAt(i);
            int cpBytes = utf8Length(cp);
            if (utf8Bytes + cpBytes > maxUtf8Bytes) {
                return sanitized.substring(0, i);
            }
            utf8Bytes += cpBytes;
            i += Character.charCount(cp);
        }
        return sanitized;
    }

    private static int utf8Length(int codePoint) {
        if (codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        if (codePoint <= 0xFFFF) {
            return 3;
        }
        return 4;
    }

    /**
     * Wraps a payload with a 1-byte header ({@link #HEADER_UNCOMPRESSED} or {@link #HEADER_LZ4}).
     * Payloads exceeding {@link #LZ4_COMPRESS_THRESHOLD} are LZ4-compressed whenever compression reduces size.
     */
    public static byte[] compress(byte[] payload) {
        if (payload == null) {
            return null;
        }
        if (payload.length > MAX_RAW_LENGTH) {
            throw new IllegalArgumentException("Payload exceeds maximum raw length of " + MAX_RAW_LENGTH + " bytes");
        }
        if (payload.length > LZ4_COMPRESS_THRESHOLD) {
            byte[] compressed = tryLz4Envelope(payload);
            if (compressed != null && compressed.length < payload.length + 1) {
                return compressed;
            }
        }
        if (payload.length >= MAX_ENCODED_LENGTH) throw new IllegalArgumentException("Metadata exceeds stored byte budget");
        byte[] wrapped = new byte[payload.length + 1];
        wrapped[0] = HEADER_UNCOMPRESSED;
        System.arraycopy(payload, 0, wrapped, 1, payload.length);
        return wrapped;
    }

    /**
     * Compresses a magic-prefixed codec payload into a 1-byte {@link #HEADER_LZ4} envelope only when
     * {@code payload.length > LZ4_COMPRESS_THRESHOLD} and the envelope is strictly smaller than {@code payload}.
     * Otherwise returns {@code payload} unchanged (zero overhead for small blobs).
     */
    public static byte[] compressIfBeneficial(byte[] payload) {
        if (payload == null) {
            return null;
        }
        if (payload.length > MAX_RAW_LENGTH) {
            throw new IllegalArgumentException("Payload exceeds maximum raw length of " + MAX_RAW_LENGTH + " bytes");
        }
        if (payload.length > LZ4_COMPRESS_THRESHOLD) {
            byte[] compressed = tryLz4Envelope(payload);
            if (compressed != null && compressed.length < payload.length) {
                return compressed;
            }
        }
        if (payload.length > MAX_ENCODED_LENGTH) throw new IllegalArgumentException("Metadata exceeds stored byte budget");
        return payload;
    }

    private static byte[] tryLz4Envelope(byte[] payload) {
        Lz4Compressor compressor = LZ4_COMPRESSOR.get();
        int maxCompressed = compressor.maxCompressedLength(payload.length);
        int lengthHeaderSize = unsignedVarSize(payload.length);
        byte[] buffer = new byte[1 + lengthHeaderSize + maxCompressed];
        buffer[0] = HEADER_LZ4;
        int offset = writeUnsignedVarInt(buffer, 1, payload.length);
        int compressedLength = compressor.compress(payload, 0, payload.length, buffer, offset, maxCompressed);
        int totalLength = offset + compressedLength;
        if (totalLength > MAX_ENCODED_LENGTH) {
            return null;
        }
        return Arrays.copyOf(buffer, totalLength);
    }

    /**
     * Transparently unwraps a 1-byte header payload ({@link #HEADER_UNCOMPRESSED} or {@link #HEADER_LZ4}) or returns
     * raw unprefixed codec bytes unchanged. Enforces {@link #MAX_ENCODED_LENGTH} before allocation to prevent LZ4
     * decompression bomb OOM attacks.
     */
    public static byte[] decompress(byte[] data) {
        if (data == null) {
            return null;
        }
        if (data.length > MAX_ENCODED_LENGTH) {
            throw new IllegalArgumentException("Compressed payload exceeds maximum size of " + MAX_ENCODED_LENGTH + " bytes");
        }
        if (data.length == 0) {
            return data;
        }
        byte flag = data[0];
        if (flag == HEADER_UNCOMPRESSED) {
            return Arrays.copyOfRange(data, 1, data.length);
        }
        if (flag == HEADER_LZ4) {
            return decompressLz4Envelope(data);
        }
        return data;
    }

    private static byte[] decompressLz4Envelope(byte[] data) {
        if (data.length < 3) {
            throw new IllegalArgumentException("Truncated LZ4 payload");
        }
        int position = 1;
        long uncompressedLengthLong = 0;
        int shift = 0;
        int bytesRead = 0;
        boolean done = false;
        while (position < data.length && bytesRead < 5) {
            int current = Byte.toUnsignedInt(data[position++]);
            uncompressedLengthLong |= (long) (current & 0x7F) << shift;
            bytesRead++;
            if ((current & 0x80) == 0) {
                done = true;
                break;
            }
            shift += 7;
        }
        if (!done || uncompressedLengthLong <= 0 || uncompressedLengthLong > MAX_RAW_LENGTH) {
            throw new IllegalArgumentException("Invalid or oversized LZ4 uncompressed length: " + uncompressedLengthLong);
        }
        if (unsignedVarSize(uncompressedLengthLong) != bytesRead) {
            throw new IllegalArgumentException("Non-canonical LZ4 uncompressed length header");
        }
        int uncompressedLength = (int) uncompressedLengthLong;
        int compressedLength = data.length - position;
        if (compressedLength <= 0) {
            throw new IllegalArgumentException("Missing LZ4 compressed body");
        }
        byte[] output = new byte[uncompressedLength];
        try {
            int actual = LZ4_DECOMPRESSOR.get().decompress(data, position, compressedLength, output, 0, uncompressedLength);
            if (actual != uncompressedLength) {
                throw new IllegalArgumentException("LZ4 decompressed length mismatch: expected " + uncompressedLength + ", got " + actual);
            }
            return output;
        }
        catch (MalformedInputException exception) {
            throw new IllegalArgumentException("Malformed LZ4 payload", exception);
        }
    }

    static boolean matchesEnvelopeMagic(byte[] data, int magicFirst, int magicSecond) {
        if (data == null || data.length < 2 || data.length > MAX_ENCODED_LENGTH) {
            return false;
        }
        if (Byte.toUnsignedInt(data[0]) == magicFirst && Byte.toUnsignedInt(data[1]) == magicSecond) {
            return true;
        }
        if (data[0] == HEADER_UNCOMPRESSED) {
            return data.length >= 3
                    && Byte.toUnsignedInt(data[1]) == magicFirst
                    && Byte.toUnsignedInt(data[2]) == magicSecond;
        }
        if (data[0] == HEADER_LZ4) {
            try {
                byte[] raw = decompressLz4Envelope(data);
                return raw.length >= 2
                        && Byte.toUnsignedInt(raw[0]) == magicFirst
                        && Byte.toUnsignedInt(raw[1]) == magicSecond;
            }
            catch (IllegalArgumentException ignored) {
                return false;
            }
        }
        return false;
    }

    private static int writeUnsignedVarInt(byte[] target, int offset, int value) {
        long v = value & 0xFFFFFFFFL;
        while ((v & ~0x7FL) != 0) {
            target[offset++] = (byte) (((int) v & 0x7F) | 0x80);
            v >>>= 7;
        }
        target[offset++] = (byte) v;
        return offset;
    }

    static class Output {

        private final String description;
        private byte[] data;
        private int size;

        Output(String description) {
            this(description, 128);
        }

        Output(String description, int initialCapacity) {
            this.description = description;
            this.data = new byte[initialCapacity];
        }

        final void write(int value) {
            requireCapacity(1);
            data[size++] = (byte) value;
        }

        final void write(byte[] value, int offset, int length) {
            Objects.checkFromIndexSize(offset, length, value.length);
            requireCapacity(length);
            System.arraycopy(value, offset, data, size, length);
            size += length;
        }

        final byte[] toByteArray() {
            return Arrays.copyOf(data, size);
        }

        final void writeInt(int value) {
            write(value >>> 24);
            write(value >>> 16);
            write(value >>> 8);
            write(value);
        }

        final void writeLong(long value) {
            write((int) (value >>> 56));
            write((int) (value >>> 48));
            write((int) (value >>> 40));
            write((int) (value >>> 32));
            write((int) (value >>> 24));
            write((int) (value >>> 16));
            write((int) (value >>> 8));
            write((int) value);
        }

        final void writeLength(int value) {
            if (value < 0 || value > MAX_CONTAINER_LENGTH) {
                throw new IllegalArgumentException(description + " collection exceeds the maximum size");
            }
            writeVarUnsigned(value);
        }

        final void writeByteLength(int value) {
            if (value < 0 || value > MAX_RAW_LENGTH) {
                throw new IllegalArgumentException(description + " binary value exceeds the maximum size");
            }
            writeVarUnsigned(value);
        }

        final void writeZigZag(long value) {
            writeVarUnsigned((value << 1) ^ (value >> 63));
        }

        final void writeVarUnsigned(long value) {
            while ((value & ~0x7fL) != 0) {
                write(((int) value & 0x7f) | 0x80);
                value >>>= 7;
            }
            write((int) value);
        }

        private void requireCapacity(int additional) {
            if (additional < 0 || size > MAX_RAW_LENGTH - additional) {
                throw new IllegalArgumentException(description + " exceeds the maximum encoded size");
            }
            int required = size + additional;
            if (required > data.length) {
                data = Arrays.copyOf(data, Math.max(required, Math.min(MAX_RAW_LENGTH, data.length << 1)));
            }
        }
    }

    static class Input {

        private final byte[] data;
        private final String description;
        private final String valueDescription;
        private int position;

        Input(byte[] data, String description) {
            this.data = data;
            this.description = description;
            this.valueDescription = description.toLowerCase(Locale.ROOT);
        }

        final int[] readIntArray() {
            int length = readLength("integer array");
            int[] values = new int[length];
            for (int index = 0; index < length; index++) {
                values[index] = checkedInteger(readZigZag());
            }
            return values;
        }

        final long[] readLongArray() {
            int length = readLength("long array");
            long[] values = new long[length];
            for (int index = 0; index < length; index++) {
                values[index] = readZigZag();
            }
            return values;
        }

        final float readFloat() {
            int bits = readInt();
            float value = Float.intBitsToFloat(bits);
            if (Float.floatToIntBits(value) != bits) {
                throw new IllegalArgumentException(description + " contains a noncanonical float");
            }
            return value;
        }

        final double readRawDouble() {
            long bits = readLong();
            double value = Double.longBitsToDouble(bits);
            if (!Double.isFinite(value) || compactDoubleType(value) != CompactDoubleType.RAW) {
                throw new IllegalArgumentException(description + " contains a noncanonical double");
            }
            return value;
        }

        final double readIntegralDouble() {
            long integer = readZigZag();
            double value = integer;
            if ((long) value != integer || compactDoubleType(value) != CompactDoubleType.INTEGER) {
                throw new IllegalArgumentException(description + " contains a noncanonical integral double");
            }
            return value;
        }

        final double readFloatDouble() {
            float value = readFloat();
            double result = value;
            if (!Double.isFinite(result) || compactDoubleType(result) != CompactDoubleType.FLOAT) {
                throw new IllegalArgumentException(description + " contains a noncanonical float-backed double");
            }
            return result;
        }

        final double readSpecialDouble() {
            switch (readUnsignedByte()) {
                case 0:
                    return Double.NaN;
                case 1:
                    return Double.POSITIVE_INFINITY;
                case 2:
                    return Double.NEGATIVE_INFINITY;
                default:
                    throw new IllegalArgumentException("Invalid special double " + valueDescription + " value");
            }
        }

        final int readLength(String valueType) {
            long value = readVarUnsigned();
            if (value < 0 || value > MAX_CONTAINER_LENGTH) {
                throw new IllegalArgumentException(description + " " + valueType + " exceeds the maximum size");
            }
            return (int) value;
        }

        final int readByteLength() {
            long value = readVarUnsigned();
            if (value < 0 || value > MAX_RAW_LENGTH) {
                throw new IllegalArgumentException(description + " binary value exceeds the maximum size");
            }
            return (int) value;
        }

        final byte[] readBytes(int length) {
            if (length > remaining()) {
                throw new IllegalArgumentException(description + " value exceeds the remaining input");
            }
            byte[] value = new byte[length];
            System.arraycopy(data, position, value, 0, length);
            position += length;
            return value;
        }

        final String readUtf8(int length) {
            if (length > remaining()) {
                throw new IllegalArgumentException(description + " string exceeds the remaining input");
            }
            try {
                String value = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(data, position, length))
                        .toString();
                position += length;
                return value;
            }
            catch (CharacterCodingException exception) {
                throw new IllegalArgumentException(description + " string is not valid UTF-8", exception);
            }
        }

        final int readUnsignedByte() {
            if (position >= data.length) {
                throw new IllegalArgumentException(description + " ended unexpectedly");
            }
            return Byte.toUnsignedInt(data[position++]);
        }

        final int readInt() {
            return readUnsignedByte() << 24
                    | readUnsignedByte() << 16
                    | readUnsignedByte() << 8
                    | readUnsignedByte();
        }

        final long readLong() {
            return (long) readUnsignedByte() << 56
                    | (long) readUnsignedByte() << 48
                    | (long) readUnsignedByte() << 40
                    | (long) readUnsignedByte() << 32
                    | (long) readUnsignedByte() << 24
                    | (long) readUnsignedByte() << 16
                    | (long) readUnsignedByte() << 8
                    | readUnsignedByte();
        }

        final long readZigZag() {
            long value = readVarUnsigned();
            return (value >>> 1) ^ -(value & 1);
        }

        final long readVarUnsigned() {
            long value = 0;
            for (int index = 0, shift = 0; index < 10; index++, shift += 7) {
                int current = readUnsignedByte();
                if (index == 9 && (current & 0xfe) != 0) {
                    throw new IllegalArgumentException(description + " variable integer is out of range");
                }
                value |= (long) (current & 0x7f) << shift;
                if ((current & 0x80) == 0) {
                    if (unsignedVarSize(value) != index + 1) {
                        throw new IllegalArgumentException(description + " variable integer is not canonical");
                    }
                    return value;
                }
            }
            throw new IllegalArgumentException(description + " variable integer is too long");
        }

        final int remaining() {
            return data.length - position;
        }

        final int position() {
            return position;
        }

        final byte[] bytesSince(int start) {
            if (start < 0 || start > position) {
                throw new IllegalArgumentException("Invalid binary input range");
            }
            return Arrays.copyOfRange(data, start, position);
        }

        final short checkedShort(long value) {
            if (value < Short.MIN_VALUE || value > Short.MAX_VALUE) {
                throw new IllegalArgumentException(description + " short is out of range");
            }
            return (short) value;
        }

        final int checkedInteger(long value) {
            if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(description + " integer is out of range");
            }
            return (int) value;
        }

        final void requireEnd() {
            if (position != data.length) {
                throw new IllegalArgumentException(description + " contains trailing bytes");
            }
        }
    }
}
