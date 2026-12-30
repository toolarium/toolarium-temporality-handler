/*
 * TemporalityJdbcLock.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import com.github.toolarium.temporality.handler.jdbc.TemporalityDatabaseException;
import com.github.toolarium.temporality.handler.jdbc.TemporalityLockTable;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Locks a data key with its row in the lock table until the end of the transaction, see {@link TemporalityLockTable}. The row is
 * identified by a hash of the record table and the data key, so one lock table serves all record tables and data key types, and
 * it contains no data keys.
 */
final class TemporalityJdbcLock {
    private static final Logger log = LoggerFactory.getLogger(TemporalityJdbcLock.class);
    private static final Duration INITIALIZE_TIMEOUT = Duration.ofSeconds(60);
    private static final String LOCK_KEY = "lock_key";
    private static final String VALUE = "value ";
    private static final Pattern NUMBER = Pattern.compile("[+-]?[0-9]+([.][0-9]+)?");
    private static final String CONDITION = " WHERE " + LOCK_KEY + " = ";
    private final String tableName;
    private final boolean allowDdl;
    private final int queryTimeoutSeconds;


    /**
     * Constructor
     *
     * @param lockTable the settings of the lock table
     * @param queryTimeoutSeconds the query timeout in seconds, 0 for no timeout
     */
    TemporalityJdbcLock(TemporalityLockTable lockTable, int queryTimeoutSeconds) {
        this.tableName = lockTable.getTableName();
        this.allowDdl = lockTable.isAllowDdl();
        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }


    /**
     * Check that the lock table exists, and create it if it is missing. This runs in an own thread: a transaction-aware data
     * source binds the transaction to the thread, and creating a table would commit the transaction of the caller on some
     * databases.
     *
     * @param dataSource the data source
     * @throws TemporalityDatabaseException if the table is missing and can not or must not be created, if the check takes longer
     *         than a minute, or in case of another database error
     * @throws IllegalStateException if the database is not supported, or in case of an unexpected error
     */
    void initialize(DataSource dataSource) {
        initialize(dataSource, INITIALIZE_TIMEOUT);
    }


    /**
     * Check that the lock table exists, and create it if it is missing, see {@link #initialize(DataSource)}. The time is limited,
     * because the caller can hold what the other thread waits for: the only connection of a pool, or a lock of its initialization.
     *
     * @param dataSource the data source
     * @param timeout the maximum time
     * @throws TemporalityDatabaseException if the table is missing and can not or must not be created, if the check takes longer
     *         than the timeout, or in case of another database error
     * @throws IllegalStateException if the database is not supported, or in case of an unexpected error
     */
    void initialize(DataSource dataSource, Duration timeout) {
        FutureTask<Void> task = new FutureTask<>(() -> {
            initializeTable(dataSource);
            return null;
        });
        Thread thread = new Thread(null, task, "temporality-lock-table", 0, false);
        thread.setDaemon(true);
        thread.setContextClassLoader(Thread.currentThread().getContextClassLoader());
        thread.start();
        try {
            task.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            throw new TemporalityDatabaseException("Could not check the lock table " + tableName + " within " + timeout.toSeconds()
                                                   + " seconds. Is there no free connection? Do not create the handler inside of a transaction or a static initializer", true, e);
        } catch (InterruptedException e) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw new TemporalityDatabaseException("Interrupted while checking the lock table " + tableName, true, e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException) {
                throw (RuntimeException) e.getCause();
            }
            if (e.getCause() instanceof Error) {
                throw (Error) e.getCause();
            }
            throw new IllegalStateException(e.getCause());
        }
    }


    /**
     * Check that the lock table exists, and create it if it is missing.
     *
     * @param dataSource the data source
     * @throws TemporalityDatabaseException in case of a database error, see {@link #initialize(DataSource)}
     * @throws IllegalArgumentException if the database does not accept the table name
     * @throws IllegalStateException if the database is not supported
     */
    private void initializeTable(DataSource dataSource) {
        boolean connected = false;
        boolean ready = false;
        TemporalityJdbcDialect dialect = null;
        try (Connection connection = dataSource.getConnection()) {
            connected = true;
            dialect = TemporalityJdbcDialect.detect(connection);
            dialect.checkName(tableName);
            SQLException missing = checkTable(connection);
            if (missing != null) {
                if (TemporalityJdbcDialect.isTemporary(dialect, missing)) {
                    throw missing;
                }
                createTable(connection, dialect, missing);
            }
            ready = true;
        } catch (SQLException e) {
            if (log.isDebugEnabled()) {
                log.debug("Error while checking the lock table {}: {}", tableName, e.getMessage(), e);
            }
            // an error while closing the connection does not matter
            if (!ready) {
                final boolean temporary = TemporalityJdbcDialect.isTemporary(dialect, e) || (!connected && TemporalityJdbcDialect.isConnectionTemporarilyMissing(dialect, e));
                throw new TemporalityDatabaseException("Could not check the lock table " + tableName + ": " + e.getMessage(), temporary, e);
            }
        }
    }


    /**
     * Read the lock table without a row, to check that it exists and can be used. The names are resolved by the database, like
     * later in a write. After an error an open transaction is rolled back, because some databases accept no other statement in it.
     *
     * @param connection the connection
     * @return the error if the table can not be read, otherwise null
     * @throws SQLException if the rollback fails
     */
    private SQLException checkTable(Connection connection) throws SQLException {
        SqlStatement statement = new SqlStatement().append("SELECT ").append(LOCK_KEY).append(" FROM ").append(tableName).append(" WHERE 1 = 0");
        try (PreparedStatement preparedStatement = statement.prepare(connection, queryTimeoutSeconds); ResultSet resultSet = preparedStatement.executeQuery()) {
            resultSet.next();
            return null;
        } catch (SQLException e) {
            if (!connection.getAutoCommit()) {
                connection.rollback();
            }
            return e;
        }
    }


    /**
     * Create the lock table. Another instance can create it at the same time; then its table is used.
     *
     * @param connection the connection
     * @param dialect the dialect
     * @param missing the error of the check
     * @throws SQLException in case of an error of the connection
     * @throws TemporalityDatabaseException if the table can not or must not be created
     */
    private void createTable(Connection connection, TemporalityJdbcDialect dialect, SQLException missing) throws SQLException {
        final String sql = dialect.getCreateLockTable(tableName, LOCK_KEY);
        final String hint = ". Create the table with: " + sql;
        if (!allowDdl) {
            throw new TemporalityDatabaseException("The lock table " + tableName + " can not be read, and it must not be created (allowDdl=false): " + missing.getMessage() + hint, false, missing);
        }
        try {
            executeUpdate(connection, new SqlStatement().append(sql));
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
            log.info("Created the lock table {}.", tableName);
        } catch (SQLException e) {
            if (!connection.getAutoCommit()) {
                connection.rollback();
            }
            if (checkTable(connection) != null) {
                e.addSuppressed(missing);
                throw new TemporalityDatabaseException("Could not create the lock table " + tableName + ": " + e.getMessage() + " (it could not be read before: " + missing.getMessage() + ")" + hint, TemporalityJdbcDialect.isTemporary(dialect, e), e);
            }
            if (log.isDebugEnabled()) {
                log.debug("Another instance created the lock table {}: {}", tableName, e.getMessage(), e);
            }
        }
    }


    /**
     * Lock a data key until the end of the transaction. Its row is inserted if it is missing, so also the first write of a new
     * data key is locked. On MySQL and MariaDB it is always inserted first (an existing row is locked by the insert), because a
     * locking read of a missing row takes a gap lock, and two first writes would then deadlock on their inserts.
     *
     * @param connection the connection
     * @param dialect the dialect
     * @param recordTable the record table
     * @param dataKey the data key, may be null
     * @param distributed true in a distributed transaction on SQL Server: the range of a missing row is locked, too, so the
     *     insert of the row is never rejected as duplicate; an error would end the distributed transaction
     * @throws SQLException in case of an error
     * @throws TemporalityDatabaseException if the row can not be locked
     */
    void lock(Connection connection, TemporalityJdbcDialect dialect, String recordTable, Object dataKey, boolean distributed) throws SQLException {
        final String lockKey = createLockKey(recordTable, dataKey);
        final boolean insertFirst = TemporalityJdbcDialect.MYSQL.equals(dialect);
        SQLException duplicate = null;
        if (insertFirst) {
            insertOrLockRow(connection, lockKey);
        }
        boolean locked = lockRow(connection, dialect, lockKey, distributed);
        if (!locked && !insertFirst) {
            duplicate = insertRow(connection, dialect, lockKey, distributed);
            locked = lockRow(connection, dialect, lockKey, distributed);
        }

        if (!locked) {
            // the row of another write exists, but this transaction does not see it: with an isolation level stricter than READ
            // COMMITTED it works with outdated data, and a new transaction sees the row
            final boolean outdated = connection.getTransactionIsolation() > Connection.TRANSACTION_READ_COMMITTED;
            throw new TemporalityDatabaseException("Could not lock the data key in the lock table " + tableName + ": its row is not visible to this transaction", outdated, duplicate);
        }

        if (!insertFirst) {
            // A changed row lets the database reject a later write which works with outdated data (isolation level stricter than
            // READ COMMITTED), a lock alone does not. MySQL and MariaDB do not need it: their locking reads see the latest rows.
            executeUpdate(connection, new SqlStatement().append("UPDATE ").append(tableName).append(" SET ").append(LOCK_KEY).append(" = ").append(LOCK_KEY).append(CONDITION).param(lockKey));
        }
    }


    /**
     * Create the key of the row of a data key. The schema and the case of the record table are ignored, and what a database can
     * treat as equal depending on the column type: the case and outer spaces of a text (e.g. a UUID), the notation of a number,
     * the time zone of a timestamp and trailing zeros of a binary. If two different data keys get the same key by that, their
     * writes only wait for each other.
     *
     * @param recordTable the record table
     * @param dataKey the data key, may be null
     * @return the key, 64 characters
     * @throws IllegalStateException if the Java runtime has no SHA-256
     */
    static String createLockKey(String recordTable, Object dataKey) {
        final String table = recordTable.substring(recordTable.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String key;
        if (dataKey == null) {
            key = "null";
        } else if (dataKey instanceof byte[]) {
            key = VALUE + HexFormat.of().formatHex(TemporalityJdbcColumns.trimTrailing((byte[]) dataKey));
        } else if (dataKey instanceof OffsetDateTime) {
            key = VALUE + ((OffsetDateTime) dataKey).toInstant();
        } else {
            String text = dataKey.toString().strip().toLowerCase(Locale.ROOT);
            if (dataKey instanceof BigDecimal) {
                text = ((BigDecimal) dataKey).toPlainString();
            }
            if (NUMBER.matcher(text).matches()) {
                text = new BigDecimal(text).stripTrailingZeros().toPlainString();
            }
            key = VALUE + text;
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((table + '\n' + key).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available: " + e.getMessage(), e);
        }
    }


    /**
     * Lock an existing row until the end of the transaction.
     *
     * @param connection the connection
     * @param dialect the dialect
     * @param lockKey the key of the row
     * @param lockRange true to lock also the range of a missing row on SQL Server
     * @return true if the row exists and is locked
     * @throws SQLException in case of an error
     */
    private boolean lockRow(Connection connection, TemporalityJdbcDialect dialect, String lockKey, boolean lockRange) throws SQLException {
        SqlStatement statement = new SqlStatement().append("SELECT ").append(LOCK_KEY).append(" FROM ");
        dialect.appendLockedTable(statement, tableName, lockRange);
        statement.append(CONDITION).param(lockKey);
        dialect.appendForUpdate(statement, queryTimeoutSeconds);
        try (PreparedStatement preparedStatement = statement.prepare(connection, queryTimeoutSeconds); ResultSet resultSet = preparedStatement.executeQuery()) {
            return resultSet.next();
        }
    }


    /**
     * Insert the row, or lock the existing row (MySQL and MariaDB). A plain insert would take only a shared lock on an existing
     * row: several waiting writes would get it together and then deadlock on the exclusive lock. {@code ON DUPLICATE KEY UPDATE}
     * takes the exclusive lock at once.
     *
     * @param connection the connection
     * @param lockKey the key of the row
     * @throws SQLException in case of an error
     */
    private void insertOrLockRow(Connection connection, String lockKey) throws SQLException {
        executeUpdate(connection, createInsert(lockKey).append(" ON DUPLICATE KEY UPDATE ").append(LOCK_KEY).append(" = ").append(LOCK_KEY));
    }


    /**
     * Insert the row. If another write inserts it at the same time, the database rejects the second insert as duplicate (after
     * the first one committed); only this insert is undone, the row is locked next.
     *
     * <p>It works without savepoints (e.g. in a distributed transaction): PostgreSQL, where an error aborts the whole
     * transaction, skips the duplicate without an error; the other databases undo only the failed statement.</p>
     *
     * @param connection the connection
     * @param dialect the dialect
     * @param lockKey the key of the row
     * @param distributed true in a distributed transaction on SQL Server: the insert is not rejected, no savepoint is used
     * @return the error of the insert if it was rejected as duplicate, otherwise null
     * @throws SQLException in case of any other error
     */
    private SQLException insertRow(Connection connection, TemporalityJdbcDialect dialect, String lockKey, boolean distributed) throws SQLException {
        SqlStatement statement = createInsert(lockKey);
        if (TemporalityJdbcDialect.POSTGRESQL.equals(dialect)) {
            executeUpdate(connection, statement.append(" ON CONFLICT DO NOTHING"));
            return null;
        }
        if (distributed) {
            executeUpdate(connection, statement);
            return null;
        }

        if (TemporalityJdbcDialect.SQL_SERVER.equals(dialect)) {
            // with XACT_ABORT ON a duplicate would end the whole transaction; a setting changed in sp_executesql is restored at its end
            statement = new SqlStatement().append("EXEC sp_executesql N'SET XACT_ABORT OFF; INSERT INTO ").append(tableName).append(" (").append(LOCK_KEY)
                                          .append(") VALUES (@lock_key)', N'@lock_key NVARCHAR(64)', @lock_key = ").param(lockKey);
        }

        final Savepoint savepoint = TemporalityJdbcHandler.createSavepoint(connection);
        try {
            executeUpdate(connection, statement);
            TemporalityJdbcHandler.releaseSavepoint(connection, savepoint);
            return null;
        } catch (SQLException e) {
            if (!dialect.isDuplicateKey(e)) {
                throw e;
            }
            if (log.isDebugEnabled()) {
                log.debug("Lock row exists already (inserted by another write): {}", e.getMessage(), e);
            }
            if (savepoint != null) {
                connection.rollback(savepoint);
                TemporalityJdbcHandler.releaseSavepoint(connection, savepoint);
            }
            return e;
        }
    }


    /**
     * Create the insert of a row.
     *
     * @param lockKey the key of the row
     * @return the statement
     */
    private SqlStatement createInsert(String lockKey) {
        return new SqlStatement().append("INSERT INTO ").append(tableName).append(" (").append(LOCK_KEY).append(") VALUES (").param(lockKey).append(")");
    }


    /**
     * Execute a statement which returns no rows.
     *
     * @param connection the connection
     * @param statement the statement
     * @throws SQLException in case of an error
     */
    private void executeUpdate(Connection connection, SqlStatement statement) throws SQLException {
        try (PreparedStatement preparedStatement = statement.prepare(connection, queryTimeoutSeconds)) {
            preparedStatement.executeUpdate();
        }
    }
}
