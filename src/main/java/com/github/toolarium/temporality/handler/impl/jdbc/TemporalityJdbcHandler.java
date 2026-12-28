/*
 * TemporalityJdbcHandler.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import com.github.toolarium.temporality.handler.IDAOService;
import com.github.toolarium.temporality.handler.ITemporalityHandler;
import com.github.toolarium.temporality.handler.ITemporalityRecord;
import com.github.toolarium.temporality.handler.TemporalityActionType;
import com.github.toolarium.temporality.handler.impl.AbstractTemporalityHandler;
import com.github.toolarium.temporality.handler.jdbc.AbstractJdbcDaoService;
import com.github.toolarium.temporality.handler.jdbc.TemporalityColumn;
import com.github.toolarium.temporality.handler.jdbc.TemporalityDatabaseException;
import com.github.toolarium.temporality.handler.jdbc.TemporalityTable;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.TemporalUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Implements {@link ITemporalityHandler} directly in the database: the records of the data key are not loaded. One
 * query decides per stored record what to do with it (it returns only the primary key, the validity and
 * the action, not the payload), then set-based statements apply the changes. The result is the same as the one of the in-memory temporality
 * handler: the same stored records, the same return value and the same exceptions.
 *
 * <p>The table of a record is read from the {@link TemporalityTable} and {@link TemporalityColumn} annotations of its
 * class. If the DAO passed to a write is an {@link AbstractJdbcDaoService}, its table is used (e.g. a table name given
 * to its constructor). The methods of the DAO {@link IDAOService#write(TemporalityActionType, Object)},
 * {@link IDAOService#delete(Object)} and {@link IDAOService#search(Object)} are not called.</p>
 *
 * <p><b>Transactions:</b> each write gets a connection from the data source and closes it at the end. If the connection
 * is in auto-commit mode, the write runs in its own transaction: it is committed, or rolled back in case of an error. If
 * auto-commit is off, the write joins the current transaction and does not commit it; then the data source must hand out
 * the connection of the current transaction (e.g. a transaction-aware data source). If a joined write fails, its own
 * changes are undone with a savepoint. The caller must roll back the transaction if there are no savepoints (e.g. in a
 * distributed transaction) and after a repeatable error (e.g. a deadlock), because some databases then have already undone the
 * whole transaction. On
 * SQL Server the database user needs the permission VIEW SERVER STATE for writes in a distributed transaction; without it the
 * write fails and ends that transaction.</p>
 *
 * <p><b>Auto-commit off without a transaction:</b> if nobody commits (e.g. a connection pool with auto-commit off and a call
 * outside of a transaction), the write is lost without an error. The handler can not detect this.</p>
 *
 * <p><b>Locking:</b> with a lock table ({@link TemporalityTable#lockTable()}) concurrent writes of the same data key never
 * overlap. If a joined transaction works with outdated data (isolation level stricter than READ COMMITTED), the write fails
 * with a repeatable {@link TemporalityDatabaseException}. Without a lock table concurrent writes can overlap if there is no
 * stored record to lock.</p>
 *
 * <p><b>Errors:</b> a database error is thrown as {@link TemporalityDatabaseException}. After a deadlock an own transaction is
 * repeated, at most {@value #MAX_ATTEMPTS} times in total. A joined transaction can only be repeated by the caller, see
 * {@link TemporalityDatabaseException#isRepeatable()}.</p>
 *
 * <p><b>Thread safety:</b> several threads can share one instance if the data source is thread-safe.</p>
 *
 * <p>Of the stored records only those with validTill {@code null} or not before the validFrom of the new record are
 * considered (like {@link IDAOService#search(Object, Instant)}); records which ended earlier are history and never change.</p>
 */
public final class TemporalityJdbcHandler extends AbstractTemporalityHandler {
    private static final Logger log = LoggerFactory.getLogger(TemporalityJdbcHandler.class);
    private static final int MAX_IN_LIST = 1000;
    private static final int MAX_ATTEMPTS = 5;
    private static final int MAX_PAUSE_MILLIS = 50;
    private static final int DATA_KEY_INDEX = 4;
    private static final int SAME_START_INDEX = 5;
    private static final int VALID_TILL_INDEX = 6;
    private static final String WHEN = " WHEN ";
    private static final String THEN = " THEN ";
    private static final String AND = " AND ";
    private static final String EQUALS = " = ";
    private static final String GREATER = " > ";
    private static final String LESS = " < ";
    private static final String LESS_EQUAL = " <= ";
    private static final String COMMA = ", ";
    private static final String WHERE = " WHERE ";
    private static final String FROM = " FROM ";
    private static final String IS_NULL = " IS NULL";
    private static final String CLOSE = ")";
    private static final String INSERT_INTO = "INSERT INTO ";
    private static final String VALUES = ") VALUES (";
    private final DataSource dataSource;
    private final Supplier<Instant> maxValidTillSupplier;
    private final int queryTimeoutSeconds;
    private final Map<TemporalityJdbcMapping, TemporalityJdbcColumns> columnsByMapping;
    private volatile TemporalityJdbcDialect detectedDialect;


    /**
     * Constructor, without query timeout.
     *
     * @param dataSource the data source
     * @param maxValidTillSupplier supplies the canonical maximum validTill; it should be the one of the in-memory handler
     * @throws IllegalArgumentException if dataSource or maxValidTillSupplier is null
     */
    public TemporalityJdbcHandler(DataSource dataSource, Supplier<Instant> maxValidTillSupplier) {
        this(dataSource, maxValidTillSupplier, null);
    }


    /**
     * Constructor
     *
     * @param dataSource the data source
     * @param maxValidTillSupplier supplies the canonical maximum validTill; it should be the one of the in-memory handler
     * @param queryTimeout the maximum time a statement may take, including the wait for a lock (rounded up to seconds);
     *     null for no timeout
     * @throws IllegalArgumentException if dataSource or maxValidTillSupplier is null, or queryTimeout is zero or negative
     */
    public TemporalityJdbcHandler(DataSource dataSource, Supplier<Instant> maxValidTillSupplier, Duration queryTimeout) {
        if (dataSource == null) {
            throw new IllegalArgumentException("dataSource must not be null");
        }
        if (maxValidTillSupplier == null) {
            throw new IllegalArgumentException("maxValidTillSupplier must not be null");
        }
        this.dataSource = dataSource;
        this.maxValidTillSupplier = maxValidTillSupplier;
        this.queryTimeoutSeconds = SqlStatement.toTimeoutSeconds(queryTimeout);
        this.columnsByMapping = new ConcurrentHashMap<>();
    }


    /**
     * @see com.github.toolarium.temporality.handler.ITemporalityHandler#writeTemporalityRecord(com.github.toolarium.temporality.handler.ITemporalityRecord, com.github.toolarium.temporality.handler.IDAOService)
     */
    @Override
    public <R extends ITemporalityRecord<R, K, D>, K, D> int writeTemporalityRecord(R record, IDAOService<R> daoService) {
        validate(record, daoService);
        TemporalityJdbcMapping mapping = TemporalityJdbcMapping.of(record.getClass());
        if (daoService instanceof AbstractJdbcDaoService) {
            mapping = mapping.withTableName(((AbstractJdbcDaoService<?>) daoService).getTableName());
        }

        // truncate to the precision of the columns, cap validTill, then check the interval (like the in-memory handler)
        final TemporalUnit precision = mapping.getTimestampPrecision();
        final Instant localMax = TemporalityJdbcMapping.limit(maxValidTillSupplier.get()).truncatedTo(precision);
        R effectiveRecord = record.clone();
        effectiveRecord.setValidFrom(record.getValidFrom().truncatedTo(precision));
        Instant validTill = record.getValidTill().truncatedTo(precision);
        if (validTill.isAfter(localMax)) {
            validTill = localMax;
        }
        effectiveRecord.setValidTill(validTill);
        if (!effectiveRecord.getValidFrom().isBefore(effectiveRecord.getValidTill())) {
            throw new IllegalArgumentException("validFrom must be before validTill");
        }
        if (log.isDebugEnabled()) {
            log.debug("Write temporality record: {}", toString(effectiveRecord));
        }

        boolean written = false;
        try (Connection connection = dataSource.getConnection()) {
            if (!connection.getAutoCommit()) {
                return writeInJoinedTransaction(connection, mapping, effectiveRecord, localMax);
            }
            int result = repeatInOwnTransaction(connection, mapping, effectiveRecord, localMax);
            written = true;
            return result;
        } catch (SQLException e) {
            // the table may have changed: read the column types again on the next write
            columnsByMapping.remove(mapping);
            if (log.isDebugEnabled()) {
                log.debug("Could not write: {}\n-> {}", toString(effectiveRecord), e.getMessage(), e);
            }
            if (written) {
                throw new TemporalityDatabaseException("The temporality record is written, but the connection could not be closed: " + e.getMessage(), false, e);
            }
            throw new TemporalityDatabaseException("Could not write the temporality record: " + e.getMessage(), TemporalityJdbcDialect.isTemporary(detectedDialect, e), e);
        }
    }


    /**
     * Write the record in the transaction of the caller. If the write fails, its changes are undone with a savepoint, so the
     * caller can not commit a partial change. An error of the undo is added as suppressed to the original error.
     *
     * @param connection the connection, not in auto-commit mode
     * @param mapping the mapping
     * @param record the record, truncated and capped
     * @param maxValidTill the maximum validTill
     * @return the number of written and deleted records
     * @throws SQLException in case of an error
     */
    private int writeInJoinedTransaction(Connection connection, TemporalityJdbcMapping mapping, ITemporalityRecord<?, ?, ?> record, Instant maxValidTill) throws SQLException {
        final boolean distributed = isDistributed(connection);
        Savepoint savepoint = null;
        if (!distributed) {
            savepoint = createSavepoint(connection);
        }
        int result;
        try {
            result = write(connection, mapping, record, maxValidTill, distributed);
        } catch (SQLException | RuntimeException | Error e) {
            if (savepoint != null) {
                try {
                    connection.rollback(savepoint);
                } catch (SQLException | RuntimeException rollbackException) {
                    e.addSuppressed(rollbackException);
                }
            }
            throw e;
        }
        releaseSavepoint(connection, savepoint);
        return result;
    }


    /**
     * Tells whether the connection takes part in a distributed transaction on SQL Server. There already the attempt to
     * create a savepoint, like any other error, ends the whole distributed transaction; other databases only reject it.
     *
     * @param connection the connection
     * @return true in a distributed transaction on SQL Server; always false on other databases, and if the database user has
     *     not the permission VIEW SERVER STATE
     * @throws SQLException in case of an error
     */
    private boolean isDistributed(Connection connection) throws SQLException {
        if (!TemporalityJdbcDialect.SQL_SERVER.equals(getDialect(connection))) {
            return false;
        }

        // only a distributed transaction has a unit of work; without the permission to read it, the answer is false (reading it
        // anyway would be an error, which ends a distributed transaction)
        SqlStatement statement = new SqlStatement().append("IF HAS_PERMS_BY_NAME(NULL, NULL, 'VIEW SERVER STATE') = 1 OR HAS_PERMS_BY_NAME(NULL, NULL, 'VIEW SERVER PERFORMANCE STATE') = 1 ")
                .append("SELECT COUNT(*) FROM sys.dm_tran_active_transactions WHERE transaction_id = CURRENT_TRANSACTION_ID() AND transaction_uow IS NOT NULL ELSE SELECT 0");
        try (PreparedStatement preparedStatement = prepare(connection, statement); ResultSet resultSet = preparedStatement.executeQuery()) {
            return resultSet.next() && resultSet.getInt(1) > 0;
        }
    }


    /**
     * Create a savepoint in the transaction of the caller.
     *
     * @param connection the connection
     * @return the savepoint, null if the connection does not support it (e.g. in a distributed transaction)
     */
    private Savepoint createSavepoint(Connection connection) {
        try {
            return connection.setSavepoint();
        } catch (SQLException e) {
            if (log.isDebugEnabled()) {
                log.debug("No savepoint available, the caller must roll back if the write fails: {}", e.getMessage(), e);
            }
            return null;
        }
    }


    /**
     * Release a savepoint, so a long transaction does not collect them. Some drivers do not support it (e.g. Oracle, SQL
     * Server); there the savepoint ends with the transaction.
     *
     * @param connection the connection
     * @param savepoint the savepoint, null if there is none
     */
    private void releaseSavepoint(Connection connection, Savepoint savepoint) {
        if (savepoint == null) {
            return;
        }
        try {
            connection.releaseSavepoint(savepoint);
        } catch (SQLException e) {
            if (log.isDebugEnabled()) {
                log.debug("Could not release the savepoint: {}", e.getMessage(), e);
            }
        }
    }


    /**
     * Write the record in an own transaction, and repeat it if the database ended it because of a deadlock. The failed
     * transaction is rolled back completely before, so repeating it is the same as writing the record a little later.
     *
     * @param connection the connection, in auto-commit mode
     * @param mapping the mapping
     * @param record the record, truncated and capped
     * @param maxValidTill the maximum validTill
     * @return the number of written and deleted records
     * @throws SQLException in case of an error, or if the last attempt ended in a deadlock, too
     */
    private int repeatInOwnTransaction(Connection connection, TemporalityJdbcMapping mapping, ITemporalityRecord<?, ?, ?> record, Instant maxValidTill) throws SQLException {
        int attempt = 1;
        while (true) {
            try {
                return writeInOwnTransaction(connection, mapping, record, maxValidTill);
            } catch (SQLException e) {
                // suppressed: the rollback or the restore of the connection failed, so it can not be used again
                if (attempt >= MAX_ATTEMPTS || e.getSuppressed().length > 0 || !getDialect(connection).isRepeatable(e)) {
                    throw e;
                }
                if (log.isDebugEnabled()) {
                    log.debug("Repeat the write after a deadlock (attempt {} of {}): {}", attempt, MAX_ATTEMPTS, e.getMessage(), e);
                }
                try {
                    // a random pause, so the same writes do not meet again
                    Thread.sleep(ThreadLocalRandom.current().nextInt(MAX_PAUSE_MILLIS * attempt));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
                attempt++;
            }
        }
    }


    /**
     * Write the record in an own transaction: commit it, or roll it back in case of an error. The auto-commit mode and the
     * isolation level are restored at the end.
     *
     * @param connection the connection, in auto-commit mode
     * @param mapping the mapping
     * @param record the record, truncated and capped
     * @param maxValidTill the maximum validTill
     * @return the number of written and deleted records
     * @throws SQLException in case of an error
     * @throws TemporalityDatabaseException if the record is written, but the connection could not be restored
     */
    private int writeInOwnTransaction(Connection connection, TemporalityJdbcMapping mapping, ITemporalityRecord<?, ?, ?> record, Instant maxValidTill) throws SQLException {
        // A write which waited for the lock row must see the records committed in the meantime, not an older snapshot. On
        // MySQL and MariaDB it also avoids gap locks, on which writes of different data keys would deadlock. Without a lock
        // table the isolation level stays: there the gap locks prevent that two first writes of the same data key overlap.
        int isolation = Connection.TRANSACTION_READ_COMMITTED;
        if (usesLockTable(mapping, mapping.getDataKeyValues(record.getDataKey()))) {
            isolation = connection.getTransactionIsolation();
        }
        final boolean changeIsolation = isolation != Connection.TRANSACTION_READ_COMMITTED;
        if (changeIsolation) {
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        }

        int result;
        try {
            connection.setAutoCommit(false);
            result = write(connection, mapping, record, maxValidTill, false);
            connection.commit();
        } catch (SQLException | RuntimeException | Error e) {
            rollbackOwnTransaction(connection, e, changeIsolation, isolation);
            throw e;
        }
        try {
            restoreConnection(connection, changeIsolation, isolation);
        } catch (SQLException e) {
            // not as SQLException: the write is committed and must not be repeated
            throw new TemporalityDatabaseException("The temporality record is written, but the connection could not be restored: " + e.getMessage(), false, e);
        }
        return result;
    }


    /**
     * Roll back an own transaction and restore the connection. If the rollback fails, the connection is aborted: enabling
     * the auto-commit mode or closing the connection could commit the partial change. The errors are added as suppressed to
     * the original error.
     *
     * @param connection the connection
     * @param cause the original error
     * @param changedIsolation true if the isolation level was changed
     * @param isolation the original isolation level
     */
    private void rollbackOwnTransaction(Connection connection, Throwable cause, boolean changedIsolation, int isolation) {
        try {
            connection.rollback();
        } catch (SQLException | RuntimeException rollbackException) {
            cause.addSuppressed(rollbackException);
            try {
                connection.abort(Runnable::run);
            } catch (SQLException | RuntimeException abortException) {
                cause.addSuppressed(abortException);
            }
            return;
        }
        try {
            restoreConnection(connection, changedIsolation, isolation);
        } catch (SQLException | RuntimeException restoreException) {
            cause.addSuppressed(restoreException);
        }
    }


    /**
     * Restore the auto-commit mode and the isolation level after an own transaction.
     *
     * @param connection the connection, without an open transaction
     * @param changedIsolation true if the isolation level was changed
     * @param isolation the original isolation level
     * @throws SQLException in case of an error
     */
    private void restoreConnection(Connection connection, boolean changedIsolation, int isolation) throws SQLException {
        try {
            connection.setAutoCommit(true);
        } finally {
            if (changedIsolation) {
                connection.setTransactionIsolation(isolation);
            }
        }
    }


    /**
     * Write the record: lock, classify the stored records, apply the changes.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param record the record, truncated and capped
     * @param maxValidTill the maximum validTill
     * @param distributed true in a distributed transaction on SQL Server, see {@link #isDistributed(Connection)}
     * @return the number of written and deleted records
     * @throws SQLException in case of an error
     */
    private int write(Connection connection, TemporalityJdbcMapping mapping, ITemporalityRecord<?, ?, ?> record, Instant maxValidTill, boolean distributed) throws SQLException {
        final TemporalityJdbcColumns payloadColumns = getColumns(connection, mapping);
        final List<Object> dataKeyValues = mapping.getDataKeyValues(record.getDataKey());
        final TemporalityJdbcDialect currentDialect = getDialect(connection);
        lock(connection, mapping, currentDialect, payloadColumns, dataKeyValues, distributed);
        Map<RowAction, List<Object>> actions = new EnumMap<>(RowAction.class);
        for (RowAction action : RowAction.values()) {
            actions.put(action, new ArrayList<>());
        }
        List<Object> capped = new ArrayList<>();
        classify(connection, mapping, currentDialect, payloadColumns, record, dataKeyValues, maxValidTill, actions, capped);

        final Object validFrom = mapping.toJdbcTimestamp(record.getValidFrom());
        final Object validTill = mapping.toJdbcTimestamp(record.getValidTill());

        // the order matters: the rests copy the capped validTill before the record is ended
        int result = delete(connection, mapping, actions.get(RowAction.OUT_OF_RANGE));
        result += update(connection, mapping, mapping.getValidTillColumn(), mapping.toJdbcTimestamp(maxValidTill), capped);
        result += insertRemainders(connection, mapping, concat(actions.get(RowAction.SPLIT), actions.get(RowAction.REPLACE_AND_SPLIT)), validTill);
        result += update(connection, mapping, mapping.getValidTillColumn(), validFrom, concat(actions.get(RowAction.END_AT_START), actions.get(RowAction.SPLIT)));
        result += delete(connection, mapping, actions.get(RowAction.DELETE));
        result += update(connection, mapping, mapping.getValidFromColumn(), validTill, actions.get(RowAction.START_AT_END));
        result += overwrite(connection, mapping, payloadColumns, record, concat(actions.get(RowAction.REPLACE), actions.get(RowAction.REPLACE_AND_SPLIT)));
        result += overwrite(connection, mapping, payloadColumns, record, actions.get(RowAction.REPLACE_AS_UPDATE));

        // the new record is not written if a stored record is identical or was replaced by it
        boolean ignore = !actions.get(RowAction.IDENTICAL).isEmpty() || !actions.get(RowAction.REPLACE).isEmpty()
                         || !actions.get(RowAction.REPLACE_AND_SPLIT).isEmpty() || !actions.get(RowAction.REPLACE_AS_UPDATE).isEmpty();
        if (!ignore) {
            result += writeRecord(connection, mapping, payloadColumns, record);
        }

        return result;
    }


    /**
     * Get the payload columns of the table of a mapping; they are read once and checked that they can be compared exactly.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @return the payload columns
     * @throws IllegalStateException if a payload column has a type which the database can not compare exactly
     * @throws SQLException in case of an error
     */
    private TemporalityJdbcColumns getColumns(Connection connection, TemporalityJdbcMapping mapping) throws SQLException {
        TemporalityJdbcColumns result = columnsByMapping.get(mapping);
        if (result == null) {
            result = TemporalityJdbcColumns.read(connection, mapping, mapping.getTableName(), queryTimeoutSeconds);
            result.checkComparable();
            columnsByMapping.put(mapping, result);
        }
        return result;
    }


    /**
     * Get the dialect of the database, detected once from the first connection.
     *
     * @param connection the connection
     * @return the dialect
     * @throws SQLException in case of an error
     */
    private TemporalityJdbcDialect getDialect(Connection connection) throws SQLException {
        TemporalityJdbcDialect result = detectedDialect;
        if (result == null) {
            result = TemporalityJdbcDialect.detect(connection);
            detectedDialect = result;
        }
        return result;
    }


    /**
     * Tells whether a data key is locked with the lock table: if there is one and the data key is not null.
     *
     * @param mapping the mapping
     * @param dataKeyValues the data key values
     * @return true if the lock table is used
     */
    private boolean usesLockTable(TemporalityJdbcMapping mapping, List<Object> dataKeyValues) {
        return mapping.getLockTableName() != null && !dataKeyValues.contains(null);
    }


    /**
     * Lock the data key until the end of the transaction. With a lock table the row of the data key in the lock table is
     * locked; it is inserted if it is missing, so also the first write of a new data key is locked. On MySQL and MariaDB
     * it is always inserted first (an existing row is locked by the insert), because a locking read of a missing row takes
     * a gap lock, and two first writes would then deadlock on their inserts. Without a lock table (or with a null data key)
     * the stored records of the data key are locked. This does not serialize all writes: a write which waited for records
     * deleted by another write holds no lock afterwards.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param dialect the dialect
     * @param columns the columns of the record table
     * @param dataKeyValues the data key values
     * @param distributed true in a distributed transaction on SQL Server: the range of a missing row is locked, too, so the
     *     insert of the row is never rejected as duplicate; an error would end the distributed transaction
     * @throws SQLException in case of an error
     * @throws TemporalityDatabaseException if the row of the data key in the lock table can not be locked
     */
    private void lock(Connection connection, TemporalityJdbcMapping mapping, TemporalityJdbcDialect dialect, TemporalityJdbcColumns columns, List<Object> dataKeyValues, boolean distributed) throws SQLException {
        final String lockTable = mapping.getLockTableName();
        if (!usesLockTable(mapping, dataKeyValues)) {
            lockRows(connection, mapping, dialect, columns, mapping.getTableName(), dataKeyValues, true);
            return;
        }

        int lockedRows;
        SQLException duplicate = null;
        if (TemporalityJdbcDialect.MYSQL.equals(dialect)) {
            insertOrLockRow(connection, mapping, lockTable, dataKeyValues);
            lockedRows = lockRows(connection, mapping, dialect, columns, lockTable, dataKeyValues, distributed);
        } else {
            lockedRows = lockRows(connection, mapping, dialect, columns, lockTable, dataKeyValues, distributed);
            if (lockedRows == 0) {
                duplicate = insertLockRow(connection, mapping, dialect, lockTable, dataKeyValues, distributed);
                lockedRows = lockRows(connection, mapping, dialect, columns, lockTable, dataKeyValues, distributed);
            }
        }

        if (lockedRows == 0) {
            // the row of another write exists, but this transaction does not see it: with an isolation level stricter than READ
            // COMMITTED it works with outdated data, and a new transaction sees the row
            final boolean outdated = connection.getTransactionIsolation() > Connection.TRANSACTION_READ_COMMITTED;
            throw new TemporalityDatabaseException("Could not lock the data key in the lock table " + lockTable + ": its row is not visible to this transaction", outdated, duplicate);
        }

        if (!TemporalityJdbcDialect.MYSQL.equals(dialect)) {
            // A changed row lets the database reject a later write which works with outdated data (isolation level stricter than
            // READ COMMITTED), a lock alone does not. MySQL and MariaDB do not need it: their locking reads see the latest rows.
            final String dataKeyColumn = mapping.getDataKeyColumns().get(0);
            SqlStatement statement = new SqlStatement().append("UPDATE ").append(lockTable).append(" SET ").append(dataKeyColumn).append(EQUALS).append(dataKeyColumn);
            appendDataKeyCondition(statement, mapping, columns, dataKeyValues);
            executeUpdate(connection, statement);
        }
    }


    /**
     * Lock the rows of the data key in a table until the end of the transaction.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param dialect the dialect
     * @param columns the columns of the record table
     * @param tableName the record table or the lock table
     * @param dataKeyValues the data key values
     * @param lockRange true to lock also the range of the data key on SQL Server
     * @return the number of locked rows
     * @throws SQLException in case of an error
     */
    private int lockRows(Connection connection, TemporalityJdbcMapping mapping, TemporalityJdbcDialect dialect, TemporalityJdbcColumns columns, String tableName, List<Object> dataKeyValues, boolean lockRange)
            throws SQLException {
        SqlStatement statement = new SqlStatement().append("SELECT ").append(mapping.getDataKeyColumns().get(0)).append(FROM);
        appendLockedTable(statement, tableName, dialect, lockRange);
        appendDataKeyCondition(statement, mapping, columns, dataKeyValues);
        appendForUpdate(statement, dialect);

        int result = 0;
        try (PreparedStatement preparedStatement = prepare(connection, statement); ResultSet resultSet = preparedStatement.executeQuery()) {
            while (resultSet.next()) {
                // consume, the rows are locked
                resultSet.getObject(1);
                result++;
            }
        }
        return result;
    }


    /**
     * Insert the row of the data key into the lock table, or lock the existing row (MySQL and MariaDB). A plain insert would
     * take only a shared lock on an existing row: several waiting writes would get it together and then deadlock on the
     * exclusive lock. {@code ON DUPLICATE KEY UPDATE} takes the exclusive lock at once.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param lockTable the lock table
     * @param dataKeyValues the data key values
     * @throws SQLException in case of an error
     */
    private void insertOrLockRow(Connection connection, TemporalityJdbcMapping mapping, String lockTable, List<Object> dataKeyValues) throws SQLException {
        final String dataKeyColumn = mapping.getDataKeyColumns().get(0);
        executeUpdate(connection, new SqlStatement().append(INSERT_INTO).append(lockTable).append(" (").append(dataKeyColumn).append(VALUES).params(dataKeyValues)
                                                    .append(") ON DUPLICATE KEY UPDATE ").append(dataKeyColumn).append(EQUALS).append(dataKeyColumn));
    }


    /**
     * Insert the row of the data key into the lock table. If another write inserts it at the same time, the database
     * rejects the second insert as duplicate (after the first one committed); only this insert is undone, the row is locked
     * next.
     *
     * <p>It works without savepoints (e.g. in a distributed transaction): PostgreSQL, where an error aborts the whole
     * transaction, skips the duplicate without an error; the other databases undo only the failed statement.</p>
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param dialect the dialect
     * @param lockTable the lock table
     * @param dataKeyValues the data key values
     * @param distributed true in a distributed transaction on SQL Server: the insert is not rejected, no savepoint is used
     * @return the error of the insert if it was rejected as duplicate, otherwise null
     * @throws SQLException in case of any other error
     */
    private SQLException insertLockRow(Connection connection, TemporalityJdbcMapping mapping, TemporalityJdbcDialect dialect, String lockTable, List<Object> dataKeyValues, boolean distributed) throws SQLException {
        SqlStatement statement = new SqlStatement().append(INSERT_INTO).append(lockTable).append(" (").append(String.join(COMMA, mapping.getDataKeyColumns()))
                                                   .append(VALUES).params(dataKeyValues).append(CLOSE);
        if (TemporalityJdbcDialect.POSTGRESQL.equals(dialect)) {
            executeUpdate(connection, statement.append(" ON CONFLICT DO NOTHING"));
            return null;
        }
        if (distributed) {
            executeUpdate(connection, statement);
            return null;
        }

        final Savepoint savepoint = createSavepoint(connection);
        try {
            executeUpdate(connection, statement);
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
            }
            return e;
        }
    }


    /**
     * Decide per stored record of the data key what to do with it. Only the primary key, the validity and the action
     * are read, not the records. The conditions are the ones of the in-memory temporality handler. It is a locking read:
     * it reads the latest committed rows also in a transaction with an older snapshot (e.g. REPEATABLE READ on MySQL).
     * Rows whose data key is equal only for the database (e.g. trailing spaces on SQL Server and MySQL) are ignored, like
     * the in-memory temporality handler does.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param dialect the dialect
     * @param payloadColumns the payload columns
     * @param record the record
     * @param dataKeyValues the data key values
     * @param maxValidTill the maximum validTill
     * @param actions the primary keys by action, filled by this method
     * @param capped the primary keys of the records whose validTill is capped to the maximum, filled by this method
     * @throws SQLException in case of an error
     */
    private void classify(Connection connection, TemporalityJdbcMapping mapping, TemporalityJdbcDialect dialect, TemporalityJdbcColumns payloadColumns, ITemporalityRecord<?, ?, ?> record, List<Object> dataKeyValues, Instant maxValidTill,
            Map<RowAction, List<Object>> actions, List<Object> capped) throws SQLException {
        final Object max = mapping.toJdbcTimestamp(maxValidTill);
        final Object validFrom = mapping.toJdbcTimestamp(record.getValidFrom());
        final Object validTill = mapping.toJdbcTimestamp(record.getValidTill());
        final String fromColumn = mapping.getValidFromColumn();
        final String tillColumn = mapping.getValidTillColumn();
        final SqlStatement statement = new SqlStatement();

        statement.append("SELECT ").append(mapping.getPrimaryKeyColumn())
                 .append(", CASE WHEN ").append(tillColumn).append(IS_NULL).append(" OR ").append(tillColumn).append(GREATER).param(max).append(" THEN 1 ELSE 0 END, CASE");

        // validFrom at or after the maximum validTill
        statement.append(WHEN).append(fromColumn).append(" >= ").param(max).append(THEN).append(literal(RowAction.OUT_OF_RANGE));

        // starting earlier (Case B, F, D)
        statement.append(WHEN).append(fromColumn).append(" < ").param(validFrom).append(" THEN CASE WHEN ");
        appendEffectiveValidTill(statement, mapping, maxValidTill, LESS_EQUAL, record.getValidFrom()).append(THEN).append(literal(RowAction.KEEP)).append(WHEN);
        appendEffectiveValidTill(statement, mapping, maxValidTill, GREATER, record.getValidTill()).append(THEN).append(literal(RowAction.SPLIT)).append(" ELSE ").append(literal(RowAction.END_AT_START)).append(" END");

        // part of the new record (Case G)
        statement.append(WHEN);
        appendEffectiveValidTill(statement, mapping, maxValidTill, LESS, record.getValidTill()).append(" OR (").append(fromColumn).append(GREATER).param(validFrom).append(AND);
        appendEffectiveValidTill(statement, mapping, maxValidTill, LESS_EQUAL, record.getValidTill()).append(CLOSE).append(THEN).append(literal(RowAction.DELETE));

        // starting at or after the end of the new record (Case C)
        statement.append(WHEN).append(fromColumn).append(" >= ").param(validTill).append(THEN).append(literal(RowAction.KEEP));

        // identical (Case A)
        statement.append(WHEN).append(fromColumn).append(EQUALS).param(validFrom).append(AND);
        appendEffectiveValidTill(statement, mapping, maxValidTill, EQUALS, record.getValidTill());
        payloadColumns.appendEquals(statement, mapping.getPayloadValues(record));
        statement.append(THEN).append(literal(RowAction.IDENTICAL));

        // same start, and same primary key if the new record has one (Case H); like the in-memory handler not for a null data key
        if (!dataKeyValues.contains(null)) {
            statement.append(WHEN).append(fromColumn).append(EQUALS).param(validFrom);
            if (record.getPrimaryKey() != null) {
                statement.append(AND).append(mapping.getPrimaryKeyColumn()).append(EQUALS).param(record.getPrimaryKey());
            }
            statement.append(" THEN CASE WHEN ");
            appendEffectiveValidTill(statement, mapping, maxValidTill, GREATER, record.getValidTill()).append(THEN).append(literal(RowAction.REPLACE_AND_SPLIT)).append(" ELSE ").append(literal(RowAction.REPLACE)).append(" END");
        }

        // same end (Case E1), otherwise starting inside and ending after the new record (Case E)
        statement.append(WHEN);
        appendEffectiveValidTill(statement, mapping, maxValidTill, EQUALS, record.getValidTill()).append(THEN).append(literal(RowAction.REPLACE_AS_UPDATE)).append(" ELSE ").append(literal(RowAction.START_AT_END)).append(" END");
        statement.append(COMMA).append(mapping.getDataKeyColumns().get(0));
        statement.append(", CASE WHEN ").append(fromColumn).append(EQUALS).param(validFrom).append(" THEN 1 ELSE 0 END, ").append(tillColumn);

        statement.append(FROM);
        appendLockedTable(statement, mapping.getTableName(), dialect, !usesLockTable(mapping, dataKeyValues));
        appendDataKeyCondition(statement, mapping, payloadColumns, dataKeyValues);
        if (TemporalityJdbcDialect.MYSQL.equals(dialect)) {
            // same condition, but not as index range: a locking range read also waits for the first row after the range, which
            // belongs to the next data key
            statement.append(" AND CASE WHEN ").append(tillColumn).append(LESS).param(validFrom).append(" THEN 0 ELSE 1 END = 1");
        } else {
            statement.append(AND).append("(").append(tillColumn).append(IS_NULL).append(" OR ").append(tillColumn).append(" >= ").param(validFrom).append(CLOSE);
        }
        appendForUpdate(statement, dialect);

        final List<SameStartRow> sameStartRows = new ArrayList<>();
        try (PreparedStatement preparedStatement = prepare(connection, statement); ResultSet resultSet = preparedStatement.executeQuery()) {
            final ResultSetMetaData metaData = resultSet.getMetaData();
            final int dataKeyType = metaData.getColumnType(DATA_KEY_INDEX);
            final String dataKeyTypeName = metaData.getColumnTypeName(DATA_KEY_INDEX);
            while (resultSet.next()) {
                Object primaryKey = resultSet.getObject(1);
                RowAction action = RowAction.valueOf(resultSet.getString(3).trim());
                if (!TemporalityJdbcColumns.isSameValue(record.getDataKey(), resultSet, DATA_KEY_INDEX, dataKeyType, dataKeyTypeName)) {
                    // the database compares less exactly than Java: never touch records of another data key
                    continue;
                }
                if (!RowAction.OUT_OF_RANGE.equals(action) && resultSet.getInt(2) == 1) {
                    capped.add(primaryKey);
                }
                if (resultSet.getInt(SAME_START_INDEX) == 1 && !RowAction.OUT_OF_RANGE.equals(action) && !RowAction.DELETE.equals(action)) {
                    // starts with the new record and ends with or after it
                    OffsetDateTime storedValidTill = resultSet.getObject(VALID_TILL_INDEX, OffsetDateTime.class);
                    Instant effectiveValidTill = maxValidTill;
                    if (storedValidTill != null && storedValidTill.toInstant().isBefore(maxValidTill)) {
                        effectiveValidTill = storedValidTill.toInstant();
                    }
                    sameStartRows.add(new SameStartRow(primaryKey, action, effectiveValidTill));
                } else {
                    actions.get(action).add(primaryKey);
                }
            }
        }
        resolveSameStart(sameStartRows, record, actions);

        if (log.isDebugEnabled()) {
            log.debug("Actions: {}, capped: {}", actions, capped);
        }
    }


    /**
     * Resolve stored records which already overlap: several records start with the new record and end with or after it.
     * Without this, each of them would be replaced by the new record. At most two of them stay: the one which is identical to the
     * new record or has its primary key becomes the new record, and the one which ends last keeps its rest after the new
     * record; the others are deleted (like the in-memory temporality handler does).
     *
     * @param rows the rows which start with the new record and end with or after it
     * @param record the new record
     * @param actions the primary keys by action, extended by this method
     */
    private void resolveSameStart(List<SameStartRow> rows, ITemporalityRecord<?, ?, ?> record, Map<RowAction, List<Object>> actions) {
        // if several end last, the one with the lowest primary key counts
        rows.sort((first, second) -> comparePrimaryKeys(first.primaryKey, second.primaryKey));
        SameStartRow last = null;
        SameStartRow identical = null;
        SameStartRow samePrimaryKey = null;
        for (SameStartRow row : rows) {
            if (last == null || row.validTill.isAfter(last.validTill)) {
                last = row;
            }
            if (identical == null && RowAction.IDENTICAL.equals(row.action)) {
                identical = row;
            }
            if (record.getPrimaryKey() != null && (RowAction.REPLACE.equals(row.action) || RowAction.REPLACE_AND_SPLIT.equals(row.action))) {
                samePrimaryKey = row;
            }
        }
        SameStartRow current = identical;
        if (current == null) {
            current = samePrimaryKey;
        }
        if (current != null && !last.validTill.isAfter(current.validTill)) {
            last = current;
        }

        for (SameStartRow row : rows) {
            RowAction action = RowAction.DELETE;
            if (row == last && (current == null || current == last)) {
                action = row.action; // like a single record
            } else if (row == last) {
                action = RowAction.START_AT_END;
            } else if (row == identical) {
                action = RowAction.IDENTICAL;
            } else if (row == current) {
                action = RowAction.REPLACE;
            }
            actions.get(action).add(row.primaryKey);
        }
    }


    /**
     * Delete records.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param primaryKeys the primary keys
     * @return the number of deleted records
     * @throws SQLException in case of an error
     */
    private int delete(Connection connection, TemporalityJdbcMapping mapping, List<Object> primaryKeys) throws SQLException {
        return executeForPrimaryKeys(connection, mapping, () -> new SqlStatement().append("DELETE FROM ").append(mapping.getTableName()), primaryKeys);
    }


    /**
     * Update one temporal column of records.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param column the column
     * @param value the new value
     * @param primaryKeys the primary keys
     * @return the number of updated records
     * @throws SQLException in case of an error
     */
    private int update(Connection connection, TemporalityJdbcMapping mapping, String column, Object value, List<Object> primaryKeys) throws SQLException {
        return executeForPrimaryKeys(connection, mapping, () -> new SqlStatement().append("UPDATE ").append(mapping.getTableName()).append(" SET ").append(column).append(EQUALS).param(value), primaryKeys);
    }


    /**
     * Overwrite records with the payload and validity of the new record.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param payloadColumns the payload columns
     * @param record the new record
     * @param primaryKeys the primary keys
     * @return the number of updated records
     * @throws SQLException in case of an error
     */
    private int overwrite(Connection connection, TemporalityJdbcMapping mapping, TemporalityJdbcColumns payloadColumns, ITemporalityRecord<?, ?, ?> record, List<Object> primaryKeys) throws SQLException {
        return executeForPrimaryKeys(connection, mapping, () -> {
            SqlStatement statement = new SqlStatement().append("UPDATE ").append(mapping.getTableName()).append(" SET ");
            appendAssignments(statement, mapping, payloadColumns, record);
            return statement;
        }, primaryKeys);
    }


    /**
     * Insert the remainders of records: a copy of each record, starting at the end of the new record.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param primaryKeys the primary keys of the records to copy
     * @param validFrom the validFrom of the remainders (the validTill of the new record)
     * @return the number of inserted records
     * @throws SQLException in case of an error
     */
    private int insertRemainders(Connection connection, TemporalityJdbcMapping mapping, List<Object> primaryKeys, Object validFrom) throws SQLException {
        int result = 0;
        for (Object primaryKey : primaryKeys) {
            List<String> copiedColumns = new ArrayList<>(mapping.getDataKeyColumns());
            copiedColumns.addAll(mapping.getPayloadColumns());
            String columns = String.join(COMMA, copiedColumns);
            SqlStatement statement = new SqlStatement().append(INSERT_INTO).append(mapping.getTableName())
                    .append(" (").append(columns).append(COMMA).append(mapping.getValidFromColumn()).append(COMMA).append(mapping.getValidTillColumn())
                    .append(") SELECT ").append(columns).append(COMMA).param(validFrom).append(COMMA).append(mapping.getValidTillColumn())
                    .append(FROM).append(mapping.getTableName()).append(WHERE).append(mapping.getPrimaryKeyColumn()).append(EQUALS).param(primaryKey);
            result += executeUpdate(connection, statement);
        }
        return result;
    }


    /**
     * Write the new record: insert it as a new row, without its primary key. The primary key of a record is only used for
     * the stored record it replaces (Case H, E1); otherwise it would overwrite the row with this primary key, e.g. a record
     * ended just before, a history record or a record of another data key.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param payloadColumns the payload columns
     * @param record the new record
     * @return the number of written records
     * @throws SQLException in case of an error
     */
    private int writeRecord(Connection connection, TemporalityJdbcMapping mapping, TemporalityJdbcColumns payloadColumns, ITemporalityRecord<?, ?, ?> record) throws SQLException {
        List<String> columns = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        columns.addAll(mapping.getDataKeyColumns());
        values.addAll(mapping.getDataKeyValues(record.getDataKey()));
        columns.addAll(mapping.getPayloadColumns());
        values.addAll(payloadColumns.toBindValues(mapping.getPayloadValues(record)));
        columns.add(mapping.getValidFromColumn());
        values.add(mapping.toJdbcTimestamp(record.getValidFrom()));
        columns.add(mapping.getValidTillColumn());
        values.add(mapping.toJdbcTimestamp(record.getValidTill()));
        executeUpdate(connection, new SqlStatement().append(INSERT_INTO).append(mapping.getTableName()).append(" (").append(String.join(COMMA, columns)).append(VALUES).params(values).append(CLOSE));
        return 1;
    }


    /**
     * Execute a statement for primary keys, in chunks of at most {@value #MAX_IN_LIST} primary keys.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param statementSupplier creates the statement without its where clause
     * @param primaryKeys the primary keys
     * @return the number of changed records
     * @throws SQLException in case of an error
     */
    private int executeForPrimaryKeys(Connection connection, TemporalityJdbcMapping mapping, Supplier<SqlStatement> statementSupplier, List<Object> primaryKeys)
            throws SQLException {
        int result = 0;
        for (int start = 0; start < primaryKeys.size(); start += MAX_IN_LIST) {
            List<Object> chunk = primaryKeys.subList(start, Math.min(start + MAX_IN_LIST, primaryKeys.size()));
            SqlStatement statement = statementSupplier.get().append(WHERE).append(mapping.getPrimaryKeyColumn()).append(" IN (").params(chunk).append(CLOSE);
            result += executeUpdate(connection, statement);
        }
        return result;
    }


    /**
     * Execute an update statement.
     *
     * @param connection the connection
     * @param statement the statement
     * @return the number of changed records
     * @throws SQLException in case of an error
     */
    private int executeUpdate(Connection connection, SqlStatement statement) throws SQLException {
        try (PreparedStatement preparedStatement = prepare(connection, statement)) {
            return preparedStatement.executeUpdate();
        }
    }


    /**
     * Prepare a statement and bind its parameters.
     *
     * @param connection the connection
     * @param statement the statement
     * @return the prepared statement
     * @throws SQLException in case of an error
     */
    private PreparedStatement prepare(Connection connection, SqlStatement statement) throws SQLException {
        if (log.isDebugEnabled()) {
            log.debug("Execute: {}", statement.getSql());
        }
        return statement.prepare(connection, queryTimeoutSeconds);
    }


    /**
     * Append the assignments of the payload and the validity of a record.
     *
     * @param statement the statement
     * @param mapping the mapping
     * @param payloadColumns the payload columns
     * @param record the record
     */
    private void appendAssignments(SqlStatement statement, TemporalityJdbcMapping mapping, TemporalityJdbcColumns payloadColumns, ITemporalityRecord<?, ?, ?> record) {
        List<String> columns = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        columns.addAll(mapping.getPayloadColumns());
        values.addAll(payloadColumns.toBindValues(mapping.getPayloadValues(record)));
        columns.add(mapping.getValidFromColumn());
        values.add(mapping.toJdbcTimestamp(record.getValidFrom()));
        columns.add(mapping.getValidTillColumn());
        values.add(mapping.toJdbcTimestamp(record.getValidTill()));

        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                statement.append(COMMA);
            }
            statement.append(columns.get(i)).append(EQUALS).param(values.get(i));
        }
    }


    /**
     * Append the table of a locking read; on SQL Server with the lock hint.
     *
     * @param statement the statement
     * @param tableName the table
     * @param dialect the dialect
     * @param lockRange true to lock also the range of the data key on SQL Server, so no row can be inserted; the range
     *     reaches up to the next data key, so it is only used if no lock table protects the data key, or for the lock table
     *     itself in a distributed transaction
     */
    private void appendLockedTable(SqlStatement statement, String tableName, TemporalityJdbcDialect dialect, boolean lockRange) {
        statement.append(tableName);
        if (TemporalityJdbcDialect.SQL_SERVER.equals(dialect)) {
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
     * @param dialect the dialect
     */
    private void appendForUpdate(SqlStatement statement, TemporalityJdbcDialect dialect) {
        if (!TemporalityJdbcDialect.SQL_SERVER.equals(dialect)) {
            statement.append(" FOR UPDATE");
            if (TemporalityJdbcDialect.ORACLE.equals(dialect) && queryTimeoutSeconds > 0) {
                statement.append(" WAIT " + queryTimeoutSeconds);
            }
        }
    }


    /**
     * Append the where clause of the data key; a null value is compared with {@code IS NULL}.
     *
     * @param statement the statement
     * @param mapping the mapping
     * @param columns the columns of the record table
     * @param dataKeyValues the data key values
     */
    private void appendDataKeyCondition(SqlStatement statement, TemporalityJdbcMapping mapping, TemporalityJdbcColumns columns, List<Object> dataKeyValues) {
        statement.append(WHERE);
        columns.appendDataKeyEquals(statement, mapping.getDataKeyColumns().get(0), dataKeyValues.get(0));
    }


    /**
     * Append a comparison of the effective validTill of a stored record with a value. The effective validTill is the
     * maximum if the validTill is {@code null} or after the maximum, otherwise the validTill. The comparison of the
     * maximum with the value is decided here, so the SQL compares only the column with parameters (a parameter as result
     * of a {@code CASE} would change the type of the comparison on some databases, e.g. to text on MySQL).
     *
     * @param statement the statement
     * @param mapping the mapping
     * @param maxValidTill the maximum validTill
     * @param operator the operator: {@link #LESS}, {@link #LESS_EQUAL}, {@link #EQUALS} or {@link #GREATER}
     * @param value the value
     * @return the statement
     */
    private SqlStatement appendEffectiveValidTill(SqlStatement statement, TemporalityJdbcMapping mapping, Instant maxValidTill, String operator, Instant value) {
        final String tillColumn = mapping.getValidTillColumn();
        final Object max = mapping.toJdbcTimestamp(maxValidTill);
        final int comparison = maxValidTill.compareTo(value);
        boolean maxMatches = comparison == 0 && (LESS_EQUAL.equals(operator) || EQUALS.equals(operator));
        if (comparison < 0) {
            maxMatches = LESS.equals(operator) || LESS_EQUAL.equals(operator);
        } else if (comparison > 0) {
            maxMatches = GREATER.equals(operator);
        }

        if (maxMatches) {
            // capped records match, others if their validTill matches
            return statement.append("(").append(tillColumn).append(IS_NULL).append(" OR ").append(tillColumn).append(GREATER).param(max)
                            .append(" OR ").append(tillColumn).append(operator).param(mapping.toJdbcTimestamp(value)).append(CLOSE);
        }

        // only records which are not capped and whose validTill matches
        return statement.append("(").append(tillColumn).append(LESS_EQUAL).param(max).append(AND).append(tillColumn).append(operator).param(mapping.toJdbcTimestamp(value)).append(CLOSE);
    }


    /**
     * Concatenate two lists.
     *
     * @param first the first list
     * @param second the second list
     * @return the concatenated list
     */
    private List<Object> concat(List<Object> first, List<Object> second) {
        List<Object> result = new ArrayList<>(first);
        result.addAll(second);
        return result;
    }


    /**
     * Get the SQL literal of an action.
     *
     * @param action the action
     * @return the SQL literal
     */
    private String literal(RowAction action) {
        return "'" + action.name() + "'";
    }


    /**
     * What to do with a stored record, decided by the classifying query. The cases are the ones of the in-memory
     * temporality handler.
     */
    private enum RowAction {
        /** validFrom at or after the maximum validTill: delete it. */
        OUT_OF_RANGE,

        /** Nothing to change: it ends before or starts after the new record (Case B, C). */
        KEEP,

        /** Identical to the new record: keep it, the new record is not written (Case A). */
        IDENTICAL,

        /** It ends at the start of the new record (Case D). */
        END_AT_START,

        /** It ends at the start of the new record, its rest after the new record is inserted as a copy (Case F). */
        SPLIT,

        /** It lies within the new record: delete it (Case G). */
        DELETE,

        /** It starts at the end of the new record (Case E). */
        START_AT_END,

        /** It is overwritten with the new record (Case H). */
        REPLACE,

        /** It is overwritten with the new record, its rest after the new record is inserted as a copy (Case H). */
        REPLACE_AND_SPLIT,

        /** It is overwritten with the new record, notified as update (Case E1). */
        REPLACE_AS_UPDATE;
    }


    /**
     * A stored record which starts with the new record and ends with or after it.
     */
    private static final class SameStartRow {
        private final Object primaryKey;
        private final RowAction action;
        private final Instant validTill;


        /**
         * Constructor
         *
         * @param primaryKey the primary key
         * @param action the action if it is the only one
         * @param validTill the validTill, capped to the maximum
         */
        SameStartRow(Object primaryKey, RowAction action, Instant validTill) {
            this.primaryKey = primaryKey;
            this.action = action;
            this.validTill = validTill;
        }
    }
}
