package net.coreprotect.database;

public final class LocationQuery {

    private LocationQuery() {
        throw new IllegalStateException("Database class");
    }

    public static String predicate(String column, String comparison) {
        return column + comparison;
    }
}
