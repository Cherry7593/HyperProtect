package net.coreprotect.utility;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import net.coreprotect.CoreProtect;

/**
 * Local sanitized error logger. External HTTP telemetry has been removed.
 */
public final class ErrorReporter {

    private static final int MAX_FINGERPRINTS = 1024;
    private static final int MAX_CAUSE_DEPTH = 4;
    private static final int MAX_MESSAGE_LENGTH = 500;

    private static final Pattern URI_PATTERN = Pattern.compile("(?:[a-zA-Z][a-zA-Z0-9+.-]*+:)++//[^\\s\"<>]++");
    private static final Pattern SECRET_PATTERN = Pattern.compile(
            "(?i)([\"']?)\\b(password|passwd|pwd|token|secret|(?:api[-_]?|auth[-_]?|access[-_]?|private[-_]?|donation[-_]?)?key)\\1\\s*([=:])\\s*"
                    + "(?:\"(?:\\\\[\\s\\S]?|[^\"\\\\])*+\"?|'(?:\\\\[\\s\\S]?|''|[^'\\\\])*+'?|[^\\s,&;]+)");
    private static final Pattern PG_DETAIL_PATTERN = Pattern.compile("(?i)\\bDETAIL:\\s*[^\\r\\n]+");
    private static final Pattern IDENTITY_HASH_PATTERN = Pattern.compile("@[0-9a-fA-F]{4,16}");
    private static final Pattern UUID_PATTERN = Pattern.compile("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b");
    private static final Pattern IP_PATTERN = Pattern.compile("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b");
    private static final Pattern PATH_PATTERN = Pattern.compile("([A-Za-z]:)?[/\\\\][^\\s:;]+");
    private static final Pattern LONG_NUMBER_PATTERN = Pattern.compile("\\b\\d{10,}\\b");

    private static final Logger FALLBACK_LOGGER = Logger.getLogger("HyperProtect");
    private static final Map<String, Boolean> SEEN_FINGERPRINTS = new LinkedHashMap<String, Boolean>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > MAX_FINGERPRINTS;
        }
    };

    private ErrorReporter() {
        throw new IllegalStateException("Utility class");
    }

    public static boolean report(Throwable throwable) {
        return reportInternal(throwable, true);
    }

    public static boolean report(Throwable throwable, boolean printStackTrace) {
        return reportInternal(throwable, printStackTrace);
    }

    public static void enable() {
        // Local logging is always available; no external worker thread needed.
    }

    public static void shutdownAndDrain(long timeoutMillis) {
        // No background HTTP telemetry worker to drain.
    }

    public static void abortOnStartupFailure() {
        // No background HTTP telemetry worker to abort.
    }

    static int fingerprintCount() {
        synchronized (SEEN_FINGERPRINTS) {
            return SEEN_FINGERPRINTS.size();
        }
    }

    static void reset() {
        synchronized (SEEN_FINGERPRINTS) {
            SEEN_FINGERPRINTS.clear();
        }
    }

    public static String normalizeMessage(String message) {
        if (message == null) {
            return "";
        }

        String normalized = URI_PATTERN.matcher(message).replaceAll("<uri>");
        normalized = PG_DETAIL_PATTERN.matcher(normalized).replaceAll("DETAIL: <redacted>");
        normalized = SECRET_PATTERN.matcher(normalized).replaceAll("$1$2$1$3<redacted>");
        normalized = IDENTITY_HASH_PATTERN.matcher(normalized).replaceAll("@");
        normalized = UUID_PATTERN.matcher(normalized).replaceAll("<uuid>");
        normalized = IP_PATTERN.matcher(normalized).replaceAll("<ip>");
        normalized = PATH_PATTERN.matcher(normalized).replaceAll("<path>");
        normalized = LONG_NUMBER_PATTERN.matcher(normalized).replaceAll("<number>");
        if (normalized.length() > MAX_MESSAGE_LENGTH) {
            normalized = normalized.substring(0, MAX_MESSAGE_LENGTH);
        }

        return normalized;
    }

    private static boolean reportInternal(Throwable throwable, boolean printStackTrace) {
        if (throwable == null) {
            return false;
        }

        String fingerprint = fingerprint(throwable);
        boolean firstSeen = addFingerprint(fingerprint);
        if (firstSeen || (printStackTrace && shouldLogRepeatedStack(fingerprint))) {
            Logger logger = resolveLogger();
            String summary = formatSummary(throwable, 0, Collections.newSetFromMap(new IdentityHashMap<>()));
            String prefix = "HyperProtect".equals(logger.getName()) ? "" : "[HyperProtect] ";
            if (printStackTrace) {
                StringBuilder diagnostic = new StringBuilder(prefix).append(summary);
                StackTraceElement[] frames = throwable.getStackTrace();
                for (int i = 0; i < Math.min(32, frames.length); i++) {
                    diagnostic.append("\n    at ").append(normalizeMessage(frames[i].toString()));
                }
                logger.log(Level.WARNING, diagnostic.toString());
            }
            else {
                logger.log(Level.WARNING, prefix + summary);
            }
        }
        return firstSeen;
    }

    private static final long REPEAT_STACK_INTERVAL_MS = 10_000L;
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> LAST_STACK_LOG = new java.util.concurrent.ConcurrentHashMap<>();

    private static boolean shouldLogRepeatedStack(String fingerprint) {
        long now = System.currentTimeMillis();
        Long prev = LAST_STACK_LOG.get(fingerprint);
        if (prev != null && (now - prev) < REPEAT_STACK_INTERVAL_MS) {
            return false;
        }
        if (LAST_STACK_LOG.size() > 256) {
            LAST_STACK_LOG.clear();
        }
        LAST_STACK_LOG.put(fingerprint, now);
        return true;
    }

    private static Logger resolveLogger() {
        try {
            CoreProtect instance = CoreProtect.getInstance();
            if (instance != null && instance.getLogger() != null) {
                return instance.getLogger();
            }
        }
        catch (Throwable ignored) {
        }
        return FALLBACK_LOGGER;
    }

    private static String formatSummary(Throwable throwable, int depth, Set<Throwable> seen) {
        if (throwable == null || depth >= MAX_CAUSE_DEPTH || !seen.add(throwable)) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(throwable.getClass().getName());
        String msg = normalizeMessage(throwable.getMessage());
        if (!msg.isEmpty()) {
            sb.append(": ").append(msg);
        }
        Throwable cause = throwable.getCause();
        if (cause != null && cause != throwable && depth + 1 < MAX_CAUSE_DEPTH) {
            String causeSummary = formatSummary(cause, depth + 1, seen);
            if (!causeSummary.isEmpty()) {
                sb.append(" | caused by ").append(causeSummary);
            }
        }
        return sb.toString();
    }

    private static boolean addFingerprint(String fingerprint) {
        synchronized (SEEN_FINGERPRINTS) {
            if (SEEN_FINGERPRINTS.containsKey(fingerprint)) {
                SEEN_FINGERPRINTS.get(fingerprint);
                return false;
            }
            SEEN_FINGERPRINTS.put(fingerprint, Boolean.TRUE);
            return true;
        }
    }

    private static String fingerprint(Throwable throwable) {
        StringBuilder builder = new StringBuilder();
        builder.append(throwable.getClass().getName()).append('|');
        builder.append(normalizeMessage(throwable.getMessage())).append('|');
        appendCoreProtectFrames(builder, throwable.getStackTrace(), 3);

        Throwable cause = throwable.getCause();
        if (cause != null && cause != throwable) {
            builder.append("|cause:").append(cause.getClass().getName()).append('|');
            builder.append(normalizeMessage(cause.getMessage())).append('|');
            appendCoreProtectFrames(builder, cause.getStackTrace(), 2);
        }

        return hash(builder.toString());
    }

    private static void appendCoreProtectFrames(StringBuilder builder, StackTraceElement[] stackTrace, int limit) {
        int added = 0;
        for (StackTraceElement frame : stackTrace) {
            if (!frame.getClassName().startsWith("net.coreprotect.")) {
                continue;
            }
            if (added > 0) {
                builder.append(',');
            }
            builder.append(frame.getClassName()).append('.').append(frame.getMethodName()).append(':').append(frame.getLineNumber());
            added++;
            if (added >= limit) {
                break;
            }
        }
    }

    private static String hash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }
        catch (Exception e) {
            return Integer.toHexString(value.hashCode());
        }
    }
}
