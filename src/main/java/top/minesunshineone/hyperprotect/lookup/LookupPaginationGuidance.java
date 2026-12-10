package top.minesunshineone.hyperprotect.lookup;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;

import net.coreprotect.database.LookupRaw;
import net.coreprotect.language.Phrase;
import net.coreprotect.model.item.InventorySources;
import net.coreprotect.model.lookup.LookupCursor;
import net.coreprotect.model.lookup.LookupOutputMode;
import net.coreprotect.model.lookup.StandardLookupRequest;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.ChatUtils;
import net.coreprotect.utility.Color;

/**
 * HyperProtect pagination UX helpers and {@code #older} window continuation logic.
 *
 * <p>Keeps fork-specific pagination guidance and keyset window boundaries isolated under
 * {@code top.minesunshineone.hyperprotect} so {@code net.coreprotect.*} classes retain
 * upstream API compatibility and minimal integration hooks.
 */
public final class LookupPaginationGuidance {

    public static final String OLDER_TOKEN = "#older";

    /** Permanent keyset boundary for an {@code #older} window, independent of each page's transient cursor. */
    public record WindowBoundary(LookupCursor tail) {
    }

    private LookupPaginationGuidance() {
        throw new IllegalStateException("Utility class");
    }

    public static boolean isOlderContinuationToken(String lowerToken) {
        return OLDER_TOKEN.equals(lowerToken);
    }

    public static long resolveOlderWindowEndTime(long startTime, long currentEndTime, long cursorTime) {
        if (cursorTime <= 0L) {
            return 0L;
        }
        long nextEndTime = cursorTime;
        if (currentEndTime > 0L && nextEndTime >= currentEndTime) {
            nextEndTime = currentEndTime;
        }
        if (nextEndTime <= 0L) {
            return 0L;
        }
        if (startTime > 0L && nextEndTime <= startTime) {
            return 0L;
        }
        return nextEndTime;
    }

    public static StandardLookupRequest olderWindow(StandardLookupRequest request, LookupCursor tail, int newPageSize) {
        long newEndTime = tail.getTime();
        List<Object> includes = new ArrayList<>(request.filters.includedBlocks);
        includes.removeIf(WindowBoundary.class::isInstance);
        includes.add(new WindowBoundary(tail));
        StandardLookupRequest.Filters nextFilters = new StandardLookupRequest.Filters(
                request.filters.users,
                includes,
                request.filters.excludedBlocks,
                request.filters.excludedUsers,
                request.filters.actions,
                request.filters.entityActions,
                request.filters.messages,
                request.filters.implicitNearBlocks);
        StandardLookupRequest.Scope scope = request.scope;
        long effectiveEnd = scope.endTime > 0L ? Math.min(scope.endTime, newEndTime) : newEndTime;
        StandardLookupRequest.Scope nextScope = new StandardLookupRequest.Scope(
                scope.location(),
                scope.x,
                scope.y,
                scope.z,
                scope.worldId,
                scope.explicitWorldId,
                scope.pendingWorldName,
                scope.startTime,
                effectiveEnd,
                scope.radius());
        return new StandardLookupRequest(
                nextFilters,
                nextScope,
                1,
                newPageSize,
                request.outputMode,
                request.rollbackState,
                request.origin,
                request.requiresLookupPermission);
    }

    /** Matches the {@code tbl} discriminator projected by each {@code LookupRaw} SELECT/UNION arm. */
    public static int resolveWindowSource(String baseTable, boolean inventoryUnion, boolean includeChat) {
        if (baseTable == null) {
            return 0;
        }
        return switch (baseTable) {
            case "entity_container" -> InventorySources.ENTITY_CONTAINER;
            case "entity_interaction" -> InventorySources.ENTITY_INTERACTION;
            case "container" -> inventoryUnion ? 1 : 0;
            case "item" -> inventoryUnion ? 2 : 0;
            case "command" -> includeChat ? 1 : 0;
            default -> 0;
        };
    }

    public static boolean shouldShowOlderWindowHint(LookupOutputMode outputMode, boolean totalRowsLowerBound,
            LookupCursor cursor, long pageEndRows) {
        return outputMode == LookupOutputMode.DETAIL
                && totalRowsLowerBound
                && cursor != null
                && cursor.getTime() > 0L
                && pageEndRows >= LookupRaw.MAX_OFFSET_ROWS;
    }

    public static String formatLowerBoundPageDisplay(String pageDisplay, int totalPages) {
        String hover = Color.GREY + Phrase.build(
                Phrase.LOOKUP_PAGE_LOWER_BOUND_HOVER,
                Color.WHITE + Integer.toString(totalPages) + Color.GREY);
        return ChatUtils.createTooltip(pageDisplay, hover);
    }

    public static String formatLowerBoundTotalBadge(String totalBadge, long rows) {
        String formattedRows = NumberFormat.getInstance().format(Math.max(0L, rows));
        String hover = Color.GREY + Phrase.build(
                Phrase.LOOKUP_TOTAL_LOWER_BOUND_HOVER,
                Color.WHITE + formattedRows + Color.GREY);
        return ChatUtils.createTooltip(totalBadge, hover);
    }

    public static String formatOlderWindowHint(String command, int maxOffsetRows,
            long oldestEpochSeconds, long currentEpochSeconds) {
        String escapedCommand = Chat.escapeComponent(command);
        String buttonDisplay = Color.AQUA + Phrase.build(Phrase.LOOKUP_OLDER_WINDOW_BUTTON);
        String button = Chat.COMPONENT_TAG_OPEN + Chat.COMPONENT_COMMAND
                + "|/" + escapedCommand + " l " + OLDER_TOKEN
                + "|" + Chat.escapeComponentTags(buttonDisplay) + Chat.COMPONENT_TAG_CLOSE;
        String timeLabel = ChatUtils.getTimeSince(oldestEpochSeconds, currentEpochSeconds, true);
        String formattedMax = NumberFormat.getInstance().format(Math.max(0, maxOffsetRows));
        return Color.GREY + Phrase.build(
                Phrase.LOOKUP_OLDER_WINDOW_HINT,
                Color.WHITE + formattedMax + Color.GREY,
                button + Color.GREY,
                timeLabel + Color.GREY);
    }
}
