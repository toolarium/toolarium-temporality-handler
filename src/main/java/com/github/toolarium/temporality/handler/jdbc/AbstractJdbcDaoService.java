/*
 * AbstractJdbcDaoService.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.jdbc;

import com.github.toolarium.temporality.handler.IDAOService;
import com.github.toolarium.temporality.handler.ITemporalityRecord;
import com.github.toolarium.temporality.handler.TemporalityActionType;
import com.github.toolarium.temporality.handler.impl.jdbc.SqlStatement;
import com.github.toolarium.temporality.handler.impl.jdbc.TemporalityJdbcColumns;
import com.github.toolarium.temporality.handler.impl.jdbc.TemporalityJdbcDialect;
import com.github.toolarium.temporality.handler.impl.jdbc.TemporalityJdbcMapping;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * A JDBC implementation of {@link IDAOService}: the SQL is generated from the {@link TemporalityTable} and
 * {@link TemporalityColumn} annotations of the record class. A subclass only creates a record from a row, see
 * {@link #toRecord(ResultSet)}.
 *
 * <p><b>Transactions:</b> each method gets a connection from the data source and closes it at the end. The temporality
 * normalizer and the in-memory temporality handler call several methods for one change; to save them together, the
 * caller runs them in a transaction, and the data source must hand out the connection of the current transaction (e.g.
 * a transaction-aware data source). With connections in auto-commit mode each method commits on its own. If
 * auto-commit is off and there is no transaction which the caller commits, a write is lost without an error.</p>
 *
 * <p><b>Records which are not stored:</b> if no row has the primary key of the record, {@code write} inserts the record with this
 * primary key. Only {@link TemporalityActionType#TERMINATE} fails with a repeatable {@link TemporalityDatabaseException}, so a record
 * deleted by another transaction does not come back.</p>
 *
 * <p><b>Errors:</b> a database error is thrown as {@link TemporalityDatabaseException}.</p>
 *
 * <p><b>Concurrency:</b> several threads can share one instance if the data source is thread-safe and the subclass keeps no
 * changeable state of its own. The DAO does not lock the stored records; the JDBC temporality handler does.</p>
 *
 * <p>A record without primary key is inserted and the database generates the primary key; it is not set on the record.</p>
 *
 * <p><b>Many records:</b> the temporality normalizer writes with {@link #write(TemporalityActionType, List)}, which does not call
 * the {@code write} of a single record. If a subclass overrides one of them, e.g. for an audit log, it must override both.</p>
 *
 * @param <R> the generic record type.
 */
public abstract class AbstractJdbcDaoService<R extends ITemporalityRecord<R, ?, ?>> implements IDAOService<R> {
    private static final Logger log = LoggerFactory.getLogger(AbstractJdbcDaoService.class);
    private static final String COMMA = ", ";
    private static final String EQUALS = " = ";
    private static final String WHERE = " WHERE ";
    private static final String WRITTEN = "written";
    private static final int DATA_KEY_INDEX = 2;
    private static final int MAX_BATCH_SIZE = 500;
    private final DataSource dataSource;
    private final TemporalityJdbcMapping mapping;
    private final String tableName;
    private final int queryTimeoutSeconds;
    private volatile TemporalityJdbcColumns payloadColumns;
    private volatile TemporalityJdbcDialect dialect;


    /**
     * Constructor
     *
     * @param dataSource the data source
     * @param recordClass the record class, annotated with {@link TemporalityTable}
     * @throws IllegalArgumentException if dataSource or recordClass is null, or the annotations of the
     *         record class are missing or not valid, see {@link TemporalityTable}
     */
    protected AbstractJdbcDaoService(DataSource dataSource, Class<R> recordClass) {
        this(dataSource, recordClass, null);
    }


    /**
     * Constructor
     *
     * @param dataSource the data source
     * @param recordClass the record class, annotated with {@link TemporalityTable}
     * @param tableName the table name, null for the one of the {@link TemporalityTable} annotation
     * @throws IllegalArgumentException if dataSource or recordClass is null, the annotations of the record
     *         class are missing or not valid (see {@link TemporalityTable}), or the table name is not a valid SQL name
     */
    protected AbstractJdbcDaoService(DataSource dataSource, Class<R> recordClass, String tableName) {
        this(dataSource, recordClass, tableName, null);
    }


    /**
     * Constructor
     *
     * @param dataSource the data source
     * @param recordClass the record class, annotated with {@link TemporalityTable}
     * @param tableName the table name, null for the one of the {@link TemporalityTable} annotation
     * @param queryTimeout the maximum time a statement of this DAO may take, including the wait for a lock (rounded up to
     *         seconds); null for no timeout. The JDBC temporality handler has its own query timeout
     * @throws IllegalArgumentException if dataSource or recordClass is null, the annotations of the record
     *         class are missing or not valid (see {@link TemporalityTable}), the table name is not a valid SQL name, or queryTimeout is zero or negative
     */
    protected AbstractJdbcDaoService(DataSource dataSource, Class<R> recordClass, String tableName, Duration queryTimeout) {
        if (dataSource == null) {
            throw new IllegalArgumentException("dataSource must not be null");
        }
        if (recordClass == null) {
            throw new IllegalArgumentException("recordClass must not be null");
        }
        this.dataSource = dataSource;
        this.mapping = TemporalityJdbcMapping.of(recordClass).withTableName(tableName);
        this.tableName = mapping.getTableName();
        this.queryTimeoutSeconds = SqlStatement.toTimeoutSeconds(queryTimeout);
    }


    /**
     * Get the table of this DAO. The JDBC temporality handler writes into this table when this DAO is passed to it.
     *
     * @return the table name
     */
    public final String getTableName() {
        return tableName;
    }


    /**
     * Update the record, or insert it if it has no primary key or its primary key is not stored.
     *
     * @throws TemporalityDatabaseException in case of a database error, or if a record to terminate is no longer stored
     * @throws IllegalArgumentException if temporalityActionType or record is null, or the data key is a time which is more precise than microseconds
     * @throws IllegalStateException if the database is not supported, or a validity column does not store an exact point in time
     * @see com.github.toolarium.temporality.handler.IDAOService#write(com.github.toolarium.temporality.handler.TemporalityActionType, java.lang.Object)
     */
    @Override
    public void write(TemporalityActionType temporalityActionType, R record) {
        checkNotNull("temporalityActionType", temporalityActionType);
        checkNotNull("record", record);
        TemporalityJdbcColumns.checkPrecision(record.getDataKey());
        boolean autoCommit = false;
        boolean written = false;
        try (Connection connection = openConnection()) {
            autoCommit = connection.getAutoCommit();
            writeRecord(connection, temporalityActionType, record, autoCommit);
            written = true;
        } catch (SQLException e) {
            if (written) {
                handleCloseError(WRITTEN, autoCommit, e);
                return;
            }
            throw toException("write", e);
        }
    }


    /**
     * Write several records with one connection, and records of the same kind in batches. The result is the same as with single writes. In
     * auto-commit mode an error can leave a part of the records stored; if one of them has no primary key, the error is then not
     * repeatable, because repeating could store it twice.
     *
     * @throws TemporalityDatabaseException in case of a database error, or if a record to terminate is no longer stored
     * @throws IllegalArgumentException if temporalityActionType, records or one of the records is null, or a data key is a time which is more precise than microseconds
     * @throws IllegalStateException if the database is not supported, or a validity column does not store an exact point in time
     * @see com.github.toolarium.temporality.handler.IDAOService#write(com.github.toolarium.temporality.handler.TemporalityActionType, java.util.List)
     */
    @Override
    public void write(TemporalityActionType temporalityActionType, List<R> records) {
        checkNotNull("temporalityActionType", temporalityActionType);
        checkNotNull("records", records);
        boolean insertOnce = false;
        for (R record : records) {
            checkNotNull("record", record);
            TemporalityJdbcColumns.checkPrecision(record.getDataKey());
            insertOnce = insertOnce || record.getPrimaryKey() == null;
        }
        if (records.isEmpty()) {
            return;
        }
        boolean autoCommit = false;
        boolean written = false;
        try (Connection connection = openConnection()) {
            autoCommit = connection.getAutoCommit();
            int index = 0;
            while (index < records.size()) {
                index = writeBatch(connection, temporalityActionType, records, index, autoCommit);
            }
            written = true;
        } catch (SQLException e) {
            if (written) {
                handleCloseError(WRITTEN, autoCommit, e);
                return;
            }
            throw toBatchException(toException("write", e), autoCommit && insertOnce && records.size() > 1);
        } catch (TemporalityDatabaseException e) {
            throw toBatchException(e, autoCommit && insertOnce && records.size() > 1);
        }
    }


    /**
     * Get the exception of a batch: it is not repeatable if repeating could store records twice.
     *
     * @param e the exception
     * @param partial true if a part of the records can be stored already, and one of them has no primary key
     * @return the exception
     */
    private TemporalityDatabaseException toBatchException(TemporalityDatabaseException e, boolean partial) {
        if (!partial || !e.isRepeatable()) {
            return e;
        }
        return new TemporalityDatabaseException(e.getMessage() + ". A part of the records can be stored already: read them before you repeat the write", false, e.getCause());
    }


    /**
     * Write the next records which have the same SQL statement in one batch.
     *
     * @param connection the connection
     * @param temporalityActionType the temporality action type
     * @param records all records
     * @param from the index of the next record
     * @param autoCommit true if the connection is in auto-commit mode
     * @return the index of the first record which is not written yet
     * @throws SQLException in case of an error
     */
    private int writeBatch(Connection connection, TemporalityActionType temporalityActionType, List<R> records, int from, boolean autoCommit) throws SQLException {
        final SqlStatement first = createChange(connection, records.get(from));
        List<SqlStatement> statements = new ArrayList<>();
        statements.add(first);
        boolean sameStatement = !first.hasLargeObject();
        while (sameStatement && statements.size() < MAX_BATCH_SIZE && from + statements.size() < records.size()) {
            SqlStatement next = createChange(connection, records.get(from + statements.size()));
            sameStatement = !next.hasLargeObject() && next.getSql().equals(first.getSql());
            if (sameStatement) {
                statements.add(next);
            }
        }
        if (statements.size() == 1) {
            writeRecord(connection, temporalityActionType, records.get(from), autoCommit);
            return from + 1;
        }

        final boolean update = records.get(from).getPrimaryKey() != null;
        final int[] counts = execute(connection, statements, autoCommit, update);
        if (update) {
            for (int i = 0; i < statements.size(); i++) {
                if (i >= counts.length || counts[i] <= 0) {
                    // not stored, or the driver does not tell it: write it again on its own
                    writeRecord(connection, temporalityActionType, records.get(from + i), autoCommit);
                }
            }
        }
        return from + statements.size();
    }


    /**
     * Create the statement which writes a record: an update if it has a primary key, otherwise an insert.
     *
     * @param connection the connection
     * @param record the record
     * @return the statement
     * @throws SQLException in case of an error
     */
    private SqlStatement createChange(Connection connection, R record) throws SQLException {
        if (record.getPrimaryKey() != null) {
            return createUpdate(connection, record);
        }
        return createInsert(connection, record, false);
    }


    /**
     * Update a record, or insert it if it has no primary key or its primary key is not stored.
     *
     * @param connection the connection
     * @param temporalityActionType the temporality action type
     * @param record the record
     * @param autoCommit true if the connection is in auto-commit mode
     * @throws SQLException in case of an error
     * @throws TemporalityDatabaseException if a record to terminate is no longer stored
     */
    private void writeRecord(Connection connection, TemporalityActionType temporalityActionType, R record, boolean autoCommit) throws SQLException {
        if (record.getPrimaryKey() == null) {
            // repeating an insert without primary key could store the record twice
            executeUpdate(connection, createInsert(connection, record, false), autoCommit, false);
            return;
        }
        if (executeUpdate(connection, createUpdate(connection, record), autoCommit, true) > 0) {
            return;
        }
        if (TemporalityActionType.TERMINATE.equals(temporalityActionType)) {
            // an insert would bring back a record which was deleted in the meantime
            throw new TemporalityDatabaseException("Could not write the temporality record: the record to terminate is no longer stored in " + tableName, true, null);
        }
        insertWithPrimaryKey(connection, record, autoCommit);
    }


    /**
     * @throws TemporalityDatabaseException in case of a database error
     * @throws IllegalArgumentException if record or its primary key is null
     * @throws IllegalStateException if the database is not supported, or a validity column does not store an exact point in time
     * @see com.github.toolarium.temporality.handler.IDAOService#delete(java.lang.Object)
     */
    @Override
    public void delete(R record) {
        checkNotNull("record", record);
        checkNotNull("primaryKey of the record", record.getPrimaryKey());
        boolean autoCommit = false;
        boolean deleted = false;
        try (Connection connection = openConnection()) {
            autoCommit = connection.getAutoCommit();
            SqlStatement statement = new SqlStatement().append("DELETE FROM ").append(tableName).append(WHERE);
            getPayloadColumns(connection).appendPrimaryKeyEquals(statement, mapping.getPrimaryKeyColumn(), record.getPrimaryKey());
            executeUpdate(connection, statement, autoCommit, true);
            deleted = true;
        } catch (SQLException e) {
            if (deleted) {
                handleCloseError("deleted", autoCommit, e);
                return;
            }
            throw toException("delete", e);
        }
    }


    /**
     * Handle an error while closing the connection after a successful change. In the transaction of the caller it is only logged: the
     * change is part of the transaction, and a broken connection still fails at the commit.
     *
     * @param change the change
     * @param committed true if the change is committed already
     * @param e the error
     * @throws TemporalityDatabaseException if the change is committed already
     */
    private void handleCloseError(String change, boolean committed, SQLException e) {
        if (log.isDebugEnabled()) {
            log.debug("The connection could not be closed: {}", e.getMessage(), e);
        }
        if (committed) {
            throw new TemporalityDatabaseException("The temporality record is " + change + ", but the connection could not be closed: " + e.getMessage(), false, e);
        }
    }


    /**
     * Search all records of the data key. If you override a search method, it must return only records of the requested data key: the
     * temporality handler does not check it again for this DAO.
     *
     * @throws TemporalityDatabaseException in case of a database error
     * @throws IllegalArgumentException if recordFilter is null
     * @throws IllegalStateException if the database is not supported, or a validity column does not store an exact point in time
     * @see com.github.toolarium.temporality.handler.IDAOService#search(java.lang.Object)
     */
    @Override
    public List<R> search(R recordFilter) {
        return query(recordFilter, null);
    }


    /**
     * Search the records; if validTillFrom is null, all records of the data key are returned.
     *
     * @throws TemporalityDatabaseException in case of a database error
     * @throws IllegalArgumentException if recordFilter is null
     * @throws IllegalStateException if the database is not supported, or a validity column does not store an exact point in time
     * @see com.github.toolarium.temporality.handler.IDAOService#search(java.lang.Object, java.time.Instant)
     */
    @Override
    public List<R> search(R recordFilter, Instant validTillFrom) {
        return query(recordFilter, validTillFrom);
    }


    /**
     * The precision of the {@link TemporalityTable} annotation.
     *
     * @see com.github.toolarium.temporality.handler.IDAOService#getTimestampPrecision()
     */
    @Override
    public ChronoUnit getTimestampPrecision() {
        return mapping.getTimestampPrecision();
    }


    /**
     * Create a record from the current row. The row has the primary key, data key, payload, validFrom and validTill
     * columns of the {@link TemporalityTable} and {@link TemporalityColumn} annotations.
     *
     * @param resultSet the result set, positioned on the row
     * @return the record
     * @throws SQLException in case of an error
     */
    protected abstract R toRecord(ResultSet resultSet) throws SQLException;


    /**
     * Read the validFrom or validTill column as instant. Always use this method for them: on MySQL and MariaDB the columns contain
     * UTC, but the drivers read them in the time zone of the application.
     *
     * @param resultSet the result set
     * @param column the column
     * @return the instant, null if the column is null
     * @throws SQLException in case of an error
     * @throws IllegalArgumentException if resultSet or column is null
     * @throws IllegalStateException if the database is not supported
     */
    protected Instant getInstant(ResultSet resultSet, String column) throws SQLException {
        checkNotNull("resultSet", resultSet);
        checkNotNull("column", column);
        TemporalityJdbcDialect currentDialect = dialect;
        if (currentDialect == null) {
            // a result set which was not created by this DAO
            currentDialect = TemporalityJdbcDialect.detect(resultSet.getStatement().getConnection());
        }
        return currentDialect.readTimestamp(resultSet, resultSet.findColumn(column));
    }


    /**
     * Reject a null parameter.
     *
     * @param name the name of the parameter
     * @param value the value
     * @throws IllegalArgumentException if the value is null
     */
    private void checkNotNull(String name, Object value) {
        if (value == null) {
            throw new IllegalArgumentException(name + " must not be null");
        }
    }


    /**
     * Get a connection; the dialect of the database is detected from the first one, to classify its errors.
     *
     * @return the connection
     * @throws SQLException in case of an error of the connection
     * @throws TemporalityDatabaseException if the data source returns no connection
     * @throws IllegalStateException if the database is not supported
     */
    private Connection openConnection() throws SQLException {
        Connection connection;
        try {
            connection = dataSource.getConnection();
        } catch (SQLException e) {
            if (log.isDebugEnabled()) {
                log.debug("Could not get a connection for {}: {}", tableName, e.getMessage(), e);
            }
            throw new TemporalityDatabaseException("Could not get a connection for the temporality record: " + e.getMessage(), TemporalityJdbcDialect.isConnectionTemporarilyMissing(dialect, e), e);
        }
        if (dialect == null) {
            try {
                dialect = TemporalityJdbcDialect.detect(connection);
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.close();
                } catch (SQLException closeException) {
                    e.addSuppressed(closeException);
                }
                throw e;
            }
        }
        return connection;
    }


    /**
     * Search the records of the data key of the filter.
     *
     * @param recordFilter the record filter
     * @param validTillFrom only records with validTill null or not before it, null for all records
     * @return the records
     * @throws TemporalityDatabaseException in case of a database error
     */
    private List<R> query(R recordFilter, Instant validTillFrom) {
        checkNotNull("recordFilter", recordFilter);
        try (Connection connection = openConnection()) {
            return query(connection, recordFilter.getDataKey(), validTillFrom);
        } catch (SQLException e) {
            throw toException("search", e);
        }
    }


    /**
     * Search the records of a data key.
     *
     * @param connection the connection
     * @param dataKey the data key, may be null
     * @param validTillFrom only records with validTill null or not before it, null for all records
     * @return the records
     * @throws SQLException in case of an error
     */
    private List<R> query(Connection connection, Object dataKey, Instant validTillFrom) throws SQLException {
        SqlStatement statement = new SqlStatement().append("SELECT ").append(String.join(COMMA, getColumns(true))).append(" FROM ").append(tableName).append(WHERE);
        getPayloadColumns(connection).appendDataKeyEquals(statement, mapping.getDataKeyColumns().get(0), dataKey);
        if (validTillFrom != null && !TemporalityJdbcDialect.isTooEarly(validTillFrom)) {
            statement.append(" AND (").append(mapping.getValidTillColumn()).append(" IS NULL OR ").append(mapping.getValidTillColumn()).append(" >= ").param(toJdbcTimestamp(validTillFrom)).append(")");
        }

        List<R> result = new ArrayList<>();
        try (PreparedStatement preparedStatement = prepare(connection, statement); ResultSet resultSet = dialect.queryRecords(preparedStatement)) {
            // the data key follows the primary key, see getColumns
            final ResultSetMetaData metaData = resultSet.getMetaData();
            final int dataKeyType = metaData.getColumnType(DATA_KEY_INDEX);
            final String dataKeyTypeName = metaData.getColumnTypeName(DATA_KEY_INDEX);
            while (resultSet.next()) {
                // some databases ignore trailing spaces in the comparison: leave out the records of another data key
                if (TemporalityJdbcColumns.isSameValue(dataKey, resultSet, DATA_KEY_INDEX, dataKeyType, dataKeyTypeName)) {
                    result.add(toRecord(resultSet));
                }
            }
        }
        return result;
    }


    /**
     * Insert a record with its primary key. If another transaction has inserted a record with this primary key in the meantime, it
     * is updated.
     *
     * @param connection the connection
     * @param record the record
     * @param autoCommit true if the connection is in auto-commit mode
     * @throws SQLException in case of an error, e.g. if another unique constraint rejects the record
     */
    private void insertWithPrimaryKey(Connection connection, R record, boolean autoCommit) throws SQLException {
        if (TemporalityJdbcDialect.POSTGRESQL.equals(dialect)) {
            // there an error would abort the whole transaction
            if (executeUpdate(connection, createInsert(connection, record, true).append(" ON CONFLICT DO NOTHING"), autoCommit, true) > 0
                    || executeUpdate(connection, createUpdate(connection, record), autoCommit, true) > 0) {
                return;
            }
            // another constraint rejected it: get its error
            executeUpdate(connection, createInsert(connection, record, true), autoCommit, true);
            return;
        }
        try {
            executeUpdate(connection, createInsert(connection, record, true), autoCommit, true);
        } catch (SQLException e) {
            if (!dialect.isDuplicateKey(e)) {
                throw e;
            }
            if (!autoCommit && isTransactionEnded(connection)) {
                // the earlier changes of the caller are lost: the update must not hide that
                throw e;
            }
            int updated;
            try {
                updated = executeUpdate(connection, createUpdate(connection, record), autoCommit, true);
            } catch (SQLException updateException) {
                updateException.addSuppressed(e);
                throw updateException;
            }
            if (updated == 0) {
                throw e;
            }
        }
    }


    /**
     * Tells whether an error ended the transaction of the caller. SQL Server does that with the setting XACT_ABORT ON.
     *
     * @param connection the connection, not in auto-commit mode
     * @return true if there is no transaction any more
     * @throws SQLException in case of an error
     */
    private boolean isTransactionEnded(Connection connection) throws SQLException {
        if (!TemporalityJdbcDialect.SQL_SERVER.equals(dialect)) {
            return false;
        }
        try (PreparedStatement preparedStatement = prepare(connection, new SqlStatement().append("SELECT @@TRANCOUNT")); ResultSet resultSet = preparedStatement.executeQuery()) {
            return resultSet.next() && resultSet.getInt(1) == 0;
        }
    }


    /**
     * Create the update of the row with the primary key of a record.
     *
     * @param connection the connection
     * @param record the record
     * @return the statement
     * @throws SQLException in case of an error
     */
    private SqlStatement createUpdate(Connection connection, R record) throws SQLException {
        SqlStatement statement = new SqlStatement().append("UPDATE ").append(tableName).append(" SET ");
        List<String> columns = getColumns(false);
        List<Object> values = getValues(connection, record, false);
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                statement.append(COMMA);
            }
            statement.append(columns.get(i)).append(EQUALS).param(values.get(i));
        }
        getPayloadColumns(connection).appendPrimaryKeyEquals(statement.append(WHERE), mapping.getPrimaryKeyColumn(), record.getPrimaryKey());
        return statement;
    }


    /**
     * Create the insert of a record.
     *
     * @param connection the connection
     * @param record the record
     * @param withPrimaryKey true to insert its primary key, too
     * @return the statement
     * @throws SQLException in case of an error
     */
    private SqlStatement createInsert(Connection connection, R record, boolean withPrimaryKey) throws SQLException {
        return new SqlStatement().append("INSERT INTO ").append(tableName).append(" (").append(String.join(COMMA, getColumns(withPrimaryKey)))
                                 .append(") VALUES (").params(getValues(connection, record, withPrimaryKey)).append(")");
    }


    /**
     * Get the columns of a row.
     *
     * @param withPrimaryKey true to start with the primary key column
     * @return the columns
     */
    private List<String> getColumns(boolean withPrimaryKey) {
        List<String> columns = new ArrayList<>();
        if (withPrimaryKey) {
            columns.add(mapping.getPrimaryKeyColumn());
        }
        columns.addAll(mapping.getDataKeyColumns());
        columns.addAll(mapping.getPayloadColumns());
        columns.add(mapping.getValidFromColumn());
        columns.add(mapping.getValidTillColumn());
        return columns;
    }


    /**
     * Get the values of a record, in the order of {@link #getColumns(boolean)}.
     *
     * @param connection the connection
     * @param record the record
     * @param withPrimaryKey true to start with the primary key
     * @return the values
     * @throws SQLException in case of an error
     */
    private List<Object> getValues(Connection connection, R record, boolean withPrimaryKey) throws SQLException {
        List<Object> values = new ArrayList<>();
        if (withPrimaryKey) {
            values.add(record.getPrimaryKey());
        }
        values.addAll(mapping.getDataKeyValues(record.getDataKey()));
        values.addAll(getPayloadColumns(connection).toBindValues(mapping.getPayloadValues(record)));
        values.add(toJdbcTimestamp(record.getValidFrom()));
        values.add(toJdbcTimestamp(record.getValidTill()));
        return values;
    }


    /**
     * Get the payload columns with their types, read at the first call and then again every ten minutes.
     *
     * @param connection the connection
     * @return the payload columns
     * @throws SQLException in case of an error
     */
    private TemporalityJdbcColumns getPayloadColumns(Connection connection) throws SQLException {
        TemporalityJdbcColumns result = payloadColumns;
        if (result == null || result.isOutdated()) {
            result = TemporalityJdbcColumns.read(connection, mapping, tableName, queryTimeoutSeconds);
            payloadColumns = result;
        }
        return result;
    }


    /**
     * Convert an instant into the JDBC value of a timestamp column, truncated to the precision of the
     * {@link TemporalityTable} annotation (like the JDBC temporality handler does). An instant after the year 9999 is
     * replaced by the default maximum validTill, because the databases can not store it.
     *
     * @param instant the instant, may be null
     * @return the JDBC value, null if the instant is null
     */
    private Object toJdbcTimestamp(Instant instant) {
        if (instant == null) {
            return null;
        }
        return dialect.toJdbcTimestamp(TemporalityJdbcMapping.limit(instant).truncatedTo(mapping.getTimestampPrecision()));
    }


    /**
     * Execute an update statement, see {@link #execute(Connection, List, boolean, boolean)}.
     *
     * @param connection the connection
     * @param statement the statement
     * @param autoCommit true if the connection is in auto-commit mode: if it is lost, the change can be stored already
     * @param repeatable true if repeating the statement does no harm if the change is stored already
     * @return the number of changed records
     * @throws SQLException in case of an error
     * @throws TemporalityDatabaseException if it is not known whether the change is stored
     */
    private int executeUpdate(Connection connection, SqlStatement statement, boolean autoCommit, boolean repeatable) throws SQLException {
        return execute(connection, List.of(statement), autoCommit, repeatable)[0];
    }


    /**
     * Execute update statements with the same SQL text, several ones as batch. An error while closing the statement after a successful
     * execution is only logged: the change is done, and a broken connection still fails at the commit.
     *
     * @param connection the connection
     * @param statements the statements, not empty
     * @param autoCommit true if the connection is in auto-commit mode: if it is lost, the change can be stored already
     * @param repeatable true if repeating the statements does no harm if the change is stored already
     * @return the number of changed records of each statement; in a batch a driver can return a negative number if it is not known
     * @throws SQLException in case of an error
     * @throws TemporalityDatabaseException if it is not known whether the change is stored
     */
    private int[] execute(Connection connection, List<SqlStatement> statements, boolean autoCommit, boolean repeatable) throws SQLException {
        final PreparedStatement preparedStatement = prepare(connection, statements.get(0));
        int[] result;
        try {
            if (statements.size() == 1) {
                result = new int[] {preparedStatement.executeUpdate()};
            } else {
                preparedStatement.addBatch();
                for (SqlStatement statement : statements.subList(1, statements.size())) {
                    statement.bind(preparedStatement);
                    preparedStatement.addBatch();
                }
                result = executeBatch(preparedStatement);
            }
        } catch (SQLException | RuntimeException e) {
            try {
                preparedStatement.close();
            } catch (SQLException closeException) {
                e.addSuppressed(closeException);
            }
            if (autoCommit && e instanceof SQLException && TemporalityJdbcDialect.isConnectionLost((SQLException) e)) {
                throw new TemporalityDatabaseException("The connection was lost, it is not known whether the change of the temporality record is stored: " + e.getMessage(), repeatable, e);
            }
            throw e;
        }
        try {
            preparedStatement.close();
        } catch (SQLException e) {
            if (log.isDebugEnabled()) {
                log.debug("Could not close the statement: {}", e.getMessage(), e);
            }
        }
        return result;
    }


    /**
     * Execute a batch. An error is thrown like the one of a single statement: the drivers wrap it, and then its kind is not visible.
     *
     * @param preparedStatement the statement
     * @return the number of changed records of each statement
     * @throws SQLException in case of an error
     */
    private int[] executeBatch(PreparedStatement preparedStatement) throws SQLException {
        try {
            return preparedStatement.executeBatch();
        } catch (BatchUpdateException e) {
            for (Throwable error : new Throwable[] {e.getCause(), e.getNextException()}) {
                if (error instanceof SQLTransientException || error instanceof SQLRecoverableException
                        || (error instanceof SQLException && (((SQLException) error).getSQLState() != null || ((SQLException) error).getErrorCode() != 0))) {
                    throw (SQLException) error;
                }
            }
            throw e;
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
     * Convert a database error into an unchecked exception; if it can come from a changed table, the column types are read again on the
     * next call.
     *
     * @param action the action
     * @param e the database error
     * @return the exception
     */
    private TemporalityDatabaseException toException(String action, SQLException e) {
        final boolean temporary = TemporalityJdbcDialect.isTemporary(dialect, e);
        if (!temporary && !TemporalityJdbcDialect.isConstraintViolation(e)) {
            // the table may have changed: read the column types again
            payloadColumns = null;
        }
        if (log.isDebugEnabled()) {
            log.debug("Could not {} in {}: {}", action, tableName, e.getMessage(), e);
        }
        return new TemporalityDatabaseException("Could not " + action + " the temporality record: " + e.getMessage(), temporary, e);
    }
}
