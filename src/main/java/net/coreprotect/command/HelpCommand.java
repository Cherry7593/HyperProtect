package net.coreprotect.command;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.bukkit.command.CommandSender;

import net.coreprotect.command.parser.LocationParser;
import net.coreprotect.language.LocalizedNames;
import net.coreprotect.language.Phrase;
import net.coreprotect.language.Selector;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;

public class HelpCommand {

    protected static void runCommand(CommandSender player, boolean permission, String label, String[] args) {
        if (!permission) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            return;
        }
        String safeLabel = (label == null || label.trim().isEmpty()) ? "hp" : label.trim();
        String topic = (args != null && args.length > 1 && args[1] != null) ? args[1] : null;
        for (String line : renderHelpLines(safeLabel, topic, LocalizedNames.isChineseMode())) {
            Chat.sendComponent(player, line);
        }
    }

    static List<String> renderHelpLines(String label, String topicArg, boolean chinese) {
        String safeLabel = (label == null || label.trim().isEmpty()) ? "hp" : label.trim();
        String root = "/" + safeLabel;
        List<String> lines = new ArrayList<>();

        if (topicArg == null || topicArg.isBlank()) {
            appendMainOverview(lines, root, chinese);
            return lines;
        }

        String normalized = topicArg.toLowerCase(Locale.ROOT).replaceAll("[^a-zA-Z]", "");
        lines.add(Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.HELP_HEADER, "HyperProtect") + Color.WHITE + " -----");

        if (normalized.equals("help")) {
            lines.add(suggestLine(root + " help ", root + " help", chinese ? "查看所有命令总览与详细帮助。" : Phrase.build(Phrase.HELP_LIST)));
        }
        else if (normalized.equals("inspect") || normalized.equals("inspector") || normalized.equals("in")
                || (normalized.equals("i") && !topicArg.contains(":"))) {
            lines.add(Color.DARK_AQUA + Phrase.build(Phrase.HELP_INSPECT_1));
            lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_2));
            lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_3));
            lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_4));
            lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_5));
            lines.add(Color.WHITE + "* " + Phrase.build(Phrase.HELP_INSPECT_6));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_INSPECT_7).replace("/hp i", root + " i").replace("/co i", root + " i"));
        }
        else if (normalized.equals("params") || normalized.equals("param") || normalized.equals("parameters") || normalized.equals("parameter")) {
            appendParamsHelp(lines, root, "lookup", Selector.FIRST, true, chinese);
        }
        else if (normalized.equals("rollback") || normalized.equals("rollbacks") || normalized.equals("rb") || normalized.equals("ro")) {
            appendParamsHelp(lines, root, "rollback", Selector.SECOND, false, chinese);
        }
        else if (normalized.equals("restore") || normalized.equals("restores") || normalized.equals("re") || normalized.equals("rs")) {
            appendParamsHelp(lines, root, "restore", Selector.THIRD, false, chinese);
        }
        else if (normalized.equals("lookup") || normalized.equals("lookups") || normalized.equals("l")) {
            lines.add(suggestLine(root + " l ", root + " lookup <参数>", chinese ? "高级查询（简写 " + root + " l）。" : Phrase.build(Phrase.HELP_LOOKUP_1)));
            lines.add(suggestLine(root + " page ", root + " page <页码[:行数]>", Phrase.build(Phrase.HELP_LOOKUP_2)));
            if (chinese) {
                lines.add(Color.GREY + "示例：" + Color.WHITE + root + " l u:Steve t:7天 r:20 b:橡木楼梯 a:容器");
            }
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_PARAMETER, root + " help params"));
        }
        else if (normalized.equals("page") || normalized.equals("pg")) {
            lines.add(suggestLine(root + " page ", root + " page <页码[:行数]>", Phrase.build(Phrase.HELP_LOOKUP_2)));
        }
        else if (normalized.equals("near")) {
            lines.add(suggestLine(root + " near", root + " near", Phrase.build(Phrase.HELP_NEAR_COMMAND)));
        }
        else if (normalized.equals("purge") || normalized.equals("purges")) {
            lines.add(suggestLine(root + " purge t:30天", root + " purge <参数>", Phrase.build(Phrase.HELP_PURGE_1)));
            lines.add(Color.DARK_AQUA + "| " + Color.GREY + "t:<时间> " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_3));
            lines.add(Color.DARK_AQUA + "| " + Color.GREY + "r:<世界/半径> " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_4));
            lines.add(Color.DARK_AQUA + "| " + Color.GREY + "i:<包含> " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_5));
            lines.add(Color.DARK_AQUA + "| " + Color.GREY + "e:<排除> " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_6));
            lines.add(Color.DARK_AQUA + "| " + Color.GREY + "a:击杀 / a:kill " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PURGE_7));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_PURGE_2, root + (chinese ? " purge t:30天" : " purge t:30d")));
        }
        else if (normalized.equals("reload")) {
            lines.add(suggestLine(root + " reload", root + " reload", Phrase.build(Phrase.HELP_RELOAD_COMMAND)));
        }
        else if (normalized.equals("status") || normalized.equals("stats") || normalized.equals("version")) {
            lines.add(suggestLine(root + " status", root + " status", Phrase.build(Phrase.HELP_STATUS)));
        }
        else if (normalized.equals("migrate")) {
            lines.add(suggestLine(root + " migrate ", root + " migrate <start|status|stop|reset> [prefix:co_] [t:90d] [filter:clean|none]",
                    chinese ? "从旧版 CoreProtect MySQL 迁移数据到 PostgreSQL/TimescaleDB。" : "Migrate legacy CoreProtect MySQL data to PostgreSQL/TimescaleDB."));
        }
        else if (normalized.equals("undo") || normalized.equals("apply") || normalized.equals("cancel")) {
            lines.add(suggestLine(root + " undo", root + " undo", Phrase.build(Phrase.HELP_UNDO_COMMAND)));
            lines.add(suggestLine(root + " apply", root + " apply / " + root + " cancel", chinese ? "应用或取消当前回滚预览。" : "Apply or cancel the pending rollback preview."));
        }
        else if (normalized.equals("consumer")) {
            lines.add(suggestLine(root + " consumer ", root + " consumer <pause|resume>", Phrase.build(Phrase.HELP_CONSUMER_COMMAND)));
        }
        else if (normalized.equals("teleport") || normalized.equals("tp")) {
            lines.add(suggestLine(root + " tp ", root + " teleport <世界> <x> <y> <z>", Phrase.build(Phrase.HELP_TELEPORT)));
        }
        else if (LocationParser.stripCoordinatePrefix(normalized + ":") != null) {
            lines.add(Color.DARK_AQUA + root + " lookup r:<半径> c:<x,y,z> " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_COORDINATES));
        }
        else if (normalized.equals("u") || normalized.equals("user") || normalized.equals("users") || normalized.equals("uuser") || normalized.equals("uusers")) {
            lines.add(Color.DARK_AQUA + root + " lookup u:<玩家/来源> " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_USER_1));
            lines.add(Color.GREY + Color.ITALIC + (chinese ? "示例：[u:Steve]、[u:#漏斗]、[u:#发射器,#凋灵]" : Phrase.build(Phrase.HELP_USER_2)));
        }
        else if (normalized.equals("t") || normalized.equals("time") || normalized.equals("ttime")) {
            lines.add(Color.DARK_AQUA + root + " lookup t:<时间> " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_TIME_1));
            lines.add(Color.GREY + Color.ITALIC + (chinese ? "示例：[t:30秒]、[t:15分]、[t:2小时]、[t:7天]、[t:2周]、[t:10天-3天]" : Phrase.build(Phrase.HELP_TIME_2)));
        }
        else if (normalized.equals("r") || normalized.equals("radius") || normalized.equals("rradius")) {
            lines.add(Color.DARK_AQUA + root + " lookup r:<半径> " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_RADIUS_1));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_RADIUS_2));
        }
        else if (normalized.equals("a") || normalized.equals("action") || normalized.equals("actions") || normalized.equals("aaction")) {
            lines.add(Color.DARK_AQUA + root + " lookup a:<操作> " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_ACTION_1));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_ACTION_2));
        }
        else if (normalized.equals("f") || normalized.equals("filter") || normalized.equals("ffilter")) {
            lines.add(Color.DARK_AQUA + root + " lookup a:<聊天|指令|告示牌> f:<关键词> " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_FILTER_1));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_FILTER_2));
        }
        else if (normalized.equals("i") || normalized.equals("include") || normalized.equals("iinclude")
                || normalized.equals("b") || normalized.equals("block") || normalized.equals("blocks")
                || normalized.equals("bblock") || normalized.equals("bblocks")) {
            lines.add(Color.DARK_AQUA + root + " lookup b/i:<方块/物品/实体> " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_INCLUDE_1));
            lines.add(Color.GREY + Color.ITALIC + (chinese ? "示例：[b:橡木楼梯]、[i:红宝石剑]、[i:stone,zombie]（支持原版与 CraftEngine 中文名）" : Phrase.build(Phrase.HELP_INCLUDE_2)));
        }
        else if (normalized.equals("e") || normalized.equals("exclude") || normalized.equals("eexclude")) {
            lines.add(Color.DARK_AQUA + root + " lookup e:<排除目标> " + Color.WHITE + "- " + Phrase.build(Phrase.HELP_EXCLUDE_1));
            lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_EXCLUDE_2));
        }
        else {
            lines.add(Color.WHITE + Phrase.build(Phrase.HELP_NO_INFO, Color.WHITE, root + " help " + topicArg));
        }
        return lines;
    }

    private static void appendMainOverview(List<String> lines, String root, boolean chinese) {
        if (chinese) {
            lines.add(Color.WHITE + "----- " + Color.DARK_AQUA + "HyperProtect 命令帮助" + Color.WHITE + " -----");
            lines.add(suggestLine(root + " i", root + " inspect " + Color.GREY + "(简写 i)", "开启或关闭方块/容器检查器"));
            lines.add(suggestLine(root + " l ", root + " lookup " + Color.GREY + "<参数> (简写 l)", "高级日志查询（方块/容器/物品/聊天等）"));
            lines.add(suggestLine(root + " near", root + " near", "快速查询周围 5 格内的活动记录"));
            lines.add(suggestLine(root + " rb ", root + " rollback " + Color.GREY + "<参数> (简写 rb)", "回滚方块、容器与实体（支持 #preview 预览）"));
            lines.add(suggestLine(root + " rs ", root + " restore " + Color.GREY + "<参数> (简写 rs)", "恢复已回滚的记录"));
            lines.add(suggestLine(root + " undo", root + " undo / apply / cancel", "撤销上次操作 / 应用预览 / 取消预览"));
            lines.add(suggestLine(root + " purge t:30天", root + " purge " + Color.GREY + "<参数>", "清理超过指定时间的历史日志"));
            lines.add(suggestLine(root + " status", root + " status", "查看数据库、写入队列、连接池与扩展状态"));
            lines.add(suggestLine(root + " migrate ", root + " migrate " + Color.GREY + "<start|status|stop>", "从旧版 COI MySQL 迁移历史数据到 PostgreSQL"));
            lines.add(suggestLine(root + " reload", root + " reload", "重新加载配置文件与语言包"));
            lines.add(Color.DARK_AQUA + "中文参数速查: " + Color.WHITE + "b:橡木楼梯 " + Color.GREY + "| "
                    + Color.WHITE + "i:红宝石剑 " + Color.GREY + "| "
                    + Color.WHITE + "u:#漏斗 " + Color.GREY + "| "
                    + Color.WHITE + "t:7天 " + Color.GREY + "| "
                    + Color.WHITE + "a:容器");
            String paramsBtn = Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_COMMAND
                    + "|" + Chat.escapeComponent(root + " help params")
                    + "|" + Chat.escapeComponentTags(Color.AQUA + "[点击查看完整参数说明]")
                    + Chat.COMPONENT_TAG_CLOSE;
            lines.add(Color.GREY + "点击任意命令可填入输入框，别名 /hp /hyperprotect /co 等价 " + paramsBtn);
            return;
        }

        lines.add(Color.WHITE + "----- " + Color.DARK_AQUA + Phrase.build(Phrase.HELP_HEADER, "HyperProtect") + Color.WHITE + " -----");
        lines.add(suggestLine(root + " help ", root + " help " + Color.GREY + "<command>", Phrase.build(Phrase.HELP_COMMAND)));
        lines.add(suggestLine(root + " i", root + " inspect", Phrase.build(Phrase.HELP_INSPECT_COMMAND)));
        lines.add(suggestLine(root + " l ", root + " lookup " + Color.GREY + "<params>", Phrase.build(Phrase.HELP_LOOKUP_COMMAND)));
        lines.add(suggestLine(root + " near", root + " near", Phrase.build(Phrase.HELP_NEAR_COMMAND)));
        lines.add(suggestLine(root + " rb ", root + " rollback " + Color.GREY + "<params>", Phrase.build(Phrase.HELP_ROLLBACK_COMMAND)));
        lines.add(suggestLine(root + " rs ", root + " restore " + Color.GREY + "<params>", Phrase.build(Phrase.HELP_RESTORE_COMMAND)));
        lines.add(suggestLine(root + " purge ", root + " purge " + Color.GREY + "<params>", Phrase.build(Phrase.HELP_PURGE_COMMAND)));
        lines.add(suggestLine(root + " status", root + " status", Phrase.build(Phrase.HELP_STATUS_COMMAND)));
        lines.add(suggestLine(root + " migrate ", root + " migrate " + Color.GREY + "<start|status|stop>", "Migrate legacy CoreProtect MySQL data to PostgreSQL."));
        lines.add(suggestLine(root + " reload", root + " reload", Phrase.build(Phrase.HELP_RELOAD_COMMAND)));
        lines.add(Color.GREY + "Examples: " + Color.WHITE + "b:oak_stairs | i:diamond_sword | u:#hopper | t:7d | a:container");
    }

    private static void appendParamsHelp(List<String> lines, String root, String command, String selector, boolean includeFilter, boolean chinese) {
        lines.add(Color.DARK_AQUA + root + " " + command + " " + Color.GREY + (chinese ? "<参数> " : "<params> ")
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_1, selector));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + (chinese ? "u:<玩家/来源> " : "u:<users> ")
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_2, selector)
                + (chinese ? Color.GREY + "（如 u:Steve、u:#漏斗）" : ""));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + (chinese ? "t:<时间> " : "t:<time> ")
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_3, selector)
                + (chinese ? Color.GREY + "（如 t:30秒、t:2小时、t:7天、t:10天-3天）" : ""));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + (chinese ? "r:<半径> " : "r:<radius> ")
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_4, selector)
                + (chinese ? Color.GREY + "（如 r:20、r:#global、r:#world）" : ""));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + "c:<x,y,z> "
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_COORDINATES));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + (chinese ? "a:<操作> " : "a:<action> ")
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_5, selector)
                + (chinese ? Color.GREY + "（如 a:方块、a:放置、a:破坏、a:容器、a:物品、a:击杀）" : ""));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + (chinese ? "b/i:<方块/物品> " : "i:<include> ")
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_6, selector)
                + (chinese ? Color.GREY + "（如 b:橡木楼梯、i:红宝石剑）" : ""));
        lines.add(Color.DARK_AQUA + "| " + Color.GREY + (chinese ? "e:<排除> " : "e:<exclude> ")
                + Color.WHITE + "- " + Phrase.build(Phrase.HELP_PARAMS_7, selector));
        if (includeFilter) {
            lines.add(Color.DARK_AQUA + "| " + Color.GREY + (chinese ? "f:<关键词> " : "f:<filter> ")
                    + Color.WHITE + "- " + Phrase.build(Phrase.HELP_FILTER_1));
        }
        lines.add(Color.GREY + Color.ITALIC + Phrase.build(Phrase.HELP_PARAMETER, root + (chinese ? " help <参数名>" : " help <param>")));
    }

    private static String suggestLine(String suggestCmd, String displayCmd, String description) {
        String hover = Color.GREY + (LocalizedNames.isChineseMode() ? "点击填入: " : "Click to suggest: ") + Color.WHITE + suggestCmd.trim();
        String clickable = Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_SUGGEST
                + "|" + Chat.escapeComponent(suggestCmd)
                + "|" + Chat.escapeComponent(hover)
                + "|" + Chat.escapeComponent(displayCmd)
                + "|" + Chat.escapeComponent(displayCmd)
                + Chat.COMPONENT_TAG_CLOSE;
        return Color.DARK_AQUA + clickable + Color.WHITE + " - " + description;
    }
}
