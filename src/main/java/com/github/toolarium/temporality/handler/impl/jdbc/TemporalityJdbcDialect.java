/*
 * TemporalityJdbcDialect.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Set;


/**
 * Defines the SQL dialects of the {@link TemporalityJdbcHandler}, detected from the connection.
 */
public enum TemporalityJdbcDialect {
    /**
     * H2: locks with {@code SELECT ... FOR UPDATE}.
     */
    STANDARD,

    /**
     * PostgreSQL: like {@link #STANDARD}; a rejected insert would abort the transaction, so the row of the lock table is
     * inserted with {@code ON CONFLICT DO NOTHING}.
     */
    POSTGRESQL,

    /**
     * MySQL and MariaDB: locks with {@code SELECT ... FOR UPDATE}; the row of the lock table is inserted before it is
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
     * SQL Server: locks with {@code SELECT ... FROM table WITH (UPDLOCK)}, so the neighbouring data keys are not locked; the row of
     * the lock table with {@code WITH (UPDLOCK, HOLDLOCK)} in a distributed transaction.
     */
    SQL_SERVER;

    private static final int MAX_CAUSES = 20;
    private static final int ORACLE_FETCH_SIZE = 500;
    private static final Instant YEAR_1 = Instant.parse("0001-01-01T00:00:00Z");
    // connection broken, database closed, database is shutting down
    private static final Set<String> H2_CONNECTION_LOST = Set.of("90067", "90098", "90121");
    // too many sessions or processes, no free handler of the listener
    private static final Set<Integer> ORACLE_OVERLOAD = Set.of(18, 20, 12516, 12519, 12520);
    // Azure SQL: service busy, database not available at the moment, limit of workers or sessions
    private static final int AZURE_REQUEST_FAILED = 40197;
    // SQL Server: no memory for a query (701, 8651) or for locks (1204), timeout while waiting for memory (8645)
    private static final Set<Integer> SQL_SERVER_MEMORY = Set.of(701, 1204, 8645, 8651);
    // PostgreSQL: out of memory (also of the memory for locks), too many connections
    private static final Set<String> POSTGRESQL_OVERLOAD = Set.of("53200", "53300");
    // MySQL and MariaDB: no memory for locks
    private static final int MYSQL_LOCK_TABLE_FULL = 1206;
    private static final Set<Integer> SQL_SERVER_OVERLOAD = Set.of(10928, 10929, AZURE_REQUEST_FAILED, 40501, 40613, 49918, 49919, 49920);


    /**
     * Detect the dialect from the database product name of the connection.
     *
     * @param connection the connection
     * @return the dialect
     * @throws SQLException in case of an error
     * @throws IllegalArgumentException if connection is null
     * @throws IllegalStateException if the database is not supported
     */
    public static TemporalityJdbcDialect detect(Connection connection) throws SQLException {
        if (connection == null) {
            throw new IllegalArgumentException("connection must not be null");
        }
        final String productName = connection.getMetaData().getDatabaseProductName();
        String name = String.valueOf(productName).toLowerCase(Locale.ROOT);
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
        if ("h2".equals(name)) {
            return STANDARD;
        }
        throw new IllegalStateException("The database " + productName + " is not supported, only PostgreSQL, Oracle, MySQL, MariaDB, SQL Server and H2. "
                                        + "Use the in-memory temporality handler with your own DAO instead");
    }


    /**
     * Check that a validity column stores an exact point in time: with time zone, or as {@code DATETIME} in UTC on MySQL and MariaDB. In
     * another type the validity could be wrong by hours without an error.
     *
     * @param tableName the table name
     * @param columnName the column name
     * @param type the JDBC type
     * @param typeName the database type name
     * @throws IllegalStateException if the column has another type
     */
    void checkValidityColumn(String tableName, String columnName, int type, String typeName) {
        final String name = String.valueOf(typeName).toUpperCase(Locale.ROOT);
        boolean valid;
        String expected = "TIMESTAMP(6) WITH TIME ZONE";
        switch (this) {
            case MYSQL:
                expected = "DATETIME(6)";
                valid = name.startsWith("DATETIME");
                break;
            case SQL_SERVER:
                expected = "DATETIMEOFFSET(6)";
                valid = name.startsWith("DATETIMEOFFSET");
                break;
            case POSTGRESQL:
                valid = "TIMESTAMPTZ".equals(name);
                break;
            case ORACLE:
                // also WITH LOCAL TIME ZONE
                valid = name.contains("TIME ZONE");
                break;
            default:
                valid = type == Types.TIMESTAMP_WITH_TIMEZONE;
                break;
        }
        if (!valid) {
            throw new IllegalStateException("The validity column " + columnName + " of the table " + tableName + " has the type " + typeName + ", but it must be "
                                            + expected + ": otherwise the validity could be wrong by the offset of the time zone");
        }
    }


    /**
     * Tells whether an instant is before the year 1: no database record can be that early.
     *
     * @param instant the instant
     * @return true if it is too early
     * @throws IllegalArgumentException if instant is null
     */
    public static boolean isTooEarly(Instant instant) {
        if (instant == null) {
            throw new IllegalArgumentException("instant must not be null");
        }
        return instant.isBefore(YEAR_1);
    }


    /**
     * Check that the database accepts a table or column name: on MySQL and MariaDB a {@code #} starts a comment.
     *
     * @param name the name
     * @throws IllegalArgumentException if the name is not possible on this database
     */
    void checkName(String name) {
        if (MYSQL.equals(this) && name.indexOf('#') >= 0) {
            throw new IllegalArgumentException("Invalid table or column name on MySQL and MariaDB, # starts a comment there: " + name);
        }
    }


    /**
     * Convert an instant into the JDBC value of a validity column. The {@code DATETIME} columns of MySQL and MariaDB have no time
     * zone, and the drivers would convert an {@link OffsetDateTime} into the time zone of the application. There the value is a
     * {@link LocalDateTime} in UTC, which the drivers do not convert.
     *
     * @param instant the instant
     * @return the JDBC value
     * @throws IllegalArgumentException if instant is null or before the year 1: not all databases can store it
     */
    public Object toJdbcTimestamp(Instant instant) {
        if (instant == null) {
            throw new IllegalArgumentException("instant must not be null");
        }
        if (isTooEarly(instant)) {
            throw new IllegalArgumentException("validFrom and validTill must not be before the year 1");
        }
        if (MYSQL.equals(this)) {
            return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        }
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }


    /**
     * Read a validity column, the counterpart of {@link #toJdbcTimestamp(Instant)}.
     *
     * @param resultSet the result set, positioned on the row
     * @param index the index of the column
     * @return the instant, null if the column is null
     * @throws SQLException in case of an error
     * @throws IllegalArgumentException if resultSet is null
     */
    public Instant readTimestamp(ResultSet resultSet, int index) throws SQLException {
        if (resultSet == null) {
            throw new IllegalArgumentException("resultSet must not be null");
        }
        if (MYSQL.equals(this)) {
            LocalDateTime value = resultSet.getObject(index, LocalDateTime.class);
            if (value == null) {
                return null;
            }
            return value.toInstant(ZoneOffset.UTC);
        }
        OffsetDateTime value = resultSet.getObject(index, OffsetDateTime.class);
        if (value == null) {
            return null;
        }
        return value.toInstant();
    }


    /**
     * Execute a query which can return many records. Oracle reads only 10 rows per call to the database by default; the other drivers
     * keep their default, because for some of them a fetch size changes how the result is read.
     *
     * @param preparedStatement the statement
     * @return the result set
     * @throws SQLException in case of an error
     * @throws IllegalArgumentException if preparedStatement is null
     */
    public ResultSet queryRecords(PreparedStatement preparedStatement) throws SQLException {
        if (preparedStatement == null) {
            throw new IllegalArgumentException("preparedStatement must not be null");
        }
        if (ORACLE.equals(this)) {
            preparedStatement.setFetchSize(ORACLE_FETCH_SIZE);
        }
        return preparedStatement.executeQuery();
    }


    /**
     * Get the statement which creates the lock table.
     *
     * @param tableName the table name
     * @param keyColumn the name of the only column, the primary key
     * @return the SQL statement
     */
    String getCreateLockTable(String tableName, String keyColumn) {
        String type = "VARCHAR(64)";
        String options = "";
        switch (this) {
            case MYSQL:
                // other storage engines do not lock rows
                options = " ENGINE=InnoDB";
                break;
            case ORACLE:
                type = "VARCHAR2(64)";
                break;
            case SQL_SERVER:
                // the driver sends a text as NVARCHAR: with another type the database could scan and lock the whole table
                type = "NVARCHAR(64)";
                break;
            default:
                break;
        }
        return "CREATE TABLE " + tableName + " (" + keyColumn + " " + type + " NOT NULL PRIMARY KEY)" + options;
    }


    /**
     * Append the table of a locking read; on SQL Server with the lock hint.
     *
     * @param statement the statement
     * @param tableName the table
     * @param lockRange true to lock also the range of a missing row on SQL Server, so no other transaction can insert it; the
     *     range reaches up to the next row, so it is only used where it is needed
     */
    void appendLockedTable(SqlStatement statement, String tableName, boolean lockRange) {
        statement.append(tableName);
        if (SQL_SERVER.equals(this)) {
            if (lockRange) {
                statement.append(" WITH (UPDLOCK, HOLDLOCK)");
            } else {
                statement.append(" WITH (UPDLOCK)");
            }
        }
    }


    /**
     * Append the end of a locking read: {@code FOR UPDATE}, except on SQL Server (lock hint on the table).
     * On Oracle with a query timeout, {@code WAIT n} lets the database end the wait for a lock, because the
     * query timeout of the driver may not end it.
     *
     * @param statement the statement
     * @param queryTimeoutSeconds the query timeout in seconds, 0 for no timeout
     */
    void appendForUpdate(SqlStatement statement, int queryTimeoutSeconds) {
        if (!SQL_SERVER.equals(this)) {
            statement.append(" FOR UPDATE");
            if (ORACLE.equals(this) && queryTimeoutSeconds > 0) {
                statement.append(" WAIT " + queryTimeoutSeconds);
            }
        }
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
     * Tells whether a constraint of the table rejected the data, e.g. a unique or a foreign key: the SQL state has the class 23. It says
     * nothing about a changed table. A database can report some constraints with another SQL state; they are not recognised.
     *
     * @param e the error
     * @return true for a violated constraint
     * @throws IllegalArgumentException if e is null
     */
    public static boolean isConstraintViolation(SQLException e) {
        if (e == null) {
            throw new IllegalArgumentException("e must not be null");
        }
        return e.getSQLState() != null && e.getSQLState().startsWith("23");
    }


    /**
     * Tells whether an error is temporary, so the same change can succeed when it is repeated in a new transaction: a
     * conflict with another transaction, a timeout, a lost connection, or an overloaded database (e.g. too many connections).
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
        if ((dialect == null || POSTGRESQL.equals(dialect)) && e.getSQLState() != null && e.getSQLState().startsWith("57P0")) {
            // PostgreSQL is shutting down, restarting or starting up; while it starts up, there is no connection to detect the dialect
            return true;
        }
        if ((dialect == null || STANDARD.equals(dialect)) && H2_CONNECTION_LOST.contains(String.valueOf(e.getSQLState()))) {
            return true;
        }
        if (isOverloaded(dialect, e)) {
            return true;
        }
        if (dialect == null) {
            return false;
        }
        return dialect.isRepeatable(e) || dialect.isTimeout(e);
    }


    /**
     * Tells whether it is only temporary that a data source returns no connection. Some connection pools report without SQL state and
     * error code that no connection is free; the cause tells whether the database rejected the connection, e.g. because of a wrong password.
     *
     * @param dialect the dialect, null if it is not known
     * @param e the error of the data source
     * @return true if the error is temporary
     * @throws IllegalArgumentException if e is null
     */
    public static boolean isConnectionTemporarilyMissing(TemporalityJdbcDialect dialect, SQLException e) {
        if (isTemporary(dialect, e)) {
            return true;
        }
        Throwable cause = e;
        for (int i = 0; i < MAX_CAUSES && cause != null; i++) {
            if (cause instanceof SQLException) {
                final SQLException error = (SQLException) cause;
                if (error.getErrorCode() != 0 || (error.getSQLState() != null && !error.getSQLState().isEmpty())) {
                    return isTemporary(dialect, error);
                }
            }
            cause = cause.getCause();
        }
        return true;
    }


    /**
     * Tells whether the database rejected a connection or statement because it is overloaded.
     *
     * @param dialect the dialect, null if it is not known: usually there is no connection in this case
     * @param e the error
     * @return true if the database is overloaded
     */
    private static boolean isOverloaded(TemporalityJdbcDialect dialect, SQLException e) {
        final int code = e.getErrorCode();
        if (ORACLE.equals(dialect) || (dialect == null && String.valueOf(e.getMessage()).contains("ORA-"))) {
            return ORACLE_OVERLOAD.contains(code);
        }
        if ((dialect == null || POSTGRESQL.equals(dialect)) && POSTGRESQL_OVERLOAD.contains(String.valueOf(e.getSQLState()))) {
            return true;
        }
        if ((MYSQL.equals(dialect) && code == MYSQL_LOCK_TABLE_FULL) || (SQL_SERVER.equals(dialect) && SQL_SERVER_MEMORY.contains(code))) {
            return true;
        }
        if ((dialect == null || MYSQL.equals(dialect)) && "42000".equals(e.getSQLState()) && (code == 1203 || code == 1226)) {
            // the limit of connections of the user
            return true;
        }
        return (dialect == null || SQL_SERVER.equals(dialect)) && SQL_SERVER_OVERLOAD.contains(code);
    }


    /**
     * Tells whether the connection was lost, so it is not known whether the database still executed the last statement.
     *
     * @param e the error
     * @return true if the connection was lost
     * @throws IllegalArgumentException if e is null
     */
    public static boolean isConnectionLost(SQLException e) {
        if (e == null) {
            throw new IllegalArgumentException("e must not be null");
        }
        final String state = String.valueOf(e.getSQLState());
        return e instanceof SQLRecoverableException || e instanceof SQLNonTransientConnectionException || state.startsWith("08") || state.startsWith("57P0")
            || H2_CONNECTION_LOST.contains(state) || e.getErrorCode() == AZURE_REQUEST_FAILED;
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
     * @throws IllegalArgumentException if e is null
     */
    public boolean isDuplicateKey(SQLException e) {
        if (e == null) {
            throw new IllegalArgumentException("e must not be null");
        }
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
