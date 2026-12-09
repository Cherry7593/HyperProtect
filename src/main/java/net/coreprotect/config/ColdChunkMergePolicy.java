package net.coreprotect.config;

/** Cold-block maintenance settings; both chunk boundaries and ages use epoch seconds. */
public record ColdChunkMergePolicy(int afterDays, int spanDays, int hourUtc, int maxMiB) {
    public ColdChunkMergePolicy {
        if (afterDays < 1 || afterDays > 3650 || spanDays < 2 || spanDays > 28 || afterDays < spanDays
                || hourUtc < 0 || hourUtc > 23 || maxMiB < 1 || maxMiB > 65536) {
            throw new IllegalArgumentException("require after-days 1..3650 and >= span-days, span-days 2..28, hour-utc 0..23, max-mib 1..65536");
        }
    }

    public boolean inWindow(long epochSeconds) {
        return Math.floorMod(epochSeconds, 86400L) / 3600 == hourUtc;
    }
}
