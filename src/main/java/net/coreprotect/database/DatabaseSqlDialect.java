package net.coreprotect.database;

import java.util.Objects;

/**
 * Unified SQL dialect adapter for HyperProtect's three supported relational backends:
 * {@link DatabaseType#MYSQL}, {@link DatabaseType#POSTGRESQL} (native PG 17), and
 * {@link DatabaseType#POSTGRESQL_TIMESCALEDB} (PG 17 + TimescaleDB 2.18+).
 */
public final class DatabaseSqlDialect {

    private DatabaseSqlDialect() {
    }

    public static String rewrite(String sql, DatabaseType type) {
        Objects.requireNonNull(type, "type");
        if (!type.isPostgreSQL()) {
            return sql;
        }
        return quoteIdentifier(sql, "user", "\"user\"");
    }

    public static String quoteColumn(String column, DatabaseType type) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(column, "column");
        if (type.isPostgreSQL()) {
            return "\"" + column.replace("\"", "\"\"") + "\"";
        }
        return "`" + column.replace("`", "``") + "`";
    }

    public static String userColumn(DatabaseType type) {
        Objects.requireNonNull(type, "type");
        return type.getUserColumn();
    }

    public static String beginTransactionSql(DatabaseType type) {
        Objects.requireNonNull(type, "type");
        return type.isMySQL() ? "START TRANSACTION" : "BEGIN";
    }

    public static String returningRowIdSuffix(DatabaseType type) {
        Objects.requireNonNull(type, "type");
        return type.isPostgreSQL() ? " RETURNING rowid" : "";
    }

    /**
     * Builds a parameterized list predicate: PG uses {@code col = ANY(?::int[])} (single array bind),
     * MySQL uses {@code col IN (?,?,...)}.
     */
    public static String intListPredicate(String column, int count, DatabaseType type) {
        Objects.requireNonNull(type, "type");
        if (count <= 0) {
            return "1=0";
        }
        if (type.isPostgreSQL()) {
            return column + " = ANY(?::int[])";
        }
        return buildInPlaceholders(column, count);
    }

    public static String longListPredicate(String column, int count, DatabaseType type) {
        Objects.requireNonNull(type, "type");
        if (count <= 0) {
            return "1=0";
        }
        if (type.isPostgreSQL()) {
            return column + " = ANY(?::bigint[])";
        }
        return buildInPlaceholders(column, count);
    }

    public static String spatialIndexColumns(DatabaseType type) {
        Objects.requireNonNull(type, "type");
        return type.isPostgreSQL() ? "(wid, x, z, y, time DESC)" : "(wid, x, z, y, time)";
    }

    public static String insertIgnoreClause(String table, String columns, String placeholders, String conflictTarget, DatabaseType type) {
        Objects.requireNonNull(type, "type");
        if (type.isPostgreSQL()) {
            String target = (conflictTarget == null || conflictTarget.isBlank()) ? "" : " (" + conflictTarget + ")";
            return "INSERT INTO " + table + " (" + columns + ") VALUES (" + placeholders + ") ON CONFLICT" + target + " DO NOTHING";
        }
        return "INSERT IGNORE INTO " + table + " (" + columns + ") VALUES (" + placeholders + ")";
    }

    public static boolean usesAppendOnlyRollbackState(DatabaseType type) {
        return type != null && type.isPostgreSQL();
    }

    public static boolean supportsNativeBinaryCopy(DatabaseType type) {
        return type != null && type.isPostgreSQL();
    }

    public static boolean supportsTimescaleHypertables(DatabaseType type) {
        return type == DatabaseType.POSTGRESQL_TIMESCALEDB;
    }

    private static String buildInPlaceholders(String column, int count) {
        StringBuilder sb = new StringBuilder(column.length() + 6 + count * 2);
        sb.append(column).append(" IN (");
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        sb.append(')');
        return sb.toString();
    }

    private static String quoteIdentifier(String sql, String identifier, String replacement) {
        if (sql == null || sql.isEmpty()) {
            return sql;
        }
        StringBuilder rewritten = new StringBuilder(sql.length() + 16);
        char quote = '\0';
        boolean backslashEscapes = false;
        for (int index = 0; index < sql.length();) {
            char character = sql.charAt(index);
            if (quote != '\0') {
                rewritten.append(character);
                index++;
                if (index < sql.length() && ((backslashEscapes && character == '\\') || (character == quote && sql.charAt(index) == quote))) {
                    rewritten.append(sql.charAt(index++));
                }
                else if (character == quote) {
                    quote = '\0';
                }
                continue;
            }
            if (character == '\'' || character == '"' || character == '`') {
                quote = character;
                backslashEscapes = character == '\'' && index > 0 && isBoundary(sql, index - 2)
                        && (sql.charAt(index - 1) == 'e' || sql.charAt(index - 1) == 'E');
                rewritten.append(character);
                index++;
                continue;
            }
            if (sql.regionMatches(true, index, identifier, 0, identifier.length())
                    && isBoundary(sql, index - 1) && isBoundary(sql, index + identifier.length())
                    && previousNonWhitespace(sql, index) != ':') {
                rewritten.append(replacement);
                index += identifier.length();
                continue;
            }
            rewritten.append(character);
            index++;
        }
        return rewritten.toString();
    }

    private static boolean isBoundary(String value, int index) {
        return index < 0 || index >= value.length() || (!Character.isLetterOrDigit(value.charAt(index)) && value.charAt(index) != '_');
    }

    private static char previousNonWhitespace(String value, int index) {
        for (int cursor = index - 1; cursor >= 0; cursor--) {
            if (!Character.isWhitespace(value.charAt(cursor))) {
                return value.charAt(cursor);
            }
        }
        return '\0';
    }
}
