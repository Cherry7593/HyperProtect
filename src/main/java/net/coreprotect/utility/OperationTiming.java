package net.coreprotect.utility;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import org.bukkit.command.CommandSender;

import net.coreprotect.config.Config;
import net.coreprotect.language.Phrase;

/**
 * Lightweight operation timing helper controlled by {@code debug-timing} in {@code config.yml}.
 *
 * <p>Supports both synchronous commands (via {@link #beginCommand(CommandSender, String)}) and
 * commands that hand work off to background threads or executor pools (via
 * {@link #handoff(CommandSender, String)}) without double-reporting.
 */
public final class OperationTiming {

    private static final ThreadLocal<CommandScope> ACTIVE_SCOPE = new ThreadLocal<>();

    private OperationTiming() {
    }

    public static boolean isEnabled() {
        Config global = Config.getGlobal();
        return global != null && global.DEBUG_TIMING;
    }

    public static String formatMillis(long elapsedNanos) {
        long clamped = Math.max(0L, elapsedNanos);
        if (clamped < 10_000_000L) {
            return String.format(Locale.ROOT, "%.2f", clamped / 1_000_000.0d);
        }
        return Long.toString(Math.round(clamped / 1_000_000.0d));
    }

    public static String formatMessage(String operation, long elapsedNanos) {
        String safeOp = (operation == null || operation.isBlank()) ? "operation" : operation;
        return Color.DARK_AQUA + "HyperProtect " + Color.GREY + "- "
                + Phrase.build(Phrase.DEBUG_TIMING, safeOp, formatMillis(elapsedNanos));
    }

    public static String formatCommandOperation(String label, String[] args) {
        String safeLabel = (label == null || label.isBlank()) ? "hp" : label.trim();
        if (args == null || args.length == 0 || args[0] == null || args[0].isBlank()) {
            return "/" + safeLabel;
        }
        String sub = ChatUtils.stripFormatting(args[0].trim());
        if (sub.isEmpty()) {
            return "/" + safeLabel;
        }
        return "/" + safeLabel + " " + sub;
    }

    public static CommandScope beginCommand(CommandSender sender, String label, String[] args) {
        return beginCommand(sender, formatCommandOperation(label, args));
    }

    public static CommandScope beginCommand(CommandSender sender, String operation) {
        CommandScope previous = ACTIVE_SCOPE.get();
        CommandScope scope = new CommandScope(sender, operation, System.nanoTime(), previous);
        ACTIVE_SCOPE.set(scope);
        return scope;
    }

    /**
     * Transfers timing ownership from the currently executing {@link CommandScope} (if any)
     * to an asynchronous worker so elapsed time covers both dispatch/queue wait and execution.
     */
    public static AsyncTimer handoff(CommandSender sender, String fallbackOperation) {
        CommandScope current = ACTIVE_SCOPE.get();
        if (current != null && !current.handedOff && (sender == null || current.sender == sender)) {
            current.handedOff = true;
            CommandSender target = sender != null ? sender : current.sender;
            return new AsyncTimer(target, current.operation, current.startNanos);
        }
        return new AsyncTimer(sender, fallbackOperation, System.nanoTime());
    }

    public static void report(CommandSender sender, String operation, long startNanos) {
        if (!isEnabled() || sender == null) {
            return;
        }
        Chat.sendMessage(sender, formatMessage(operation, System.nanoTime() - startNanos));
    }

    public static void reportInspect(CommandSender sender, long startNanos) {
        if (!isEnabled() || sender == null) {
            return;
        }
        String label = Phrase.build(Phrase.DEBUG_TIMING_INSPECT);
        Chat.sendMessage(sender, formatMessage(label, System.nanoTime() - startNanos));
    }

    public static void reportConsole(String operation, long startNanos) {
        if (!isEnabled()) {
            return;
        }
        Chat.console(Phrase.build(Phrase.DEBUG_TIMING, operation, formatMillis(System.nanoTime() - startNanos)));
    }

    public static final class CommandScope implements AutoCloseable {
        private final CommandSender sender;
        private final String operation;
        private final long startNanos;
        private final CommandScope previous;
        private boolean handedOff;

        private CommandScope(CommandSender sender, String operation, long startNanos, CommandScope previous) {
            this.sender = sender;
            this.operation = operation;
            this.startNanos = startNanos;
            this.previous = previous;
        }

        @Override
        public void close() {
            if (previous == null) {
                ACTIVE_SCOPE.remove();
            }
            else {
                ACTIVE_SCOPE.set(previous);
            }
            if (!handedOff) {
                report(sender, operation, startNanos);
            }
        }
    }

    public static final class AsyncTimer {
        private final CommandSender sender;
        private final String operation;
        private final long startNanos;
        private final Util.SenderConnection senderConnection;
        private final AtomicBoolean finished = new AtomicBoolean(false);

        private AsyncTimer(CommandSender sender, String operation, long startNanos) {
            this.sender = sender;
            this.operation = operation;
            this.startNanos = startNanos;
            this.senderConnection = Util.captureSenderConnection(sender);
        }

        public void finish() {
            if (!finished.compareAndSet(false, true)) {
                return;
            }
            if (!isEnabled() || sender == null || !senderConnection.isConnected()) {
                return;
            }
            Chat.sendMessage(sender, formatMessage(operation, System.nanoTime() - startNanos));
        }

        public void cancel() {
            finished.set(true);
        }
    }
}
