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
import com.github.toolarium.temporality.handler.jdbc.TemporalityLockTable;
import com.github.toolarium.temporality.handler.jdbc.TemporalityTable;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.TemporalUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.Iterator;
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
 * <p><b>Locking:</b> concurrent writes of the same data key never overlap: each write locks the row of its data key in the lock
 * table ({@link TemporalityLockTable}) until the end of its transaction. If a joined transaction works with outdated data
 * (isolation level stricter than READ COMMITTED), the write fails with a repeatable {@link TemporalityDatabaseException}.</p>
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
    private static final int MAX_CACHED_TABLES = 1000;
    private static final int MAX_ATTEMPTS = 5;
    private static final int MAX_PAUSE_MILLIS = 50;
    private static final int DATA_KEY_INDEX = 4;
    private static final int SAME_START_INDEX = 5;
    private static final int VALID_TILL_INDEX = 6;
    private static final String WHEN = " WHEN ";
    private static final String THEN = " THEN ";
    private static final String AND = " AND ";
    private static final String OR = " OR ";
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
    private final TemporalityJdbcLock dataKeyLock;
    private final Map<List<String>, TemporalityJdbcColumns> columnsByTable;
    private volatile TemporalityJdbcDialect detectedDialect;


    /**
     * Constructor, without query timeout and with the default lock table.
     *
     * @param dataSource the data source
     * @param maxValidTillSupplier supplies the canonical maximum validTill; it should be the one of the in-memory handler
     * @throws IllegalArgumentException if dataSource or maxValidTillSupplier is null
     * @throws IllegalStateException if the database is not supported
     * @throws TemporalityDatabaseException if the lock table is missing and can not be created
     */
    public TemporalityJdbcHandler(DataSource dataSource, Supplier<Instant> maxValidTillSupplier) {
        this(dataSource, maxValidTillSupplier, null);
    }


    /**
     * Constructor, with the default lock table.
     *
     * @param dataSource the data source
     * @param maxValidTillSupplier supplies the canonical maximum validTill; it should be the one of the in-memory handler
     * @param queryTimeout the maximum time a statement may take, including the wait for a lock (rounded up to seconds);
     *     null for no timeout
     * @throws IllegalArgumentException if dataSource or maxValidTillSupplier is null, or queryTimeout is zero or negative
     * @throws IllegalStateException if the database is not supported
     * @throws TemporalityDatabaseException if the lock table is missing and can not be created
     */
    public TemporalityJdbcHandler(DataSource dataSource, Supplier<Instant> maxValidTillSupplier, Duration queryTimeout) {
        this(dataSource, maxValidTillSupplier, queryTimeout, null);
    }


    /**
     * Constructor. It accesses the database: it checks that the lock table exists, and creates it if it is missing. It needs a
     * connection in another thread, so do not create a handler inside of a transaction or a static initializer.
     *
     * @param dataSource the data source
     * @param maxValidTillSupplier supplies the canonical maximum validTill; it should be the one of the in-memory handler
     * @param queryTimeout the maximum time a statement may take, including the wait for a lock (rounded up to seconds);
     *     null for no timeout
     * @param lockTable the settings of the lock table, null for the default
     * @throws IllegalArgumentException if dataSource or maxValidTillSupplier is null, or queryTimeout is zero or negative
     * @throws IllegalStateException if the database is not supported
     * @throws TemporalityDatabaseException if the lock table is missing and can not or must not be created, or if the check takes longer than a minute
     */
    public TemporalityJdbcHandler(DataSource dataSource, Supplier<Instant> maxValidTillSupplier, Duration queryTimeout, TemporalityLockTable lockTable) {
        if (dataSource == null) {
            throw new IllegalArgumentException("dataSource must not be null");
        }
        if (maxValidTillSupplier == null) {
            throw new IllegalArgumentException("maxValidTillSupplier must not be null");
        }
        this.dataSource = dataSource;
        this.maxValidTillSupplier = maxValidTillSupplier;
        this.queryTimeoutSeconds = SqlStatement.toTimeoutSeconds(queryTimeout);
        this.columnsByTable = new ConcurrentHashMap<>();
        TemporalityLockTable effectiveLockTable = lockTable;
        if (effectiveLockTable == null) {
            effectiveLockTable = new TemporalityLockTable();
        }
        this.dataKeyLock = new TemporalityJdbcLock(effectiveLockTable, queryTimeoutSeconds);
        this.dataKeyLock.initialize(dataSource);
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

        int result = 0;
        boolean connected = false;
        boolean joined = false;
        boolean written = false;
        try (Connection connection = dataSource.getConnection()) {
            connected = true;
            // first, because the classification of an error needs it
            getDialect(connection);
            joined = !connection.getAutoCommit();
            if (joined) {
                result = writeInJoinedTransaction(connection, mapping, effectiveRecord, localMax);
            } else {
                result = repeatInOwnTransaction(connection, mapping, effectiveRecord, localMax);
            }
            written = true;
        } catch (SQLException e) {
            if (written) {
                if (log.isDebugEnabled()) {
                    log.debug("The connection could not be closed: {}", e.getMessage(), e);
                }
                if (joined) {
                    // the changes are part of the transaction of the caller, and a broken connection still fails at its commit
                    return result;
                }
                throw new TemporalityDatabaseException("The temporality record is written, but the connection could not be closed: " + e.getMessage(), false, e);
            }
            final boolean temporary = TemporalityJdbcDialect.isTemporary(detectedDialect, e) || (!connected && TemporalityJdbcDialect.isConnectionTemporarilyMissing(detectedDialect, e));
            if (!temporary && connected && !TemporalityJdbcDialect.isConstraintViolation(e)) {
                // the table may have changed: read the column types again on the next write
                columnsByTable.remove(mapping.getTableKey());
            }
            if (log.isDebugEnabled()) {
                log.debug("Could not write: {}\n-> {}", toString(effectiveRecord), e.getMessage(), e);
            }
            throw new TemporalityDatabaseException("Could not write the temporality record: " + e.getMessage(), temporary, e);
        }
        return result;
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
    static Savepoint createSavepoint(Connection connection) {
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
    static void releaseSavepoint(Connection connection, Savepoint savepoint) {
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
     * @throws TemporalityDatabaseException if the record is written, but the connection could not be restored, or if the connection
     *         was lost during the commit
     */
    private int writeInOwnTransaction(Connection connection, TemporalityJdbcMapping mapping, ITemporalityRecord<?, ?, ?> record, Instant maxValidTill) throws SQLException {
        // A write which waited for the lock row must see the records committed in the meantime, not an older snapshot. On
        // MySQL and MariaDB it also avoids gap locks, on which writes of different data keys would deadlock.
        final int isolation = connection.getTransactionIsolation();
        final boolean changeIsolation = isolation != Connection.TRANSACTION_READ_COMMITTED;
        if (changeIsolation) {
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        }

        int result;
        boolean committing = false;
        try {
            connection.setAutoCommit(false);
            result = write(connection, mapping, record, maxValidTill, false);
            committing = true;
            connection.commit();
        } catch (SQLException | RuntimeException | Error e) {
            rollbackOwnTransaction(connection, e, changeIsolation, isolation);
            if (committing && e instanceof SQLException && TemporalityJdbcDialect.isConnectionLost((SQLException) e)) {
                // repeating it does no harm: if the record is stored, it is found as identical
                throw new TemporalityDatabaseException("The connection was lost during the commit, it is not known whether the temporality record is written. The write can be repeated: " + e.getMessage(), true, e);
            }
            throw e;
        }
        try {
            restoreConnection(connection, changeIsolation, isolation);
        } catch (SQLException | RuntimeException e) {
            // the connection must not go back to a pool with changed settings
            abort(connection, e);
            // not as SQLException: the write is committed and must not be repeated
            throw new TemporalityDatabaseException("The temporality record is written, but the connection could not be restored: " + e.getMessage(), false, e);
        }
        return result;
    }


    /**
     * Roll back an own transaction and restore the connection. If the rollback fails, the connection is aborted: enabling
     * the auto-commit mode or closing the connection could commit the partial change. It is also aborted if it can not be
     * restored, so a pool does not hand it out with changed settings. The errors are added as suppressed to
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
            abort(connection, cause);
            return;
        }
        try {
            restoreConnection(connection, changedIsolation, isolation);
        } catch (SQLException | RuntimeException restoreException) {
            cause.addSuppressed(restoreException);
            abort(connection, cause);
        }
    }


    /**
     * Abort a connection which can not be used any more.
     *
     * @param connection the connection
     * @param cause the original error; an error of the abort is added as suppressed
     */
    private void abort(Connection connection, Throwable cause) {
        try {
            connection.abort(Runnable::run);
        } catch (SQLException | RuntimeException abortException) {
            cause.addSuppressed(abortException);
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
        dataKeyLock.lock(connection, currentDialect, mapping.getTableName(), record.getDataKey(), distributed);
        Map<RowAction, List<Object>> actions = new EnumMap<>(RowAction.class);
        for (RowAction action : RowAction.values()) {
            actions.put(action, new ArrayList<>());
        }
        List<Object> capped = new ArrayList<>();
        final List<StoredRow> splitRows = classify(connection, mapping, currentDialect, payloadColumns, record, dataKeyValues, maxValidTill, actions, capped);

        final Object validFrom = toJdbcTimestamp(record.getValidFrom());
        final Object validTill = toJdbcTimestamp(record.getValidTill());

        // The order matters: the changes themselves never let two rows overlap or end at the same time, a constraint of the table could reject that.
        // A record is shortened before its rest is inserted, and overwritten only after its payload was copied into the rest.
        int result = delete(connection, mapping, actions.get(RowAction.OUT_OF_RANGE));
        result += update(connection, mapping, mapping.getValidTillColumn(), toJdbcTimestamp(maxValidTill), capped);
        result += delete(connection, mapping, actions.get(RowAction.DELETE));
        result += update(connection, mapping, mapping.getValidTillColumn(), validFrom, concat(actions.get(RowAction.END_AT_START), actions.get(RowAction.SPLIT)));
        result += update(connection, mapping, mapping.getValidFromColumn(), validTill, actions.get(RowAction.START_AT_END));
        // not counted: these records are overwritten below
        update(connection, mapping, mapping.getValidTillColumn(), validTill, actions.get(RowAction.REPLACE_AND_SPLIT));
        result += insertRemainders(connection, mapping, splitRows, validTill);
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
     * Get the payload columns of the table of a mapping; they are read at the first write and then again every ten
     * minutes, and checked that they can be compared exactly.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @return the payload columns
     * @throws IllegalStateException if a payload column has a type which the database can not compare exactly, or a validity column has a
     *         type which does not store an exact point in time
     * @throws SQLException in case of an error
     */
    private TemporalityJdbcColumns getColumns(Connection connection, TemporalityJdbcMapping mapping) throws SQLException {
        TemporalityJdbcColumns result = columnsByTable.get(mapping.getTableKey());
        if (result == null || result.isOutdated()) {
            result = TemporalityJdbcColumns.read(connection, mapping, mapping.getTableName(), queryTimeoutSeconds);
            result.checkComparable();
            putLimited(columnsByTable, mapping.getTableKey(), result, MAX_CACHED_TABLES);
        }
        return result;
    }


    /**
     * Put an entry into a cache. If the cache is full, other entries are removed for a new key until there is room, e.g. in an application
     * with a table per tenant; they are read again when they are needed.
     *
     * @param cache the cache
     * @param key the key
     * @param value the value
     * @param maxSize the maximum number of entries; simultaneous calls can exceed it by a few
     * @param <K> the key type
     * @param <V> the value type
     */
    static <K, V> void putLimited(Map<K, V> cache, K key, V value, int maxSize) {
        if (!cache.containsKey(key)) {
            Iterator<K> keys = cache.keySet().iterator();
            while (cache.size() >= maxSize && keys.hasNext()) {
                keys.next();
                keys.remove();
            }
        }
        cache.put(key, value);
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
     * @return the records which are split, with their validTill
     * @throws SQLException in case of an error
     */
    private List<StoredRow> classify(Connection connection, TemporalityJdbcMapping mapping, TemporalityJdbcDialect dialect, TemporalityJdbcColumns payloadColumns, ITemporalityRecord<?, ?, ?> record, List<Object> dataKeyValues, Instant maxValidTill,
            Map<RowAction, List<Object>> actions, List<Object> capped) throws SQLException {
        final Object max = toJdbcTimestamp(maxValidTill);
        final Object validFrom = toJdbcTimestamp(record.getValidFrom());
        final Object validTill = toJdbcTimestamp(record.getValidTill());
        final String fromColumn = mapping.getValidFromColumn();
        final String tillColumn = mapping.getValidTillColumn();
        final SqlStatement statement = new SqlStatement();

        statement.append("SELECT ").append(mapping.getPrimaryKeyColumn())
                 .append(", CASE WHEN ").append(tillColumn).append(IS_NULL).append(OR).append(tillColumn).append(GREATER).param(max).append(" THEN 1 ELSE 0 END, CASE");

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
        dialect.appendLockedTable(statement, mapping.getTableName(), false);
        appendDataKeyCondition(statement, mapping, payloadColumns, dataKeyValues);
        if (TemporalityJdbcDialect.MYSQL.equals(dialect)) {
            // same condition, but not as index range: a locking range read also waits for the first row after the range, which
            // belongs to the next data key
            statement.append(" AND CASE WHEN ").append(tillColumn).append(LESS).param(validFrom).append(" THEN 0 ELSE 1 END = 1");
        } else {
            statement.append(AND).append("(").append(tillColumn).append(IS_NULL).append(OR).append(tillColumn).append(" >= ").param(validFrom).append(CLOSE);
        }
        if (record.getValidTill().isBefore(maxValidTill)) {
            // Leave out the later records, except those which must be deleted or capped because of the maximum, and those which end
            // at or before the end of the new record (zero length). On MySQL not as index condition, see above.
            String end = CLOSE;
            if (TemporalityJdbcDialect.MYSQL.equals(dialect)) {
                statement.append(" AND CASE WHEN (");
                end = ") THEN 1 ELSE 0 END = 1";
            } else {
                statement.append(" AND (");
            }
            statement.append(fromColumn).append(LESS).param(validTill).append(OR).append(fromColumn).append(" >= ").param(max)
                     .append(OR).append(tillColumn).append(GREATER).param(max).append(OR).append(tillColumn).append(IS_NULL)
                     .append(OR).append(tillColumn).append(LESS_EQUAL).param(validTill).append(end);
        }
        dialect.appendForUpdate(statement, queryTimeoutSeconds);

        final List<StoredRow> sameStartRows = new ArrayList<>();
        final List<StoredRow> splitRows = new ArrayList<>();
        try (PreparedStatement preparedStatement = prepare(connection, statement); ResultSet resultSet = dialect.queryRecords(preparedStatement)) {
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
                final boolean sameStart = resultSet.getInt(SAME_START_INDEX) == 1;
                Instant effectiveValidTill = dialect.readTimestamp(resultSet, VALID_TILL_INDEX);
                if (effectiveValidTill == null || effectiveValidTill.isAfter(maxValidTill)) {
                    effectiveValidTill = maxValidTill;
                }
                StoredRow row = new StoredRow(primaryKey, action, effectiveValidTill);
                if (sameStart && !RowAction.OUT_OF_RANGE.equals(action) && !RowAction.DELETE.equals(action)) {
                    // starts with the new record and ends with or after it
                    sameStartRows.add(row);
                } else {
                    addAction(row, action, actions, splitRows);
                }
            }
        }
        resolveSameStart(sameStartRows, record, actions, splitRows);

        if (log.isDebugEnabled()) {
            log.debug("Actions: {}, capped: {}", actions, capped);
        }
        return splitRows;
    }


    /**
     * Add the action of a stored record.
     *
     * @param row the row
     * @param action the action
     * @param actions the primary keys by action, extended by this method
     * @param splitRows the records which are split, extended by this method
     */
    private void addAction(StoredRow row, RowAction action, Map<RowAction, List<Object>> actions, List<StoredRow> splitRows) {
        actions.get(action).add(row.primaryKey);
        if (RowAction.SPLIT.equals(action) || RowAction.REPLACE_AND_SPLIT.equals(action)) {
            splitRows.add(row);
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
     * @param splitRows the records which are split, extended by this method
     */
    private void resolveSameStart(List<StoredRow> rows, ITemporalityRecord<?, ?, ?> record, Map<RowAction, List<Object>> actions, List<StoredRow> splitRows) {
        // if several end last, the one with the lowest primary key counts
        rows.sort((first, second) -> comparePrimaryKeys(first.primaryKey, second.primaryKey));
        StoredRow last = null;
        StoredRow identical = null;
        StoredRow samePrimaryKey = null;
        for (StoredRow row : rows) {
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
        StoredRow current = identical;
        if (current == null) {
            current = samePrimaryKey;
        }
        if (current != null && !last.validTill.isAfter(current.validTill)) {
            last = current;
        }

        for (StoredRow row : rows) {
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
            addAction(row, action, actions, splitRows);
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
     * @param rows the records to copy, with their validTill before they were shortened
     * @param validFrom the validFrom of the remainders (the validTill of the new record)
     * @return the number of inserted records
     * @throws SQLException in case of an error
     */
    private int insertRemainders(Connection connection, TemporalityJdbcMapping mapping, List<StoredRow> rows, Object validFrom) throws SQLException {
        final TemporalityJdbcColumns tableColumns = getColumns(connection, mapping);
        int result = 0;
        for (StoredRow row : rows) {
            List<String> copiedColumns = new ArrayList<>(mapping.getDataKeyColumns());
            copiedColumns.addAll(mapping.getPayloadColumns());
            String columns = String.join(COMMA, copiedColumns);
            SqlStatement statement = new SqlStatement().append(INSERT_INTO).append(mapping.getTableName())
                    .append(" (").append(columns).append(COMMA).append(mapping.getValidFromColumn()).append(COMMA).append(mapping.getValidTillColumn())
                    .append(") SELECT ").append(columns).append(COMMA).param(validFrom).append(COMMA).param(toJdbcTimestamp(row.validTill))
                    .append(FROM).append(mapping.getTableName()).append(WHERE);
            tableColumns.appendPrimaryKeyEquals(statement, mapping.getPrimaryKeyColumn(), row.primaryKey);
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
        values.add(toJdbcTimestamp(record.getValidFrom()));
        columns.add(mapping.getValidTillColumn());
        values.add(toJdbcTimestamp(record.getValidTill()));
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
        final TemporalityJdbcColumns tableColumns = getColumns(connection, mapping);
        int result = 0;
        for (int start = 0; start < primaryKeys.size(); start += MAX_IN_LIST) {
            List<Object> chunk = primaryKeys.subList(start, Math.min(start + MAX_IN_LIST, primaryKeys.size()));
            SqlStatement statement = statementSupplier.get().append(WHERE);
            tableColumns.appendPrimaryKeyIn(statement, mapping.getPrimaryKeyColumn(), fillUp(chunk));
            result += executeUpdate(connection, statement);
        }
        return result;
    }


    /**
     * Repeat the last primary key until the number of primary keys is a power of two or the maximum, so the database gets only a
     * few different SQL texts and can reuse their execution plans.
     *
     * @param primaryKeys the primary keys, not empty
     * @return the primary keys
     */
    static List<Object> fillUp(List<Object> primaryKeys) {
        int size = 1;
        while (size < primaryKeys.size()) {
            size *= 2;
        }
        size = Math.min(size, MAX_IN_LIST);
        List<Object> result = new ArrayList<>(primaryKeys);
        while (result.size() < size) {
            result.add(primaryKeys.get(primaryKeys.size() - 1));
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
        values.add(toJdbcTimestamp(record.getValidFrom()));
        columns.add(mapping.getValidTillColumn());
        values.add(toJdbcTimestamp(record.getValidTill()));

        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                statement.append(COMMA);
            }
            statement.append(columns.get(i)).append(EQUALS).param(values.get(i));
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
        final Object max = toJdbcTimestamp(maxValidTill);
        final int comparison = maxValidTill.compareTo(value);
        boolean maxMatches = comparison == 0 && (LESS_EQUAL.equals(operator) || EQUALS.equals(operator));
        if (comparison < 0) {
            maxMatches = LESS.equals(operator) || LESS_EQUAL.equals(operator);
        } else if (comparison > 0) {
            maxMatches = GREATER.equals(operator);
        }

        if (maxMatches) {
            // capped records match, others if their validTill matches
            return statement.append("(").append(tillColumn).append(IS_NULL).append(OR).append(tillColumn).append(GREATER).param(max)
                            .append(OR).append(tillColumn).append(operator).param(toJdbcTimestamp(value)).append(CLOSE);
        }

        // only records which are not capped and whose validTill matches
        return statement.append("(").append(tillColumn).append(LESS_EQUAL).param(max).append(AND).append(tillColumn).append(operator).param(toJdbcTimestamp(value)).append(CLOSE);
    }


    /**
     * Convert an instant into the JDBC value of a validity column; the dialect is detected before.
     *
     * @param instant the instant
     * @return the JDBC value
     */
    private Object toJdbcTimestamp(Instant instant) {
        return detectedDialect.toJdbcTimestamp(instant);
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
     * A stored record of the data key.
     */
    private static final class StoredRow {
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
        StoredRow(Object primaryKey, RowAction action, Instant validTill) {
            this.primaryKey = primaryKey;
            this.action = action;
            this.validTill = validTill;
        }
    }
}
