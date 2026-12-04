package net.coreprotect.config;

import java.util.Locale;
import java.util.logging.Logger;

/** A duration in whole seconds, or zero for automatic sizing. Bare numbers are seconds. */
public final class WindowSetting {
    public static final int AUTO = 0;

    private WindowSetting() {}

    public static int parse(String key, String value, int min, int max) {
        if (value == null || value.trim().equalsIgnoreCase("auto")) return AUTO;
        String spec = value.trim().toLowerCase(Locale.ROOT);
        try {
            int multiplier = spec.endsWith("d") ? 86400 : spec.endsWith("h") ? 3600 : spec.endsWith("m") ? 60 : 1;
            String number = spec.matches(".*[smhd]$") ? spec.substring(0, spec.length() - 1) : spec;
            int seconds = Math.multiplyExact(Integer.parseInt(number), multiplier);
            if (seconds >= min && seconds <= max) return seconds;
        }
        catch (ArithmeticException | NumberFormatException ignored) {
            // Invalid and overflowing values are handled the same way as out-of-range values.
        }
        Logger.getLogger("HyperProtect").warning(key + ": expected auto or " + min + ".." + max + " seconds (s/m/h/d); using auto");
        return AUTO;
    }
}
