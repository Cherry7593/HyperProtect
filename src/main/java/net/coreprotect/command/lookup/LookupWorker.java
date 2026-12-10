package net.coreprotect.command.lookup;

import java.sql.Connection;
import java.sql.Statement;

import org.bukkit.command.CommandSender;

import net.coreprotect.command.CommandExecutorPool;
import net.coreprotect.database.Database;
import net.coreprotect.database.QueryGuard;
import net.coreprotect.language.Phrase;
import net.coreprotect.services.CoreProtectRuntime;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.LookupThrottle;
import net.coreprotect.utility.OperationTiming;
import net.coreprotect.utility.Util;

public abstract class LookupWorker implements Runnable {
    protected final CommandSender player;
    private final LookupThrottle.Claim claim;
    private final Util.SenderConnection senderConnection;
    private final OperationTiming.AsyncTimer timing;

    protected LookupWorker(CommandSender player) {
        this.player = player;
        this.claim = LookupThrottle.acquire(player, 50);
        this.senderConnection = Util.captureSenderConnection(player);
        this.timing = OperationTiming.handoff(player, "/hp lookup");
    }

    public final void start() {
        if (!CommandExecutorPool.submitLookup(player, this)) {
            if (claim != null) {
                claim.close();
            }
            timing.finish();
        }
    }

    @Override
    public final void run() {
        try {
            if (claim == null) {
                sendThrottled();
                return;
            }

            claim.runLookup(this::execute);
        }
        finally {
            timing.finish();
        }
    }

    private void execute() {
        if (!senderConnection.isConnected()) {
            return;
        }
        if (!CoreProtectRuntime.canAcquireActiveUnscopedRead()) {
            sendBusy();
            return;
        }
        try (Connection connection = CoreProtectRuntime.acquirePostOpenReadConnection(Database.getReadOnlyConnection())) {
            if (connection == null) {
                sendBusy();
                return;
            }
            if (!senderConnection.isConnected()) {
                return;
            }

            try (Statement statement = connection.createStatement()) {
                QueryGuard.applyDefaultTimeout(statement);
                query(statement);
            }
        }
        catch (QueryGuard.QueryBusyException busy) {
            sendBusy();
        }
        catch (Exception e) {
            ErrorReporter.report(e);
        }
    }

    protected final boolean isSenderConnected() {
        return senderConnection.isConnected();
    }

    private void sendBusy() {
        if (senderConnection.isConnected()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.DATABASE_BUSY));
        }
    }

    private void sendThrottled() {
        if (senderConnection.isConnected()) {
            Chat.sendMessage(player, Color.DARK_AQUA + "HyperProtect " + Color.WHITE + "- " + Phrase.build(Phrase.COMMAND_THROTTLED));
        }
    }

    protected abstract void query(Statement statement);
}
