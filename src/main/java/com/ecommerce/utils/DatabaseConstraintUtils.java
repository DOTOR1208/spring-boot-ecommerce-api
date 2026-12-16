package com.ecommerce.utils;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import org.springframework.dao.DuplicateKeyException;

public final class DatabaseConstraintUtils {

    private static final String SQLSTATE_ANSI_UNIQUE_VIOLATION = "23505";
    private static final String SQLSTATE_MYSQL_INTEGRITY_VIOLATION = "23000";
    private static final int MYSQL_ER_DUP_ENTRY = 1062;

    private DatabaseConstraintUtils() {
    }

    public static boolean isUniqueConstraintViolation(final Throwable throwable) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = throwable;
        while (current != null && visited.add(current)) {
            if (current instanceof DuplicateKeyException) {
                return true;
            }
            if (current instanceof SQLException sqlEx && isSqlUniqueViolation(sqlEx)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean isSqlUniqueViolation(final SQLException sqlEx) {
        SQLException cursor = sqlEx;
        while (cursor != null) {
            String sqlState = cursor.getSQLState();
            if (SQLSTATE_ANSI_UNIQUE_VIOLATION.equals(sqlState)) {
                return true;
            }
            if (SQLSTATE_MYSQL_INTEGRITY_VIOLATION.equals(sqlState)
                    && cursor.getErrorCode() == MYSQL_ER_DUP_ENTRY) {
                return true;
            }
            cursor = cursor.getNextException();
        }
        return false;
    }
}
