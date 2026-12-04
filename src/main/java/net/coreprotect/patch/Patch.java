package net.coreprotect.patch;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import net.coreprotect.config.ConfigHandler;
import net.coreprotect.database.Database;
import net.coreprotect.database.TablePrefix;
import net.coreprotect.language.Phrase;
import net.coreprotect.utility.Chat;
import net.coreprotect.utility.Color;
import net.coreprotect.utility.ErrorReporter;
import net.coreprotect.utility.VersionUtils;

/**
 * Fresh-database version recorder and compatibility guard for HyperProtect.
 *
 * <p>Legacy CoreProtect schema-migration patch scripts have been removed in favor of
 * clean initial schema creation ({@code hp_version}).
 */
public class Patch {

    private static volatile Integer[] firstVersion = null;

    public static String getFirstVersion() {
        String result = "";
        if (firstVersion != null && firstVersion.length >= 3) {
            if (firstVersion[0] == 0 && firstVersion[1] == 0 && firstVersion[2] == 0) {
                String pluginVersion = VersionUtils.getPluginVersion();
                result = pluginVersion != null ? pluginVersion : "";
            }
            else {
                result = formatDisplayVersion(firstVersion);
            }
        }
        return result;
    }

    static String formatDisplayVersion(Integer[] version) {
        if (version == null) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (int i = 1; i < version.length; i++) {
            if (i > 1) {
                builder.append('.');
            }
            builder.append(version[i] != null ? version[i] : 0);
        }
        return builder.toString();
    }

    static String formatDisplayVersion(BuildVersion version) {
        if (version == null) {
            return "";
        }
        String base = formatDisplayVersion(version.toIntegerArray());
        String display = version.display();
        int plusIndex = display.indexOf('+');
        int preMetadataEnd = plusIndex >= 0 ? plusIndex : display.length();
        int dashIndex = display.indexOf('-');
        if (dashIndex >= 0 && dashIndex < preMetadataEnd) {
            return base + display.substring(dashIndex, preMetadataEnd);
        }
        return base;
    }

    public static Integer[] getDatabaseVersion(Connection connection, boolean lastVersion) throws SQLException {
        return getDatabaseVersion(connection, ConfigHandler.prefix, lastVersion);
    }

    public static Integer[] getDatabaseVersion(Connection connection, String tablePrefix, boolean lastVersion) throws SQLException {
        BuildVersion version = getDatabaseBuildVersion(connection, tablePrefix, lastVersion);
        return version != null ? version.toIntegerArray() : new Integer[] { 0, 0, 0 };
    }

    private static BuildVersion getDatabaseBuildVersion(Connection connection, String tablePrefix, boolean lastVersion) throws SQLException {
        String query = "SELECT version FROM " + TablePrefix.of(tablePrefix).table("version") + " ORDER BY rowid " + (lastVersion ? "DESC" : "ASC") + " LIMIT 1";
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(query)) {
            if (!rows.next()) {
                return null;
            }
            try {
                return BuildVersion.parseDatabaseVersion(rows.getString("version"));
            }
            catch (IllegalArgumentException exception) {
                throw new SQLException("Invalid recorded database version", exception);
            }
        }
    }

    public static BuildVersion currentPluginBuildVersion() {
        Integer[] internalVersion = VersionUtils.getInternalPluginVersion();
        String baseNumeric = VersionUtils.formatInternalVersion(internalVersion);
        String strippedVersion = VersionUtils.getPluginVersion();
        String rawVersion = VersionUtils.getRawPluginVersion();

        String preRelease = "";
        if (rawVersion != null) {
            String rawStripped = stripPreReleaseAndBuild(rawVersion);
            if (strippedVersion != null
                    && strippedVersion.trim().equals(rawStripped)
                    && matchesEditionNumeric(rawStripped, internalVersion)) {
                preRelease = extractPreRelease(rawVersion);
            }
        }

        String branch = VersionUtils.getBranch();
        if (branch == null) {
            branch = ConfigHandler.EDITION_BRANCH;
        }
        if (preRelease.isEmpty() && branch != null && branch.contains("-dev")) {
            preRelease = "-dev";
        }
        return BuildVersion.parse(baseNumeric + preRelease);
    }

    private static String stripPreReleaseAndBuild(String version) {
        if (version == null) {
            return "";
        }
        String trimmed = version.trim();
        int dashIndex = trimmed.indexOf('-');
        int plusIndex = trimmed.indexOf('+');
        int cutIndex = -1;
        if (dashIndex >= 0 && plusIndex >= 0) {
            cutIndex = Math.min(dashIndex, plusIndex);
        }
        else if (dashIndex >= 0) {
            cutIndex = dashIndex;
        }
        else if (plusIndex >= 0) {
            cutIndex = plusIndex;
        }
        return (cutIndex >= 0 ? trimmed.substring(0, cutIndex) : trimmed).trim();
    }

    private static String extractPreRelease(String version) {
        if (version == null) {
            return "";
        }
        String trimmed = version.trim();
        int plusIndex = trimmed.indexOf('+');
        String beforeMetadata = plusIndex >= 0 ? trimmed.substring(0, plusIndex) : trimmed;
        int dashIndex = beforeMetadata.indexOf('-');
        return dashIndex >= 0 ? beforeMetadata.substring(dashIndex) : "";
    }

    private static boolean matchesEditionNumeric(String strippedVersion, Integer[] internalVersion) {
        if (strippedVersion == null || strippedVersion.isEmpty()
                || internalVersion == null || internalVersion.length < 3
                || internalVersion[0] == null || internalVersion[0] != ConfigHandler.EDITION_VERSION) {
            return false;
        }
        String[] parts = strippedVersion.split("\\.");
        int expectedLength = Math.max(3, parts.length + 1);
        if (internalVersion.length != expectedLength) {
            return false;
        }
        for (int i = 1; i < expectedLength; i++) {
            int expectedSegment = 0;
            if (i - 1 < parts.length) {
                String part = parts[i - 1];
                if (part.isEmpty()) {
                    return false;
                }
                for (int c = 0; c < part.length(); c++) {
                    if (part.charAt(c) < '0' || part.charAt(c) > '9') {
                        return false;
                    }
                }
                try {
                    expectedSegment = Integer.parseInt(part);
                }
                catch (NumberFormatException exception) {
                    return false;
                }
            }
            if (internalVersion[i] == null || internalVersion[i] != expectedSegment) {
                return false;
            }
        }
        return true;
    }

    public static synchronized boolean versionCheck(boolean startup) {
        if (ConfigHandler.converterRunning) {
            return false;
        }
        try {
            return versionCheckInternal(currentPluginBuildVersion());
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return false;
        }
    }

    static synchronized boolean versionCheckFor(BuildVersion currentVersion, boolean startup) {
        if (ConfigHandler.converterRunning) {
            return false;
        }
        try {
            return versionCheckInternal(currentVersion);
        }
        catch (Exception e) {
            ErrorReporter.report(e);
            return false;
        }
    }

    public static boolean verifyAndRecordVersion(Connection connection, String tablePrefix, BuildVersion currentVersion) throws SQLException {
        BuildVersion oldestVersion = getDatabaseBuildVersion(connection, tablePrefix, false);
        BuildVersion lastVersion = getDatabaseBuildVersion(connection, tablePrefix, true);
        if (lastVersion == null) {
            recordVersion(connection, tablePrefix, currentVersion);
            firstVersion = currentVersion.toIntegerArray();
            return true;
        }

        firstVersion = oldestVersion != null ? oldestVersion.toIntegerArray() : lastVersion.toIntegerArray();
        int cmp = lastVersion.compareTo(currentVersion);
        if (cmp > 0) {
            Chat.sendConsoleMessage(Color.RED + "[" + ConfigHandler.EDITION_NAME + "] "
                    + Phrase.build(Phrase.VERSION_REQUIRED, ConfigHandler.EDITION_NAME, "v" + formatDisplayVersion(lastVersion)));
            return false;
        }
        if (cmp < 0) {
            recordVersion(connection, tablePrefix, currentVersion);
        }
        return true;
    }

    private static void recordVersion(Connection connection, String prefix, BuildVersion version) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO " + TablePrefix.of(prefix).table("version")
                + " (time,version) VALUES (?,?)")) {
            insert.setInt(1, (int) (System.currentTimeMillis() / 1000L));
            insert.setString(2, version.display());
            insert.executeUpdate();
        }
    }

    private static boolean versionCheckInternal(BuildVersion currentVersion) throws SQLException {
        Database.revalidateRelationalDatabaseLock();
        try (Connection connection = Database.getConnection(true, 0);
                Database.LockBinding boundLock = Database.bindLockConnection(connection)) {
            if (connection == null) {
                return false;
            }
            Database.revalidateRelationalDatabaseLock();
            boolean ok = verifyAndRecordVersion(connection, ConfigHandler.prefix, currentVersion);
            if (ok) {
                Database.revalidateRelationalDatabaseLock();
            }
            return ok;
        }
    }
}
