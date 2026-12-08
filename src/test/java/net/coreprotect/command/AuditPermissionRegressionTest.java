package net.coreprotect.command;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.List;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import net.coreprotect.model.action.LookupActions;
import net.coreprotect.listener.player.PlayerCommandListener;
import net.coreprotect.services.CoreProtectRuntime;

class AuditPermissionRegressionTest {
    @Test void defaultLookupRequiresEverySourceButScopedNearCanShowOnlyBlocks() {
        var user = mock(CommandSender.class);
        when(user.hasPermission(anyString())).thenReturn(true);
        assertTrue(LookupCommand.hasResolvedActionPermissions(user,List.of(),false));
        when(user.hasPermission("coreprotect.lookup.item")).thenReturn(false);
        assertFalse(LookupCommand.hasResolvedActionPermissions(user,List.of(),false));
        assertFalse(LookupCommand.hasResolvedActionPermissions(user,List.of(),true));
        var blocks = List.of(LookupActions.BLOCK_BREAK,LookupActions.BLOCK_PLACE);
        var nearOnly = mock(CommandSender.class);
        assertTrue(LookupCommand.hasResolvedActionPermissions(nearOnly, blocks, true));
        assertFalse(LookupCommand.hasResolvedActionPermissions(nearOnly, blocks, false));
        when(nearOnly.isPermissionSet("coreprotect.lookup.block")).thenReturn(true);
        assertFalse(LookupCommand.hasResolvedActionPermissions(nearOnly,blocks,true));
    }
    @Test void ordinaryAndSensitiveCommandInputs() {
        assertEquals("/say hello",PlayerCommandListener.sanitizeAndRedactCommand("/say hello"));
        assertEquals("/login <redacted>",PlayerCommandListener.sanitizeAndRedactCommand("/login example"));
    }
    @Test void rollbackGateSpansOwnersAndPublicationCommit() {
        var runtime = new CoreProtectRuntime();
        runtime.markEnabled();
        var first = runtime.tryBeginRollbackOperation("first",true);
        assertTrue(first.isStarted());
        assertFalse(runtime.claimLegacyRollback("second",true).isStarted());
        runtime.registerRollbackPublications(1);
        first.claim().close();
        assertFalse(runtime.claimLegacyRollback("second",true).isStarted());
        runtime.completeRollbackPublications(1);
        var next = runtime.claimLegacyRollback("second",true);
        assertTrue(next.isStarted()); next.claim().close();
    }
}
