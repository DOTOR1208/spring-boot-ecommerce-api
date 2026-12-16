package com.ecommerce.utils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

class DatabaseConstraintUtilsTest {

    @Test
    @DisplayName("isUniqueConstraintViolation - Detects MySQL ER_DUP_ENTRY (SQLState 23000, errorCode 1062)")
    void isUniqueConstraintViolation_MySqlDuplicateEntry_ReturnsTrue() {
        SQLException mySqlDup = new SQLException("Duplicate entry 'alice' for key 'users.UK_username'", "23000", 1062);
        DataIntegrityViolationException wrapped = new DataIntegrityViolationException("could not execute statement",
                new RuntimeException(mySqlDup));

        assertTrue(DatabaseConstraintUtils.isUniqueConstraintViolation(wrapped));
    }

    @Test
    @DisplayName("isUniqueConstraintViolation - Rejects MySQL FK violation (SQLState 23000, errorCode 1452)")
    void isUniqueConstraintViolation_MySqlForeignKey_ReturnsFalse() {
        SQLException mySqlFk = new SQLException("Cannot add or update a child row: a foreign key constraint fails", "23000", 1452);
        DataIntegrityViolationException wrapped = new DataIntegrityViolationException("FK error", mySqlFk);

        assertFalse(DatabaseConstraintUtils.isUniqueConstraintViolation(wrapped));
    }

    @Test
    @DisplayName("isUniqueConstraintViolation - Rejects MySQL NOT NULL violation (SQLState 23000, errorCode 1048)")
    void isUniqueConstraintViolation_MySqlNotNull_ReturnsFalse() {
        SQLException mySqlNotNull = new SQLException("Column 'email' cannot be null", "23000", 1048);
        DataIntegrityViolationException wrapped = new DataIntegrityViolationException("NOT NULL error", mySqlNotNull);

        assertFalse(DatabaseConstraintUtils.isUniqueConstraintViolation(wrapped));
    }

    @Test
    @DisplayName("isUniqueConstraintViolation - Detects H2 / ANSI unique violation (SQLState 23505)")
    void isUniqueConstraintViolation_H2Unique_ReturnsTrue() {
        SQLException h2Dup = new SQLException("Unique index or primary key violation", "23505", 23505);
        DataIntegrityViolationException wrapped = new DataIntegrityViolationException("H2 unique", h2Dup);

        assertTrue(DatabaseConstraintUtils.isUniqueConstraintViolation(wrapped));
    }

    @Test
    @DisplayName("isUniqueConstraintViolation - Detects Spring DuplicateKeyException")
    void isUniqueConstraintViolation_SpringDuplicateKey_ReturnsTrue() {
        assertTrue(DatabaseConstraintUtils.isUniqueConstraintViolation(new DuplicateKeyException("dup")));
    }

    @Test
    @DisplayName("isUniqueConstraintViolation - Handles null and generic exceptions safely")
    void isUniqueConstraintViolation_NullOrGeneric_ReturnsFalse() {
        assertFalse(DatabaseConstraintUtils.isUniqueConstraintViolation(null));
        assertFalse(DatabaseConstraintUtils.isUniqueConstraintViolation(new DataIntegrityViolationException("generic")));
    }
}
