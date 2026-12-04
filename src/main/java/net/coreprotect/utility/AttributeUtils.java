package net.coreprotect.utility;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.bukkit.Keyed;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.attribute.Attributable;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.EntityType;

public final class AttributeUtils {

    /**
     * Attribute base values that entity kill data can leave out, frozen from the 26.2 attribute registry defaults.
     * Kill data marks each left-out attribute with the bit of its position here, and a restore sets exactly this
     * value, whatever the defaults of the restoring server are. Entries may only be appended: changing or reordering
     * one would change what the bits of stored kill data mean. The bits are a long, so at most 64 entries fit.
     */
    private static final List<BaselineAttribute> BASELINE = List.of(
            new BaselineAttribute("air_drag_modifier", 1.0),
            new BaselineAttribute("armor", 0.0),
            new BaselineAttribute("armor_toughness", 0.0),
            new BaselineAttribute("attack_damage", 2.0),
            new BaselineAttribute("attack_knockback", 0.0),
            new BaselineAttribute("attack_speed", 4.0),
            new BaselineAttribute("below_name_distance", 10.0),
            new BaselineAttribute("block_break_speed", 1.0),
            new BaselineAttribute("block_interaction_range", 4.5),
            new BaselineAttribute("bounciness", 0.0),
            new BaselineAttribute("burning_time", 1.0),
            new BaselineAttribute("camera_distance", 4.0),
            new BaselineAttribute("entity_interaction_range", 3.0),
            new BaselineAttribute("explosion_knockback_resistance", 0.0),
            new BaselineAttribute("fall_damage_multiplier", 1.0),
            new BaselineAttribute("flying_speed", 0.4),
            new BaselineAttribute("follow_range", 32.0),
            new BaselineAttribute("friction_modifier", 1.0),
            new BaselineAttribute("gravity", 0.08),
            new BaselineAttribute("jump_strength", 0.41999998688697815),
            new BaselineAttribute("knockback_resistance", 0.0),
            new BaselineAttribute("luck", 0.0),
            new BaselineAttribute("max_absorption", 0.0),
            new BaselineAttribute("max_health", 20.0),
            new BaselineAttribute("mining_efficiency", 0.0),
            new BaselineAttribute("movement_efficiency", 0.0),
            new BaselineAttribute("movement_speed", 0.7),
            new BaselineAttribute("name_tag_distance", 64.0),
            new BaselineAttribute("oxygen_bonus", 0.0),
            new BaselineAttribute("safe_fall_distance", 3.0),
            new BaselineAttribute("scale", 1.0),
            new BaselineAttribute("sneaking_speed", 0.3),
            new BaselineAttribute("spawn_reinforcements", 0.0),
            new BaselineAttribute("step_height", 0.6),
            new BaselineAttribute("submerged_mining_speed", 0.2),
            new BaselineAttribute("sweeping_damage_ratio", 0.0),
            new BaselineAttribute("tempt_range", 10.0),
            new BaselineAttribute("water_movement_efficiency", 0.0),
            new BaselineAttribute("waypoint_receive_range", 0.0),
            new BaselineAttribute("waypoint_transmit_range", 0.0)
    );

    private static final Map<String, Integer> BASELINE_BIT_BY_KEY = buildBaselineBitIndex();
    private static final Map<EntityType, Map<String, Double>> SPECIES_OVERRIDES = buildSpeciesOverrides();

    private static Map<String, Integer> buildBaselineBitIndex() {
        Map<String, Integer> index = new HashMap<>(BASELINE.size() * 2);
        for (int bit = 0; bit < BASELINE.size(); bit++) {
            index.put(BASELINE.get(bit).key, bit);
        }
        return Collections.unmodifiableMap(index);
    }

    /**
     * Species-specific vanilla 1.21+ attribute base overrides relative to {@link #BASELINE}.
     * Used for lossless species baseline diffing so normal mobs store only modified attributes (<60B/entity).
     */
    private static Map<EntityType, Map<String, Double>> buildSpeciesOverrides() {
        EnumMap<EntityType, Map<String, Double>> map = new EnumMap<>(EntityType.class);
        registerSpecies(map, "ZOMBIE", Map.of("follow_range", 35.0, "movement_speed", 0.23, "attack_damage", 3.0, "armor", 2.0));
        registerSpecies(map, "ZOMBIE_VILLAGER", Map.of("follow_range", 35.0, "movement_speed", 0.23, "attack_damage", 3.0, "armor", 2.0));
        registerSpecies(map, "HUSK", Map.of("follow_range", 35.0, "movement_speed", 0.23, "attack_damage", 3.0, "armor", 2.0));
        registerSpecies(map, "DROWNED", Map.of("follow_range", 35.0, "movement_speed", 0.23, "attack_damage", 3.0, "armor", 2.0));
        registerSpecies(map, "ZOMBIFIED_PIGLIN", Map.of("follow_range", 35.0, "movement_speed", 0.23, "attack_damage", 5.0, "armor", 2.0));
        registerSpecies(map, "SKELETON", Map.of("movement_speed", 0.25));
        registerSpecies(map, "STRAY", Map.of("movement_speed", 0.25));
        registerSpecies(map, "BOGGED", Map.of("max_health", 16.0, "movement_speed", 0.25));
        registerSpecies(map, "WITHER_SKELETON", Map.of("movement_speed", 0.25, "attack_damage", 4.0));
        registerSpecies(map, "CREEPER", Map.of("movement_speed", 0.25));
        registerSpecies(map, "SPIDER", Map.of("max_health", 16.0, "movement_speed", 0.3));
        registerSpecies(map, "CAVE_SPIDER", Map.of("max_health", 12.0, "movement_speed", 0.3));
        registerSpecies(map, "ENDERMAN", Map.of("max_health", 40.0, "movement_speed", 0.3, "attack_damage", 7.0, "follow_range", 64.0, "step_height", 1.0));
        registerSpecies(map, "VILLAGER", Map.of("movement_speed", 0.5, "follow_range", 48.0));
        registerSpecies(map, "WANDERING_TRADER", Map.of("movement_speed", 0.5, "follow_range", 48.0));
        registerSpecies(map, "WITCH", Map.of("max_health", 26.0, "movement_speed", 0.25));
        registerSpecies(map, "PILLAGER", Map.of("max_health", 24.0, "movement_speed", 0.35, "attack_damage", 5.0, "follow_range", 32.0));
        registerSpecies(map, "VINDICATOR", Map.of("max_health", 24.0, "movement_speed", 0.35, "attack_damage", 5.0, "follow_range", 12.0));
        registerSpecies(map, "EVOKER", Map.of("max_health", 24.0, "movement_speed", 0.5, "follow_range", 12.0));
        registerSpecies(map, "RAVAGER", Map.of("max_health", 100.0, "movement_speed", 0.3, "knockback_resistance", 0.75, "attack_damage", 12.0, "attack_knockback", 1.5, "follow_range", 32.0, "step_height", 1.0));
        registerSpecies(map, "COW", Map.of("max_health", 10.0, "movement_speed", 0.2));
        registerSpecies(map, "MOOSHROOM", Map.of("max_health", 10.0, "movement_speed", 0.2));
        registerSpecies(map, "PIG", Map.of("max_health", 10.0, "movement_speed", 0.25));
        registerSpecies(map, "SHEEP", Map.of("max_health", 8.0, "movement_speed", 0.23));
        registerSpecies(map, "CHICKEN", Map.of("max_health", 4.0, "movement_speed", 0.25));
        registerSpecies(map, "RABBIT", Map.of("max_health", 3.0, "movement_speed", 0.3));
        registerSpecies(map, "FOX", Map.of("max_health", 10.0, "movement_speed", 0.3, "follow_range", 32.0, "attack_damage", 2.0, "safe_fall_distance", 5.0));
        registerSpecies(map, "WOLF", Map.of("max_health", 8.0, "movement_speed", 0.3, "attack_damage", 4.0));
        registerSpecies(map, "CAT", Map.of("max_health", 10.0, "movement_speed", 0.3, "attack_damage", 3.0));
        registerSpecies(map, "OCELOT", Map.of("max_health", 10.0, "movement_speed", 0.3, "attack_damage", 3.0));
        registerSpecies(map, "BEE", Map.of("max_health", 10.0, "flying_speed", 0.6, "movement_speed", 0.3, "attack_damage", 2.0, "follow_range", 48.0));
        registerSpecies(map, "HORSE", Map.of("step_height", 1.0, "follow_range", 16.0));
        registerSpecies(map, "DONKEY", Map.of("step_height", 1.0, "follow_range", 16.0));
        registerSpecies(map, "MULE", Map.of("step_height", 1.0, "follow_range", 16.0));
        registerSpecies(map, "CAMEL", Map.of("max_health", 32.0, "movement_speed", 0.09, "jump_strength", 0.42, "step_height", 1.5));
        registerSpecies(map, "LLAMA", Map.of("movement_speed", 0.175, "follow_range", 40.0, "step_height", 1.0));
        registerSpecies(map, "IRON_GOLEM", Map.of("max_health", 100.0, "movement_speed", 0.25, "knockback_resistance", 1.0, "attack_damage", 15.0, "step_height", 1.0));
        registerSpecies(map, "SNOW_GOLEM", Map.of("max_health", 4.0, "movement_speed", 0.2));
        registerSpecies(map, "BLAZE", Map.of("attack_damage", 6.0, "movement_speed", 0.23, "follow_range", 48.0));
        registerSpecies(map, "GHAST", Map.of("max_health", 10.0, "follow_range", 100.0));
        registerSpecies(map, "PIGLIN", Map.of("max_health", 16.0, "movement_speed", 0.35, "attack_damage", 5.0));
        registerSpecies(map, "PIGLIN_BRUTE", Map.of("max_health", 50.0, "movement_speed", 0.35, "attack_damage", 7.0));
        registerSpecies(map, "HOGLIN", Map.of("max_health", 40.0, "movement_speed", 0.3, "knockback_resistance", 0.6, "attack_knockback", 1.0, "attack_damage", 6.0));
        registerSpecies(map, "GUARDIAN", Map.of("max_health", 30.0, "attack_damage", 6.0, "movement_speed", 0.5));
        registerSpecies(map, "ELDER_GUARDIAN", Map.of("max_health", 80.0, "attack_damage", 8.0, "movement_speed", 0.3));
        registerSpecies(map, "SHULKER", Map.of("max_health", 30.0));
        registerSpecies(map, "PHANTOM", Map.of("max_health", 20.0, "attack_damage", 2.0));
        registerSpecies(map, "WITHER", Map.of("max_health", 300.0, "movement_speed", 0.6, "flying_speed", 0.6, "follow_range", 40.0, "armor", 4.0));
        registerSpecies(map, "WARDEN", Map.of("max_health", 500.0, "movement_speed", 0.3, "knockback_resistance", 1.0, "attack_knockback", 1.5, "attack_damage", 30.0));
        registerSpecies(map, "ENDER_DRAGON", Map.of("max_health", 200.0));
        registerSpecies(map, "AXOLOTL", Map.of("max_health", 14.0, "movement_speed", 1.0, "attack_damage", 2.0, "step_height", 1.0));
        registerSpecies(map, "GOAT", Map.of("max_health", 10.0, "movement_speed", 0.2, "attack_damage", 2.0));
        registerSpecies(map, "FROG", Map.of("max_health", 10.0, "movement_speed", 1.0, "attack_damage", 10.0, "step_height", 1.0));
        registerSpecies(map, "ALLAY", Map.of("max_health", 20.0, "flying_speed", 0.1, "movement_speed", 0.1, "attack_damage", 2.0, "follow_range", 48.0));
        registerSpecies(map, "SNIFFER", Map.of("max_health", 14.0, "movement_speed", 0.09));
        registerSpecies(map, "ARMADILLO", Map.of("max_health", 12.0, "movement_speed", 0.14));
        registerSpecies(map, "BREEZE", Map.of("max_health", 30.0, "movement_speed", 0.63, "follow_range", 24.0, "attack_damage", 3.0));
        registerSpecies(map, "TURTLE", Map.of("max_health", 30.0, "movement_speed", 0.25));
        registerSpecies(map, "PANDA", Map.of("max_health", 20.0, "movement_speed", 0.15, "attack_damage", 6.0));
        registerSpecies(map, "PARROT", Map.of("max_health", 6.0, "flying_speed", 0.4, "movement_speed", 0.2, "attack_damage", 3.0));
        registerSpecies(map, "SQUID", Map.of("max_health", 10.0));
        registerSpecies(map, "GLOW_SQUID", Map.of("max_health", 10.0));
        registerSpecies(map, "BAT", Map.of("max_health", 6.0));
        registerSpecies(map, "PLAYER", Map.of("attack_damage", 1.0, "movement_speed", 0.1, "attack_speed", 4.0, "luck", 0.0));
        return Collections.unmodifiableMap(map);
    }

    private static void registerSpecies(EnumMap<EntityType, Map<String, Double>> target, String entityName, Map<String, Double> overrides) {
        try {
            EntityType type = EntityType.valueOf(entityName);
            target.put(type, overrides);
        }
        catch (IllegalArgumentException ignored) {
            // Forward/backward compatibility across Paper API builds
        }
    }

    private AttributeUtils() {
        throw new IllegalStateException("Utility class");
    }

    public static Attribute resolve(Object value) {
        if (value instanceof Attribute) {
            return (Attribute) value;
        }
        NamespacedKey key = key(value);
        Attribute exact = Registry.ATTRIBUTE.get(key);
        return exact != null ? exact : resolveKey(key, Registry.ATTRIBUTE);
    }

    static Attribute resolve(Object value, Iterable<Attribute> attributes) {
        if (value instanceof Attribute) {
            return (Attribute) value;
        }
        return resolveKey(key(value), attributes);
    }

    private static Attribute resolveKey(NamespacedKey key, Iterable<Attribute> attributes) {
        String normalized = normalize(key.getKey());
        Attribute alias = null;
        for (Attribute candidate : attributes) {
            NamespacedKey candidateKey = ((Keyed) candidate).getKey();
            if (key.equals(candidateKey)) {
                return candidate;
            }
            if (alias == null && key.getNamespace().equals(NamespacedKey.MINECRAFT)
                    && candidateKey.getNamespace().equals(NamespacedKey.MINECRAFT)
                    && normalized.equals(normalize(candidateKey.getKey()))) {
                alias = candidate;
            }
        }
        if (alias != null) {
            return alias;
        }
        throw new IllegalArgumentException("Unknown attribute key " + key);
    }

    private static NamespacedKey key(Object value) {
        if (value instanceof NamespacedKey) {
            return (NamespacedKey) value;
        }
        if (value instanceof Keyed) {
            return ((Keyed) value).getKey();
        }
        if (!(value instanceof String)) {
            throw new IllegalArgumentException("Invalid attribute key " + value);
        }

        String name = (String) value;
        if (name.indexOf(':') < 0 && name.equals(name.toUpperCase(Locale.ROOT))) {
            name = name.toLowerCase(Locale.ROOT);
            int separator = name.indexOf('_');
            if (separator > 0 && isLegacyCategory(name.substring(0, separator))) {
                name = name.substring(0, separator) + '.' + name.substring(separator + 1);
            }
        }
        NamespacedKey key = NamespacedKey.fromString(name);
        if (key == null) {
            throw new IllegalArgumentException("Invalid attribute key " + value);
        }

        return key;
    }

    private static String normalize(String key) {
        int separator = key.indexOf('.');
        if (separator > 0 && isLegacyCategory(key.substring(0, separator))) {
            return key.substring(separator + 1);
        }
        return key;
    }

    private static boolean isLegacyCategory(String category) {
        return category.equals("generic") || category.equals("player")
                || category.equals("horse") || category.equals("zombie");
    }

    /**
     * Returns the baseline bit of an attribute that kill data can leave out: it has no modifiers and its base value is
     * the baseline value.
     *
     * @param attributeInstance
     *            the attribute of the entity that is being logged
     * @return the bit, or -1 when the attribute has to be stored
     */
    public static int baselineBit(AttributeInstance attributeInstance) {
        return baselineBit(null, attributeInstance);
    }

    /**
     * Species-aware variant of {@link #baselineBit(AttributeInstance)}. Matches the species default base value for
     * {@code entityType} (falling back to the generic registry baseline when no species override exists).
     */
    public static int baselineBit(EntityType entityType, AttributeInstance attributeInstance) {
        if (!attributeInstance.getModifiers().isEmpty()) {
            return -1;
        }
        NamespacedKey key = ((Keyed) attributeInstance.getAttribute()).getKey();
        if (!key.getNamespace().equals(NamespacedKey.MINECRAFT)) {
            return -1;
        }
        return baselineBit(entityType, normalize(key.getKey()), attributeInstance.getBaseValue());
    }

    /**
     * Pure-value species baseline bit lookup (suitable for unit tests and offline diffing without Bukkit runtime).
     */
    public static int baselineBit(EntityType entityType, String attributeKey, double baseValue) {
        if (attributeKey == null) {
            return -1;
        }
        String name = normalize(attributeKey.startsWith("minecraft:") ? attributeKey.substring("minecraft:".length()) : attributeKey);
        Integer bit = BASELINE_BIT_BY_KEY.get(name);
        if (bit == null) {
            return -1;
        }
        double expected = speciesBaselineValue(entityType, name, BASELINE.get(bit).value);
        return Double.compare(baseValue, expected) == 0 ? bit : -1;
    }

    /**
     * Returns the expected default attribute value for {@code entityType}, or the generic baseline value if none.
     */
    public static double speciesBaselineValue(EntityType entityType, String attributeKey) {
        String name = normalize(attributeKey.startsWith("minecraft:") ? attributeKey.substring("minecraft:".length()) : attributeKey);
        Integer bit = BASELINE_BIT_BY_KEY.get(name);
        double generic = bit != null ? BASELINE.get(bit).value : Double.NaN;
        return speciesBaselineValue(entityType, name, generic);
    }

    private static double speciesBaselineValue(EntityType entityType, String normalizedKey, double genericDefault) {
        if (entityType != null) {
            Map<String, Double> overrides = SPECIES_OVERRIDES.get(entityType);
            if (overrides != null) {
                Double speciesValue = overrides.get(normalizedKey);
                if (speciesValue != null) {
                    return speciesValue;
                }
            }
        }
        return genericDefault;
    }

    /**
     * Computes a compact diff of raw attribute values against {@code entityType}'s species baseline.
     * Attributes matching the species default are recorded in {@link SpeciesAttributeDiff#baselineBits()} and omitted
     * from {@link SpeciesAttributeDiff#overrides()}.
     */
    public static SpeciesAttributeDiff diffAttributes(EntityType entityType, Map<String, Double> attributes) {
        long bits = 0L;
        Map<String, Double> overrides = new LinkedHashMap<>();
        if (attributes != null) {
            for (Map.Entry<String, Double> entry : attributes.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                int bit = baselineBit(entityType, entry.getKey(), entry.getValue());
                if (bit >= 0) {
                    bits |= (1L << bit);
                }
                else {
                    overrides.put(entry.getKey(), entry.getValue());
                }
            }
        }
        return new SpeciesAttributeDiff(bits, overrides);
    }

    /**
     * Reconstructs the full attribute map from a {@link SpeciesAttributeDiff} and {@code entityType}.
     */
    public static Map<String, Double> expandDiff(EntityType entityType, SpeciesAttributeDiff diff) {
        Map<String, Double> restored = new LinkedHashMap<>();
        if (diff == null) {
            return restored;
        }
        long bits = diff.baselineBits();
        for (int bit = 0; bit < BASELINE.size(); bit++) {
            if ((bits & (1L << bit)) != 0L) {
                BaselineAttribute attr = BASELINE.get(bit);
                restored.put(attr.key, speciesBaselineValue(entityType, attr.key, attr.value));
            }
        }
        if (diff.overrides() != null) {
            restored.putAll(diff.overrides());
        }
        return restored;
    }

    public record SpeciesAttributeDiff(long baselineBits, Map<String, Double> overrides) {
    }

    /**
     * Sets every attribute whose bit is set to its baseline value without modifiers. Attributes without a bit keep the
     * value they spawned with, including attributes that did not exist when the kill was logged.
     *
     * @param attributable
     *            the restored entity
     * @param baselineBits
     *            the baseline bits stored with the kill data
     */
    public static void restoreBaseline(Attributable attributable, long baselineBits) {
        restoreBaseline(null, attributable, baselineBits);
    }

    /**
     * Species-aware variant of {@link #restoreBaseline(Attributable, long)}.
     */
    public static void restoreBaseline(EntityType entityType, Attributable attributable, long baselineBits) {
        for (int bit = 0; bit < BASELINE.size(); bit++) {
            if ((baselineBits & (1L << bit)) == 0) {
                continue;
            }
            BaselineAttribute baseline = BASELINE.get(bit);
            Attribute attribute = ResolvedBaseline.ATTRIBUTES[bit];
            if (attribute == null) {
                continue;
            }

            AttributeInstance attributeInstance = attributable.getAttribute(attribute);
            if (attributeInstance == null) {
                continue;
            }
            attributeInstance.setBaseValue(speciesBaselineValue(entityType, baseline.key, baseline.value));
            for (AttributeModifier modifier : new ArrayList<>(attributeInstance.getModifiers())) {
                attributeInstance.removeModifier(modifier);
            }
        }
    }

    private static final class ResolvedBaseline {
        private static final Attribute[] ATTRIBUTES = load();

        private static Attribute[] load() {
            Attribute[] attributes = new Attribute[BASELINE.size()];
            for (int bit = 0; bit < BASELINE.size(); bit++) {
                try {
                    attributes[bit] = resolve(NamespacedKey.minecraft(BASELINE.get(bit).key));
                }
                catch (IllegalArgumentException ignored) {
                }
            }
            return attributes;
        }
    }

    private static final class BaselineAttribute {
        private final String key;
        private final double value;

        private BaselineAttribute(String key, double value) {
            this.key = key;
            this.value = value;
        }
    }
}
