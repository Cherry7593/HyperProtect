package net.coreprotect.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import org.bukkit.command.Command;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.command.parser.ActionParser;
import net.coreprotect.command.parser.TimeParser;
import net.coreprotect.database.DatabaseType;
import top.minesunshineone.hyperprotect.farm.FarmControlConfig;
import net.coreprotect.language.LanguageService;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.model.action.SessionActions;
import net.coreprotect.model.item.ItemTransactionActions;
import net.coreprotect.patch.BuildVersion;
import net.coreprotect.patch.Patch;
import net.coreprotect.utility.Chat;

class CommandPolishAndLocalizationTest {

    @AfterEach
    void resetLanguage() {
        LanguageService.loadLocal(null, "en", null);
    }

    @Test
    void timeParserSupportsChineseUnitsCompoundsAndRangesAlongsideEnglish() {
        LanguageService.loadLocal(null, "zh-cn", null);

        // Single Chinese units
        assertEquals(30L, TimeParser.parseTime(new String[] { "l", "t:30秒" })[0]);
        assertEquals(45L, TimeParser.parseTime(new String[] { "l", "t:45秒钟" })[0]);
        assertEquals(900L, TimeParser.parseTime(new String[] { "l", "t:15分" })[0]);
        assertEquals(900L, TimeParser.parseTime(new String[] { "l", "t:15分钟" })[0]);
        assertEquals(7200L, TimeParser.parseTime(new String[] { "l", "t:2时" })[0]);
        assertEquals(7200L, TimeParser.parseTime(new String[] { "l", "t:2小时" })[0]);
        assertEquals(5400L, TimeParser.parseTime(new String[] { "l", "t:1.5小时" })[0]);
        assertEquals(604800L, TimeParser.parseTime(new String[] { "l", "t:7天" })[0]);
        assertEquals(604800L, TimeParser.parseTime(new String[] { "l", "t:7日" })[0]);
        assertEquals(1209600L, TimeParser.parseTime(new String[] { "l", "t:2周" })[0]);
        assertEquals(1209600L, TimeParser.parseTime(new String[] { "l", "t:2星期" })[0]);

        // Compound Chinese duration
        assertEquals(86400L + 43200L + 1800L, TimeParser.parseTime(new String[] { "l", "t:1天12小时30分" })[0]);

        // Chinese time range t:10天-3天
        long[] range = TimeParser.parseTime(new String[] { "l", "t:10天-3天" });
        assertEquals(10L * 86400L, range[0]);
        assertEquals(3L * 86400L, range[1]);
        assertTrue(TimeParser.isValidDuration("10天-3天"));
        assertEquals("10天 - 3天", TimeParser.parseTimeString(new String[] { "l", "t:10天-3天" }));

        // English syntax remains 100% compatible
        assertEquals(2L * 604800L + 5L * 86400L + 7L * 3600L + 2L * 60L + 10L,
                TimeParser.parseTime(new String[] { "l", "t:2w5d7h2m10s" })[0]);
        long[] enRange = TimeParser.parseTime(new String[] { "l", "t:1d-1h" });
        assertEquals(86400L, enRange[0]);
        assertEquals(3600L, enRange[1]);
    }

    @Test
    void actionParserSupportsAllChineseAliasesAndPreservesEnglishActions() {
        assertEquals(List.of(LookupActions.BLOCK_BREAK, LookupActions.BLOCK_PLACE), ActionParser.parseAction(new String[] { "l", "a:方块" }));
        assertEquals(List.of(LookupActions.BLOCK_PLACE), ActionParser.parseAction(new String[] { "l", "a:放置" }));
        assertEquals(List.of(LookupActions.BLOCK_BREAK), ActionParser.parseAction(new String[] { "l", "a:破坏" }));
        assertEquals(List.of(LookupActions.CONTAINER), ActionParser.parseAction(new String[] { "l", "a:容器" }));
        assertEquals(List.of(LookupActions.CONTAINER, ItemTransactionActions.ADD), ActionParser.parseAction(new String[] { "l", "a:存入" }));
        assertEquals(List.of(LookupActions.CONTAINER, ItemTransactionActions.REMOVE), ActionParser.parseAction(new String[] { "l", "a:取出" }));
        assertEquals(List.of(LookupActions.ITEM), ActionParser.parseAction(new String[] { "l", "a:物品" }));
        assertEquals(List.of(LookupActions.ITEM, ItemTransactionActions.ADD), ActionParser.parseAction(new String[] { "l", "a:拾取" }));
        assertEquals(List.of(LookupActions.ITEM, ItemTransactionActions.REMOVE), ActionParser.parseAction(new String[] { "l", "a:丢弃" }));
        assertEquals(List.of(LookupActions.INTERACTION), ActionParser.parseAction(new String[] { "l", "a:交互" }));
        assertEquals(List.of(LookupActions.ENTITY_KILL), ActionParser.parseAction(new String[] { "l", "a:击杀" }));
        assertEquals(List.of(LookupActions.ENTITY_KILL, LookupActions.ENTITY_SPAWN), ActionParser.parseAction(new String[] { "l", "a:实体" }));
        assertEquals(List.of(LookupActions.CHAT), ActionParser.parseAction(new String[] { "l", "a:聊天" }));
        assertEquals(List.of(LookupActions.COMMAND), ActionParser.parseAction(new String[] { "l", "a:指令" }));
        assertEquals(List.of(LookupActions.COMMAND), ActionParser.parseAction(new String[] { "l", "a:命令" }));
        assertEquals(List.of(LookupActions.SIGN), ActionParser.parseAction(new String[] { "l", "a:牌子" }));
        assertEquals(List.of(LookupActions.SIGN), ActionParser.parseAction(new String[] { "l", "a:告示牌" }));
        assertEquals(List.of(LookupActions.SESSION), ActionParser.parseAction(new String[] { "l", "a:会话" }));
        assertEquals(List.of(LookupActions.SESSION, SessionActions.LOGIN), ActionParser.parseAction(new String[] { "l", "a:登录" }));
        assertEquals(List.of(LookupActions.USERNAME), ActionParser.parseAction(new String[] { "l", "a:改名" }));

        // Multi-action Chinese combination & English preservation
        assertEquals(List.of(LookupActions.CHAT, LookupActions.COMMAND), ActionParser.parseAction(new String[] { "l", "a:聊天,指令" }, true));
        assertEquals(List.of(LookupActions.CONTAINER), ActionParser.parseAction(new String[] { "l", "a:container" }));
        assertEquals(List.of(LookupActions.BLOCK_PLACE), ActionParser.parseAction(new String[] { "l", "a:+block" }));
    }

    @Test
    void statusCommandRendersChineseOpsDashboardInObserveAndEnforceModes() {
        LanguageService.loadLocal(null, "zh-cn", null);

        StatusCommand.StatusSnapshot observeSnapshot = new StatusCommand.StatusSnapshot(
                "hp", "HyperProtect", "26.12.1", "26.12.1",
                DatabaseType.POSTGRESQL_TIMESCALEDB, "hp_",
                true, false, true,
                true, 128L, 128, 65536, 0L, 0L,
                new StatusCommand.PoolMetrics(true, 1, 3, 4, 4),
                new StatusCommand.PoolMetrics(true, 2, 6, 8, 8),
                true, 42, 18, 9, 69,
                true, true,
                true, FarmControlConfig.Mode.OBSERVE, 3, 1250L,
                0L, 16, 2L * 1024 * 1024 * 1024, 16L * 1024 * 1024 * 1024);

        List<String> rawLines = StatusCommand.renderStatusLines(observeSnapshot, true);
        String rawJoined = String.join("\n", rawLines);
        String plain = String.join("\n", rawLines.stream().map(Chat::toPlainText).toList());

        assertTrue(plain.contains("HyperProtect v26.12.1"), plain);
        assertFalse(plain.contains("Community Edition"), plain);
        assertFalse(plain.contains("·"), "Redesigned status panel should avoid middle-dot clutter: " + plain);
        assertFalse(plain.contains("▪"), "Redesigned status panel should avoid bullet-dot clutter: " + plain);
        assertTrue(plain.contains("PostgreSQL 17 + TimescaleDB"), plain);
        assertTrue(plain.contains("128 待刷"), plain);
        assertTrue(plain.contains("写 1/4"), plain);
        assertTrue(plain.contains("读 2/8"), plain);
        assertTrue(plain.contains("CraftEngine ✓ (42/18/9)"), plain);
        assertFalse(plain.contains("farmtop"), "Status panel must not show removed /hp farmtop: " + rawJoined);
        assertFalse(plain.contains("生电"), "Status panel must not show removed farm hotspot row: " + plain);
        assertFalse(plain.contains("patreon"), "Must not contain Patreon link");
        assertFalse(plain.contains("coreprotect.net"), "Must not contain coreprotect.net link");

        // CraftEngine uninstalled
        StatusCommand.StatusSnapshot enforceSnapshot = new StatusCommand.StatusSnapshot(
                "hp", "HyperProtect", "26.12.1", "",
                DatabaseType.POSTGRESQL, "hp_",
                true, false, true,
                true, 0L, 0, 65536, 0L, 0L,
                StatusCommand.PoolMetrics.UNINITIALIZED,
                StatusCommand.PoolMetrics.UNINITIALIZED,
                false, 0, 0, 0, 0,
                false, false,
                true, FarmControlConfig.Mode.ENFORCE, 1, 500L,
                10L, 8, 1024L * 1024 * 1024, 8L * 1024 * 1024 * 1024);

        String enforcePlain = String.join("\n", StatusCommand.renderStatusLines(enforceSnapshot, true).stream().map(Chat::toPlainText).toList());
        assertTrue(enforcePlain.contains("CraftEngine 未装"), enforcePlain);
    }

    @Test
    void helpCommandRendersClickableChineseOverviewAndParameterCheatSheet() {
        LanguageService.loadLocal(null, "zh-cn", null);

        List<String> overview = HelpCommand.renderHelpLines("hp", null, true);
        String raw = String.join("\n", overview);
        String plain = String.join("\n", overview.stream().map(Chat::toPlainText).toList());

        assertTrue(plain.contains("HyperProtect 命令帮助"), plain);
        assertTrue(plain.contains("/hp inspect"), plain);
        assertTrue(plain.contains("/hp lookup"), plain);
        assertTrue(plain.contains("/hp migrate"), plain);
        assertFalse(plain.contains("/hp farmtop"), plain);
        assertTrue(plain.contains("b:橡木楼梯"), plain);
        assertTrue(plain.contains("i:红宝石剑"), plain);
        assertTrue(plain.contains("u:#漏斗"), plain);
        assertTrue(plain.contains("t:7d"), plain);
        assertTrue(plain.contains("a:容器"), plain);
        assertTrue(raw.contains("<COMPONENT>SUGGEST|/hp i|"), "Help overview should embed clickable SUGGEST tags");
        assertTrue(raw.contains("COMMAND|/hp help params|"), "Help overview should embed clickable /hp help params button");
        assertFalse(plain.contains("coreprotect.net"), "Help output must not contain coreprotect.net links");

        String paramsPlain = String.join("\n", HelpCommand.renderHelpLines("hp", "params", true).stream().map(Chat::toPlainText).toList());
        assertTrue(paramsPlain.contains("t:10d-3d"), paramsPlain);
        assertTrue(paramsPlain.contains("a:容器"), paramsPlain);
        assertTrue(paramsPlain.contains("b:橡木楼梯"), paramsPlain);
    }

    @Test
    void tabHandlerCompletesHpAndCoSubcommandsAndChineseAliases() {
        LanguageService.loadLocal(null, "zh-cn", null);
        TabHandler tabHandler = new TabHandler();
        Player admin = mock(Player.class);
        when(admin.hasPermission(anyString())).thenReturn(true);
        Command hpCmd = mock(Command.class);

        List<String> rootCompletions = tabHandler.onTabComplete(admin, hpCmd, "hp", new String[] { "" });
        assertNotNull(rootCompletions);
        assertTrue(rootCompletions.containsAll(List.of("migrate", "status", "help", "purge", "lookup", "inspect", "rollback", "restore")));
        assertFalse(rootCompletions.contains("farmtop"));

        List<String> migrateArgs = tabHandler.onTabComplete(admin, hpCmd, "hp", new String[] { "migrate", "" });
        assertNotNull(migrateArgs);
        assertTrue(migrateArgs.containsAll(List.of("start", "status", "stop", "reset")));

        List<String> actionArgs = tabHandler.onTabComplete(admin, hpCmd, "co", new String[] { "l", "a:" });
        assertNotNull(actionArgs);
        assertTrue(actionArgs.contains("a:container"));
        assertTrue(actionArgs.contains("a:容器"));
        assertTrue(actionArgs.contains("a:方块"));

        List<String> timeArgs = tabHandler.onTabComplete(admin, hpCmd, "hp", new String[] { "l", "t:7" });
        assertNotNull(timeArgs);
        assertTrue(timeArgs.contains("t:7d"));
        assertTrue(timeArgs.contains("t:7m"));
        assertFalse(timeArgs.contains("t:7天"));
    }

    @Test
    void freshDatabaseVersionInitializationRecordsCurrentVersionCleanly() throws Exception {
        Connection conn = mock(Connection.class);
        Statement selectStmt = mock(Statement.class);
        java.sql.PreparedStatement insertStmt = mock(java.sql.PreparedStatement.class);
        ResultSet emptyRs = mock(ResultSet.class);
        when(emptyRs.next()).thenReturn(false);
        when(selectStmt.executeQuery(anyString())).thenReturn(emptyRs);
        when(conn.createStatement()).thenReturn(selectStmt);
        when(conn.prepareStatement("INSERT INTO hp_version (time,version) VALUES (?,?)")).thenReturn(insertStmt);

        BuildVersion current = BuildVersion.parse(ConfigHandler.PATCH_VERSION);
        assertEquals(ConfigHandler.PATCH_VERSION, Patch.currentPluginBuildVersion().display());
        assertTrue(Patch.verifyAndRecordVersion(conn, "hp_", current));
        verify(insertStmt).setString(2, ConfigHandler.PATCH_VERSION);
        verify(insertStmt).executeUpdate();
        assertEquals(ConfigHandler.PATCH_VERSION, Patch.getFirstVersion());

        // Existing matching version succeeds without inserting
        Connection conn2 = mock(Connection.class);
        Statement matchStmt = mock(Statement.class);
        ResultSet matchRs = mock(ResultSet.class);
        when(matchRs.next()).thenReturn(true);
        when(matchRs.getString("version")).thenReturn(ConfigHandler.PATCH_VERSION);
        when(matchStmt.executeQuery(anyString())).thenReturn(matchRs);
        when(conn2.createStatement()).thenReturn(matchStmt);
        assertTrue(Patch.verifyAndRecordVersion(conn2, "hp_", current));

        // Legacy 2.x prefixed database row (e.g. 2.26.12.1) is also normalized cleanly
        assertEquals(BuildVersion.parse("26.12.1"), BuildVersion.parseDatabaseVersion("2.26.12.1"));
        assertEquals(BuildVersion.parse("24.9"), BuildVersion.parseDatabaseVersion("2.24.9"));
    }

    @Test
    void paginationLinksAllowDirectJumpToHighLastPage() {
        String navPage1 = net.coreprotect.utility.ChatUtils.getPageNavigation("hp", 1, 2500, true);
        assertTrue(navPage1.contains("/hp l 2500|2500"), navPage1);

        String navPage2500 = net.coreprotect.utility.ChatUtils.getPageNavigation("hp", 2500, 2500, true);
        assertTrue(navPage2500.contains("/hp l 2499|◀ "), navPage2500);
        assertTrue(navPage2500.contains("/hp l 1|1 "), navPage2500);

        // Sweet-spot row-offset guard: 50,000 rows => page 2500 & 12501 (@4/page) allowed; 12502 blocked
        assertFalse(LookupCommand.exceedsDirectOffsetLimit(2500, 4));
        assertFalse(LookupCommand.exceedsDirectOffsetLimit(12501, 4));
        assertTrue(LookupCommand.exceedsDirectOffsetLimit(12502, 4));
        assertFalse(LookupCommand.exceedsDirectOffsetLimit(1001, 50));
        assertTrue(LookupCommand.exceedsDirectOffsetLimit(1002, 50));
    }
}
