package net.coreprotect.listener.player;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;

import net.coreprotect.consumer.Queue;

public final class PlayerChatListener implements Listener {

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChat(AsyncPlayerChatEvent event) {
        String sanitized = Queue.sanitizeTextForStorage(event.getMessage(), Queue.MAX_TEXT_UTF8_BYTES);
        if (sanitized != null && !sanitized.isBlank()) {
            Queue.queuePlayerChat(event.getPlayer(), sanitized, System.currentTimeMillis() / 1000L, event.isCancelled());
        }
    }
}
