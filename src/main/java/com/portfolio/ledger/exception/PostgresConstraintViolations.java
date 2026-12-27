package com.portfolio.ledger.exception;

import org.postgresql.util.PSQLException;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

public final class PostgresConstraintViolations {
    private PostgresConstraintViolations() {
    }

    public static boolean isUniqueConstraint(DataIntegrityViolationException exception, String constraintName) {
        boolean foundUniqueConstraint = false;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        var pending = new ArrayDeque<Throwable>();
        pending.add(exception);
        while (!pending.isEmpty()) {
            Throwable current = pending.removeFirst();
            if (!visited.add(current)) {
                continue;
            }
            if (current.getCause() != null) {
                pending.addLast(current.getCause());
            }
            if (current instanceof SQLException sqlException) {
                if (sqlException.getNextException() != null) {
                    pending.addLast(sqlException.getNextException());
                }
                if (sqlException.getSQLState() != null && !"23505".equals(sqlException.getSQLState())) {
                    return false;
                }
                if (sqlException instanceof PSQLException postgres) {
                    if (!"23505".equals(postgres.getSQLState()) || postgres.getServerErrorMessage() == null
                            || !constraintName.equals(postgres.getServerErrorMessage().getConstraint())) {
                        return false;
                    }
                    foundUniqueConstraint = true;
                }
            }
        }
        return foundUniqueConstraint;
    }
}
