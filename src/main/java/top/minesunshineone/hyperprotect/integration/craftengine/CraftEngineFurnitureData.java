package top.minesunshineone.hyperprotect.integration.craftengine;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Compact 7-segment marker codec and PDC metadata wrapper for CraftEngine custom furniture.
 *
 * <p>Marker format (stored in {@code hp_block.blockdata} via direct UTF-8 passthrough):
 * {@code craftengine:furniture[<b64(id)>|<b64(variant)>|<x>|<y>|<z>|<yaw>|<pitch>]}
 */
public final class CraftEngineFurnitureData {

    public static final String MARKER_PREFIX = "craftengine:furniture[";
    public static final String MARKER_SUFFIX = "]";
    public static final String META_PDC_KEY = "ce_furniture_pdc";

    private CraftEngineFurnitureData() {
        throw new IllegalStateException("Utility class");
    }

    public static boolean isFurnitureMarker(String data) {
        return data != null
                && data.length() > MARKER_PREFIX.length() + MARKER_SUFFIX.length()
                && data.startsWith(MARKER_PREFIX)
                && data.endsWith(MARKER_SUFFIX);
    }

    public static String encode(String furnitureId, String variant, double x, double y, double z, float yaw, float pitch) {
        if (furnitureId == null || furnitureId.isEmpty()) {
            throw new IllegalArgumentException("furnitureId must not be empty");
        }
        String normalizedId = furnitureId.toLowerCase(Locale.ROOT);
        String safeVariant = variant == null ? "" : variant;
        String encodedId = Base64.getUrlEncoder().withoutPadding().encodeToString(normalizedId.getBytes(StandardCharsets.UTF_8));
        String encodedVariant = Base64.getUrlEncoder().withoutPadding().encodeToString(safeVariant.getBytes(StandardCharsets.UTF_8));
        return MARKER_PREFIX
                + encodedId + "|"
                + encodedVariant + "|"
                + formatDouble(x) + "|"
                + formatDouble(y) + "|"
                + formatDouble(z) + "|"
                + formatFloat(yaw) + "|"
                + formatFloat(pitch)
                + MARKER_SUFFIX;
    }

    public static ParsedFurniture parse(String marker) {
        if (!isFurnitureMarker(marker)) {
            return null;
        }
        String body = marker.substring(MARKER_PREFIX.length(), marker.length() - MARKER_SUFFIX.length());
        String[] parts = body.split("\\|", -1);
        if (parts.length != 7) {
            return null;
        }
        try {
            String id = decodeBase64(parts[0]);
            if (id == null || id.isEmpty()) {
                return null;
            }
            String variant = decodeBase64(parts[1]);
            double x = Double.parseDouble(parts[2]);
            double y = Double.parseDouble(parts[3]);
            double z = Double.parseDouble(parts[4]);
            float yaw = Float.parseFloat(parts[5]);
            float pitch = Float.parseFloat(parts[6]);
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || !Float.isFinite(yaw) || !Float.isFinite(pitch)) {
                return null;
            }
            return new ParsedFurniture(id.toLowerCase(Locale.ROOT), variant == null ? "" : variant, x, y, z, yaw, pitch);
        }
        catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static String extractId(String marker) {
        if (!isFurnitureMarker(marker)) {
            return null;
        }
        int start = MARKER_PREFIX.length();
        int sep = marker.indexOf('|', start);
        if (sep <= start) {
            return null;
        }
        try {
            String decoded = decodeBase64(marker.substring(start, sep));
            return decoded == null || decoded.isEmpty() ? null : decoded.toLowerCase(Locale.ROOT);
        }
        catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static List<Object> wrapPdcMeta(byte[] pdcBytes) {
        if (pdcBytes == null || pdcBytes.length == 0) {
            return null;
        }
        Map<String, Object> entry = new LinkedHashMap<>(2);
        entry.put(META_PDC_KEY, pdcBytes);
        return Collections.singletonList(entry);
    }

    public static byte[] extractPdcMeta(List<?> meta) {
        if (meta == null || meta.isEmpty()) {
            return null;
        }
        for (Object item : meta) {
            if (item instanceof Map<?, ?> map) {
                Object value = map.get(META_PDC_KEY);
                if (value instanceof byte[] bytes && bytes.length > 0) {
                    return bytes;
                }
            }
        }
        return null;
    }

    private static String decodeBase64(String encoded) {
        if (encoded == null || encoded.isEmpty()) {
            return "";
        }
        try {
            return new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
        }
        catch (IllegalArgumentException urlFailure) {
            return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
        }
    }

    private static String formatDouble(double value) {
        return Double.toString(value);
    }

    private static String formatFloat(float value) {
        return Float.toString(value);
    }

    public record ParsedFurniture(String id, String variant, double x, double y, double z, float yaw, float pitch) {
    }
}
