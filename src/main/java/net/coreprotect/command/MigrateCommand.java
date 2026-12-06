package net.coreprotect.command;

import java.io.File;
import java.text.NumberFormat;
import java.util.Locale;

import org.bukkit.command.CommandSender;

import net.coreprotect.CoreProtect;
import net.coreprotect.command.parser.TimeParser;
import net.coreprotect.config.Config;
import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.TablePrefix;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.FilterMode;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.Options;
import top.minesunshineone.hyperprotect.database.postgres.MysqlToPostgresMigrator.ProgressSnapshot;
import net.coreprotect.language.Phrase;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;

/**
 * {@code /hp migrate <start|status|stop|reset> [prefix:co_] [t:90d] [filter:clean|none]}
 *
 * <p>Streams legacy CoreProtect MySQL records into the active HyperProtect PostgreSQL / TimescaleDB
 * database with SHA-256 metadata deduplication, optional noise filtering, and checkpoint resume.
 */
public final class MigrateCommand {

    private static final String CHECKPOINT_FILENAME = "migrate-checkpoint.properties";

    private MigrateCommand() {
    }

    public static void runCommand(CommandSender sender, String label, boolean permission, String[] args) {
        if (!permission) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.NO_PERMISSION));
            return;
        }
        String root = "/" + (label == null || label.isBlank() ? "hp" : label);
        if (args == null || args.length < 2) {
            sendUsage(sender, root);
            return;
        }

        String action = args[1].toLowerCase(Locale.ROOT);
        switch (action) {
            case "status":
                sendStatus(sender);
                return;
            case "stop":
                if (!MysqlToPostgresMigrator.isRunning()) {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- 当前没有运行中的迁移任务。");
                }
                else {
                    MysqlToPostgresMigrator.requestStop();
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- 已请求暂停迁移，当前批次写完后将保存断点并退出。");
                }
                return;
            case "reset":
                if (MysqlToPostgresMigrator.isRunning()) {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- 请先执行 " + root + " migrate stop 暂停迁移后再重置断点。");
                    return;
                }
                File cp = checkpointFile();
                if (cp.exists() && cp.delete()) {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- 已清除迁移断点记录。");
                }
                else {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- 没有需要清除的断点记录。");
                }
                return;
            case "start":
                handleStart(sender, root, args);
                return;
            default:
                sendUsage(sender, root);
        }
    }

    private static void handleStart(CommandSender sender, String root, String[] args) {
        if (ConfigHandler.databaseType == null || !ConfigHandler.databaseType.isPostgreSQL()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED
                    + "- 目标数据库必须是 PostgreSQL 或 TimescaleDB（请先在 config.yml 配置 database-type: timescaledb 或 postgresql 并配置好 mysql-* 源库信息）。");
            return;
        }
        if (ConfigHandler.hikariDataSource == null) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- 目标数据库连接池尚未就绪。");
            return;
        }
        if (MysqlToPostgresMigrator.isRunning()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.YELLOW + "- 迁移任务已在后台运行，输入 " + root + " migrate status 查看进度。");
            return;
        }
        String mysqlHost = Config.getGlobal().MYSQL_HOST;
        String mysqlDb = Config.getGlobal().MYSQL_DATABASE;
        if (mysqlHost == null || mysqlHost.isBlank() || mysqlDb == null || mysqlDb.isBlank()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- 请先在 config.yml 中填写旧版 COI 的 mysql-host / mysql-database / mysql-username / mysql-password。");
            return;
        }

        String sourcePrefix = "co_";
        long minEpochSeconds = 0L;
        FilterMode filterMode = FilterMode.CLEAN;

        for (int i = 2; i < args.length; i++) {
            String raw = args[i];
            if (raw == null || raw.isBlank()) continue;
            String lower = raw.toLowerCase(Locale.ROOT);
            if (lower.startsWith("prefix:") || lower.startsWith("p:")) {
                String val = raw.substring(raw.indexOf(':') + 1).trim();
                try {
                    sourcePrefix = TablePrefix.of(val).raw();
                }
                catch (IllegalArgumentException e) {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- 无效的源表前缀：" + val);
                    return;
                }
            }
            else if (lower.startsWith("t:") || lower.startsWith("time:")) {
                long[] range = TimeParser.parseTime(new String[] { raw });
                if (range == null || range.length == 0 || range[0] <= 0L) {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- 无法识别的时间范围：" + raw + "（示例：t:90d、t:180d）");
                    return;
                }
                minEpochSeconds = range[0];
            }
            else if (lower.startsWith("filter:") || lower.startsWith("f:")) {
                String mode = lower.substring(lower.indexOf(':') + 1).trim();
                if ("none".equals(mode) || "all".equals(mode)) {
                    filterMode = FilterMode.NONE;
                }
                else if ("clean".equals(mode)) {
                    filterMode = FilterMode.CLEAN;
                }
                else {
                    Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- filter 仅支持 clean 或 none。");
                    return;
                }
            }
            else {
                Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.RED + "- 未知参数：" + raw);
                sendUsage(sender, root);
                return;
            }
        }

        Options options = new Options(sourcePrefix, minEpochSeconds, filterMode, 5_000, checkpointFile());
        boolean started = MysqlToPostgresMigrator.startAsync(options, msg ->
                Chat.console(msg));
        if (!started) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.YELLOW + "- 迁移任务已在运行中。");
            return;
        }
        String rangeText = minEpochSeconds > 0L ? "限定起始时间戳 >= " + minEpochSeconds : "全部历史";
        String filterText = filterMode == FilterMode.CLEAN ? "clean（跳过漏斗/树叶/水流/聊天等噪音）" : "none（全量保留）";
        Chat.sendMessage(sender, Color.DARK_AQUA + "HyperProtect " + Color.GREEN + "- 已在后台启动 MySQL → PostgreSQL 迁移任务：");
        Chat.sendMessage(sender, Color.GREY + "  源库: " + Color.WHITE + mysqlHost + "/" + mysqlDb + " (前缀 " + sourcePrefix + ")  "
                + Color.GREY + "范围: " + Color.WHITE + rangeText);
        Chat.sendMessage(sender, Color.GREY + "  过滤: " + Color.WHITE + filterText + "  "
                + Color.GREY + "查看进度: " + Color.AQUA + root + " migrate status");
    }

    private static void sendStatus(CommandSender sender) {
        ProgressSnapshot snap = MysqlToPostgresMigrator.snapshot();
        NumberFormat nf = NumberFormat.getIntegerInstance(Locale.ROOT);
        String state;
        if (snap.running()) {
            state = snap.cancelled() ? Color.YELLOW + "正在暂停..." : Color.GREEN + "运行中";
        }
        else if (snap.lastError() != null) {
            state = Color.RED + "失败（" + snap.lastError() + "）";
        }
        else if (snap.completed()) {
            state = Color.GREEN + "已完成";
        }
        else if (snap.cancelled()) {
            state = Color.YELLOW + "已暂停（可断点续传）";
        }
        else {
            state = Color.GREY + "未启动";
        }
        Chat.sendMessage(sender, Color.DARK_AQUA + "迁移状态  " + state
                + (snap.currentTable() != null && !snap.currentTable().isEmpty() ? Color.GREY + "  当前表 " + Color.WHITE + snap.currentTable() : ""));
        if (snap.migratedRows() > 0L || snap.skippedRows() > 0L || snap.running()) {
            Chat.sendMessage(sender, Color.DARK_AQUA + "迁移进度  "
                    + Color.GREY + "已迁 " + Color.WHITE + nf.format(snap.migratedRows())
                    + Color.GREY + "  过滤 " + Color.WHITE + nf.format(snap.skippedRows())
                    + Color.GREY + "  速率 " + Color.WHITE + nf.format(snap.rowsPerSecond()) + "/s");
        }
    }

    private static void sendUsage(CommandSender sender, String root) {
        Chat.sendMessage(sender, Color.WHITE + "----- " + Color.DARK_AQUA + "HyperProtect 旧版 COI MySQL 迁移" + Color.WHITE + " -----");
        Chat.sendMessage(sender, Color.AQUA + root + " migrate start " + Color.GREY + "[prefix:co_] [t:90d] [filter:clean|none]");
        Chat.sendMessage(sender, Color.GREY + "  从 config.yml 的 mysql-* 源库流式迁移到当前 PostgreSQL/TimescaleDB（支持断点续传与 NBT 去重）");
        Chat.sendMessage(sender, Color.AQUA + root + " migrate status " + Color.GREY + "- 查看迁移实时进度");
        Chat.sendMessage(sender, Color.AQUA + root + " migrate stop   " + Color.GREY + "- 安全暂停并保存断点");
        Chat.sendMessage(sender, Color.AQUA + root + " migrate reset  " + Color.GREY + "- 清除断点从头开始");
    }

    private static File checkpointFile() {
        CoreProtect instance = CoreProtect.getInstance();
        if (instance != null && instance.getDataFolder() != null) {
            return new File(instance.getDataFolder(), CHECKPOINT_FILENAME);
        }
        return new File(CHECKPOINT_FILENAME);
    }
}
