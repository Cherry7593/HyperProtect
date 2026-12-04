package net.coreprotect.command.parser;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class GivableItemIdParser {

    protected static final Pattern PATTERN = Pattern.compile("#([0-9]+)");
    private static final Pattern TOKEN_PATTERN = Pattern.compile("#([A-Za-z0-9_-]{4,32})");

    public static Integer parseGivableItemId(String[] inputArguments) {
        if (inputArguments == null) {
            return null;
        }
        for (int index = 1; index < inputArguments.length; index++) {
            String argument = ParserUtils.normalize(inputArguments[index]);
            Matcher matcher = PATTERN.matcher(argument);
            if (matcher.matches()) {
                try {
                    return Integer.parseInt(matcher.group(1));
                }
                catch (NumberFormatException e) {
                    return null;
                }
            }
        }
        return null;
    }

    public static Long parseStrictGivableItemId(String[] inputArguments) {
        if (inputArguments == null || inputArguments.length != 2) {
            return null;
        }
        String argument = inputArguments[1] == null ? "" : inputArguments[1].trim();
        Matcher matcher = PATTERN.matcher(argument);
        if (!matcher.matches()) {
            return null;
        }
        try {
            long parsed = Long.parseLong(matcher.group(1));
            return parsed > 0L ? parsed : null;
        }
        catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Parses a strict per-player give token argument (e.g. {@code /co give #a7f9c2e1}).
     */
    public static String parseStrictGivableToken(String[] inputArguments) {
        if (inputArguments == null || inputArguments.length != 2) {
            return null;
        }
        String argument = inputArguments[1] == null ? "" : inputArguments[1].trim();
        Matcher matcher = TOKEN_PATTERN.matcher(argument);
        return matcher.matches() ? matcher.group(1) : null;
    }
}
