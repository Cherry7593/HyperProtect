package net.coreprotect.paper.listener;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.coreprotect.consumer.Queue;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

public final class PaperChatListener implements Listener {

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChat(AsyncChatEvent event) {
        String message = PlainTextComponentSerializer.plainText().serialize(event.message());
        String sanitized = Queue.sanitizeTextForStorage(message, Queue.MAX_TEXT_UTF8_BYTES);
        if (sanitized != null && !sanitized.isBlank()) {
            Queue.queuePlayerChat(event.getPlayer(), sanitized, System.currentTimeMillis() / 1000L, event.isCancelled());
        }
    }
}
