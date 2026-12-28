/*
 * TemporalityJdbcDialect.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.util.Locale;


/**
 * Defines the SQL dialects of the {@link TemporalityJdbcHandler}, detected from the connection.
 */
public enum TemporalityJdbcDialect {
    /**
     * H2 and others: locks with {@code SELECT ... FOR UPDATE}.
     */
    STANDARD,

    /**
     * PostgreSQL: like {@link #STANDARD}; a rejected insert would abort the transaction, so the row of a lock table is
     * inserted with {@code ON CONFLICT DO NOTHING}.
     */
    POSTGRESQL,

    /**
     * MySQL and MariaDB: locks with {@code SELECT ... FOR UPDATE}; the row of a lock table is inserted before it is
     * locked, because a locking read of a missing row takes a gap lock, and two first writes of the same data key would
     * then deadlock on their inserts.
     */
    MYSQL,

    /**
     * Oracle: locks with {@code SELECT ... FOR UPDATE}; compares {@code CLOB} and {@code BLOB} columns with
     * {@code DBMS_LOB.COMPARE}.
     */
    ORACLE,

    /**
     * SQL Server: locks with {@code SELECT ... FROM table WITH (UPDLOCK, HOLDLOCK)}; with a lock table only with
     * {@code WITH (UPDLOCK)}, so the neighbouring data keys are not locked (except in a distributed transaction).
     */
    SQL_SERVER;


    /**
     * Detect the dialect from the database product name of the connection.
     *
     * @param connection the connection
     * @return the dialect
     * @throws SQLException in case of an error
     */
    public static TemporalityJdbcDialect detect(Connection connection) throws SQLException {
        String productName = connection.getMetaData().getDatabaseProductName();
        if (productName == null) {
            return STANDARD;
        }

        String name = productName.toLowerCase(Locale.ROOT);
        if (name.contains("oracle")) {
            return ORACLE;
        }
        if (name.contains("microsoft sql server")) {
            return SQL_SERVER;
        }
        if (name.contains("mysql") || name.contains("mariadb")) {
            return MYSQL;
        }
        if (name.contains("postgresql")) {
            return POSTGRESQL;
        }
        return STANDARD;
    }


    /**
     * Tells whether the database ended a statement or transaction because of a deadlock or a serialization failure, so the
     * transaction can be repeated after a rollback. A lock timeout is none of them: MySQL reports it with the same SQL state,
     * so the error codes decide where the SQL state is not clear.
     *
     * @param e the error
     * @return true if the transaction can be repeated
     */
    boolean isRepeatable(SQLException e) {
        final int code = e.getErrorCode();
        switch (this) {
            case MYSQL:
                // deadlock, and a record changed since the snapshot of the transaction (MariaDB)
                return code == 1213 || code == 1020;
            case ORACLE:
                // ORA-00060: deadlock, ORA-08177: serialization failure
                return code == 60 || code == 8177;
            case SQL_SERVER:
                // chosen as deadlock victim, and an update conflict with SNAPSHOT isolation
                return code == 1205 || code == 3960;
            default:
                return "40001".equals(e.getSQLState()) || "40P01".equals(e.getSQLState());
        }
    }


    /**
     * Tells whether an error is temporary, so the same change can succeed when it is repeated in a new transaction: a
     * conflict with another transaction, a timeout, or a lost connection.
     *
     * @param dialect the dialect, null if it is not known (e.g. there was no connection)
     * @param e the error
     * @return true if the error is temporary
     * @throws IllegalArgumentException if e is null
     */
    public static boolean isTemporary(TemporalityJdbcDialect dialect, SQLException e) {
        if (e == null) {
            throw new IllegalArgumentException("e must not be null");
        }
        if (e instanceof SQLTransientException || e instanceof SQLRecoverableException || (e.getSQLState() != null && e.getSQLState().startsWith("08"))) {
            return true;
        }
        if (dialect == null) {
            return false;
        }
        return dialect.isRepeatable(e) || dialect.isTimeout(e);
    }


    /**
     * Tells whether a statement ended because of a lock timeout or a query timeout.
     *
     * @param e the error
     * @return true in case of a timeout
     */
    private boolean isTimeout(SQLException e) {
        final int code = e.getErrorCode();
        switch (this) {
            case MYSQL:
                // lock wait timeout, statement interrupted, maximum execution time (MariaDB, MySQL)
                return code == 1205 || code == 1317 || code == 1969 || code == 3024;
            case ORACLE:
                // ORA-00054 and ORA-30006: lock timeout, ORA-02049: lock timeout in a distributed transaction, ORA-01013: statement cancelled
                return code == 54 || code == 2049 || code == 30006 || code == 1013;
            case SQL_SERVER:
                // lock timeout, statement cancelled by the query timeout
                return code == 1222 || "HY008".equals(e.getSQLState());
            default:
                // PostgreSQL: lock not available, H2: lock timeout, both: statement cancelled
                return "55P03".equals(e.getSQLState()) || "HYT00".equals(e.getSQLState()) || "57014".equals(e.getSQLState());
        }
    }


    /**
     * Tells whether an insert was rejected because a row with the same key exists.
     *
     * @param e the error
     * @return true in case of a duplicate key
     */
    boolean isDuplicateKey(SQLException e) {
        final int code = e.getErrorCode();
        switch (this) {
            case MYSQL:
                return code == 1062;
            case ORACLE:
                return code == 1;
            case SQL_SERVER:
                return code == 2627 || code == 2601;
            default:
                return "23505".equals(e.getSQLState()) || "23000".equals(e.getSQLState());
        }
    }
}
