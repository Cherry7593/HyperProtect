package net.coreprotect.utility;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.bukkit.Material;
import org.bukkit.entity.Painting;

import net.coreprotect.config.ConfigHandler;

public class MaterialUtils {

    private static final String NAMESPACE = "minecraft:";

    /**
     * Zero-allocation immutable lookup maps for standard Bukkit materials
     * (upper-case, lower-case, and {@code minecraft:}-prefixed keys).
     */
    private static final Map<String, Material> STANDARD_TYPES = buildStandardTypes();
    private static final EnumMap<Material, String> NAMESPACED_LOWER_NAMES = buildNamespacedLowerNames();

    private static Map<String, Material> buildStandardTypes() {
        Material[] values = Material.values();
        Map<String, Material> map = new HashMap<>(values.length * 4);
        for (Material m : values) {
            String upper = m.name();
            if (upper.startsWith(Material.LEGACY_PREFIX)) {
                continue;
            }
            String lower = upper.toLowerCase(Locale.ROOT);
            map.put(upper, m);
            map.put(lower, m);
            map.put("MINECRAFT:" + upper, m);
            map.put(NAMESPACE + lower, m);
        }
        return Map.copyOf(map);
    }

    private static EnumMap<Material, String> buildNamespacedLowerNames() {
        EnumMap<Material, String> map = new EnumMap<>(Material.class);
        for (Material m : Material.values()) {
            map.put(m, NAMESPACE + m.name().toLowerCase(Locale.ROOT));
        }
        return map;
    }

    public static Map<String, Material> standardTypes() {
        return STANDARD_TYPES;
    }

    private MaterialUtils() {
        throw new IllegalStateException("Utility class");
    }

    public static int getBlockId(Material material) {
        if (material == null) {
            material = Material.AIR;
        }
        String cached = NAMESPACED_LOWER_NAMES.get(material);
        return ConfigHandler.resolveIdentifierId(ConfigHandler.CacheType.MATERIALS, cached != null ? cached : (NAMESPACE + material.name().toLowerCase(Locale.ROOT)), true);
    }

    public static int getBlockId(String blockData, Material fallback, boolean internal) {
        String name = BlockTypeUtils.getBlockDataKey(blockData);
        if (name.length() == 0 && fallback != null) {
            name = fallback.getKey().toString();
        }

        return name.length() == 0 ? -1 : getBlockId(name, internal);
    }

    public static int getBlockId(String name, boolean internal) {
        name = name.toLowerCase(Locale.ROOT).trim();
        if (!name.contains(":")) {
            name = NAMESPACE + name;
        }
        return ConfigHandler.resolveIdentifierId(ConfigHandler.CacheType.MATERIALS, name, internal);
    }

    public static int getBlockdataId(String data, boolean internal) {
        data = data.toLowerCase(Locale.ROOT).trim();
        return ConfigHandler.resolveIdentifierId(ConfigHandler.CacheType.BLOCKDATA, data, internal);
    }

    public static String getBlockDataString(int id) {
        // Internal ID pulled from DB
        String blockdata = ConfigHandler.getIdentifierValue(ConfigHandler.CacheType.BLOCKDATA, id);
        return blockdata == null ? "" : blockdata;
    }

    public static String getBlockName(int id) {
        String name = ConfigHandler.getIdentifierValue(ConfigHandler.CacheType.MATERIALS, id);
        return name == null ? "" : name;
    }

    public static String getBlockDisplayName(int id, int data) {
        Material material = getType(id);
        if (material != null) {
            return StringUtils.nameFilter(material.name().toLowerCase(Locale.ROOT), data);
        }

        return getBlockName(id);
    }

    public static String getBlockNameShort(int id) {
        String name = getBlockName(id);
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    public static Material getType(int id) {
        // Internal ID pulled from DB
        return id > 0 ? getTypeFromStoredName(getBlockName(id)) : null;
    }

    public static Material getTypeFromStoredName(String blockName) {
        if (blockName == null || blockName.isEmpty()) {
            return null;
        }
        // Fast zero-allocation lookup for standard namespaced/plain materials
        Material fast = STANDARD_TYPES.get(blockName);
        if (fast != null) {
            return fast;
        }

        String name = blockName.toUpperCase(Locale.ROOT);
        fast = STANDARD_TYPES.get(name);
        if (fast != null) {
            return fast;
        }

        if (name.startsWith("MINECRAFT:")) {
            name = name.substring("MINECRAFT:".length());
        }
        else if (name.indexOf(':') >= 0) {
            return null;
        }

        if (name.isEmpty()) {
            return null;
        }

        if (net.coreprotect.bukkit.BukkitAdapter.ADAPTER != null) {
            name = net.coreprotect.bukkit.BukkitAdapter.ADAPTER.parseLegacyName(name);
        }
        Material material = STANDARD_TYPES.get(name);
        if (material == null) {
            material = Material.getMaterial(name);
        }

        if (material == null && Material.getMaterial(Material.LEGACY_PREFIX + name) != null) {
            material = Material.getMaterial(name, true);
        }

        return material;
    }

    public static Material getType(String name) {
        // Name entered by user
        if (name == null) {
            return null;
        }
        Material fast = STANDARD_TYPES.get(name);
        if (fast != null) {
            return fast;
        }

        name = name.toUpperCase(Locale.ROOT).trim();
        if (!name.isEmpty() && !name.startsWith("#")) {
            fast = STANDARD_TYPES.get(name);
            if (fast != null) {
                return fast;
            }
            if (name.startsWith("MINECRAFT:")) {
                name = name.substring("MINECRAFT:".length());
            }
            else if (name.indexOf(':') >= 0) {
                return null;
            }

            if (name.isEmpty()) {
                return null;
            }

            if (net.coreprotect.bukkit.BukkitAdapter.ADAPTER != null) {
                name = net.coreprotect.bukkit.BukkitAdapter.ADAPTER.parseLegacyName(name);
            }
            fast = STANDARD_TYPES.get(name);
            if (fast != null) {
                return fast;
            }
            return isEnumName(name) ? Material.getMaterial(name) : Material.matchMaterial(name);
        }

        return null;
    }

    // matchMaterial only uppercases and strips whitespace and non-word characters before getMaterial, none of which changes an A-Z, 0-9 and underscore name
    private static boolean isEnumName(String name) {
        for (int index = 0; index < name.length(); index++) {
            char character = name.charAt(index);
            if ((character < 'A' || character > 'Z') && (character < '0' || character > '9') && character != '_') {
                return false;
            }
        }

        return !name.isEmpty();
    }

    public static int getArtId(String name, boolean internal) {
        name = name.toLowerCase(Locale.ROOT).trim();
        return ConfigHandler.resolveIdentifierId(ConfigHandler.CacheType.ART, name, internal);
    }

    public static String getPaintingArtName(Painting painting) {
        return net.coreprotect.bukkit.BukkitAdapter.ADAPTER != null ? net.coreprotect.bukkit.BukkitAdapter.ADAPTER.getPaintingArtKey(painting) : "";
    }

    public static String getArtName(int id) {
        // Internal ID pulled from DB
        String artName = ConfigHandler.getIdentifierValue(ConfigHandler.CacheType.ART, id);
        return artName == null ? "" : artName;
    }

    public static boolean listContains(Set<Material> list, Material value) {
        return list != null && value != null && list.contains(value);
    }

    public static int rolledBack(int rolledBack, boolean isInventory) {
        switch (rolledBack) {
            case 1: // just block rolled back
                return isInventory ? 0 : 1;
            case 2: // just inventory rolled back
                return isInventory ? 1 : 0;
            case 3: // block and inventory rolled back
                return 1;
            default: // no rollbacks
                return 0;
        }
    }

    public static int toggleRolledBack(int rolledBack, boolean isInventory) {
        switch (rolledBack) {
            case 1: // just block rolled back
                return isInventory ? 3 : 0;
            case 2: // just inventory rolled back
                return isInventory ? 0 : 3;
            case 3: // block and inventory rolled back
                return isInventory ? 1 : 2;
            default: // no rollbacks
                return isInventory ? 2 : 1;
        }
    }
}
