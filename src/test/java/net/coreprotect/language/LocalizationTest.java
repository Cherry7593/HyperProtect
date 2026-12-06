package net.coreprotect.language;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.EntityType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import net.coreprotect.command.MigrateCommand;
import net.coreprotect.command.parser.MaterialParser;
import net.coreprotect.command.parser.UserParser;
import net.coreprotect.config.Config;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import top.minesunshineone.hyperprotect.farm.FarmControlEngine;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.paper.PaperComponentChat;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatComponentParser;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.TextDecoration;

class LocalizationTest {

    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{(\\d+)\\}");
    private static final Pattern SELECTOR_PATTERN = Pattern.compile("\\{([^{}]*\\|[^{}]*)\\}");

    private boolean previousHoverEvents;

    @BeforeEach
    void enableHoverEvents() {
        previousHoverEvents = Config.getGlobal().HOVER_EVENTS;
        Config.getGlobal().HOVER_EVENTS = true;
    }

    @AfterEach
    void resetLanguageState() {
        Config.getGlobal().HOVER_EVENTS = previousHoverEvents;
        LanguageService.loadLocal(null, "en", null);
    }

    @Test
    void bundledDictionaryCoversModernAnd26xBlocksItemsAndEntities() {
        assertTrue(LocalizedNames.dictionarySize() > 2900, "Bundled zh_cn dictionary should be loaded");

        // Core & 1.21-26.3 specific checks
        assertEquals("橡木楼梯", LocalizedNames.getMaterialChineseName("oak_stairs"));
        assertEquals("block.minecraft.oak_stairs", LocalizedNames.getMaterialTranslationKey("oak_stairs"));

        assertEquals("涂蜡的氧化铜灯笼", LocalizedNames.getMaterialChineseName("waxed_oxidized_copper_lantern"));
        assertEquals("block.minecraft.waxed_oxidized_copper_lantern", LocalizedNames.getMaterialTranslationKey("waxed_oxidized_copper_lantern"));

        assertEquals("红灌木", LocalizedNames.getMaterialChineseName("red_shrub"));
        assertEquals("block.minecraft.red_shrub", LocalizedNames.getMaterialTranslationKey("red_shrub"));

        assertEquals("层孔菇", LocalizedNames.getMaterialChineseName("shelf_mushroom"));
        assertEquals("block.minecraft.shelf_mushroom", LocalizedNames.getMaterialTranslationKey("shelf_mushroom"));

        assertEquals("麦秆床", LocalizedNames.getMaterialChineseName("straw_bed"));
        assertEquals("block.minecraft.straw_bed", LocalizedNames.getMaterialTranslationKey("straw_bed"));

        assertEquals("铜箱子", LocalizedNames.getMaterialChineseName("copper_chest"));
        assertEquals("block.minecraft.copper_chest", LocalizedNames.getMaterialTranslationKey("copper_chest"));

        assertEquals("合成器", LocalizedNames.getMaterialChineseName("crafter"));
        assertEquals("block.minecraft.crafter", LocalizedNames.getMaterialTranslationKey("crafter"));

        assertEquals("橡木展示架", LocalizedNames.getMaterialChineseName("oak_shelf"));
        assertEquals("白色坐垫", LocalizedNames.getMaterialChineseName("white_cushion"));
        assertEquals("item.minecraft.diamond_sword", LocalizedNames.getMaterialTranslationKey("diamond_sword"));
        assertEquals("钻石剑", LocalizedNames.getMaterialChineseName("diamond_sword"));

        assertEquals("铜傀儡", LocalizedNames.getEntityChineseName("copper_golem"));
        assertEquals("entity.minecraft.copper_golem", LocalizedNames.getEntityTranslationKey("copper_golem"));

        assertEquals("快乐恶魂", LocalizedNames.getEntityChineseName("happy_ghast"));
        assertEquals("entity.minecraft.happy_ghast", LocalizedNames.getEntityTranslationKey("happy_ghast"));

        // Supplemental wall banner coverage
        assertEquals("墙上的白色旗帜", LocalizedNames.getMaterialChineseName("white_wall_banner"));

        // Verify 100% coverage across every non-legacy Paper 26.3 Material and EntityType
        List<String> missingMaterials = new ArrayList<>();
        for (Material m : Material.values()) {
            if (m.name().startsWith(Material.LEGACY_PREFIX)) {
                continue;
            }
            if (LocalizedNames.getMaterialChineseName(m.name()) == null) {
                missingMaterials.add(m.name().toLowerCase(Locale.ROOT));
            }
        }
        assertTrue(missingMaterials.isEmpty(), "Missing zh_cn names for Paper 26.3 materials: " + missingMaterials);

        List<String> missingEntities = new ArrayList<>();
        for (EntityType type : EntityType.values()) {
            if (type == EntityType.UNKNOWN) {
                continue;
            }
            if (LocalizedNames.getEntityChineseName(type.name()) == null) {
                missingEntities.add(type.name().toLowerCase(Locale.ROOT));
            }
        }
        assertTrue(missingEntities.isEmpty(), "Missing zh_cn names for Paper 26.3 entities: " + missingEntities);
    }

    @Test
    void actorFormattingRendersChineseWithHoverSuggestAndConsoleFallback() {
        LanguageService.loadLocal(null, "zh-cn", null);
        assertTrue(LocalizedNames.isChineseMode());

        // Normal player names must remain untouched
        assertEquals("Steve", LocalizedNames.formatActorComponent("Steve"));
        assertEquals("Notch", LocalizedNames.formatActorComponent("Notch"));

        // Known #actor mappings
        assertEquals("漏斗", LocalizedNames.getActorChineseName("#hopper"));
        assertEquals("发射器", LocalizedNames.getActorChineseName("#dispenser"));
        assertEquals("凋灵", LocalizedNames.getActorChineseName("#wither"));
        assertEquals("铜傀儡", LocalizedNames.getActorChineseName("#copper_golem"));
        assertEquals("自动合成器", LocalizedNames.getActorChineseName("#crafter"));

        String tag = Color.DARK_AQUA + LocalizedNames.formatActorComponent("#dispenser");

        // Player Adventure component: displays 发射器, hover shows 系统来源: #dispenser, click suggests /co l u:#dispenser
        Component playerTree = PaperComponentChat.buildComponent(tag, null, false, true);
        List<Component> leaves = collectLeaves(playerTree);
        Component actorLeaf = leaves.stream()
                .filter(c -> c instanceof TextComponent tc && "发射器".equals(tc.content()))
                .findFirst()
                .orElse(null);
        assertNotNull(actorLeaf, "Player view should render actor Chinese label '发射器'");
        assertNotNull(actorLeaf.clickEvent(), "Actor component should have suggest ClickEvent");
        assertEquals(ClickEvent.suggestCommand("/hp l u:#dispenser "), actorLeaf.clickEvent());
        assertNotNull(actorLeaf.hoverEvent(), "Actor component should have HoverEvent");
        String hoverPlain = extractPlainText((Component) actorLeaf.hoverEvent().value());
        assertTrue(hoverPlain.contains("系统来源: #dispenser"), "Hover should mention '#dispenser': " + hoverPlain);

        // Console view: displays 发射器(#dispenser) without click/hover noise
        Component consoleTree = PaperComponentChat.buildComponent(tag, null, true, false);
        String consolePlain = extractPlainText(consoleTree);
        assertEquals("发射器(#dispenser)", consolePlain);
        assertEquals("发射器(#dispenser)", Chat.toPlainText(tag));

        // English mode: natural #dispenser untouched
        LanguageService.loadLocal(null, "en", null);
        assertFalse(LocalizedNames.isChineseMode());
        assertEquals("#dispenser", LocalizedNames.formatActorComponent("#dispenser"));
    }

    @Test
    void materialHoverMergesExistingNbtAndEnchantmentsWithoutOverwriting() {
        LanguageService.loadLocal(null, "zh-cn", null);

        String existingEnchantHover = Color.AQUA + "神剑\n" + Color.GREY + "锋利 V\n耐久 III";
        String tag = LocalizedNames.formatMaterialComponent("diamond_sword", existingEnchantHover, true);

        Component playerTree = PaperComponentChat.buildComponent(Color.DARK_AQUA + tag, null, false, true);
        TranslatableComponent translatable = findFirstTranslatable(playerTree);
        assertNotNull(translatable, "Player view must receive native TranslatableComponent");
        assertEquals("item.minecraft.diamond_sword", translatable.key());
        assertEquals("钻石剑", translatable.fallback());
        assertNotNull(translatable.hoverEvent());
        String hoverText = extractPlainText((Component) translatable.hoverEvent().value());
        assertTrue(hoverText.contains("钻石剑"), "Merged hover must contain Chinese name: " + hoverText);
        assertTrue(hoverText.contains("minecraft:diamond_sword"), "Merged hover must contain technical ID: " + hoverText);
        assertTrue(hoverText.contains("神剑"), "Merged hover must preserve custom item name: " + hoverText);
        assertTrue(hoverText.contains("锋利 V"), "Merged hover must preserve enchantments: " + hoverText);
        assertTrue(hoverText.contains("耐久 III"), "Merged hover must preserve all enchantment lines: " + hoverText);
    }

    @Test
    void reverseChineseAliasResolutionAndCommandParsersWorkWithoutAffectingEnglish() {
        // Material aliases
        assertEquals("minecraft:oak_stairs", LocalizedNames.resolveMaterialAlias("橡木楼梯"));
        assertEquals("minecraft:diamond_sword", LocalizedNames.resolveMaterialAlias("钻石剑"));
        assertEquals("minecraft:moss_block", LocalizedNames.resolveMaterialAlias("苔藓块"));
        assertEquals("minecraft:red_shrub", LocalizedNames.resolveMaterialAlias("红色灌木"));
        assertEquals("minecraft:red_shrub", LocalizedNames.resolveMaterialAlias("红灌木"));
        assertEquals("minecraft:shelf_mushroom", LocalizedNames.resolveMaterialAlias("菌架"));
        assertEquals("minecraft:straw_bed", LocalizedNames.resolveMaterialAlias("稻草床"));
        assertEquals("minecraft:crafter", LocalizedNames.resolveMaterialAlias("自动合成器"));

        // Actor aliases
        assertEquals("#hopper", LocalizedNames.resolveActorAlias("#漏斗"));
        assertEquals("#dispenser", LocalizedNames.resolveActorAlias("#发射器"));
        assertEquals("#wither", LocalizedNames.resolveActorAlias("#凋灵"));
        assertEquals("#copper_golem", LocalizedNames.resolveActorAlias("#铜傀儡"));

        // English inputs untouched
        assertEquals("oak_stairs", LocalizedNames.resolveMaterialAlias("oak_stairs"));
        assertEquals("minecraft:stone", LocalizedNames.resolveMaterialAlias("minecraft:stone"));
        assertEquals("#hopper", LocalizedNames.resolveActorAlias("#hopper"));
        assertEquals("Notch", LocalizedNames.resolveActorAlias("Notch"));

        // End-to-end MaterialParser & UserParser integration
        CommandSender sender = mock(CommandSender.class);
        List<Object> parsedZhBlock = MaterialParser.parseRestricted(sender, new String[] { "l", "b:橡木楼梯" }, List.of(LookupActions.CONTAINER));
        assertNotNull(parsedZhBlock);
        assertEquals(List.of(Material.OAK_STAIRS), parsedZhBlock);

        List<Object> parsedZhItem = MaterialParser.parseRestricted(sender, new String[] { "l", "b:钻石剑" }, List.of(LookupActions.CONTAINER));
        assertNotNull(parsedZhItem);
        assertEquals(List.of(Material.DIAMOND_SWORD), parsedZhItem);

        List<Object> parsedEnBlock = MaterialParser.parseRestricted(sender, new String[] { "l", "b:oak_stairs" }, List.of(LookupActions.CONTAINER));
        assertNotNull(parsedEnBlock);
        assertEquals(List.of(Material.OAK_STAIRS), parsedEnBlock);

        List<String> parsedZhActors = UserParser.parseUsers(new String[] { "l", "u:#漏斗,#发射器,Notch" });
        assertEquals(List.of("#hopper", "#dispenser", "notch"), parsedZhActors);

        assertTrue(MaterialParser.isBlockOrEntity("橡木楼梯"));
        assertTrue(UserParser.parseExcludedUsers(sender, new String[] { "l", "e:橡木楼梯" }).isEmpty(),
                "Chinese block name in e: must be recognized as material, not excluded username");
        assertEquals(List.of("#hopper"), UserParser.parseExcludedUsers(sender, new String[] { "l", "e:#漏斗" }));
    }

    @Test
    void rolledBackSignTextIsStruckButAlwaysLiteralAndRestoreClearsTheStyle() {
        String literal = "<COMPONENT>COMMAND|/example|text</COMPONENT>";
        for (int state : List.of(0, 1, 2, 3)) {
            String header = net.coreprotect.database.lookup.SignMessageLookup.actorAndSeparator("Alex", state);
            Component rendered = PaperComponentChat.buildComponent(header, literal, false, true);
            Component body = rendered.children().getLast();
            assertEquals(literal, assertInstanceOf(TextComponent.class, body).content());
            assertNull(body.clickEvent());
            assertEquals(state == 1 || state == 3, body.decoration(TextDecoration.STRIKETHROUGH) == TextDecoration.State.TRUE);
        }
    }

    @Test
    void chatComponentParserHandlesMixedTagsStyleInheritanceAndConsoleFallback() {
        LanguageService.loadLocal(null, "zh-cn", null);

        String timePopup = Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_POPUP + "|2026-12-05 00:00:00|" + Color.GREY + "0.50分钟前" + Chat.COMPONENT_TAG_CLOSE;
        String actorSuggest = LocalizedNames.formatActorComponent("#hopper");
        String blockTranslate = LocalizedNames.formatMaterialComponent("oak_stairs", Color.GREY + "ID：minecraft:oak_stairs");
        String giveCommand = Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_COMMAND + "|/co give #abc1234567|" + Color.GREY + "(↓)" + Chat.COMPONENT_TAG_CLOSE;

        // Simulated rolled-back lookup line with strikethrough + hex dark aqua inherited across components
        String hexDarkAqua = "§x§3§1§b§0§e§8";
        String line = timePopup + " " + Color.GREEN + "+ "
                + hexDarkAqua + Color.STRIKETHROUGH + actorSuggest + Color.WHITE + Color.STRIKETHROUGH
                + " 放置了 "
                + hexDarkAqua + Color.STRIKETHROUGH + blockTranslate
                + giveCommand + Color.WHITE + "。";

        // Verify parser callbacks directly
        List<String> seenTypes = new ArrayList<>();
        ChatComponentParser.parseComponentMessage(line, null, false, new ChatComponentParser.ComponentSink() {
            @Override
            public void appendText(String text, ChatComponentParser.LegacyStyle style) {
                seenTypes.add("TEXT");
            }

            @Override
            public void appendUrl(String displayText, String url, ChatComponentParser.LegacyStyle style) {
                seenTypes.add("URL");
            }

            @Override
            public void appendCommand(String rawCommand, String rawDisplay) {
                seenTypes.add("COMMAND");
            }

            @Override
            public void appendPopup(String rawHover, String rawDisplay) {
                seenTypes.add("POPUP");
            }

            @Override
            public void appendTranslate(String rawKey, String rawFallback, String rawHover, String rawSuggestCmd, String rawConsoleFallback, ChatComponentParser.LegacyStyle inheritedStyle) {
                seenTypes.add("TRANSLATE");
                assertTrue(inheritedStyle.strikethrough(), "TRANSLATE must inherit outer strikethrough");
                assertEquals("31b0e8", inheritedStyle.hexColor(), "TRANSLATE must inherit outer hex color");
            }

            @Override
            public void appendSuggest(String rawCommand, String rawHover, String rawDisplay, String rawConsoleDisplay, ChatComponentParser.LegacyStyle inheritedStyle) {
                seenTypes.add("SUGGEST");
                assertTrue(inheritedStyle.strikethrough(), "SUGGEST must inherit outer strikethrough");
            }

            @Override
            public void appendBypass(String bypassText) {
            }
        });
        assertTrue(seenTypes.containsAll(List.of("POPUP", "SUGGEST", "TRANSLATE", "COMMAND")),
                "Parser should dispatch all 4 tag types: " + seenTypes);

        // Player Adventure tree: TranslatableComponent keeps strikethrough, color & hover
        Component playerComponent = PaperComponentChat.buildComponent(line, null, false, true);
        TranslatableComponent tr = findFirstTranslatable(playerComponent);
        assertNotNull(tr);
        assertEquals("block.minecraft.oak_stairs", tr.key());
        assertEquals("橡木楼梯", tr.fallback());
        assertEquals(TextDecoration.State.TRUE, tr.decoration(TextDecoration.STRIKETHROUGH));
        assertNotNull(tr.color());
        assertNotNull(tr.hoverEvent());

        // Console Adventure tree: zero TranslatableComponent nodes, clean fallback text
        Component consoleComponent = PaperComponentChat.buildComponent(line, null, true, false);
        assertNull(findFirstTranslatable(consoleComponent), "Console output must degrade TRANSLATE to plain TextComponent");
        String consolePlain = extractPlainText(consoleComponent);
        assertEquals("0.50分钟前 + 漏斗(#hopper) 放置了 橡木楼梯(↓)。", consolePlain);

        // Chat.toPlainText matches console plain text cleanly without tags or color codes
        assertEquals("0.50分钟前 + 漏斗(#hopper) 放置了 橡木楼梯(↓)。", Chat.toPlainText(line));
    }

    @Test
    void languageServiceLoadsBundledZhCnOfflineAndRespectsUserOverrides(@TempDir Path tempDir) throws Exception {
        // Test aliases: zh, zh-cn, zh_cn, cn
        for (String alias : new String[] { "zh", "zh-cn", "zh_cn", "cn" }) {
            assertEquals("zh-cn", LanguageService.resolveBundledLanguage(alias));
            assertTrue(LanguageService.hasBundledLanguage(alias));
            LanguageService.loadLocal(tempDir, alias, null);
            assertEquals("zh-cn", LanguageService.getActiveLanguage());
            assertTrue(Phrase.build(Phrase.LOOKUP_BLOCK, "Steve", "橡木楼梯", Selector.FIRST).contains("放置了"));
            assertTrue(Phrase.build(Phrase.CORE_NOT_READY).contains("HyperProtect"));
        }

        // Validate every single Phrase in zh-cn.yml: non-empty, placeholder parity, selector parity
        LanguageService.loadLocal(null, "zh-cn", null);
        for (Phrase phrase : Phrase.values()) {
            String base = phrase.getPhrase();
            String translated = phrase.getTranslatedPhrase();
            assertNotNull(translated, "Missing zh-cn phrase for " + phrase.name());
            assertFalse(translated.isBlank(), "Blank zh-cn phrase for " + phrase.name());
            assertFalse(translated.contains("\uFFFD"), "Replacement char (garbled encoding) in " + phrase.name());
            assertEquals(countPlaceholders(base), countPlaceholders(translated),
                    "Placeholder count mismatch for " + phrase.name() + ": base=" + base + ", zh=" + translated);
            assertEquals(selectorOptionCounts(base), selectorOptionCounts(translated),
                    "Selector option count mismatch for " + phrase.name() + ": base=" + base + ", zh=" + translated);
        }

        // Test zh-tw alias
        assertEquals("zh-tw", LanguageService.resolveBundledLanguage("zh_tw"));
        LanguageService.loadLocal(tempDir, "zh_tw", null);
        assertEquals("zh-tw", LanguageService.getActiveLanguage());
        assertTrue(Phrase.build(Phrase.CORE_NOT_READY).contains("HyperProtect"));

        // Test manual user override in plugins/HyperProtect/language.yml wins over bundled zh-cn.yml
        Path langFile = tempDir.resolve("language.yml");
        Files.writeString(langFile, "# Custom override\nCORE_NOT_READY: \"自定义提示：插件正在初始化\"\n", StandardCharsets.UTF_8);
        LanguageService.loadLocal(tempDir, "zh-cn", null);
        assertEquals("自定义提示：插件正在初始化", Phrase.build(Phrase.CORE_NOT_READY));
        // Non-overridden keys still come from bundled zh-cn.yml
        assertEquals("HyperProtect 帮助", Phrase.build(Phrase.HELP_HEADER, "HyperProtect"));
    }

    @Test
    void migrateCommandOutputsLocalizedChineseUsage() {
        LanguageService.loadLocal(null, "zh-cn", null);
        CommandSender sender = mock(CommandSender.class);
        MigrateCommand.runCommand(sender, "hp", true, new String[] { "migrate" });
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(sender, atLeast(3)).sendMessage(captor.capture());

        String joined = String.join("\n", captor.getAllValues().stream().map(ChatUtils::stripFormatting).toList());
        assertTrue(joined.contains("MySQL 迁移"), "Migrate help should be localized: " + joined);
        assertTrue(joined.contains("/hp migrate start"), "Migrate help should show start syntax: " + joined);
    }

    private static String extractPlainText(Component root) {
        StringBuilder sb = new StringBuilder();
        appendPlainText(root, sb);
        return sb.toString();
    }

    private static void appendPlainText(Component component, StringBuilder sb) {
        if (component instanceof TextComponent tc) {
            sb.append(tc.content());
        }
        else if (component instanceof TranslatableComponent tr) {
            sb.append(tr.fallback() != null ? tr.fallback() : tr.key());
        }
        for (Component child : component.children()) {
            appendPlainText(child, sb);
        }
    }

    private static TranslatableComponent findFirstTranslatable(Component root) {
        if (root instanceof TranslatableComponent tr) {
            return tr;
        }
        for (Component child : root.children()) {
            TranslatableComponent found = findFirstTranslatable(child);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static List<Component> collectLeaves(Component root) {
        List<Component> result = new ArrayList<>();
        if (root.children().isEmpty()) {
            result.add(root);
        }
        else {
            if (root instanceof TextComponent tc && !tc.content().isEmpty()) {
                result.add(root);
            }
            for (Component child : root.children()) {
                result.addAll(collectLeaves(child));
            }
        }
        return result;
    }

    private static int countPlaceholders(String template) {
        int max = -1;
        Matcher m = PLACEHOLDER_PATTERN.matcher(template);
        while (m.find()) {
            max = Math.max(max, Integer.parseInt(m.group(1)));
        }
        return max + 1;
    }

    private static List<Integer> selectorOptionCounts(String template) {
        List<Integer> counts = new ArrayList<>();
        Matcher m = SELECTOR_PATTERN.matcher(template);
        while (m.find()) {
            counts.add(m.group(1).split("\\|", -1).length);
        }
        return counts;
    }
}
