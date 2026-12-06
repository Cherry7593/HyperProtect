package net.coreprotect.language;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import org.bukkit.Material;

import net.coreprotect.config.Config;
import top.minesunshineone.hyperprotect.integration.craftengine.CraftEngineBridge;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.MaterialUtils;

/**
 * Offline localization and native Adventure {@code TranslatableComponent} formatting engine
 * for Minecraft blocks, items, entities, and HyperProtect {@code #actor} system sources.
 *
 * <p>Uses bundled Minecraft 1.21–26.4 Simplified Chinese names ({@code /lang/lookup-zh_cn.properties})
 * as zero-drift fallback / console text and reverse-alias lookup, while sending native client-side
 * {@code Component.translatable(key, fallback)} to players so resource packs and any client locale
 * render cleanly without version drift.
 */
public final class LocalizedNames {

    public static final String DICTIONARY_RESOURCE = "/lang/lookup-zh_cn.properties";
    private static final String DEFAULT_NAMESPACE = "minecraft:";
    private static final String BLOCK_KEY_PREFIX = "block.minecraft.";
    private static final String ITEM_KEY_PREFIX = "item.minecraft.";
    private static final String ENTITY_KEY_PREFIX = "entity.minecraft.";
    private static final String AMBIGUOUS_SENTINEL = "\u0000AMBIGUOUS";

    private static final Map<String, String> ALL_TRANSLATIONS;
    private static final Map<String, String> BLOCK_ZH_CN;
    private static final Map<String, String> ITEM_ZH_CN;
    private static final Map<String, String> ENTITY_ZH_CN;
    private static final Map<String, String> ACTOR_ZH_CN;
    private static final Map<String, String> FARM_RULE_ZH_CN;
    private static final Map<String, String> REVERSE_MATERIAL_ALIAS;
    private static final Map<String, String> REVERSE_ENTITY_ALIAS;
    private static final Map<String, String> REVERSE_ACTOR_ALIAS;

    static {
        Map<String, String> all = new HashMap<>(4096);
        Map<String, String> blocks = new HashMap<>(2048);
        Map<String, String> items = new HashMap<>(1024);
        Map<String, String> entities = new HashMap<>(256);

        loadBundledDictionary(all, blocks, items, entities);

        ALL_TRANSLATIONS = Collections.unmodifiableMap(all);
        BLOCK_ZH_CN = Collections.unmodifiableMap(blocks);
        ITEM_ZH_CN = Collections.unmodifiableMap(items);
        ENTITY_ZH_CN = Collections.unmodifiableMap(entities);
        ACTOR_ZH_CN = Collections.unmodifiableMap(buildActorDictionary());
        FARM_RULE_ZH_CN = Collections.unmodifiableMap(buildFarmRuleDictionary());
        REVERSE_MATERIAL_ALIAS = Collections.unmodifiableMap(buildReverseMaterialAliases(blocks, items));
        REVERSE_ENTITY_ALIAS = Collections.unmodifiableMap(buildReverseEntityAliases(entities));
        REVERSE_ACTOR_ALIAS = Collections.unmodifiableMap(buildReverseActorAliases(ACTOR_ZH_CN, entities));
    }

    private LocalizedNames() {
        throw new IllegalStateException("Utility class");
    }

    private static void loadBundledDictionary(
            Map<String, String> all,
            Map<String, String> blocks,
            Map<String, String> items,
            Map<String, String> entities) {
        try (InputStream in = LocalizedNames.class.getResourceAsStream(DICTIONARY_RESOURCE)) {
            if (in == null) {
                return;
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty() || line.charAt(0) == '#') {
                        continue;
                    }
                    int eq = line.indexOf('=');
                    if (eq <= 0) {
                        continue;
                    }
                    String key = line.substring(0, eq).trim();
                    String value = line.substring(eq + 1).trim();
                    if (key.isEmpty() || value.isEmpty()) {
                        continue;
                    }
                    all.put(key, value);
                    if (key.startsWith(BLOCK_KEY_PREFIX)) {
                        String id = key.substring(BLOCK_KEY_PREFIX.length());
                        if (id.indexOf('.') < 0) {
                            blocks.put(id, value);
                        }
                    }
                    else if (key.startsWith(ITEM_KEY_PREFIX)) {
                        String id = key.substring(ITEM_KEY_PREFIX.length());
                        if (id.indexOf('.') < 0) {
                            items.put(id, value);
                        }
                    }
                    else if (key.startsWith(ENTITY_KEY_PREFIX)) {
                        String id = key.substring(ENTITY_KEY_PREFIX.length());
                        if (id.indexOf('.') < 0) {
                            entities.put(id, value);
                        }
                    }
                }
            }
        }
        catch (IOException ignored) {
            // Fall back gracefully to translation keys / English identifiers
        }
    }

    private static Map<String, String> buildActorDictionary() {
        Map<String, String> map = new LinkedHashMap<>();
        // Containers, redstone & automation
        map.put("#hopper", "漏斗");
        map.put("#dispenser", "发射器");
        map.put("#dropper", "投掷器");
        map.put("#piston", "活塞");
        map.put("#crafter", "自动合成器");
        map.put("#furnace", "熔炉");
        map.put("#copper_golem", "铜傀儡");
        map.put("#bundle", "收纳袋");
        map.put("#container", "容器");
        map.put("#bonemeal", "骨粉");

        // Liquids, fire, explosions & natural physics
        map.put("#water", "水流");
        map.put("#lava", "岩浆");
        map.put("#fluid", "流体");
        map.put("#fire", "火焰");
        map.put("#tnt", "TNT");
        map.put("#primed_tnt", "已点燃的TNT");
        map.put("#tnt_minecart", "TNT矿车");
        map.put("#minecart_tnt", "TNT矿车");
        map.put("#explosion", "爆炸");
        map.put("#bed", "床爆炸");
        map.put("#respawn_anchor", "重生锚爆炸");
        map.put("#end_crystal", "末地水晶");
        map.put("#lightning", "闪电");
        map.put("#lightning_bolt", "闪电");
        map.put("#decay", "树叶腐烂");
        map.put("#gravity", "方块下落");
        map.put("#physics", "方块物理");
        map.put("#obstruction", "阻挡破坏");
        map.put("#portal", "传送门");
        map.put("#void", "虚空");
        map.put("#magic", "魔法");

        // Growth & spread
        map.put("#vine", "藤蔓生长");
        map.put("#tree", "树木生长");
        map.put("#mushroom", "蘑菇生长");
        map.put("#sculk", "幽匿蔓延");
        map.put("#sculk_catalyst", "幽匿催发体");
        map.put("#amethyst", "紫水晶生长");
        map.put("#bamboo", "竹子生长");
        map.put("#kelp", "海带生长");
        map.put("#chorus", "紫颂生长");

        // Entities & mobs
        map.put("#wither", "凋灵");
        map.put("#wither_skull", "凋灵之首");
        map.put("#wither_effect", "凋零效果");
        map.put("#creeper", "苦力怕");
        map.put("#villager", "村民");
        map.put("#enderman", "末影人");
        map.put("#enderdragon", "末影龙");
        map.put("#ender_dragon", "末影龙");
        map.put("#ender_dragon_part", "末影龙");
        map.put("#sheep", "绵羊");
        map.put("#fox", "狐狸");
        map.put("#snowman", "雪傀儡");
        map.put("#snow_golem", "雪傀儡");
        map.put("#ravager", "劫掠兽");
        map.put("#zombie", "僵尸");
        map.put("#silverfish", "蠹虫");
        map.put("#turtle", "海龟");
        map.put("#wind_charge", "风弹");
        map.put("#windcharge", "风弹");
        map.put("#breeze_wind_charge", "旋风人风弹");
        map.put("#breezewindcharge", "旋风人风弹");
        map.put("#entity", "实体");

        // Commands & external plugins
        map.put("#command", "指令");
        map.put("#server", "服务器");
        map.put("#worldedit", "WorldEdit");
        map.put("#we", "WorldEdit");
        map.put("#fawe", "FAWE");
        map.put("#unknown", "未知来源");
        return map;
    }

    private static Map<String, String> buildFarmRuleDictionary() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("dispenser-bonemeal", "发射器骨粉催熟");
        map.put("dispenser-liquid", "发射器流体放收");
        map.put("wither-cage", "凋灵笼/破坏机");
        map.put("liquid-cobble-and-flush", "刷石机/水流冲刷");
        map.put("piston-farm", "活塞生电机器");
        map.put("mob-farming", "刷怪塔/实体农场");
        map.put("machine-container", "高频容器传输");
        return map;
    }

    private static Map<String, String> buildReverseMaterialAliases(Map<String, String> blocks, Map<String, String> items) {
        Map<String, String> reverse = new HashMap<>(4096);
        for (Map.Entry<String, String> entry : blocks.entrySet()) {
            putReverseMaterial(reverse, entry.getValue(), DEFAULT_NAMESPACE + entry.getKey());
        }
        for (Map.Entry<String, String> entry : items.entrySet()) {
            putReverseMaterial(reverse, entry.getValue(), DEFAULT_NAMESPACE + entry.getKey());
        }

        // Common community Chinese aliases & 1.21-26.4 friendly aliases
        Map<String, String> extras = new LinkedHashMap<>();
        extras.put("红色灌木", "minecraft:red_shrub");
        extras.put("菌架", "minecraft:shelf_mushroom");
        extras.put("稻草床", "minecraft:straw_bed");
        extras.put("自动合成器", "minecraft:crafter");
        extras.put("橡木置物架", "minecraft:oak_shelf");
        extras.put("云杉木置物架", "minecraft:spruce_shelf");
        extras.put("白桦木置物架", "minecraft:birch_shelf");
        extras.put("丛林木置物架", "minecraft:jungle_shelf");
        extras.put("金合欢木置物架", "minecraft:acacia_shelf");
        extras.put("深色橡木置物架", "minecraft:dark_oak_shelf");
        extras.put("红树木置物架", "minecraft:mangrove_shelf");
        extras.put("樱花木置物架", "minecraft:cherry_shelf");
        extras.put("苍白橡木置物架", "minecraft:pale_oak_shelf");
        extras.put("竹置物架", "minecraft:bamboo_shelf");
        extras.put("绯红木置物架", "minecraft:crimson_shelf");
        extras.put("诡异木置物架", "minecraft:warped_shelf");
        extras.put("红石粉", "minecraft:redstone");
        extras.put("石头", "minecraft:stone");
        extras.put("原石", "minecraft:cobblestone");
        extras.put("木箱", "minecraft:chest");
        extras.put("箱子", "minecraft:chest");
        for (Map.Entry<String, String> entry : extras.entrySet()) {
            String key = normalizeAliasKey(entry.getKey());
            reverse.putIfAbsent(key, entry.getValue());
        }
        return reverse;
    }

    private static void putReverseMaterial(Map<String, String> reverse, String zhName, String namespacedId) {
        String key = normalizeAliasKey(zhName);
        if (key.isEmpty()) {
            return;
        }
        String existing = reverse.get(key);
        if (existing == null) {
            reverse.put(key, namespacedId);
        }
        else if (existing.equals(namespacedId) || existing.equals(AMBIGUOUS_SENTINEL)) {
            return;
        }
        else {
            // Prefer canonical base block/item over wall/potted variants
            boolean existingDerived = isDerivedVariant(existing);
            boolean incomingDerived = isDerivedVariant(namespacedId);
            if (existingDerived && !incomingDerived) {
                reverse.put(key, namespacedId);
            }
            else if (!existingDerived && incomingDerived) {
                return;
            }
            else {
                reverse.put(key, AMBIGUOUS_SENTINEL);
            }
        }
    }

    private static boolean isDerivedVariant(String namespacedId) {
        String shortId = stripNamespace(namespacedId);
        return shortId.startsWith("potted_")
                || shortId.startsWith("wall_")
                || shortId.contains("_wall_")
                || shortId.startsWith("attached_")
                || shortId.equals("moving_piston")
                || shortId.equals("piston_head");
    }

    private static Map<String, String> buildReverseEntityAliases(Map<String, String> entities) {
        Map<String, String> reverse = new HashMap<>(512);
        for (Map.Entry<String, String> entry : entities.entrySet()) {
            String key = normalizeAliasKey(entry.getValue());
            if (key.isEmpty()) {
                continue;
            }
            String existing = reverse.get(key);
            if (existing == null) {
                reverse.put(key, entry.getKey());
            }
            else if (!existing.equals(entry.getKey())) {
                // Prefer non-transient base entity (e.g. creaking over creaking_transient)
                if (existing.endsWith("_transient") && !entry.getKey().endsWith("_transient")) {
                    reverse.put(key, entry.getKey());
                }
                else if (!existing.endsWith("_transient") && entry.getKey().endsWith("_transient")) {
                    continue;
                }
                else {
                    reverse.put(key, AMBIGUOUS_SENTINEL);
                }
            }
        }
        return reverse;
    }

    private static Map<String, String> buildReverseActorAliases(Map<String, String> actors, Map<String, String> entities) {
        Map<String, String> reverse = new HashMap<>(512);
        // Primary curated actor mappings (first entry wins when aliases share the same Chinese label, e.g. #enderdragon before #ender_dragon)
        for (Map.Entry<String, String> entry : actors.entrySet()) {
            String key = normalizeAliasKey(entry.getValue());
            if (!key.isEmpty()) {
                reverse.putIfAbsent(key, entry.getKey());
            }
        }
        // Convenient alternate names for common actors
        reverse.putIfAbsent(normalizeAliasKey("合成器"), "#crafter");
        reverse.putIfAbsent(normalizeAliasKey("熔岩"), "#lava");
        reverse.putIfAbsent(normalizeAliasKey("水"), "#water");
        reverse.putIfAbsent(normalizeAliasKey("火"), "#fire");
        reverse.putIfAbsent(normalizeAliasKey("重力"), "#gravity");
        reverse.putIfAbsent(normalizeAliasKey("落沙"), "#gravity");
        reverse.putIfAbsent(normalizeAliasKey("腐烂"), "#decay");
        reverse.putIfAbsent(normalizeAliasKey("幽匿"), "#sculk");
        reverse.putIfAbsent(normalizeAliasKey("雷电"), "#lightning");

        // Also allow #<entity_zh> -> #<entity_id> for all entities
        for (Map.Entry<String, String> entry : entities.entrySet()) {
            String key = normalizeAliasKey(entry.getValue());
            if (!key.isEmpty()) {
                reverse.putIfAbsent(key, "#" + entry.getKey());
            }
        }
        return reverse;
    }

    /**
     * Returns whether HyperProtect's active language is Chinese (Simplified or Traditional).
     */
    public static boolean isChineseMode() {
        String lang = LanguageService.getActiveLanguage();
        if (lang == null || lang.isEmpty()) {
            Config global = Config.getGlobal();
            if (global != null && global.LANGUAGE != null && !global.LANGUAGE.isEmpty()) {
                lang = global.LANGUAGE;
            }
        }
        return isChineseLanguageCode(lang);
    }

    public static boolean isChineseLanguageCode(String language) {
        if (language == null) {
            return false;
        }
        String normalized = language.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        return normalized.equals("zh")
                || normalized.startsWith("zh-")
                || normalized.equals("cn")
                || normalized.equals("chs")
                || normalized.equals("cht")
                || normalized.equals("tw");
    }

    /**
     * Returns the number of entries loaded from {@value #DICTIONARY_RESOURCE}.
     */
    public static int dictionarySize() {
        return ALL_TRANSLATIONS.size();
    }

    /**
     * Resolves the Minecraft translation key for a block or item identifier (e.g.
     * {@code "oak_stairs"} -> {@code "block.minecraft.oak_stairs"},
     * {@code "diamond_sword"} -> {@code "item.minecraft.diamond_sword"}).
     * Returns {@code null} for non-{@code minecraft:} custom namespaces or empty inputs.
     */
    public static String getMaterialTranslationKey(String identifier) {
        return getMaterialTranslationKey(identifier, false);
    }

    public static String getMaterialTranslationKey(String identifier, boolean preferItem) {
        String fullId = normalizeMinecraftId(identifier);
        if (fullId == null) {
            return null;
        }
        if (!fullId.startsWith(DEFAULT_NAMESPACE)) {
            return CraftEngineBridge.getClientTranslationKey(fullId);
        }
        String shortId = fullId.substring(DEFAULT_NAMESPACE.length());
        if (shortId.isEmpty() || "unknown".equals(shortId)) {
            return null;
        }

        if (preferItem) {
            if (ITEM_ZH_CN.containsKey(shortId)) {
                return ITEM_KEY_PREFIX + shortId;
            }
            if (BLOCK_ZH_CN.containsKey(shortId)) {
                return BLOCK_KEY_PREFIX + shortId;
            }
        }
        else {
            if (BLOCK_ZH_CN.containsKey(shortId)) {
                return BLOCK_KEY_PREFIX + shortId;
            }
            if (ITEM_ZH_CN.containsKey(shortId)) {
                return ITEM_KEY_PREFIX + shortId;
            }
        }

        Material material = MaterialUtils.getType(shortId);
        if (material != null) {
            return (material.isBlock() && !preferItem ? BLOCK_KEY_PREFIX : ITEM_KEY_PREFIX) + shortId;
        }
        return (preferItem ? ITEM_KEY_PREFIX : BLOCK_KEY_PREFIX) + shortId;
    }

    /**
     * Resolves the Minecraft translation key for an entity identifier (e.g.
     * {@code "happy_ghast"} -> {@code "entity.minecraft.happy_ghast"}).
     */
    public static String getEntityTranslationKey(String identifier) {
        String fullId = normalizeMinecraftId(identifier);
        if (fullId == null || !fullId.startsWith(DEFAULT_NAMESPACE)) {
            return null;
        }
        String shortId = fullId.substring(DEFAULT_NAMESPACE.length());
        if (shortId.isEmpty() || "unknown".equals(shortId)) {
            return null;
        }
        return ENTITY_KEY_PREFIX + shortId;
    }

    /**
     * Looks up the Simplified Chinese name for a block/item identifier, or {@code null} if unknown.
     */
    public static String getMaterialChineseName(String identifier) {
        String fullId = normalizeMinecraftId(identifier);
        if (fullId == null) {
            return null;
        }
        if (!fullId.startsWith(DEFAULT_NAMESPACE)) {
            return CraftEngineBridge.getChineseName(fullId);
        }
        String shortId = fullId.substring(DEFAULT_NAMESPACE.length());
        String name = BLOCK_ZH_CN.get(shortId);
        if (name != null) {
            return name;
        }
        return ITEM_ZH_CN.get(shortId);
    }

    /**
     * Looks up the Simplified Chinese name for an entity identifier, or {@code null} if unknown.
     */
    public static String getEntityChineseName(String identifier) {
        String fullId = normalizeMinecraftId(identifier);
        if (fullId == null || !fullId.startsWith(DEFAULT_NAMESPACE)) {
            return null;
        }
        String shortId = fullId.substring(DEFAULT_NAMESPACE.length());
        return ENTITY_ZH_CN.get(shortId);
    }

    /**
     * Looks up the Simplified Chinese name for a {@code #actor} identifier, or {@code null} if unknown.
     */
    public static String getActorChineseName(String actor) {
        if (actor == null || actor.length() < 2 || actor.charAt(0) != '#') {
            return null;
        }
        String lower = actor.trim().toLowerCase(Locale.ROOT);
        String direct = ACTOR_ZH_CN.get(lower);
        if (direct != null) {
            return direct;
        }
        String stripped = lower.substring(1);
        String entityName = ENTITY_ZH_CN.get(stripped);
        if (entityName != null) {
            return entityName;
        }
        String blockName = BLOCK_ZH_CN.get(stripped);
        if (blockName != null) {
            return blockName;
        }
        return ITEM_ZH_CN.get(stripped);
    }

    /**
     * Formats a block/item identifier as an inline {@code TRANSLATE} chat component tag.
     *
     * <p>Players receive a native Adventure {@code Component.translatable(key, fallback)} with
     * merged hover metadata (preserving any existing NBT/enchantment tooltip). Console senders
     * automatically degrade to clean plain fallback text.
     */
    public static String formatMaterialComponent(String identifier, String existingHover) {
        return formatMaterialComponent(identifier, existingHover, false);
    }

    public static String formatMaterialComponent(String identifier, String existingHover, boolean preferItem) {
        if (identifier == null || identifier.isEmpty()) {
            return "";
        }
        String trimmed = identifier.trim();
        String fullId = normalizeMinecraftId(trimmed);
        String shortId = stripNamespace(fullId);
        String translationKey = getMaterialTranslationKey(fullId, preferItem);
        boolean chinese = isChineseMode();
        String zhName = getMaterialChineseName(fullId);

        if (translationKey == null) {
            // Custom namespace or unknown literal — show Chinese POPUP with merged ID hover when available
            if (chinese && zhName != null) {
                String mergedHover = mergeMaterialHover(true, zhName, fullId, existingHover);
                return buildPopupOrPlain(zhName, mergedHover);
            }
            return buildPopupOrPlain(shortId, existingHover);
        }

        String fallback = (chinese && zhName != null) ? zhName : shortId;
        String mergedHover = mergeMaterialHover(chinese, zhName, fullId, existingHover);

        return buildTranslateTag(translationKey, fallback, mergedHover, "", "");
    }

    /**
     * Formats an entity identifier as an inline {@code TRANSLATE} chat component tag.
     */
    public static String formatEntityComponent(String identifier) {
        return formatEntityComponent(identifier, null);
    }

    public static String formatEntityComponent(String identifier, String existingHover) {
        if (identifier == null || identifier.isEmpty()) {
            return "";
        }
        String trimmed = identifier.trim();
        String fullId = normalizeMinecraftId(trimmed);
        String shortId = stripNamespace(fullId);
        String translationKey = getEntityTranslationKey(fullId);
        boolean chinese = isChineseMode();
        String zhName = getEntityChineseName(fullId);

        if (translationKey == null) {
            String display = (chinese && zhName != null) ? zhName : shortId;
            return buildPopupOrPlain(display, existingHover);
        }

        String fallback = (chinese && zhName != null) ? zhName : shortId;
        String mergedHover = mergeEntityHover(chinese, zhName, fullId, existingHover);

        return buildTranslateTag(translationKey, fallback, mergedHover, "", "");
    }

    /**
     * Formats a player name or {@code #actor} source.
     *
     * <p>Normal player names are returned unchanged. In Chinese mode, known {@code #actor}
     * identifiers render as a clickable {@code SUGGEST} component displaying the Chinese name
     * to players (hovering shows {@code 系统来源: #actor（点击填入筛选）} and clicking fills
     * {@code /co l u:#actor }) and {@code 中文名(#actor)} on console.
     */
    public static String formatActorComponent(String actor) {
        return formatActorComponent(actor, "hp");
    }

    public static String formatActorComponent(String actor, String commandLabel) {
        if (actor == null || actor.isEmpty()) {
            return "";
        }
        if (actor.charAt(0) != '#') {
            return actor;
        }
        if (!isChineseMode()) {
            return actor;
        }
        String zhName = getActorChineseName(actor);
        if (zhName == null) {
            return actor;
        }

        String safeLabel = (commandLabel == null || commandLabel.trim().isEmpty()) ? "hp" : commandLabel.trim();
        String suggestCmd = "/" + safeLabel + " l u:" + actor + " ";
        String hover = Color.GREY + "系统来源: " + Color.WHITE + actor + Color.GREY + "（点击填入筛选）";
        String consoleDisplay = zhName + "(" + actor + ")";

        return Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_SUGGEST
                + "|" + Chat.escapeComponent(suggestCmd)
                + "|" + Chat.escapeComponent(hover)
                + "|" + Chat.escapeComponent(zhName)
                + "|" + Chat.escapeComponent(consoleDisplay)
                + Chat.COMPONENT_TAG_CLOSE;
    }

    /**
     * Plain-text localized material display (e.g. for rollback summaries or no-data notices).
     */
    public static String formatMaterialPlain(String identifier) {
        if (identifier == null || identifier.isEmpty()) {
            return "";
        }
        String shortId = stripNamespace(normalizeMinecraftId(identifier));
        if (!isChineseMode()) {
            return shortId;
        }
        String zhName = getMaterialChineseName(identifier);
        return zhName != null ? zhName : shortId;
    }

    /**
     * Plain-text localized entity display.
     */
    public static String formatEntityPlain(String identifier) {
        if (identifier == null || identifier.isEmpty()) {
            return "";
        }
        String shortId = stripNamespace(normalizeMinecraftId(identifier));
        if (!isChineseMode()) {
            return shortId;
        }
        String zhName = getEntityChineseName(identifier);
        return zhName != null ? zhName : shortId;
    }

    /**
     * Plain-text localized actor display ({@code 发射器(#dispenser)} in Chinese mode).
     */
    public static String formatActorPlain(String actor) {
        if (actor == null || actor.isEmpty() || actor.charAt(0) != '#' || !isChineseMode()) {
            return actor == null ? "" : actor;
        }
        String zhName = getActorChineseName(actor);
        return zhName != null ? zhName + "(" + actor + ")" : actor;
    }

    /**
     * Formats a {@code FarmControlEngine} rule key for human-friendly display in {@code /co farmtop}.
     */
    public static String formatFarmRule(String ruleKey) {
        if (ruleKey == null || ruleKey.isEmpty()) {
            return "";
        }
        if (!isChineseMode()) {
            return ruleKey;
        }
        String zh = FARM_RULE_ZH_CN.get(ruleKey.trim().toLowerCase(Locale.ROOT));
        return zh != null ? zh : ruleKey;
    }

    /**
     * Reverse-resolves a Chinese material/block/item alias (e.g. {@code "橡木楼梯"} -> {@code "minecraft:oak_stairs"}).
     * ASCII/English inputs are returned unchanged immediately.
     */
    public static String resolveMaterialAlias(String input) {
        if (input == null || input.isEmpty() || isAscii(input)) {
            return input;
        }
        String candidate = input.trim();
        if (candidate.toLowerCase(Locale.ROOT).startsWith(DEFAULT_NAMESPACE)) {
            candidate = candidate.substring(DEFAULT_NAMESPACE.length());
        }
        String key = normalizeAliasKey(candidate);
        String resolved = REVERSE_MATERIAL_ALIAS.get(key);
        if (resolved != null && !AMBIGUOUS_SENTINEL.equals(resolved)) {
            return resolved;
        }
        String ceResolved = CraftEngineBridge.resolveChineseAlias(candidate);
        if (ceResolved != null) {
            return ceResolved;
        }
        return input;
    }

    /**
     * Reverse-resolves a Chinese entity alias (e.g. {@code "铜傀儡"} -> {@code "copper_golem"}).
     * ASCII/English inputs are returned unchanged immediately.
     */
    public static String resolveEntityAlias(String input) {
        if (input == null || input.isEmpty() || isAscii(input)) {
            return input;
        }
        String candidate = input.trim();
        if (candidate.toLowerCase(Locale.ROOT).startsWith(DEFAULT_NAMESPACE)) {
            candidate = candidate.substring(DEFAULT_NAMESPACE.length());
        }
        String key = normalizeAliasKey(candidate);
        String resolved = REVERSE_ENTITY_ALIAS.get(key);
        if (resolved != null && !AMBIGUOUS_SENTINEL.equals(resolved)) {
            return resolved;
        }
        return input;
    }

    /**
     * Reverse-resolves a Chinese {@code #actor} alias (e.g. {@code "#漏斗"} -> {@code "#hopper"},
     * {@code "#发射器"} -> {@code "#dispenser"}, {@code "#铜傀儡"} -> {@code "#copper_golem"}).
     * ASCII/English inputs and non-{@code #} inputs are returned unchanged immediately.
     */
    public static String resolveActorAlias(String input) {
        if (input == null || input.length() < 2 || input.charAt(0) != '#' || isAscii(input)) {
            return input;
        }
        String key = normalizeAliasKey(input.substring(1));
        String resolved = REVERSE_ACTOR_ALIAS.get(key);
        return resolved != null ? resolved : input;
    }

    private static String mergeMaterialHover(boolean chinese, String zhName, String fullId, String existingHover) {
        boolean hasExisting = existingHover != null && !existingHover.isBlank();
        if (!chinese || zhName == null) {
            return hasExisting ? existingHover : (Color.GREY + fullId);
        }
        if (!hasExisting) {
            return Color.WHITE + zhName + Color.GREY + " (" + fullId + ")";
        }
        // Preserve all existing NBT / enchantment / slot / data / rolled-back lines intact.
        String header = existingHover.contains(fullId)
                ? Color.WHITE + zhName + Color.GREY + " (" + fullId + ")"
                : Color.WHITE + zhName + Color.GREY + " (ID: " + fullId + ")";
        return header + "\n" + existingHover;
    }

    private static String mergeEntityHover(boolean chinese, String zhName, String fullId, String existingHover) {
        boolean hasExisting = existingHover != null && !existingHover.isBlank();
        if (!chinese || zhName == null) {
            return hasExisting ? existingHover : (Color.GREY + "Entity ID: " + Color.WHITE + fullId);
        }
        String header = Color.WHITE + zhName + Color.GREY + " (实体 ID: " + fullId + ")";
        if (!hasExisting) {
            return Color.WHITE + zhName + "\n" + Color.GREY + "实体 ID: " + Color.WHITE + fullId;
        }
        return header + "\n" + existingHover;
    }

    private static String buildTranslateTag(String key, String fallback, String hover, String suggestCmd, String consoleFallback) {
        StringBuilder sb = new StringBuilder(Chat.COMPONENT_TAG_OPEN).append(Chat.COMPONENT_TRANSLATE);
        sb.append('|').append(Chat.escapeComponent(key));
        sb.append('|').append(Chat.escapeComponent(fallback));
        sb.append('|').append(Chat.escapeComponent(hover == null ? "" : hover));
        if ((suggestCmd != null && !suggestCmd.isEmpty()) || (consoleFallback != null && !consoleFallback.isEmpty())) {
            sb.append('|').append(Chat.escapeComponent(suggestCmd == null ? "" : suggestCmd));
        }
        if (consoleFallback != null && !consoleFallback.isEmpty()) {
            sb.append('|').append(Chat.escapeComponent(consoleFallback));
        }
        return sb.append(Chat.COMPONENT_TAG_CLOSE).toString();
    }

    private static String buildPopupOrPlain(String display, String hover) {
        if (hover == null || hover.isBlank()) {
            return Chat.escapeComponentTags(display);
        }
        return Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_POPUP
                + "|" + Chat.escapeComponent(hover)
                + "|" + Chat.escapeComponentTags(display)
                + Chat.COMPONENT_TAG_CLOSE;
    }

    private static String normalizeMinecraftId(String identifier) {
        if (identifier == null) {
            return null;
        }
        String lower = identifier.trim().toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) {
            return null;
        }
        if (lower.indexOf(':') < 0) {
            return DEFAULT_NAMESPACE + lower;
        }
        return lower;
    }

    private static String stripNamespace(String id) {
        if (id == null) {
            return "";
        }
        return id.startsWith(DEFAULT_NAMESPACE) ? id.substring(DEFAULT_NAMESPACE.length()) : id;
    }

    private static String normalizeAliasKey(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (!Character.isWhitespace(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    private static boolean isAscii(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) >= 0x80) {
                return false;
            }
        }
        return true;
    }
}
