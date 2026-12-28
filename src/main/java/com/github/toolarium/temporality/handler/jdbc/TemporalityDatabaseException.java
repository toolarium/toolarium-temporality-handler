/*
 * TemporalityDatabaseException.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.jdbc;


/**
 * A database error of the JDBC temporality handler or of an {@link AbstractJdbcDaoService}. {@link #isRepeatable()} tells
 * whether it is worth to repeat the change, independent of the database.
 */
public class TemporalityDatabaseException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final boolean repeatable;


    /**
     * Constructor
     *
     * @param message the message
     * @param repeatable true if the change can succeed when it is repeated
     * @param cause the database error, null if the database did not report one (e.g. a record to change is no longer stored)
     */
    public TemporalityDatabaseException(String message, boolean repeatable, Throwable cause) {
        super(message, cause);
        this.repeatable = repeatable;
    }


    /**
     * Tells whether the change can succeed when it is repeated: it failed because of a conflict with another transaction or
     * because of a timeout or a lost connection. If the change was part of a transaction of the caller, roll it back and repeat the whole
     * transaction.
     *
     * @return true if it can succeed when it is repeated; false for any other error, e.g. a missing table, or if the message says that the record is written
     */
    public boolean isRepeatable() {
        return repeatable;
    }
}
