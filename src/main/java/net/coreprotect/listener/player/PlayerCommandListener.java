package net.coreprotect.listener.player;

import java.util.Locale;
import java.util.Set;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;

import net.coreprotect.config.Config;
import net.coreprotect.consumer.Queue;

public final class PlayerCommandListener implements Listener {

    /**
     * Built-in non-bypassable sensitive commands whose arguments are always redacted
     * before logging (H6 defense against credential leakage in co_command).
     */
    private static final Set<String> SENSITIVE_COMMANDS = Set.of(
            "login", "l", "register", "reg",
            "changepassword", "changepass", "cp", "passwd", "password",
            "auth", "2fa", "totp", "email", "unregister", "setpassword", "recover", "pin"
    );

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerCommandPreprocess(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        if (Config.getConfig(player.getWorld()).PLAYER_COMMANDS) {
            long timestamp = System.currentTimeMillis() / 1000L;
            String safeMessage = sanitizeAndRedactCommand(event.getMessage());
            if (safeMessage != null && !safeMessage.isBlank()) {
                Queue.queuePlayerCommand(player, safeMessage, timestamp);
            }
        }
    }

    /**
     * Strips PostgreSQL-illegal NUL bytes, redacts arguments of sensitive auth/password commands
     * (including namespaced variants such as {@code /authme:login}), and truncates UTF-8 to 1024B.
     */
    public static String sanitizeAndRedactCommand(String rawMessage) {
        if (rawMessage == null) {
            return null;
        }
        String cleaned = Queue.sanitizeTextForStorage(rawMessage, Queue.MAX_TEXT_UTF8_BYTES);
        if (cleaned == null || cleaned.isEmpty()) {
            return cleaned;
        }
        String redacted = redactSensitiveCommand(cleaned);
        return Queue.sanitizeTextForStorage(redacted, Queue.MAX_TEXT_UTF8_BYTES);
    }

    public static String redactSensitiveCommand(String commandLine) {
        if (commandLine == null || commandLine.isEmpty()) {
            return commandLine;
        }
        String trimmed = commandLine.trim();
        if (trimmed.isEmpty()) {
            return trimmed;
        }
        int firstSpace = findFirstWhitespace(trimmed);
        if (firstSpace < 0) {
            // Command with no arguments -> nothing sensitive to redact
            return trimmed;
        }
        String commandToken = trimmed.substring(0, firstSpace);
        int start = 0;
        while (start < commandToken.length() && commandToken.charAt(start) == '/') start++;
        String bare = commandToken.substring(start);
        int colonIdx = bare.lastIndexOf(':');
        if (colonIdx >= 0 && colonIdx + 1 < bare.length()) {
            bare = bare.substring(colonIdx + 1);
        }
        if (SENSITIVE_COMMANDS.contains(bare.toLowerCase(Locale.ROOT))) {
            return commandToken + " <redacted>";
        }
        return trimmed;
    }

    private static int findFirstWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return i;
            }
        }
        return -1;
    }
}
