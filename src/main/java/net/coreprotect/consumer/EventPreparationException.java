package net.coreprotect.consumer;

import java.io.InterruptedIOException;
import java.sql.DataTruncation;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLNonTransientException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;

import net.coreprotect.database.DatabaseType;
import net.coreprotect.utility.Throwables;

public final class EventPreparationException extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private final Object entry;

    public EventPreparationException(Object entry, Exception cause) {
        super("Failed to prepare consumer entry", cause);
        this.entry = entry;
    }

    public Object entry() {
        return entry;
    }

    public static EventPreparationException find(Throwable failure) {
        return (EventPreparationException) Throwables.find(failure, EventPreparationException.class::isInstance);
    }

    public boolean isPermanent(DatabaseType databaseType) {
        return shouldLimitRetries(getCause(), databaseType);
    }

    public static boolean shouldLimitRetries(Throwable failure, DatabaseType databaseType) {
        if (failure == null) {
            return false;
        }
        RetryEvidence evidence = new RetryEvidence();
        boolean transientFailure = Throwables.anyMatch(failure, current -> {
            if (isTransientFailure(current, databaseType)) {
                return true;
            }
            if (current instanceof IllegalArgumentException
                    || current instanceof ClassCastException
                    || current instanceof NullPointerException
                    || current instanceof IndexOutOfBoundsException
                    || current instanceof ArithmeticException
                    || current instanceof DataTruncation
                    || (current instanceof SQLNonTransientException && !(current instanceof SQLNonTransientConnectionException))
                    || (current instanceof SQLException && isPermanentSqlFailure((SQLException) current, databaseType))) {
                evidence.permanent = true;
            }
            evidence.sqlFailure |= current instanceof SQLException;
            return false;
        });
        if (transientFailure) {
            return false;
        }
        return evidence.permanent || !evidence.sqlFailure;
    }

    private static boolean isTransientFailure(Throwable failure, DatabaseType databaseType) {
        if (failure instanceof SQLNonTransientConnectionException
                || failure instanceof SQLTransientException
                || failure instanceof SQLRecoverableException
                || failure instanceof InterruptedException
                || failure instanceof InterruptedIOException) {
            return true;
        }
        if (failure instanceof SQLException) {
            SQLException sql = (SQLException) failure;
            String sqlState = sql.getSQLState();
            if (sqlState != null && (sqlState.startsWith("08") || sqlState.startsWith("40")
                    || sqlState.startsWith("HYT") || sqlState.equals("57014"))) {
                return true;
            }
            return databaseType == DatabaseType.MYSQL && (sql.getErrorCode() == 1205 || sql.getErrorCode() == 1213);
        }
        return false;
    }

    private static boolean isPermanentSqlFailure(SQLException failure, DatabaseType databaseType) {
        String state = failure.getSQLState();
        if (state != null && (state.startsWith("22") || state.startsWith("23"))) {
            return true;
        }
        int code = failure.getErrorCode();
        if (databaseType == DatabaseType.MYSQL) {
            return code == 1265 || code == 1366;
        }
        return false;
    }

    private static final class RetryEvidence {
        private boolean permanent;
        private boolean sqlFailure;
    }
}
