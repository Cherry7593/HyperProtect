package net.coreprotect.utility;

/**
 * Lightweight JVM/OS runtime helpers (OSHI/sysctl native hardware probing removed).
 */
public final class SystemUtils {

    private SystemUtils() {
        throw new IllegalStateException("Utility class");
    }

    public static int availableProcessors() {
        return Math.max(1, Runtime.getRuntime().availableProcessors());
    }

    public static long maxHeapBytes() {
        return Runtime.getRuntime().maxMemory();
    }
}
