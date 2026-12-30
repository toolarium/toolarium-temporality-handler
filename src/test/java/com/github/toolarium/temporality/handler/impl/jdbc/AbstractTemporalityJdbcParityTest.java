/*
 * AbstractTemporalityJdbcParityTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.github.toolarium.temporality.handler.ITemporalityHandler;
import com.github.toolarium.temporality.handler.MyRecord;
import com.github.toolarium.temporality.handler.MyRecordDAO;
import com.github.toolarium.temporality.handler.TemporalityActionType;
import com.github.toolarium.temporality.handler.TemporalityHandlerFactory;
import com.github.toolarium.temporality.handler.impl.TemporalityHandlerImpl;
import com.github.toolarium.temporality.handler.jdbc.TemporalityDatabaseException;
import com.github.toolarium.temporality.handler.jdbc.TemporalityLockTable;
import com.github.toolarium.temporality.handler.util.TemporalityOverlapCheck;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TimeZone;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.sql.XAConnection;
import javax.sql.XADataSource;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;


/**
 * Runs every write through the in-memory temporality handler and through the {@link TemporalityJdbcHandler}, each on its
 * own table, and compares the return values, the exceptions and the stored rows.
 */
public abstract class AbstractTemporalityJdbcParityTest {
    private static final Instant T0 = Instant.parse("2023-12-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant T2 = Instant.parse("2024-02-01T00:00:00Z");
    private static final Instant T3 = Instant.parse("2024-03-01T00:00:00Z");
    private static final Instant T4 = Instant.parse("2024-04-01T00:00:00Z");
    private static final Instant T5 = Instant.parse("2024-05-01T00:00:00Z");
    private static final Instant T6 = Instant.parse("2024-06-01T00:00:00Z");
    private static final Instant T7 = Instant.parse("2024-07-01T00:00:00Z");
    private static final Instant[] GRID = {T0, T1, T2, T3, T4, T5, T6, T7, ITemporalityHandler.DEFAULT_MAX_VALID_TILL};
    private static final String[] VALUES = {"a", "b", "c", null};
    private static final String[] KEYS = {"k1", "k2", "k3"};
    private static final String REFERENCE_TABLE = "reference_record";
    private static final String JDBC_TABLE = "my_record";
    private static final String LOCK_TABLE = TemporalityLockTable.DEFAULT_TABLE_NAME;
    private static final String REFERENCE_LOB_TABLE = "reference_lob_record";
    private static final String LOB_TABLE = "lob_record";
    private static final String FLOAT_TABLE = "float_record";
    private static final String KEY = "key";
    private static final String VALUE_A = "a";
    private static final String VALUE_B = "b";
    private static final String VALUE_C = "c";
    private static final String CODE = "ab";
    private static final String UNCHANGED = "result 0";
    private static final String ONE_CHANGE = "result 1";
    private static final String ROLLBACK = "rollback";
    private static final String SEPARATOR = "|";
    private static final int PARALLEL_WRITERS = 4;
    private static final int PARALLEL_ROUNDS = 15;
    private Connection connection;
    private MyRecordJdbcDAO referenceDao;
    private MyRecordJdbcDAO jdbcDao;
    private MyLobRecordJdbcDAO referenceLobDao;
    private MyLobRecordJdbcDAO lobDao;
    private TemporalityHandlerImpl referenceHandler;
    private TemporalityJdbcHandler jdbcHandler;


    /**
     * The kinds of payload columns of the test tables.
     */
    protected enum ColumnType {
        /** A short text, case-sensitive. */
        TEXT,

        /** A large text, case-sensitive. */
        CLOB,

        /** A large binary. */
        BLOB,

        /** A fixed length text of 5 characters, case-sensitive. */
        CHAR,

        /** A floating point number. */
        FLOAT;
    }


    /**
     * Set up the tables and handlers.
     *
     * @throws SQLException in case of an error
     */
    @BeforeEach
    public void setUp() throws SQLException {
        connection = createConnection();
        connection.setAutoCommit(true);
        final String textColumn = "payload " + getColumnType(ColumnType.TEXT);
        final String lobColumns = "payload_text " + getColumnType(ColumnType.CLOB) + ", payload_data " + getColumnType(ColumnType.BLOB) + ", payload_code " + getColumnType(ColumnType.CHAR);
        Map<String, String> tables = new LinkedHashMap<>();
        tables.put(REFERENCE_TABLE, textColumn);
        tables.put(JDBC_TABLE, textColumn);
        tables.put(REFERENCE_LOB_TABLE, lobColumns);
        tables.put(LOB_TABLE, lobColumns);
        tables.put(FLOAT_TABLE, "payload " + getColumnType(ColumnType.FLOAT));
        for (Map.Entry<String, String> table : tables.entrySet()) {
            final String tableName = table.getKey();
            try (Statement statement = connection.createStatement()) {
                for (String sql : getDropTableStatements(tableName)) {
                    try {
                        statement.execute(sql);
                    } catch (SQLException e) {
                        // the table or sequence does not exist yet
                    }
                }
                for (String sql : getCreateTableStatements(tableName, table.getValue())) {
                    statement.execute(sql);
                }
                statement.execute("CREATE INDEX " + tableName + "_idx ON " + tableName + " (data_key, valid_till)");
            }
        }
        // the handler creates it
        dropTable(LOCK_TABLE);
        connection.setAutoCommit(false);
        TestDataSource dataSource = TestDataSource.shared(connection);
        referenceDao = new MyRecordJdbcDAO(dataSource, REFERENCE_TABLE);
        jdbcDao = new MyRecordJdbcDAO(dataSource, null);
        referenceLobDao = new MyLobRecordJdbcDAO(dataSource, REFERENCE_LOB_TABLE);
        lobDao = new MyLobRecordJdbcDAO(dataSource, null);

        referenceHandler = new TemporalityHandlerImpl();
        jdbcHandler = new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill);
    }


    /**
     * Close the connection.
     *
     * @throws SQLException in case of an error
     */
    @AfterEach
    public void tearDown() throws SQLException {
        if (connection != null) {
            connection.rollback();
            connection.close();
        }
    }


    /**
     * Case A: the same record twice.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void caseA() throws SQLException {
        assertWrite(record(VALUE_A, T1, T3));
        assertWrite(record(VALUE_A, T1, T3));
        assertWrite(record(null, T4, T5));
        assertWrite(record(null, T4, T5));
    }


    /**
     * Case B: the new record starts after the existing one ends, also touching.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void caseB() throws SQLException {
        assertWrite(record(VALUE_A, T1, T2));
        assertWrite(record(VALUE_B, T3, T4));
        assertWrite(record(VALUE_C, T2, T3));
    }


    /**
     * Case C: the new record ends before the existing one starts, also touching.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void caseC() throws SQLException {
        assertWrite(record(VALUE_A, T4, T5));
        assertWrite(record(VALUE_B, T1, T2));
        assertWrite(record(VALUE_C, T2, T4));
    }


    /**
     * Case D: the new record starts inside the existing one and ends later.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void caseD() throws SQLException {
        assertWrite(record(VALUE_A, T1, T3));
        assertWrite(record(VALUE_B, T2, T4));
    }


    /**
     * Case E: the new record starts earlier and ends inside the existing one.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void caseE() throws SQLException {
        assertWrite(record(VALUE_A, T2, T4));
        assertWrite(record(VALUE_B, T1, T3));
    }


    /**
     * Case F: the new record lies inside the existing one.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void caseF() throws SQLException {
        assertWrite(record(VALUE_A, T1, T4));
        assertWrite(record(VALUE_B, T2, T3));
    }


    /**
     * Case G: the new record spans several existing ones.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void caseG() throws SQLException {
        assertWrite(record(VALUE_A, T2, T3));
        assertWrite(record(VALUE_B, T3, T4));
        assertWrite(record(VALUE_C, T4, T5));
        assertWrite(record(VALUE_A, T1, T6));
    }


    /**
     * Case H: same start, the new record ends earlier or at the same time.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void caseH() throws SQLException {
        assertWrite(record(VALUE_A, T1, T4));
        assertWrite(record(VALUE_B, T1, T2));
        assertWrite(record(VALUE_C, T1, T2));
    }


    /**
     * Records with a primary key: Case H with the own primary key, Case E1 with another one and a new record with an
     * unknown primary key. The primary keys are compared, too.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void primaryKey() throws SQLException {
        assertWrite(record(VALUE_A, T1, T4));
        assertEquals(readAll(REFERENCE_TABLE, true), readAll(JDBC_TABLE, true));
        assertWrite(new MyRecord(1L, KEY, VALUE_B, T1, T2));
        assertEquals(readAll(REFERENCE_TABLE, true), readAll(JDBC_TABLE, true));
        assertWrite(new MyRecord(99L, KEY, VALUE_C, T1, T2));
        assertEquals(readAll(REFERENCE_TABLE, true), readAll(JDBC_TABLE, true));
        assertWrite(new MyRecord(77L, KEY, VALUE_A, T6, T7));
        assertEquals(readAll(REFERENCE_TABLE, true), readAll(JDBC_TABLE, true));
        assertWrite(new MyRecord(77L, KEY, VALUE_B, T5, T7));
        assertEquals(readAll(REFERENCE_TABLE, true), readAll(JDBC_TABLE, true));
    }


    /**
     * A record with the primary key of a stored record which is not replaced (Case D, F) or of a record of another data
     * key is saved as a new row: the row with this primary key keeps its history.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void primaryKeyOfOtherRecord() throws SQLException {
        assertWrite(record(VALUE_A, T1, T5));
        final Long primaryKey = jdbcDao.search(record(null, T1, T5)).get(0).getPrimaryKey();

        // Case D: the stored record ends at T4, the new record is a new row
        assertWrite(new MyRecord(primaryKey, KEY, VALUE_B, T4, T6));
        // Case F: the stored record ends at T2, its rest starts at T3, the new record is a new row
        assertWrite(new MyRecord(primaryKey, KEY, VALUE_C, T2, T3));
        // another data key: the stored record is not touched
        assertWrite(new MyRecord(primaryKey, "other", VALUE_A, T1, T2));
        assertEquals(readAll(REFERENCE_TABLE, true), readAll(JDBC_TABLE, true));

        List<String> rows = readAll(JDBC_TABLE, false);
        assertEquals(5, rows.size());
        assertTrue(rows.contains(KEY + SEPARATOR + VALUE_A + SEPARATOR + T1 + SEPARATOR + T2));
        assertTrue(rows.contains(KEY + SEPARATOR + VALUE_C + SEPARATOR + T2 + SEPARATOR + T3));
        assertTrue(rows.contains(KEY + SEPARATOR + VALUE_A + SEPARATOR + T3 + SEPARATOR + T4));
        assertTrue(rows.contains(KEY + SEPARATOR + VALUE_B + SEPARATOR + T4 + SEPARATOR + T6));
        assertTrue(rows.contains("other" + SEPARATOR + VALUE_A + SEPARATOR + T1 + SEPARATOR + T2));
    }


    /**
     * A write which waits for the lock of another transaction fails with a {@link TemporalityDatabaseException} once the query
     * timeout is reached, without changing the stored rows.
     *
     * @throws Exception in case of an error
     */
    @Test
    public void queryTimeoutOnLock() throws Exception {
        assertWrite(record(VALUE_A, T1, T3));
        // the connection of the test does not commit by itself
        connection.commit();
        Connection first = createConnection();
        first.setAutoCommit(false);
        // opened before, so the time to open a connection is not measured
        Connection second = createConnection();
        try {
            TemporalityJdbcHandler firstHandler = new TemporalityJdbcHandler(TestDataSource.shared(first), referenceHandler::getMaxValidTill);
            TemporalityJdbcHandler secondHandler = new TemporalityJdbcHandler(TestDataSource.shared(second), referenceHandler::getMaxValidTill, Duration.ofSeconds(1));
            assertEquals(1, firstHandler.writeTemporalityRecord(record(VALUE_B, T1, T3), jdbcDao));

            long start = System.nanoTime();
            TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> secondHandler.writeTemporalityRecord(record(VALUE_C, T2, T4), jdbcDao));
            assertTrue(e.isRepeatable(), e.getMessage());
            // the query timeout, not the lock timeout of the database (H2 test connection: 10 seconds)
            Duration duration = Duration.ofNanos(System.nanoTime() - start);
            assertEquals(isQueryTimeoutOnLockWait(), duration.compareTo(Duration.ofSeconds(8)) < 0, "the write fails after the query timeout (H2: after the lock timeout), not after " + duration);
        } finally {
            first.rollback();
            first.close();
            second.close();
        }
        assertEquals(readAll(REFERENCE_TABLE, true), readAll(JDBC_TABLE, true));
    }


    /**
     * A null data key: like the in-memory handler, a record with the same validFrom does not replace the stored record
     * (no Case H), the stored record starts at the end of the new record instead.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void nullDataKey() throws SQLException {
        assertWrite(new MyRecord(null, VALUE_A, T1, T4));
        assertWrite(new MyRecord(null, VALUE_B, T1, T2));
        assertEquals(readAll(REFERENCE_TABLE, true), readAll(JDBC_TABLE, true));
        assertWrite(new MyRecord(null, VALUE_C, T1, T2));
        assertWrite(new MyRecord(null, VALUE_C, T3, T4));
        assertEquals(readAll(REFERENCE_TABLE, true), readAll(JDBC_TABLE, true));
    }


    /**
     * Payloads which differ only in upper and lower case are different records, like in Java: the payload columns must
     * compare case-sensitively.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void caseSensitivePayload() throws SQLException {
        assertWrite(record(VALUE_A, T1, T3));
        assertWrite(record("A", T1, T3));
        assertWrite(record(VALUE_A, T1, T3));
    }


    /**
     * The maxValidTill cleanup: open-ended records and records after the maximum are capped, records starting at or after
     * the maximum are deleted.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void maxValidTillCleanup() throws SQLException {
        Instant max = Instant.parse("2030-01-01T00:00:00Z");
        referenceHandler.setMaxValidTill(max);
        for (MyRecordJdbcDAO dao : new MyRecordJdbcDAO[] {referenceDao, jdbcDao}) {
            insertRow(dao, KEY, "open", T1, null);
            insertRow(dao, KEY, "far", T5, Instant.parse("2040-01-01T00:00:00Z"));
            insertRow(dao, KEY, "out", Instant.parse("2031-01-01T00:00:00Z"), Instant.parse("2032-01-01T00:00:00Z"));
            insertRow(dao, KEY, "history", T0, T1);
            insertRow(dao, "other", "open", T1, null);
        }
        assertWrite(record(VALUE_A, T2, T3));
        assertWrite(record(VALUE_B, T6, ITemporalityHandler.DEFAULT_MAX_VALID_TILL));
        assertWrite(record(VALUE_B, T6, ITemporalityHandler.DEFAULT_MAX_VALID_TILL));
    }


    /**
     * Stored records with zero length (terminated by the normalizer).
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void zeroLengthRecords() throws SQLException {
        for (MyRecordJdbcDAO dao : new MyRecordJdbcDAO[] {referenceDao, jdbcDao}) {
            insertRow(dao, KEY, VALUE_A, T2, T2);
            insertRow(dao, KEY, VALUE_B, T4, T4);
            insertRow(dao, KEY, VALUE_C, T0, T0);
        }
        assertWrite(record(VALUE_A, T2, T3));
        assertWrite(record(VALUE_B, T1, T5));
    }


    /**
     * A record of zero length at the end of the new record and a reversed one are deleted, although they start at or after its end.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void zeroLengthRecordAtEnd() throws SQLException {
        for (MyRecordJdbcDAO dao : new MyRecordJdbcDAO[] {referenceDao, jdbcDao}) {
            insertRow(dao, KEY, VALUE_A, T3, T3);
            insertRow(dao, KEY, VALUE_B, T5, T2);
            insertRow(dao, KEY, VALUE_C, T4, T6);
        }
        assertEquals("result 3", assertWrite(record(VALUE_A, T1, T3)));
    }


    /**
     * An unchanged record with an empty text as payload is not written again, also on Oracle, which stores it as null.
     */
    @Test
    public void emptyPayload() {
        assertEquals(1, jdbcHandler.writeTemporalityRecord(record("", T1, T3), jdbcDao));
        assertEquals(0, jdbcHandler.writeTemporalityRecord(record("", T1, T3), jdbcDao));
        assertEquals(1, jdbcDao.search(record(null, T1, T3), Instant.MIN).size(), "a very early limit means all records");
    }


    /**
     * Invalid records throw the same exceptions.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void invalidRecords() throws SQLException {
        assertWrite(record(VALUE_A, null, T2));
        assertWrite(record(VALUE_A, T1, null));
        assertWrite(record(VALUE_A, T2, T2));
        assertWrite(record(VALUE_A, T3, T2));
        assertTrue(assertWrite(record(VALUE_A, Instant.MIN, T2)).contains("before the year 1"));
        assertEquals("temporalityActionType must not be null", assertThrows(IllegalArgumentException.class, () -> jdbcDao.write(null, record(VALUE_A, T1, T2))).getMessage());
        assertWrite(record(VALUE_A, Instant.parse("9999-12-31T13:00:00Z"), Instant.parse("9999-12-31T14:00:00Z")));
        assertEquals("record must not be null", assertThrows(IllegalArgumentException.class, () -> jdbcHandler.writeTemporalityRecord(null, jdbcDao)).getMessage());
        assertEquals("daoService must not be null", assertThrows(IllegalArgumentException.class, () -> jdbcHandler.writeTemporalityRecord(record(VALUE_A, T1, T2), null)).getMessage());
    }


    /**
     * The validity is truncated to the precision of the columns before the write, also by the in-memory handler with a JDBC
     * DAO: the same record again is unchanged, an interval which is empty after the truncation is rejected.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void truncation() throws SQLException {
        MyRecord record = record(VALUE_A, T1.plusNanos(123456789), T3.plusNanos(999));
        assertEquals(ONE_CHANGE, assertWrite(record));
        assertEquals(UNCHANGED, assertWrite(record));
        assertEquals(UNCHANGED, assertWrite(record(VALUE_A, T1.plusNanos(123456000), T3)));
        assertTrue(assertWrite(record(VALUE_A, T5.plusNanos(100), T5.plusNanos(200))).contains("validFrom must be before validTill"));
    }


    /**
     * A maximum validTill which is finer than the precision of the columns is truncated, too: the same open-ended record
     * again is unchanged.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void truncatedMaxValidTill() throws SQLException {
        referenceHandler.setMaxValidTill(Instant.parse("2030-01-01T00:00:00.123456789Z"));
        assertEquals(ONE_CHANGE, assertWrite(record(VALUE_A, T1, ITemporalityHandler.DEFAULT_MAX_VALID_TILL)));
        assertEquals(UNCHANGED, assertWrite(record(VALUE_A, T1, ITemporalityHandler.DEFAULT_MAX_VALID_TILL)));
    }


    /**
     * A maximum validTill after the year 9999 can not be stored: the default maximum is used instead.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void maxValidTillAfterYear9999() throws SQLException {
        TemporalityJdbcHandler handler = new TemporalityJdbcHandler(TestDataSource.shared(connection), () -> Instant.MAX);
        assertEquals(1, handler.writeTemporalityRecord(record(VALUE_A, T1, Instant.MAX), jdbcDao));
        assertEquals(ITemporalityHandler.DEFAULT_MAX_VALID_TILL, jdbcDao.search(record(null, T1, T3)).get(0).getValidTill());
        assertEquals(0, handler.writeTemporalityRecord(record(VALUE_A, T1, Instant.MAX), jdbcDao));

        // the in-memory handler with the JDBC DAO
        referenceHandler.setMaxValidTill(Instant.MAX);
        assertEquals(2, referenceHandler.writeTemporalityRecord(record(VALUE_B, T3, Instant.MAX), jdbcDao));
        assertEquals(ITemporalityHandler.DEFAULT_MAX_VALID_TILL, jdbcDao.search(record(null, T1, T3), T4).get(0).getValidTill());
        assertEquals(0, referenceHandler.writeTemporalityRecord(record(VALUE_B, T3, Instant.MAX), jdbcDao));

        // after the default maximum
        final MyRecord late = record(VALUE_C, ITemporalityHandler.DEFAULT_MAX_VALID_TILL.plusSeconds(3600), Instant.MAX);
        assertThrows(IllegalArgumentException.class, () -> referenceHandler.writeTemporalityRecord(late, jdbcDao));
        assertThrows(IllegalArgumentException.class, () -> handler.writeTemporalityRecord(late, jdbcDao));
    }


    /**
     * The DAO terminates a stored record, but does not insert a record again which was deleted in the meantime. With another
     * action type, a record with its own primary key is inserted.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void terminateDeletedRecord() throws SQLException {
        insertRow(jdbcDao, KEY, VALUE_A, T1, T3);
        MyRecord stored = jdbcDao.search(record(null, T1, T3)).get(0);
        stored.setValidTill(T2);
        jdbcDao.write(TemporalityActionType.TERMINATE, stored);
        assertEquals(T2, jdbcDao.search(stored).get(0).getValidTill());

        jdbcDao.delete(stored);
        assertTrue(assertThrows(TemporalityDatabaseException.class, () -> jdbcDao.write(TemporalityActionType.TERMINATE, stored)).isRepeatable());
        assertTrue(readAll(JDBC_TABLE, false).isEmpty());

        jdbcDao.write(TemporalityActionType.UPDATE, stored);
        assertEquals(stored.getPrimaryKey(), jdbcDao.search(stored).get(0).getPrimaryKey());
    }


    /**
     * The DAO passed to a write is not used: the records are written into the table of the record annotations.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void daoNotUsed() throws SQLException {
        MyRecordDAO dao = new MyRecordDAO();
        assertEquals(1, jdbcHandler.writeTemporalityRecord(record(VALUE_A, T1, T3), dao));
        assertEquals(0, dao.getNumberOfRecords());
        assertEquals(1, readAll(JDBC_TABLE, false).size());
    }


    /**
     * A connection in auto-commit mode: the write runs in an own transaction, which is committed, and the connection is
     * closed.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void ownTransaction() throws SQLException {
        TestDataSource dataSource = TestDataSource.newConnections(this::createConnection);
        TemporalityJdbcHandler handler = new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill);
        // the connection which checked the lock table
        dataSource.getConnections().clear();
        assertEquals(1, handler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        assertEquals(1, dataSource.getConnections().size());
        assertTrue(dataSource.getConnections().get(0).isClosed());

        // committed: visible to the connection of the test
        assertEquals(1, readAll(JDBC_TABLE, false).size());
    }


    /**
     * A write which fails in its own transaction is rolled back completely: the record ended by the first statement is
     * restored, and the connection is closed.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void ownTransactionRollback() throws SQLException {
        TestDataSource dataSource = TestDataSource.newConnections(this::createConnection);
        TemporalityJdbcHandler handler = new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill);
        assertEquals(1, handler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        List<String> before = readAll(JDBC_TABLE, true);

        // Case D: ends the stored record, then the insert fails because the payload is longer than its column
        connection.commit();
        assertThrows(TemporalityDatabaseException.class, () -> handler.writeTemporalityRecord(record(tooLongPayload(), T2, T4), jdbcDao));
        assertEquals(before, readAll(JDBC_TABLE, true));
        for (Connection connection : dataSource.getConnections()) {
            assertTrue(connection.isClosed());
        }
    }


    /**
     * An own transaction runs with READ COMMITTED, and restores the auto-commit mode and the isolation
     * level of the connection, also after an error (e.g. for a connection pool).
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void ownTransactionRestoresConnection() throws SQLException {
        List<String> calls = new ArrayList<>();
        try (Connection own = interceptConnection(createConnection(), calls, () -> null, null)) {
            final int isolation = Connection.TRANSACTION_SERIALIZABLE;
            own.setTransactionIsolation(isolation);
            calls.clear();
            TemporalityJdbcHandler handler = new TemporalityJdbcHandler(TestDataSource.shared(own), referenceHandler::getMaxValidTill);
            assertEquals(1, handler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
            final int readCommitted = calls.indexOf("setTransactionIsolation " + Connection.TRANSACTION_READ_COMMITTED);
            assertTrue(readCommitted >= 0 && readCommitted < calls.indexOf("setAutoCommit false"), "calls: " + calls);
            assertTrue(own.getAutoCommit());
            assertEquals(isolation, own.getTransactionIsolation());

            assertThrows(TemporalityDatabaseException.class, () -> handler.writeTemporalityRecord(record(tooLongPayload(), T2, T4), jdbcDao));
            assertTrue(own.getAutoCommit());
            assertEquals(isolation, own.getTransactionIsolation());
        }
    }


    /**
     * If the rollback of an own transaction fails, the connection is aborted and the auto-commit mode is not enabled: that
     * could commit the partial change.
     */
    @Test
    public void ownTransactionRollbackFails() {
        List<String> calls = new ArrayList<>();
        TestDataSource dataSource = TestDataSource.newConnections(() -> interceptConnection(createConnection(), calls, () -> new SQLException("commit failed"), () -> new SQLException("rollback failed")));
        TemporalityJdbcHandler handler = new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill);
        TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> handler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        assertEquals("commit failed", e.getCause().getMessage());
        assertEquals("rollback failed", e.getCause().getSuppressed()[0].getMessage());
        assertTrue(calls.contains("abort"), "calls: " + calls);
        assertFalse(calls.contains("setAutoCommit true"), "calls: " + calls);
    }


    /**
     * An own transaction is also rolled back after an {@link Error}.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void ownTransactionError() throws SQLException {
        List<String> calls = new ArrayList<>();
        TestDataSource dataSource = TestDataSource.newConnections(() -> interceptConnection(createConnection(), calls, () -> new OutOfMemoryError("test"), null));
        TemporalityJdbcHandler handler = new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill);
        assertThrows(OutOfMemoryError.class, () -> handler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        assertTrue(calls.indexOf(ROLLBACK) >= 0 && calls.indexOf(ROLLBACK) < calls.indexOf("setAutoCommit true"), "calls: " + calls);
        assertTrue(readAll(JDBC_TABLE, false).isEmpty());
    }


    /**
     * The factory creates a new JDBC handler per call and rejects a null data source.
     */
    @Test
    public void factoryCreatesNewHandler() {
        TestDataSource dataSource = TestDataSource.shared(connection);
        ITemporalityHandler handler = TemporalityHandlerFactory.getInstance().getTemporalityJdbcHandler(dataSource);
        assertNotSame(handler, TemporalityHandlerFactory.getInstance().getTemporalityJdbcHandler(dataSource));
        assertThrows(IllegalArgumentException.class, () -> TemporalityHandlerFactory.getInstance().getTemporalityJdbcHandler(null));
    }


    /**
     * A query timeout is set on every statement, rounded up to seconds; the factory rejects a timeout which is
     * not positive.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void queryTimeout() throws SQLException {
        List<String> statements = new ArrayList<>();
        List<Integer> timeouts = new ArrayList<>();
        TestDataSource dataSource = TestDataSource.newConnections(() -> recordQueryTimeouts(createConnection(), statements, timeouts));
        TemporalityJdbcHandler handler = new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill, Duration.ofMillis(1500));
        assertEquals(1, handler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        assertFalse(statements.isEmpty());
        assertEquals(Collections.nCopies(statements.size(), 2), timeouts, "statements: " + statements);

        // rounded up also below a millisecond; a very long timeout does not overflow
        statements.clear();
        timeouts.clear();
        handler = new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill, Duration.ofNanos(1_000_000_001L));
        assertEquals(1, handler.writeTemporalityRecord(record(VALUE_B, T1, T3), jdbcDao));
        assertFalse(statements.isEmpty());
        assertEquals(Collections.nCopies(statements.size(), 2), timeouts, "statements: " + statements);
        assertEquals(Integer.MAX_VALUE / 1000, SqlStatement.toTimeoutSeconds(Duration.ofSeconds(Long.MAX_VALUE, 1)));

        // the factory uses 30 seconds by default, another timeout or none
        final TemporalityHandlerFactory factory = TemporalityHandlerFactory.getInstance();
        assertFactoryTimeout(30, factory.getTemporalityJdbcHandler(dataSource), VALUE_A, statements, timeouts);
        assertFactoryTimeout(5, factory.getTemporalityJdbcHandler(dataSource, Duration.ofSeconds(5)), VALUE_B, statements, timeouts);
        assertFactoryTimeout(0, factory.getTemporalityJdbcHandler(dataSource, null), VALUE_A, statements, timeouts);

        TestDataSource shared = TestDataSource.shared(connection);
        assertThrows(IllegalArgumentException.class, () -> factory.getTemporalityJdbcHandler(shared, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> factory.getTemporalityJdbcHandler(shared, Duration.ofSeconds(-1)));
    }


    /**
     * Assert the query timeout of a handler: it is set on every statement of a write.
     *
     * @param seconds the expected timeout, 0 if none is set
     * @param handler the handler
     * @param value the value to write, not the stored one
     * @param statements the recorded statements
     * @param timeouts the recorded timeouts
     */
    private void assertFactoryTimeout(int seconds, ITemporalityHandler handler, String value, List<String> statements, List<Integer> timeouts) {
        statements.clear();
        timeouts.clear();
        assertEquals(1, handler.writeTemporalityRecord(record(value, T1, T3), jdbcDao));
        assertFalse(statements.isEmpty());
        int expected = statements.size();
        if (seconds == 0) {
            expected = 0;
        }
        assertEquals(Collections.nCopies(expected, seconds), timeouts, "statements: " + statements);
    }


    /**
     * Only plain SQL names are accepted as table name.
     */
    @Test
    public void invalidTableName() {
        TestDataSource dataSource = TestDataSource.shared(connection);
        assertThrows(IllegalArgumentException.class, () -> new MyRecordJdbcDAO(dataSource, "my_record; DROP TABLE my_record"));
        assertThrows(IllegalArgumentException.class, () -> new MyRecordJdbcDAO(dataSource, "1record"));
        assertEquals("app.my_record", new MyRecordJdbcDAO(dataSource, "app.my_record").getTableName());
    }


    /**
     * The JDBC handler writes into the table of an {@link com.github.toolarium.temporality.handler.jdbc.AbstractJdbcDaoService}.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void tableOfDao() throws SQLException {
        assertEquals(1, jdbcHandler.writeTemporalityRecord(record(VALUE_A, T1, T3), referenceDao));
        assertEquals(1, readAll(REFERENCE_TABLE, false).size());
        assertTrue(readAll(JDBC_TABLE, false).isEmpty());
    }


    /**
     * Two concurrent first writes of a new data key: the second waits for the lock row of the first one, so it sees the
     * committed record of the first one and ends it, like the in-memory handler does when the writes run one after the
     * other. Without the lock both would insert, and the records would overlap.
     *
     * @throws Exception in case of an error
     */
    @Test
    public void concurrentFirstWrites() throws Exception {
        Connection first = createConnection();
        first.setAutoCommit(false);
        try {
            TemporalityJdbcHandler firstHandler = new TemporalityJdbcHandler(TestDataSource.shared(first), referenceHandler::getMaxValidTill);
            final CountDownLatch locking = new CountDownLatch(1);
            TemporalityJdbcHandler secondHandler = new TemporalityJdbcHandler(TestDataSource.newConnections(() -> signalLock(createConnection(), locking)), referenceHandler::getMaxValidTill);
            assertEquals(1, firstHandler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));

            CompletableFuture<Integer> second = CompletableFuture.supplyAsync(() -> secondHandler.writeTemporalityRecord(record(VALUE_B, T2, T4), jdbcDao));
            assertWaiting(locking, Arrays.asList(second));
            first.commit();
            assertEquals(2, second.get(30, TimeUnit.SECONDS));
        } finally {
            first.close();
        }

        assertEquals(1, referenceHandler.writeTemporalityRecord(record(VALUE_A, T1, T3), referenceDao));
        assertEquals(2, referenceHandler.writeTemporalityRecord(record(VALUE_B, T2, T4), referenceDao));
        assertEquals(readAll(REFERENCE_TABLE, false), readAll(JDBC_TABLE, false));
    }


    /**
     * Two first writes of a new data key started at the same moment, repeated for several new data keys: both writes look
     * for the missing lock row at the same time, so both may insert it. Both writes must succeed (no deadlock), and the
     * stored records must be the same as if the writes had run one after the other, in either order.
     *
     * @throws Exception in case of an error
     */
    @Test
    public void simultaneousFirstWrites() throws Exception {
        final String orderAb = "orderAb";
        final String orderBa = "orderBa";
        referenceHandler.writeTemporalityRecord(new MyRecord(orderAb, VALUE_A, T1, T3), referenceDao);
        referenceHandler.writeTemporalityRecord(new MyRecord(orderAb, VALUE_B, T2, T4), referenceDao);
        referenceHandler.writeTemporalityRecord(new MyRecord(orderBa, VALUE_B, T2, T4), referenceDao);
        referenceHandler.writeTemporalityRecord(new MyRecord(orderBa, VALUE_A, T1, T3), referenceDao);
        final List<String> expectedAb = rowsOf(REFERENCE_TABLE, orderAb);
        final List<String> expectedBa = rowsOf(REFERENCE_TABLE, orderBa);

        TemporalityJdbcHandler handler = new TemporalityJdbcHandler(TestDataSource.newConnections(this::createConnection), referenceHandler::getMaxValidTill);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 20; i++) {
                final String key = "race" + i;
                CyclicBarrier start = new CyclicBarrier(2);
                Future<Integer> first = executor.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    return handler.writeTemporalityRecord(new MyRecord(key, VALUE_A, T1, T3), jdbcDao);
                });
                Future<Integer> second = executor.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    return handler.writeTemporalityRecord(new MyRecord(key, VALUE_B, T2, T4), jdbcDao);
                });
                assertNotNull(first.get(60, TimeUnit.SECONDS), "first write of " + key);
                assertNotNull(second.get(60, TimeUnit.SECONDS), "second write of " + key);

                // end the transaction of the test connection, so it sees the committed rows of the writes (e.g. on MySQL)
                connection.commit();
                List<String> actual = rowsOf(JDBC_TABLE, key);
                assertTrue(actual.equals(expectedAb) || actual.equals(expectedBa), "rows of " + key + ": " + actual);
            }
        } finally {
            executor.shutdownNow();
        }
    }


    /**
     * Several concurrent writes of the same existing data key: all of them succeed (no deadlock on the lock row), and the
     * stored records do not overlap.
     *
     * @throws Exception in case of an error
     */
    @Test
    public void concurrentWritesOfExistingKey() throws Exception {
        assertWrite(record(VALUE_A, T0, T7));
        connection.commit();

        assertEquals(0, writeParallel((thread, round) -> record("value" + thread + "-" + round, GRID[thread], GRID[thread + 1 + round % 4])), "repeated writes");
        // all writes lie within the first record, so there is neither an overlap nor a gap
        List<MyRecord> records = new ArrayList<>(jdbcDao.search(record(null, T0, T7)));
        records.sort(Comparator.comparing(MyRecord::getValidFrom));
        Instant end = T0;
        for (MyRecord stored : records) {
            assertEquals(end, stored.getValidFrom(), "records: " + records);
            end = stored.getValidTill();
        }
        assertEquals(T7, end);
    }


    /**
     * Several writes wait for the lock of the same existing data key at the same time: once it is released, they run one
     * after the other and all succeed (no deadlock between the waiting writes).
     *
     * @throws Exception in case of an error
     */
    @Test
    public void waitingWritesOfExistingKey() throws Exception {
        assertWrite(record(VALUE_A, T0, T7));
        connection.commit();

        Connection first = createConnection();
        first.setAutoCommit(false);
        ExecutorService executor = Executors.newFixedThreadPool(PARALLEL_WRITERS);
        try {
            TemporalityJdbcHandler firstHandler = new TemporalityJdbcHandler(TestDataSource.shared(first), referenceHandler::getMaxValidTill);
            final CountDownLatch locking = new CountDownLatch(PARALLEL_WRITERS);
            TemporalityJdbcHandler handler = new TemporalityJdbcHandler(TestDataSource.newConnections(() -> signalLock(createConnection(), locking)), referenceHandler::getMaxValidTill);
            assertEquals(3, firstHandler.writeTemporalityRecord(record(VALUE_B, T1, T2), jdbcDao));

            List<Future<Integer>> writers = new ArrayList<>();
            for (int i = 0; i < PARALLEL_WRITERS; i++) {
                final MyRecord record = record("waiting" + i, GRID[2 + i], GRID[3 + i]);
                writers.add(executor.submit(() -> handler.writeTemporalityRecord(record, jdbcDao)));
            }
            assertWaiting(locking, writers);
            first.commit();
            for (Future<Integer> writer : writers) {
                assertTrue(writer.get(60, TimeUnit.SECONDS) > 0);
            }
        } finally {
            executor.shutdownNow();
            first.close();
        }
        connection.commit();
        List<String> expected = new ArrayList<>(Arrays.asList(row(VALUE_A, T0, T1), row(VALUE_B, T1, T2), row(VALUE_A, T6, T7)));
        for (int i = 0; i < PARALLEL_WRITERS; i++) {
            expected.add(row("waiting" + i, GRID[2 + i], GRID[3 + i]));
        }
        Collections.sort(expected);
        assertEquals(expected, readAll(JDBC_TABLE, false));
    }


    /**
     * Concurrent first writes of different new data keys, which are neighbours in the index: all of them succeed (no
     * deadlock on the gaps between the data keys).
     *
     * @throws Exception in case of an error
     */
    @Test
    public void concurrentFirstWritesOfDifferentKeys() throws Exception {
        assertEquals(0, writeParallel((thread, round) -> new MyRecord("new" + (100 + round) + "-" + thread, VALUE_A, T1, T3)), "repeated writes");
        assertEquals(PARALLEL_WRITERS * PARALLEL_ROUNDS, readAll(JDBC_TABLE, false).size());
    }


    /**
     * Payloads which differ only in trailing spaces are different records, like in Java.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void trailingSpacesInPayload() throws SQLException {
        assertWrite(record(VALUE_A, T1, T3));
        assertWrite(record(VALUE_A + " ", T1, T3));
        assertWrite(record(VALUE_A + " ", T1, T3));
        assertWrite(record(VALUE_A, T1, T3));
        assertWrite(record("äö ", T1, T3));
        assertWrite(record("äö ", T1, T3));
    }


    /**
     * Data keys which differ only in trailing spaces are different data keys, like in Java: a write does not touch the
     * records of the other one.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void trailingSpacesInDataKey() throws SQLException {
        final String otherKey = KEY + " ";
        assertWrite(record(VALUE_A, T1, T5));
        assertWrite(new MyRecord(otherKey, VALUE_B, T2, T3));
        assertWrite(new MyRecord(otherKey, VALUE_C, T1, T6));
        assertWrite(record(VALUE_B, T2, T4));
        assertEquals(readAll(REFERENCE_TABLE, true), readAll(JDBC_TABLE, true));

        // the search of the DAO returns only the records of the exact data key
        for (String dataKey : new String[] {KEY, otherKey}) {
            List<MyRecord> records = jdbcDao.search(new MyRecord(dataKey, null, T1, T2));
            assertFalse(records.isEmpty());
            for (MyRecord stored : records) {
                assertEquals(dataKey, stored.getDataKey());
            }
        }
    }


    /**
     * Without savepoints (e.g. in a distributed transaction) a write joins the transaction of the caller as well.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void joinedTransactionWithoutSavepoint() throws SQLException {
        TemporalityJdbcHandler handler = new TemporalityJdbcHandler(TestDataSource.shared(withoutSavepoints(connection)), referenceHandler::getMaxValidTill);
        assertEquals(1, handler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        assertEquals(2, handler.writeTemporalityRecord(record(VALUE_B, T2, T4), jdbcDao));
        assertEquals(2, readAll(JDBC_TABLE, false).size());
    }


    /**
     * Two concurrent first writes of a new data key, the second one without savepoints: if its insert of the lock row is
     * rejected as duplicate, it still goes on and sees the committed record of the first one.
     *
     * @throws Exception in case of an error
     */
    @Test
    public void concurrentFirstWritesWithoutSavepoint() throws Exception {
        try (Connection first = createConnection(); Connection second = createConnection()) {
            first.setAutoCommit(false);
            second.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            second.setAutoCommit(false);
            TemporalityJdbcHandler firstHandler = new TemporalityJdbcHandler(TestDataSource.shared(first), referenceHandler::getMaxValidTill);
            final CountDownLatch locking = new CountDownLatch(1);
            TemporalityJdbcHandler secondHandler = new TemporalityJdbcHandler(TestDataSource.shared(signalLock(withoutSavepoints(second), locking)), referenceHandler::getMaxValidTill);
            assertEquals(1, firstHandler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
            CompletableFuture<Integer> write = CompletableFuture.supplyAsync(() -> secondHandler.writeTemporalityRecord(record(VALUE_B, T2, T4), jdbcDao));
            assertWaiting(locking, Arrays.asList(write));
            first.commit();
            assertEquals(2, write.get(30, TimeUnit.SECONDS));
            second.commit();
        }
        assertEquals(2, readAll(JDBC_TABLE, false).size());
    }


    /**
     * A write in a distributed (XA) transaction, which waits for another first write of the same new data key: it succeeds
     * and sees the committed record.
     *
     * @throws Exception in case of an error
     */
    @Test
    public void distributedTransaction() throws Exception {
        final XAConnection xaConnection = createXADataSource().getXAConnection();
        final Connection first = createConnection();
        try {
            first.setAutoCommit(false);
            TemporalityJdbcHandler firstHandler = new TemporalityJdbcHandler(TestDataSource.shared(first), referenceHandler::getMaxValidTill);
            assertEquals(1, firstHandler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));

            final Connection distributed = xaConnection.getConnection();
            distributed.setAutoCommit(false);
            final XAResource resource = xaConnection.getXAResource();
            final Xid xid = new TestXid();
            resource.start(xid, XAResource.TMNOFLAGS);
            final CountDownLatch locking = new CountDownLatch(1);
            TemporalityJdbcHandler handler = new TemporalityJdbcHandler(TestDataSource.shared(signalLock(distributed, locking)), referenceHandler::getMaxValidTill);
            CompletableFuture<Integer> second = CompletableFuture.supplyAsync(() -> handler.writeTemporalityRecord(record(VALUE_B, T2, T4), jdbcDao));
            assertWaiting(locking, Arrays.asList(second));
            first.commit();
            assertEquals(2, second.get(30, TimeUnit.SECONDS));
            assertEquals(1, handler.writeTemporalityRecord(new MyRecord("other", VALUE_C, T1, T3), jdbcDao));
            resource.end(xid, XAResource.TMSUCCESS);
            resource.commit(xid, true);
        } finally {
            first.close();
            xaConnection.close();
        }
        connection.commit();
        assertEquals(3, readAll(JDBC_TABLE, false).size());
    }


    /**
     * First writes of the same new data key started at the same moment, one in a distributed (XA) transaction and one in an
     * own transaction, repeated for several data keys: both succeed, and the stored records do not overlap.
     *
     * @throws Exception in case of an error
     */
    @Test
    public void simultaneousDistributedFirstWrites() throws Exception {
        final XAConnection xaConnection = createXADataSource().getXAConnection();
        final ExecutorService executor = Executors.newFixedThreadPool(2);
        try (Connection own = createConnection()) {
            final Connection distributed = xaConnection.getConnection();
            final XAResource resource = xaConnection.getXAResource();
            distributed.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            TemporalityJdbcHandler distributedHandler = new TemporalityJdbcHandler(TestDataSource.shared(distributed), referenceHandler::getMaxValidTill);
            TemporalityJdbcHandler ownHandler = new TemporalityJdbcHandler(TestDataSource.shared(own), referenceHandler::getMaxValidTill);
            for (int i = 0; i < 20; i++) {
                final String key = "xa" + i;
                CyclicBarrier start = new CyclicBarrier(2);
                Future<Integer> first = executor.submit(() -> {
                    distributed.setAutoCommit(false);
                    final Xid xid = new TestXid();
                    resource.start(xid, XAResource.TMNOFLAGS);
                    start.await(30, TimeUnit.SECONDS);
                    int result = distributedHandler.writeTemporalityRecord(new MyRecord(key, VALUE_A, T1, T3), jdbcDao);
                    resource.end(xid, XAResource.TMSUCCESS);
                    resource.commit(xid, true);
                    return result;
                });
                Future<Integer> second = executor.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    return ownHandler.writeTemporalityRecord(new MyRecord(key, VALUE_B, T2, T4), jdbcDao);
                });
                assertEquals(3, first.get(60, TimeUnit.SECONDS) + second.get(60, TimeUnit.SECONDS), "written records of " + key);
                connection.commit();
                List<MyRecord> records = jdbcDao.search(new MyRecord(key, null, T1, T4));
                assertEquals(2, records.size());
                assertTrue(TemporalityOverlapCheck.findOverlaps(records).isEmpty(), "records of " + key);
            }
        } finally {
            executor.shutdownNow();
            xaConnection.close();
        }
    }


    /**
     * If the connection can not be restored after the commit, the write fails but is not repeated, also if the error looks
     * like a deadlock.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void restoreFailsAfterCommit() throws SQLException {
        final SQLException deadlock = deadlock();
        final List<String> calls = new ArrayList<>();
        TestDataSource dataSource = TestDataSource.newConnections(() -> {
            Connection own = interceptConnection(createConnection(), calls, () -> null, null);
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                if ("setAutoCommit".equals(method.getName()) && Boolean.TRUE.equals(args[0])) {
                    throw deadlock;
                }
                try {
                    return method.invoke(own, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        });
        TemporalityJdbcHandler handler = new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill);
        TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> handler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        assertTrue(e.getMessage().contains("is written"), e.getMessage());
        assertFalse(e.isRepeatable());
        assertEquals(1, Collections.frequency(calls, "commit"));
        assertEquals(1, readAll(JDBC_TABLE, false).size());
    }


    /**
     * An open write of a new data key does not block the writes of the neighbouring data keys, neither
     * existing nor new ones. The table is filled, so the database uses the index like it does with real data.
     *
     * @throws Exception in case of an error
     */
    @Test
    public void neighbouringDataKeys() throws Exception {
        for (int i = 0; i < 2000; i++) {
            insertRow(jdbcDao, "fill" + (10000 + i), VALUE_A, T1, T3);
        }
        for (String dataKey : new String[] {"n100", "n200"}) {
            assertEquals(1, jdbcHandler.writeTemporalityRecord(new MyRecord(dataKey, VALUE_A, T1, T3), jdbcDao));
        }
        connection.commit();

        try (Connection first = createConnection(); Connection second = createConnection()) {
            // the default on MySQL and MariaDB is REPEATABLE READ, which locks the gaps
            first.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            first.setAutoCommit(false);
            TemporalityJdbcHandler firstHandler = new TemporalityJdbcHandler(TestDataSource.shared(first), referenceHandler::getMaxValidTill);
            TemporalityJdbcHandler secondHandler = new TemporalityJdbcHandler(TestDataSource.shared(second), referenceHandler::getMaxValidTill, Duration.ofSeconds(5));
            assertEquals(1, firstHandler.writeTemporalityRecord(new MyRecord("n150", VALUE_A, T1, T3), jdbcDao));
            try {
                for (String dataKey : new String[] {"n100", "n200"}) {
                    assertEquals(2, secondHandler.writeTemporalityRecord(new MyRecord(dataKey, VALUE_B, T2, T4), jdbcDao));
                }
                for (String dataKey : new String[] {"n149", "n151"}) {
                    assertEquals(1, secondHandler.writeTemporalityRecord(new MyRecord(dataKey, VALUE_B, T2, T4), jdbcDao));
                }
            } finally {
                first.rollback();
            }
        }
    }


    /**
     * Concurrent first writes with the data key null do not overlap, the first one is locked as well.
     *
     * @throws Exception in case of an error
     */
    @Test
    public void concurrentFirstWritesOfNullDataKey() throws Exception {
        try (Connection first = createConnection()) {
            first.setAutoCommit(false);
            TemporalityJdbcHandler firstHandler = new TemporalityJdbcHandler(TestDataSource.shared(first), referenceHandler::getMaxValidTill);
            final CountDownLatch locking = new CountDownLatch(1);
            TemporalityJdbcHandler secondHandler = new TemporalityJdbcHandler(TestDataSource.newConnections(() -> signalLock(createConnection(), locking)), referenceHandler::getMaxValidTill);
            assertEquals(1, firstHandler.writeTemporalityRecord(new MyRecord(null, VALUE_A, T1, T3), jdbcDao));
            CompletableFuture<Integer> second = CompletableFuture.supplyAsync(() -> secondHandler.writeTemporalityRecord(new MyRecord(null, VALUE_B, T2, T4), jdbcDao));
            assertWaiting(locking, Arrays.asList(second));
            first.commit();
            assertEquals(2, second.get(30, TimeUnit.SECONDS));
        }
        // a new transaction, so it sees the committed rows (e.g. on MySQL)
        connection.commit();
        final String noKey = null + SEPARATOR;
        assertEquals(Arrays.asList(noKey + VALUE_A + SEPARATOR + T1 + SEPARATOR + T2, noKey + VALUE_B + SEPARATOR + T2 + SEPARATOR + T4), readAll(JDBC_TABLE, false));
    }


    /**
     * The name of the lock table can be set. It must exist if it must not be created; the error then contains the statement which
     * creates it, and the handler works with a table created by this statement.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void lockTableSettings() throws SQLException {
        final String ownTable = "my_own_lock";
        dropTable(ownTable);
        final TestDataSource dataSource = TestDataSource.newConnections(this::createConnection);
        final TemporalityHandlerFactory factory = TemporalityHandlerFactory.getInstance();
        final TemporalityLockTable noDdl = new TemporalityLockTable().setTableName(ownTable).setAllowDdl(false);
        TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> factory.getTemporalityJdbcHandler(dataSource, null, noDdl));
        assertFalse(e.isRepeatable(), e.getMessage());
        final String createTable = e.getMessage().substring(e.getMessage().indexOf("CREATE TABLE " + ownTable));

        connection.setAutoCommit(true);
        try (Statement statement = connection.createStatement()) {
            statement.execute(createTable);
        }
        assertEquals(1, factory.getTemporalityJdbcHandler(dataSource, null, noDdl).writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        assertEquals(1, countRows(ownTable));
        assertEquals(0, countRows(LOCK_TABLE));

        // the handler creates it itself
        dropTable(ownTable);
        ITemporalityHandler handler = factory.getTemporalityJdbcHandler(dataSource, null, new TemporalityLockTable().setTableName(ownTable));
        assertEquals(2, handler.writeTemporalityRecord(record(VALUE_B, T2, T4), jdbcDao));
        assertEquals(1, countRows(ownTable));
        dropTable(ownTable);
        connection.setAutoCommit(false);
    }


    /**
     * The name of the lock table can contain the schema.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void lockTableWithSchema() throws SQLException {
        String schema = connection.getSchema();
        if (schema == null) {
            // MySQL and MariaDB
            schema = connection.getCatalog();
        }
        final String tableName = schema + ".my_schema_lock";
        connection.setAutoCommit(true);
        dropTable(tableName);
        final TestDataSource dataSource = TestDataSource.newConnections(this::createConnection);
        final TemporalityLockTable lockTable = new TemporalityLockTable().setTableName(tableName);
        for (int i = 0; i < 2; i++) {
            // the second handler finds the table of the first one
            ITemporalityHandler handler = TemporalityHandlerFactory.getInstance().getTemporalityJdbcHandler(dataSource, null, lockTable);
            assertEquals(1, handler.writeTemporalityRecord(new MyRecord(KEY + i, VALUE_A, T1, T3), jdbcDao));
        }
        assertEquals(2, countRows(tableName));
        dropTable(tableName);
        connection.setAutoCommit(false);
    }


    /**
     * An empty text as data key: Oracle stores it as null, so it is rejected there; the other databases handle it like any other.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void emptyDataKey() throws SQLException {
        final MyRecord first = new MyRecord("", VALUE_A, T1, T3);
        if (TemporalityJdbcDialect.ORACLE.equals(TemporalityJdbcDialect.detect(connection))) {
            assertThrows(IllegalArgumentException.class, () -> jdbcHandler.writeTemporalityRecord(first, jdbcDao));
            assertTrue(readAll(JDBC_TABLE, false).isEmpty());
            return;
        }
        assertWrite(first);
        assertWrite(new MyRecord("", VALUE_B, T2, T4));
    }


    /**
     * Several instances started at the same time create the lock table together: each of them has found that it is missing before the first
     * one creates it.
     *
     * @throws Exception in case of an error
     */
    @Test
    public void simultaneousLockTableCreation() throws Exception {
        final CyclicBarrier creating = new CyclicBarrier(PARALLEL_WRITERS);
        final TestDataSource dataSource = TestDataSource.newConnections(() -> waitBeforeCreateTable(createConnection(), creating));
        ExecutorService executor = Executors.newFixedThreadPool(PARALLEL_WRITERS);
        connection.setAutoCommit(true);
        try {
            for (int i = 0; i < 5; i++) {
                dropTable(LOCK_TABLE);
                CyclicBarrier start = new CyclicBarrier(PARALLEL_WRITERS);
                List<Future<TemporalityJdbcHandler>> handlers = new ArrayList<>();
                for (int j = 0; j < PARALLEL_WRITERS; j++) {
                    handlers.add(executor.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        return new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill);
                    }));
                }
                for (Future<TemporalityJdbcHandler> handler : handlers) {
                    assertNotNull(handler.get(60, TimeUnit.SECONDS));
                }
            }
        } finally {
            executor.shutdownNow();
            connection.setAutoCommit(false);
        }
        assertEquals(0, countRows(LOCK_TABLE));
    }


    /**
     * The lock table is checked in another thread, so a transaction which is bound to the thread of the caller is not used.
     */
    @Test
    public void lockTableNotInTransactionOfCaller() {
        List<Thread> threads = Collections.synchronizedList(new ArrayList<>());
        TestDataSource dataSource = TestDataSource.newConnections(() -> {
            threads.add(Thread.currentThread());
            return createConnection();
        });
        assertNotNull(new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill));
        assertEquals(1, threads.size());
        assertFalse(threads.contains(Thread.currentThread()));

        // a lost connection is repeatable
        TestDataSource lost = TestDataSource.newConnections(() -> {
            throw new SQLException("no connection", "08001");
        });
        assertTrue(assertThrows(TemporalityDatabaseException.class, () -> new TemporalityJdbcHandler(lost, referenceHandler::getMaxValidTill)).isRepeatable());
    }


    /**
     * A write in an own transaction is repeated after a deadlock, but not without end.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void repeatAfterDeadlock() throws SQLException {
        final SQLException deadlock = deadlock();
        final List<String> calls = new ArrayList<>();
        TestDataSource dataSource = TestDataSource.newConnections(() -> interceptConnection(createConnection(), calls, () -> {
            if (Collections.frequency(calls, "commit") <= 2) {
                return deadlock;
            }
            return null;
        }, null));
        TemporalityJdbcHandler handler = new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill);
        assertEquals(1, handler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        assertEquals(3, Collections.frequency(calls, "commit"));
        assertEquals(2, Collections.frequency(calls, ROLLBACK));
        assertEquals(1, readAll(JDBC_TABLE, false).size());

        connection.commit();
        calls.clear();
        dataSource = TestDataSource.newConnections(() -> interceptConnection(createConnection(), calls, () -> deadlock, null));
        TemporalityJdbcHandler failingHandler = new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill);
        TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> failingHandler.writeTemporalityRecord(record(VALUE_B, T2, T4), jdbcDao));
        assertTrue(e.isRepeatable());
        assertEquals(5, Collections.frequency(calls, "commit"));
        assertEquals(1, readAll(JDBC_TABLE, false).size());
    }


    /**
     * The query timeout of the DAO is set on every statement; a timeout which is not positive is rejected.
     */
    @Test
    public void queryTimeoutOfDao() {
        List<String> statements = new ArrayList<>();
        List<Integer> timeouts = new ArrayList<>();
        TestDataSource dataSource = TestDataSource.newConnections(() -> recordQueryTimeouts(createConnection(), statements, timeouts));
        MyRecordJdbcDAO dao = new MyRecordJdbcDAO(dataSource, null, Duration.ofMillis(1500));
        insertRow(dao, KEY, VALUE_A, T1, T3);
        MyRecord stored = dao.search(record(null, T1, T3)).get(0);
        dao.write(TemporalityActionType.UPDATE, stored);
        dao.delete(stored);
        assertTrue(dao.search(stored).isEmpty());
        assertTrue(statements.size() >= 5, "statements: " + statements);
        assertEquals(Collections.nCopies(statements.size(), 2), timeouts, "statements: " + statements);
        assertThrows(IllegalArgumentException.class, () -> new MyRecordJdbcDAO(dataSource, null, Duration.ZERO));
    }


    /**
     * Large texts which differ only in trailing spaces and large binaries which differ only in trailing zeros are different.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void trailingSpacesInLargeObjects() throws SQLException {
        assertLobWrite(lob("text", new byte[] {1, 2}, CODE, T1, T3));
        assertEquals(ONE_CHANGE, assertLobWrite(lob("text ", new byte[] {1, 2}, CODE, T1, T3)));
        assertEquals(UNCHANGED, assertLobWrite(lob("text ", new byte[] {1, 2}, CODE, T1, T3)));
        assertEquals(ONE_CHANGE, assertLobWrite(lob("text ", new byte[] {1, 2, 0}, CODE, T1, T3)));
        assertEquals(UNCHANGED, assertLobWrite(lob("text ", new byte[] {1, 2, 0}, CODE, T1, T3)));
    }


    /**
     * A write which fails in the transaction of the caller undoes its own changes: the caller can go on and commit without
     * a partial change, and the earlier changes of the transaction are kept.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void joinedTransactionFailure() throws SQLException {
        assertEquals(1, jdbcHandler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        List<String> before = readAll(JDBC_TABLE, true);

        // Case D: ends the stored record, then the insert fails because the payload is longer than its column
        TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> jdbcHandler.writeTemporalityRecord(record(tooLongPayload(), T2, T4), jdbcDao));
        assertFalse(e.isRepeatable(), e.getMessage());
        assertEquals(before, readAll(JDBC_TABLE, true));
        assertEquals(2, jdbcHandler.writeTemporalityRecord(record(VALUE_B, T2, T4), jdbcDao));
        connection.commit();
        assertEquals(2, readAll(JDBC_TABLE, true).size());
    }


    /**
     * A write in a transaction of the caller which works with outdated data (isolation level stricter than READ COMMITTED), for
     * an existing and for a new data key: another write was committed in the meantime. The records never overlap: the write
     * either sees the other record, or fails with a repeatable error and succeeds in a new transaction.
     *
     * @throws Exception in case of an error
     */
    @Test
    public void outdatedJoinedTransaction() throws Exception {
        assertEquals(1, jdbcHandler.writeTemporalityRecord(record(VALUE_A, T0, T1), jdbcDao));
        connection.commit();
        for (String dataKey : new String[] {KEY, "newKey"}) {
            try (Connection own = createConnection(); Connection outdated = createConnection()) {
                outdated.setTransactionIsolation(getOutdatedIsolation(outdated));
                outdated.setAutoCommit(false);
                readSnapshot(outdated);
                TemporalityJdbcHandler ownHandler = new TemporalityJdbcHandler(TestDataSource.shared(own), referenceHandler::getMaxValidTill);
                assertEquals(1, ownHandler.writeTemporalityRecord(new MyRecord(dataKey, VALUE_B, T2, T4), jdbcDao));

                TemporalityJdbcHandler outdatedHandler = new TemporalityJdbcHandler(TestDataSource.shared(outdated), referenceHandler::getMaxValidTill);
                final MyRecord record = new MyRecord(dataKey, VALUE_C, T3, T5);
                try {
                    assertEquals(2, outdatedHandler.writeTemporalityRecord(record, jdbcDao));
                } catch (TemporalityDatabaseException e) {
                    assertTrue(e.isRepeatable(), e.getMessage());
                    outdated.rollback();
                    assertEquals(2, outdatedHandler.writeTemporalityRecord(record, jdbcDao));
                }
                outdated.commit();
            }
            connection.commit();
            // both ways are correct, but the result must be the same
            List<String> expected = new ArrayList<>(Arrays.asList(row(VALUE_B, T2, T3), row(VALUE_C, T3, T5)));
            if (KEY.equals(dataKey)) {
                expected.add(0, row(VALUE_A, T0, T1));
            }
            assertEquals(expected, rowsOf(JDBC_TABLE, dataKey).stream().map(r -> KEY + SEPARATOR + r).collect(Collectors.toList()), "records of " + dataKey);
        }
    }


    /**
     * A lock table which does not accept a row with only the key: the write fails with the error of the database, which is not
     * repeatable.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void unusableLockTable() throws SQLException {
        connection.setAutoCommit(true);
        dropTable(LOCK_TABLE);
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE " + LOCK_TABLE + " (lock_key " + getColumnType(ColumnType.TEXT) + " NOT NULL PRIMARY KEY, extra " + getColumnType(ColumnType.TEXT) + " NOT NULL)");
        }
        connection.setAutoCommit(false);
        TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> jdbcHandler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        assertTrue(e.getCause() instanceof SQLException);
        assertFalse(e.isRepeatable(), e.getMessage());
        assertTrue(readAll(JDBC_TABLE, false).isEmpty());
    }


    /**
     * Drop a table if it exists; the connection must be in auto-commit mode.
     *
     * @param tableName the table
     * @throws SQLException in case of an error of the connection
     */
    private void dropTable(String tableName) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE " + tableName);
        } catch (SQLException e) {
            // the table does not exist yet
            assertFalse(connection.isClosed());
        }
    }


    /**
     * Count the rows of a table.
     *
     * @param tableName the table
     * @return the number of rows
     * @throws SQLException in case of an error
     */
    private int countRows(String tableName) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
            assertTrue(resultSet.next());
            return resultSet.getInt(1);
        }
    }


    /**
     * Start the transaction of a connection by a read of another table, so its data is fixed.
     *
     * @param connection the connection
     * @throws SQLException in case of an error
     */
    private void readSnapshot(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery("SELECT COUNT(*) FROM " + REFERENCE_TABLE)) {
            assertTrue(resultSet.next());
        }
    }


    /**
     * If the connection can not be closed after the commit, the error of the handler and of the DAO says that the record is written
     * or deleted.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void closeFailsAfterCommit() throws SQLException {
        TestDataSource dataSource = TestDataSource.newConnections(() -> {
            Connection own = createConnection();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                try {
                    Object result = method.invoke(own, args);
                    if ("close".equals(method.getName())) {
                        throw new SQLException("close failed", "08006");
                    }
                    return result;
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        });
        TemporalityJdbcHandler handler = new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill);
        TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> handler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        assertTrue(e.getMessage().contains("is written"), e.getMessage());
        assertFalse(e.isRepeatable());
        assertEquals(1, readAll(JDBC_TABLE, false).size());

        MyRecordJdbcDAO dao = new MyRecordJdbcDAO(dataSource, null);
        final MyRecord stored = jdbcDao.search(record(null, T1, T3)).get(0);
        connection.commit();
        e = assertThrows(TemporalityDatabaseException.class, () -> dao.write(TemporalityActionType.CREATE, record(VALUE_B, T3, T4)));
        assertTrue(e.getMessage().contains("is written"), e.getMessage());
        assertFalse(e.isRepeatable());
        e = assertThrows(TemporalityDatabaseException.class, () -> dao.write(TemporalityActionType.TERMINATE, stored));
        assertTrue(e.getMessage().contains("is written"), e.getMessage());
        e = assertThrows(TemporalityDatabaseException.class, () -> dao.delete(stored));
        assertTrue(e.getMessage().contains("is deleted"), e.getMessage());
        assertEquals(1, readAll(JDBC_TABLE, false).size());
    }


    /**
     * The DAO rejects null records, and it does not delete a record without primary key.
     */
    @Test
    public void nullRecordOfDao() {
        final String message = "record must not be null";
        assertEquals(message, assertThrows(IllegalArgumentException.class, () -> jdbcDao.write(TemporalityActionType.CREATE, (MyRecord) null)).getMessage());
        assertEquals(message, assertThrows(IllegalArgumentException.class, () -> jdbcDao.delete(null)).getMessage());
        assertEquals("primaryKey of the record must not be null", assertThrows(IllegalArgumentException.class, () -> jdbcDao.delete(record(VALUE_A, T1, T3))).getMessage());
        assertEquals("recordFilter must not be null", assertThrows(IllegalArgumentException.class, () -> jdbcDao.search(null)).getMessage());
        assertEquals("recordFilter must not be null", assertThrows(IllegalArgumentException.class, () -> jdbcDao.search(null, T1)).getMessage());
    }


    /**
     * A record class without annotations is rejected.
     */
    @Test
    public void missingAnnotation() {
        assertThrows(IllegalArgumentException.class, () -> TemporalityJdbcMapping.of(String.class));
    }


    /**
     * Large text, large binary and fixed length text payload: compared in the database without loading the values. The
     * values are larger than the limits of a plain string binding (e.g. 32 KB on Oracle).
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void largeObjects() throws SQLException {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < 100_000; i++) {
            builder.append((char) ('a' + i % 26));
        }
        final String text = builder.toString();
        final byte[] data = new byte[50_000];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) i;
        }
        final byte[] changedData = data.clone();
        changedData[data.length - 1]++;

        assertEquals(ONE_CHANGE, assertLobWrite(lob(text, data, CODE, T1, T3)));
        assertEquals(UNCHANGED, assertLobWrite(lob(text, data, CODE, T1, T3)));
        assertEquals(UNCHANGED, assertLobWrite(lob(text, data, "ab ", T1, T3)));
        assertLobWrite(lob(text + "z", data, CODE, T1, T3));
        assertLobWrite(lob(text + "z", changedData, CODE, T1, T3));
        assertLobWrite(lob(text + "z", changedData, "AB", T1, T3));
        assertLobWrite(lob(text, data, CODE, T2, T4));
        assertLobWrite(lob(null, null, null, T5, T6));
        assertEquals(UNCHANGED, assertLobWrite(lob(null, null, null, T5, T6)));
    }


    /**
     * A payload column which the database can not compare exactly (floating point) is rejected.
     */
    @Test
    public void rejectedColumnType() {
        MyRecord record = new MyFloatRecord(KEY, "1", T1, T3);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> jdbcHandler.writeTemporalityRecord(record, new MyRecordDAO()));
        assertTrue(e.getMessage().contains("can not compare exactly"), e.getMessage());
    }


    /**
     * A validity column which does not store an exact point in time is rejected by the handler and the DAO, and nothing is stored.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void rejectedValidityColumnType() throws SQLException {
        final String tableName = "wrong_type_record";
        String validType = " TIMESTAMP\\(6\\) WITH TIME ZONE";
        String wrongType = " TIMESTAMP(6)";
        if (TemporalityJdbcDialect.MYSQL.equals(TemporalityJdbcDialect.detect(connection))) {
            validType = " DATETIME\\(6\\)";
        } else if (TemporalityJdbcDialect.SQL_SERVER.equals(TemporalityJdbcDialect.detect(connection))) {
            validType = " DATETIMEOFFSET\\(6\\)";
            wrongType = " DATETIME2(6)";
        }
        connection.setAutoCommit(true);
        for (String column : new String[] {"valid_from", "valid_till"}) {
            try (Statement statement = connection.createStatement()) {
                for (String sql : getCreateTableStatements(tableName, "payload " + getColumnType(ColumnType.TEXT))) {
                    statement.execute(sql.replaceFirst(column + validType, column + wrongType));
                }
                try {
                    MyRecordJdbcDAO dao = new MyRecordJdbcDAO(TestDataSource.shared(connection), tableName);
                    MyRecord record = new MyRecord(KEY, VALUE_A, T1, T3);
                    for (Executable call : List.<Executable>of(() -> jdbcHandler.writeTemporalityRecord(record, dao), () -> dao.write(TemporalityActionType.CREATE, record), () -> dao.search(record))) {
                        IllegalStateException e = assertThrows(IllegalStateException.class, call);
                        assertTrue(e.getMessage().startsWith("The validity column " + column + " of the table " + tableName + " has the type "), e.getMessage());
                    }
                    try (ResultSet resultSet = statement.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
                        assertTrue(resultSet.next());
                        assertEquals(0, resultSet.getInt(1));
                    }
                } finally {
                    for (String sql : getDropTableStatements(tableName)) {
                        statement.execute(sql);
                    }
                }
            }
        }
        connection.setAutoCommit(false);
    }


    /**
     * Stored records with the same start which already overlap: the new record is stored only once, and only the record which
     * ends last keeps its rest.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void overlappingRecordsWithSameStart() throws SQLException {
        final String prefix = KEY + SEPARATOR;
        final String rest = prefix + VALUE_A + SEPARATOR + T3 + SEPARATOR + T5;
        final String expected = prefix + VALUE_C + SEPARATOR + T1 + SEPARATOR + T3;
        for (MyRecordJdbcDAO dao : new MyRecordJdbcDAO[] {referenceDao, jdbcDao}) {
            insertRow(dao, KEY, VALUE_A, T1, T5);
            insertRow(dao, KEY, VALUE_B, T1, T4);
            insertRow(dao, KEY, VALUE_B, T1, T3);
        }
        assertWrite(record(VALUE_C, T1, T3));
        assertEquals(Arrays.asList(rest, expected), readAll(JDBC_TABLE, false));

        // the identical record is stored already: only the overlap is removed
        for (MyRecordJdbcDAO dao : new MyRecordJdbcDAO[] {referenceDao, jdbcDao}) {
            insertRow(dao, KEY, VALUE_B, T1, T4);
        }
        assertEquals(ONE_CHANGE, assertWrite(record(VALUE_C, T1, T3)));
        assertEquals(Arrays.asList(rest, prefix + VALUE_B + SEPARATOR + T3 + SEPARATOR + T4, expected), readAll(JDBC_TABLE, false));
    }


    /**
     * Stored records with the same start which already overlap, and a new record with the primary key of the shorter one: it
     * replaces this one, and the longer one keeps its rest.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void overlappingRecordsWithPrimaryKey() throws SQLException {
        for (MyRecordJdbcDAO dao : new MyRecordJdbcDAO[] {referenceDao, jdbcDao}) {
            insertRow(dao, KEY, VALUE_A, T1, T5);
            insertRow(dao, KEY, VALUE_B, T1, T4);
        }
        assertEquals("result 2", assertWrite(new MyRecord(2L, KEY, VALUE_C, T1, T3)));
        assertEquals(readAll(REFERENCE_TABLE, true), readAll(JDBC_TABLE, true));
        assertEquals(Arrays.asList(KEY + SEPARATOR + VALUE_A + SEPARATOR + T3 + SEPARATOR + T5, KEY + SEPARATOR + VALUE_C + SEPARATOR + T1 + SEPARATOR + T3),
                     readAll(JDBC_TABLE, false));
    }


    /**
     * Random stored records which overlap, also open-ended ones, with the same end and with a null data key; the new record has
     * no primary key, the one of a stored record or an unknown one: both handlers give the same result, and the new record is
     * stored exactly once.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void randomOverlappingRecords() throws SQLException {
        Random random = new Random(815);
        for (int i = 0; i < 100; i++) {
            String dataKey = KEY + i;
            if (random.nextInt(5) == 0) {
                dataKey = null;
            }
            for (int j = 0; j < 4; j++) {
                int start = random.nextInt(2);
                Instant end = null;
                if (random.nextInt(5) > 0) {
                    end = GRID[start + 1 + random.nextInt(3)];
                }
                insertRow(referenceDao, dataKey, VALUE_A + j, GRID[start], end);
                insertRow(jdbcDao, dataKey, VALUE_A + j, GRID[start], end);
            }

            int from = random.nextInt(2);
            MyRecord record = new MyRecord(dataKey, VALUE_A + random.nextInt(6), GRID[from], GRID[from + 1 + random.nextInt(3)]);
            MyRecord referenceRecord = record.clone();
            int choice = random.nextInt(10);
            if (choice < 4) {
                // the rows were inserted in the same order, but their primary keys can differ between the tables
                record.setPrimaryKey(lastPrimaryKeys(jdbcDao, record).get(choice));
                referenceRecord.setPrimaryKey(lastPrimaryKeys(referenceDao, record).get(choice));
            } else if (choice == 4) {
                record.setPrimaryKey(99999L);
                referenceRecord.setPrimaryKey(99999L);
            }
            assertEquals(run(() -> referenceHandler.writeTemporalityRecord(referenceRecord, referenceDao)), run(() -> jdbcHandler.writeTemporalityRecord(record, jdbcDao)), "Result of " + record);
            List<String> rows = readAll(JDBC_TABLE, false);
            assertEquals(readAll(REFERENCE_TABLE, false), rows, "Rows after " + record);
            String row = dataKey + SEPARATOR + record.getValue() + SEPARATOR + record.getValidFrom() + SEPARATOR + record.getValidTill();
            assertEquals(1, Collections.frequency(rows, row), row);
        }
    }


    /**
     * Get the primary keys of the four rows of a data key which were inserted last.
     *
     * @param dao the DAO
     * @param filter the record with the data key
     * @return the primary keys, highest first
     */
    private List<Long> lastPrimaryKeys(MyRecordJdbcDAO dao, MyRecord filter) {
        List<Long> result = new ArrayList<>();
        for (MyRecord record : dao.search(filter)) {
            result.add(record.getPrimaryKey());
        }
        result.sort(Collections.reverseOrder());
        return result.subList(0, 4);
    }


    /**
     * Random writes of several data keys on a small grid of instants, so boundaries meet often.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void randomWrites() throws SQLException {
        Random random = new Random(4711);
        for (int i = 0; i < 400; i++) {
            String dataKey = KEYS[random.nextInt(KEYS.length)];
            String value = VALUES[random.nextInt(VALUES.length)];
            int from = random.nextInt(GRID.length - 1);
            int till = from + 1 + random.nextInt(GRID.length - from - 1);
            if (random.nextInt(20) == 0) {
                // invalid interval
                till = from;
            }
            if (random.nextInt(25) == 0) {
                // zero-length record, like the normalizer terminates
                for (MyRecordJdbcDAO dao : new MyRecordJdbcDAO[] {referenceDao, jdbcDao}) {
                    insertRow(dao, dataKey, value, GRID[from], GRID[from]);
                }
            }
            assertWrite(new MyRecord(dataKey, value, GRID[from], GRID[till]));
        }
    }


    /**
     * The stored validity does not depend on the time zone of the application: two starts with the same local time, before and
     * after the end of daylight saving time, are different. On MySQL and MariaDB the columns contain UTC. No other test runs at the same
     * time, because the time zone is a setting of the whole JVM.
     *
     * @throws SQLException in case of an error
     */
    @Test
    @ResourceLock(Resources.GLOBAL)
    public void daylightSavingTime() throws SQLException {
        final Instant first = Instant.parse("2025-10-26T00:30:00Z");
        final Instant second = Instant.parse("2025-10-26T01:30:00Z");
        final Instant max = ITemporalityHandler.DEFAULT_MAX_VALID_TILL;
        final TimeZone timeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Zurich"));
        try {
            TestDataSource dataSource = TestDataSource.newConnections(this::createConnection);
            TemporalityJdbcHandler handler = new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill);
            MyRecordJdbcDAO dao = new MyRecordJdbcDAO(dataSource, null);
            for (ITemporalityHandler writer : new ITemporalityHandler[] {handler, referenceHandler}) {
                final String dataKey = writer.getClass().getSimpleName();
                assertEquals(1, writer.writeTemporalityRecord(new MyRecord(dataKey, VALUE_A, first, max), dao));
                assertEquals(2, writer.writeTemporalityRecord(new MyRecord(dataKey, VALUE_B, second, max), dao));
                List<MyRecord> stored = new ArrayList<>(dao.search(new MyRecord(dataKey, null, first, max)));
                stored.sort((a, b) -> a.getValidFrom().compareTo(b.getValidFrom()));
                assertEquals(2, stored.size());
                assertEquals(first, stored.get(0).getValidFrom());
                assertEquals(second, stored.get(0).getValidTill());
                assertEquals(second, stored.get(1).getValidFrom());
                assertEquals(max, stored.get(1).getValidTill());
            }
        } finally {
            TimeZone.setDefault(timeZone);
        }

        if (TemporalityJdbcDialect.MYSQL.equals(TemporalityJdbcDialect.detect(connection))) {
            try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery("SELECT CAST(MIN(valid_from) AS CHAR) FROM " + JDBC_TABLE)) {
                assertTrue(resultSet.next());
                assertTrue(resultSet.getString(1).startsWith("2025-10-26 00:30:00"), resultSet.getString(1));
            }
        }
    }


    /**
     * A changed text is written, although a collation which ignores the width of characters (SQL Server) treats it as equal.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void changedCharacterWidth() throws SQLException {
        final String wide = "m" + Character.toString(0xb2);
        final String normal = "m2";
        assertEquals(ONE_CHANGE, assertWrite(record(wide, T1, T5)));
        assertEquals(ONE_CHANGE, assertWrite(record(normal, T1, T5)));
        assertEquals(UNCHANGED, assertWrite(record(normal, T1, T5)));

        final byte[] data = {1};
        assertEquals(ONE_CHANGE, assertLobWrite(lob(wide, data, wide, T1, T5)));
        assertEquals(ONE_CHANGE, assertLobWrite(lob(normal, data, wide, T1, T5)));
        assertEquals(ONE_CHANGE, assertLobWrite(lob(normal, data, normal, T1, T5)));
        assertEquals(UNCHANGED, assertLobWrite(lob(normal, data, normal, T1, T5)));
    }


    /**
     * A binary data key and payload which are shorter than their columns of fixed length are found, other ones are not.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void fixedLengthBinary() throws SQLException {
        String type = "BINARY(4)";
        if (TemporalityJdbcDialect.POSTGRESQL.equals(TemporalityJdbcDialect.detect(connection))) {
            type = "BYTEA";
        } else if (TemporalityJdbcDialect.ORACLE.equals(TemporalityJdbcDialect.detect(connection))) {
            type = "RAW(4)";
        }
        final String tableName = createTableWithDataKey(type, type);
        final byte[] value = {1};
        try (PreparedStatement preparedStatement = connection.prepareStatement("INSERT INTO " + tableName + " (data_key, payload, valid_from) VALUES (?, ?, CURRENT_TIMESTAMP)")) {
            preparedStatement.setBytes(1, value);
            preparedStatement.setBytes(2, value);
            assertEquals(1, preparedStatement.executeUpdate());
        }
        assertEquals(1, countBinary(tableName, value, value), type);
        assertEquals(0, countBinary(tableName, new byte[] {2}, value), type);
        assertEquals(0, countBinary(tableName, value, new byte[] {1, 1}), type);

        // the database can return it with the zeros
        try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery("SELECT data_key FROM " + tableName)) {
            assertTrue(resultSet.next());
            final int jdbcType = resultSet.getMetaData().getColumnType(1);
            final String typeName = resultSet.getMetaData().getColumnTypeName(1);
            assertTrue(TemporalityJdbcColumns.isSameValue(value, resultSet, 1, jdbcType, typeName), type);
            assertFalse(TemporalityJdbcColumns.isSameValue(new byte[] {1, 1}, resultSet, 1, jdbcType, typeName), type);
        }
        connection.commit();
    }


    /**
     * Count the rows with a binary data key and payload.
     *
     * @param tableName the table name
     * @param dataKey the data key
     * @param payload the payload
     * @return the number of rows
     * @throws SQLException in case of an error
     */
    private int countBinary(String tableName, byte[] dataKey, byte[] payload) throws SQLException {
        TemporalityJdbcColumns columns = TemporalityJdbcColumns.read(connection, TemporalityJdbcMapping.of(MyRecord.class), tableName, 0);
        SqlStatement statement = new SqlStatement().append("SELECT COUNT(*) FROM ").append(tableName).append(" WHERE ");
        columns.appendDataKeyEquals(statement, "data_key", dataKey);
        columns.appendEquals(statement, Arrays.asList((Object) payload));
        try (PreparedStatement preparedStatement = statement.prepare(connection, 0); ResultSet resultSet = preparedStatement.executeQuery()) {
            assertTrue(resultSet.next());
            return resultSet.getInt(1);
        }
    }


    /**
     * A data key column of fixed length, which the database fills with spaces: the stored records are found, also with trailing
     * spaces in the data key.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void fixedLengthDataKey() throws SQLException {
        final TestDataSource dataSource = TestDataSource.shared(connection);
        for (String type : new String[] {"CHAR(10)", "NCHAR(10)"}) {
            final String tableName = createTableWithDataKey(type);
            MyRecordJdbcDAO dao = new MyRecordJdbcDAO(dataSource, tableName);
            String dataKey = "abc";
            for (ITemporalityHandler writer : new ITemporalityHandler[] {jdbcHandler, referenceHandler}) {
                assertEquals(1, writer.writeTemporalityRecord(new MyRecord(dataKey, VALUE_A, T1, T5), dao), type);
                assertEquals(2, writer.writeTemporalityRecord(new MyRecord(dataKey, VALUE_B, T2, T5), dao), type);
                assertEquals(2, writer.writeTemporalityRecord(new MyRecord(dataKey + " ", VALUE_C, T3, T5), dao), type);
                assertEquals(3, dao.search(new MyRecord(dataKey, null, T1, T5)).size(), type);
                dataKey = "abcd";
            }
            connection.commit();
        }
    }


    /**
     * A table which allows only one record per data key and validTill: splitting a record (Case F, H) shortens it before its rest
     * is inserted, also if the record is open-ended.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void uniqueValidTill() throws SQLException {
        for (String tableName : new String[] {REFERENCE_TABLE, JDBC_TABLE}) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE UNIQUE INDEX " + tableName + "_uk ON " + tableName + " (valid_till, data_key)");
            }
        }
        assertWrite(record(VALUE_A, T1, T4));
        assertWrite(record(VALUE_B, T2, T3));
        assertWrite(record(VALUE_A, T4, T7));
        assertWrite(record(VALUE_B, T4, T5));
        assertEquals(5, readAll(JDBC_TABLE, false).size());

        insertRow(referenceDao, KEYS[0], VALUE_A, T1, null);
        insertRow(jdbcDao, KEYS[0], VALUE_A, T1, null);
        assertWrite(new MyRecord(KEYS[0], VALUE_B, T2, T3));
        assertEquals(3, rowsOf(JDBC_TABLE, KEYS[0]).size());

        // a terminated record at the start of the new record is deleted before another record ends there
        insertRow(jdbcDao, KEYS[1], VALUE_A, T1, T5);
        insertRow(jdbcDao, KEYS[1], VALUE_C, T2, T2);
        assertEquals(4, jdbcHandler.writeTemporalityRecord(new MyRecord(KEYS[1], VALUE_B, T2, T3), jdbcDao));
        assertEquals(3, rowsOf(JDBC_TABLE, KEYS[1]).size());
    }


    /**
     * A text as data key of a UUID column, which SQL Server returns in upper case: both handlers find the stored records.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void uuidDataKey() throws SQLException {
        String type = "VARCHAR(36)";
        if (TemporalityJdbcDialect.SQL_SERVER.equals(TemporalityJdbcDialect.detect(connection))) {
            type = "UNIQUEIDENTIFIER";
        }
        final String tableName = createTableWithDataKey(type);
        MyRecordJdbcDAO dao = new MyRecordJdbcDAO(TestDataSource.shared(connection), tableName);
        String dataKey = "0a1b2c3d-0000-0000-0000-00000000000a";
        for (ITemporalityHandler writer : new ITemporalityHandler[] {jdbcHandler, referenceHandler}) {
            assertEquals(1, writer.writeTemporalityRecord(new MyRecord(dataKey, VALUE_A, T1, T5), dao));
            assertEquals(2, writer.writeTemporalityRecord(new MyRecord(dataKey, VALUE_B, T2, T5), dao));
            dataKey = "0a1b2c3d-0000-0000-0000-00000000000b";
        }
    }


    /**
     * Create a table with another type of the data key column.
     *
     * @param type the type
     * @return the table name
     * @throws SQLException in case of an error
     */
    private String createTableWithDataKey(String type) throws SQLException {
        return createTableWithDataKey(type, getColumnType(ColumnType.TEXT));
    }


    /**
     * Create a table with other types of the data key and the payload column.
     *
     * @param type the type of the data key
     * @param payloadType the type of the payload
     * @return the table name
     * @throws SQLException in case of an error
     */
    private String createTableWithDataKey(String type, String payloadType) throws SQLException {
        final String tableName = "other_key_record";
        connection.setAutoCommit(true);
        try (Statement statement = connection.createStatement()) {
            for (String sql : getDropTableStatements(tableName)) {
                try {
                    statement.execute(sql);
                } catch (SQLException e) {
                    // the table or sequence does not exist yet
                    assertFalse(connection.isClosed());
                }
            }
            for (String sql : getCreateTableStatements(tableName, "payload " + payloadType)) {
                statement.execute(sql.replaceFirst("data_key VARCHAR2?\\(100\\)( COLLATE \\w+)?", "data_key " + type));
            }
        }
        connection.setAutoCommit(false);
        return tableName;
    }


    /**
     * If the connection is lost during the commit, the handler says that the result is not known. Repeating the write does no
     * harm: the record is stored once.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void connectionLostDuringCommit() throws SQLException {
        TestDataSource dataSource = TestDataSource.newConnections(() -> {
            Connection own = createConnection();
            return interceptConnection(own, new ArrayList<>(), () -> {
                try {
                    own.commit();
                } catch (SQLException e) {
                    return e;
                }
                return new SQLException("lost", "08006");
            }, null);
        });
        TemporalityJdbcHandler handler = new TemporalityJdbcHandler(dataSource, referenceHandler::getMaxValidTill);
        TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> handler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        assertTrue(e.getMessage().contains("not known"), e.getMessage());
        assertTrue(e.isRepeatable());

        assertEquals(0, jdbcHandler.writeTemporalityRecord(record(VALUE_A, T1, T3), jdbcDao));
        assertEquals(1, readAll(JDBC_TABLE, false).size());
    }


    /**
     * Many records are written in batches with the same result as single writes: inserts, updates, an update of a record which is not
     * stored, and large objects. A record to terminate must be stored.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void writeManyRecords() throws SQLException {
        List<MyRecord> records = new ArrayList<>();
        for (int i = 0; i < 510; i++) {
            String value = VALUE_A + i;
            if (i % 7 == 0) {
                value = null;
            }
            records.add(record(value, T1.plusSeconds(i), T2));
        }
        jdbcDao.write(TemporalityActionType.CREATE, records);
        for (MyRecord record : records) {
            referenceDao.write(TemporalityActionType.CREATE, record);
        }
        assertEquals(readAll(REFERENCE_TABLE, false), readAll(JDBC_TABLE, false));

        List<MyRecord> stored = jdbcDao.search(record(null, T1, T2));
        assertEquals(records.size(), stored.size());
        stored.forEach(r -> r.setValidTill(r.getValidFrom()));
        jdbcDao.write(TemporalityActionType.TERMINATE, stored);
        assertTrue(jdbcDao.search(record(null, T1, T2)).stream().allMatch(r -> r.getValidFrom().equals(r.getValidTill())));
        assertEquals(records.size(), readAll(JDBC_TABLE, false).size());

        final MyRecord deleted = stored.get(1);
        jdbcDao.delete(deleted);
        TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> jdbcDao.write(TemporalityActionType.TERMINATE, stored.subList(0, 3)));
        assertTrue(e.isRepeatable());
        jdbcDao.write(TemporalityActionType.UPDATE, stored.subList(0, 3));
        assertEquals(records.size(), readAll(JDBC_TABLE, false).size());
        jdbcDao.write(TemporalityActionType.UPDATE, List.of());

        final byte[] data = {1};
        final List<MyLobRecord> lobs = Arrays.asList(lob(VALUE_A, data, CODE, T1, T2), lob(null, null, CODE, T2, T3), lob(null, null, CODE, T3, T4), lob(VALUE_B, data, CODE, T4, T5));
        lobDao.write(TemporalityActionType.CREATE, lobs);
        for (MyLobRecord lob : lobs) {
            referenceLobDao.write(TemporalityActionType.CREATE, lob);
        }
        assertEquals(readLobs(REFERENCE_LOB_TABLE), readLobs(LOB_TABLE));
    }


    /**
     * If the connection is lost while several records are inserted in auto-commit mode, they can be stored: the error is not repeatable, but
     * it is for updates.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void connectionLostDuringBatch() throws SQLException {
        MyRecordJdbcDAO insertFails = new MyRecordJdbcDAO(TestDataSource.newConnections(() -> failAfter(createConnection(), "INSERT", "executeBatch")), null);
        List<MyRecord> records = List.of(record(VALUE_A, T1, T2), record(VALUE_B, T2, T3));
        TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> insertFails.write(TemporalityActionType.CREATE, records));
        assertTrue(e.getMessage().contains("not known"), e.getMessage());
        assertFalse(e.isRepeatable());
        assertEquals(2, readAll(JDBC_TABLE, false).size());

        final List<MyRecord> stored = jdbcDao.search(record(null, T1, T3));
        connection.commit();
        MyRecordJdbcDAO updateFails = new MyRecordJdbcDAO(TestDataSource.newConnections(() -> failAfter(createConnection(), "UPDATE", "executeBatch")), null);
        e = assertThrows(TemporalityDatabaseException.class, () -> updateFails.write(TemporalityActionType.UPDATE, stored));
        assertTrue(e.isRepeatable());
    }


    /**
     * A number as data key is not the same as a text which only starts with it: MySQL and MariaDB find it, too.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void numberInTextDataKey() throws SQLException {
        for (String dataKey : new String[] {"1", "01", "1abc", "2"}) {
            insertRow(jdbcDao, dataKey, VALUE_A, T1, T2);
        }
        SqlStatement sql = new SqlStatement().append("SELECT data_key FROM ").append(JDBC_TABLE);
        if (TemporalityJdbcDialect.MYSQL.equals(TemporalityJdbcDialect.detect(connection))) {
            // other databases reject this comparison if the column contains another text
            TemporalityJdbcColumns.read(connection, TemporalityJdbcMapping.of(MyRecord.class), JDBC_TABLE, 0).appendDataKeyEquals(sql.append(" WHERE "), "data_key", 1L);
        }
        List<String> same = new ArrayList<>();
        try (PreparedStatement preparedStatement = sql.prepare(connection, 0); ResultSet resultSet = preparedStatement.executeQuery()) {
            while (resultSet.next()) {
                if (TemporalityJdbcColumns.isSameValue(1L, resultSet, 1, resultSet.getMetaData().getColumnType(1), resultSet.getMetaData().getColumnTypeName(1))) {
                    same.add(resultSet.getString(1));
                }
            }
        }
        Collections.sort(same);
        assertEquals(List.of("01", "1"), same);
    }


    /**
     * If the connection is lost during a change of the DAO, the change can be stored. Repeating an update or delete does no harm. Without primary key, repeating the insert would
     * store it twice, so the error is not repeatable. An error while closing the statement is no error of the write.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void connectionLostDuringChangeOfDao() throws SQLException {
        MyRecordJdbcDAO dao = new MyRecordJdbcDAO(TestDataSource.newConnections(() -> failAfter(createConnection(), "INSERT", "executeUpdate")), null);
        TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> dao.write(TemporalityActionType.CREATE, record(VALUE_A, T1, T2)));
        assertTrue(e.getMessage().contains("not known"), e.getMessage());
        assertFalse(e.isRepeatable());
        assertEquals(1, readAll(JDBC_TABLE, false).size());
        connection.commit();

        MyRecordJdbcDAO closeFails = new MyRecordJdbcDAO(TestDataSource.newConnections(() -> failAfter(createConnection(), "INSERT", "close")), null);
        closeFails.write(TemporalityActionType.CREATE, record(VALUE_B, T2, T3));
        assertEquals(2, readAll(JDBC_TABLE, false).size());

        final MyRecord stored = jdbcDao.search(record(null, T1, T3)).get(0);
        connection.commit();
        MyRecordJdbcDAO updateFails = new MyRecordJdbcDAO(TestDataSource.newConnections(() -> failAfter(createConnection(), "UPDATE", "executeUpdate")), null);
        e = assertThrows(TemporalityDatabaseException.class, () -> updateFails.write(TemporalityActionType.UPDATE, stored));
        assertTrue(e.getMessage().contains("not known"), e.getMessage());
        assertTrue(e.isRepeatable());
        MyRecordJdbcDAO deleteFails = new MyRecordJdbcDAO(TestDataSource.newConnections(() -> failAfter(createConnection(), "DELETE", "executeUpdate")), null);
        e = assertThrows(TemporalityDatabaseException.class, () -> deleteFails.delete(stored));
        assertTrue(e.getMessage().contains("not known"), e.getMessage());
        assertTrue(e.isRepeatable());
        assertEquals(1, readAll(JDBC_TABLE, false).size());
    }


    /**
     * Another write inserts the lock row of the same new data key just before this write does, in an own transaction and in a
     * transaction of the caller: this write uses the row and sees the record of the other one.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void lockRowInsertedByOther() throws SQLException {
        final TemporalityJdbcHandler other = new TemporalityJdbcHandler(TestDataSource.newConnections(this::createConnection), referenceHandler::getMaxValidTill);
        for (boolean autoCommit : new boolean[] {true, false}) {
            final String key = "lock" + autoCommit;
            try (Connection own = createConnection()) {
                own.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                own.setAutoCommit(autoCommit);
                Connection before = beforeInsert(own, LOCK_TABLE, () -> other.writeTemporalityRecord(new MyRecord(key, VALUE_A, T1, T3), jdbcDao));
                TemporalityJdbcHandler handler = new TemporalityJdbcHandler(TestDataSource.shared(before), referenceHandler::getMaxValidTill);
                assertEquals(2, handler.writeTemporalityRecord(new MyRecord(key, VALUE_B, T2, T4), jdbcDao));
                if (!autoCommit) {
                    own.commit();
                }
            }
            assertEquals(2, rowsOf(JDBC_TABLE, key).size());
            connection.commit();
        }
    }


    /**
     * A backdated write does not lock the later records, but a later record without end is still limited to the maximum.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void laterRecordsNotLocked() throws SQLException {
        assertWrite(record(VALUE_A, T5, T6));
        for (MyRecordJdbcDAO dao : new MyRecordJdbcDAO[] {referenceDao, jdbcDao}) {
            insertRow(dao, KEY, VALUE_B, T6, null);
        }
        assertEquals("result 2", assertWrite(record(VALUE_C, T1, T2)));
        connection.commit();
        if (TemporalityJdbcDialect.MYSQL.equals(TemporalityJdbcDialect.detect(connection))) {
            // there also the rows are locked which are read but do not match
            return;
        }
        final MyRecord later = jdbcDao.search(record(null, T1, T2)).stream().filter(r -> T5.equals(r.getValidFrom())).findFirst().get();
        connection.commit();
        try (Connection blocking = createConnection()) {
            blocking.setAutoCommit(false);
            new MyRecordJdbcDAO(TestDataSource.shared(blocking), null).write(TemporalityActionType.UPDATE, later);
            TemporalityJdbcHandler handler = new TemporalityJdbcHandler(TestDataSource.newConnections(this::createConnection), referenceHandler::getMaxValidTill, Duration.ofSeconds(5));
            if (!TemporalityJdbcDialect.SQL_SERVER.equals(TemporalityJdbcDialect.detect(connection))) {
                // SQL Server can scan a small table and then waits for the row
                assertEquals(1, handler.writeTemporalityRecord(record(VALUE_C, T3, T4), jdbcDao));
            }
            blocking.rollback();
        }
    }


    /**
     * Another transaction inserts a record with the same new primary key just before the DAO does: the DAO updates it, in
     * auto-commit mode and in a transaction. An error of another unique constraint is not hidden.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void samePrimaryKeyInsertedByOther() throws SQLException {
        MyRecordJdbcDAO other = new MyRecordJdbcDAO(TestDataSource.newConnections(this::createConnection), null);
        long primaryKey = 500;
        for (boolean autoCommit : new boolean[] {true, false}) {
            final MyRecord otherRecord = new MyRecord(primaryKey, KEY, VALUE_A + primaryKey, T1, T2);
            final MyRecord own = new MyRecord(primaryKey, KEY, VALUE_B + primaryKey, T1, T2);
            try (Connection dataConnection = createConnection()) {
                // with REPEATABLE READ, MySQL locks the gap of the missing row, so the other insert would wait
                dataConnection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                dataConnection.setAutoCommit(autoCommit);
                Connection before = beforeInsert(dataConnection, JDBC_TABLE, () -> other.write(TemporalityActionType.CREATE, otherRecord));
                new MyRecordJdbcDAO(TestDataSource.shared(before), null).write(TemporalityActionType.CREATE, own);
                if (!autoCommit) {
                    dataConnection.commit();
                }
            }
            assertTrue(readAll(JDBC_TABLE, false).contains(KEY + SEPARATOR + VALUE_B + primaryKey + SEPARATOR + T1 + SEPARATOR + T2));
            connection.commit();
            primaryKey++;
        }
        assertEquals(2, readAll(JDBC_TABLE, false).size());
        connection.commit();

        connection.setAutoCommit(true);
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE UNIQUE INDEX " + JDBC_TABLE + "_uq ON " + JDBC_TABLE + " (payload)");
        }
        connection.setAutoCommit(false);
        TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> other.write(TemporalityActionType.CREATE, new MyRecord(600L, KEY, VALUE_B + 500, T3, T4)));
        assertFalse(e.isRepeatable());
        assertEquals(2, readAll(JDBC_TABLE, false).size());
    }


    /**
     * Wrap a connection: an action runs once before the first insert into a table is prepared.
     *
     * @param connection the connection
     * @param tableName the table
     * @param action the action
     * @return the wrapped connection
     */
    static Connection beforeInsert(Connection connection, String tableName, Runnable action) {
        final AtomicBoolean done = new AtomicBoolean();
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
            if ("prepareStatement".equals(method.getName()) && String.valueOf(args[0]).contains("INSERT INTO " + tableName) && done.compareAndSet(false, true)) {
                action.run();
            }
            try {
                return method.invoke(connection, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }


    /**
     * Wrap a connection: a method of its statements of one kind is executed, but then fails as if the connection was lost.
     *
     * @param connection the connection
     * @param sql the start of the SQL text of the statements
     * @param failingMethod the method of the statement
     * @return the wrapped connection
     */
    private static Connection failAfter(Connection connection, String sql, String failingMethod) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
            try {
                Object result = method.invoke(connection, args);
                if (!(result instanceof PreparedStatement) || !String.valueOf(args[0]).startsWith(sql)) {
                    return result;
                }
                return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, (p, m, a) -> {
                    try {
                        Object statementResult = m.invoke(result, a);
                        if (failingMethod.equals(m.getName())) {
                            throw new SQLException("connection lost", "08006");
                        }
                        return statementResult;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }


    /**
     * Create the connection.
     *
     * @return the connection
     * @throws SQLException in case of an error
     */
    protected abstract Connection createConnection() throws SQLException;


    /**
     * Create the data source for distributed transactions.
     *
     * @return the data source
     * @throws SQLException in case of an error
     */
    protected abstract XADataSource createXADataSource() throws SQLException;


    /**
     * Get the statements which create a table (and its sequence, if any). The default is for H2 and PostgreSQL.
     *
     * @param tableName the table name
     * @param payloadColumns the definitions of the payload columns
     * @return the statements
     */
    protected List<String> getCreateTableStatements(String tableName, String payloadColumns) {
        return Arrays.asList("CREATE TABLE " + tableName + " (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, data_key VARCHAR(100), " + payloadColumns + ", "
                             + "valid_from TIMESTAMP(6) WITH TIME ZONE NOT NULL, valid_till TIMESTAMP(6) WITH TIME ZONE)");
    }


    /**
     * Get the database type of a payload column. The default is for H2.
     *
     * @param columnType the column type
     * @return the database type
     */
    protected String getColumnType(ColumnType columnType) {
        switch (columnType) {
            case CLOB:
                return "CLOB";
            case BLOB:
                return "BLOB";
            case CHAR:
                return "CHAR(5)";
            case FLOAT:
                return "DOUBLE PRECISION";
            default:
                return "VARCHAR(100)";
        }
    }


    /**
     * Get an isolation level in which a transaction can work with outdated data. The default is REPEATABLE READ, or
     * SERIALIZABLE if the database does not support it.
     *
     * @param connection the connection
     * @return the isolation level
     * @throws SQLException in case of an error
     */
    protected int getOutdatedIsolation(Connection connection) throws SQLException {
        if (connection.getMetaData().supportsTransactionIsolationLevel(Connection.TRANSACTION_REPEATABLE_READ)) {
            return Connection.TRANSACTION_REPEATABLE_READ;
        }
        return Connection.TRANSACTION_SERIALIZABLE;
    }


    /**
     * Tells whether the query timeout also ends the wait for a lock. The default is true.
     *
     * @return true if the query timeout ends the wait for a lock
     */
    protected boolean isQueryTimeoutOnLockWait() {
        return true;
    }


    /**
     * Get the query which counts the sessions waiting for a lock.
     *
     * @return the query, null if the user of the test can not read it, or if it does not show each wait (H2); this is the default
     */
    protected String getBlockedSessionsQuery() {
        return null;
    }


    /**
     * Get the statements which drop the table (and its sequence, if any); their errors are ignored.
     *
     * @param tableName the table name
     * @return the statements
     */
    protected List<String> getDropTableStatements(String tableName) {
        return Arrays.asList("DROP TABLE " + tableName);
    }


    /**
     * Write records in parallel, each with its own connection: in every round all writers start at the same moment. All
     * writes must succeed.
     *
     * @param records creates the record of a writer and a round
     * @return the number of rolled back transactions, i.e. of the writes repeated after a deadlock
     * @throws Exception in case of an error
     */
    private int writeParallel(BiFunction<Integer, Integer, MyRecord> records) throws Exception {
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        List<String> failures = Collections.synchronizedList(new ArrayList<>());
        CyclicBarrier start = new CyclicBarrier(PARALLEL_WRITERS);
        ExecutorService executor = Executors.newFixedThreadPool(PARALLEL_WRITERS);
        try {
            List<Future<?>> writers = new ArrayList<>();
            for (int i = 0; i < PARALLEL_WRITERS; i++) {
                final int writer = i;
                writers.add(executor.submit(() -> {
                    // one open connection per writer, so the writes really meet
                    try (Connection own = interceptConnection(createConnection(), calls, () -> null, null)) {
                        TemporalityJdbcHandler handler = new TemporalityJdbcHandler(TestDataSource.shared(own), referenceHandler::getMaxValidTill);
                        for (int round = 0; round < PARALLEL_ROUNDS; round++) {
                            start.await(60, TimeUnit.SECONDS);
                            try {
                                handler.writeTemporalityRecord(records.apply(writer, round), jdbcDao);
                            } catch (TemporalityDatabaseException e) {
                                failures.add(e.getMessage());
                            }
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> writer : writers) {
                writer.get(180, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
        assertEquals(Collections.emptyList(), failures);

        // end the transaction of the test connection, so it sees the committed rows of the writes (e.g. on MySQL)
        connection.commit();
        return Collections.frequency(new ArrayList<>(calls), ROLLBACK);
    }


    /**
     * Wrap a connection: it signals when a write is about to lock its data key.
     *
     * @param connection the connection
     * @param locking counted down before the first statement on the lock table, except the check whether it exists
     * @return the wrapped connection
     */
    private static Connection signalLock(Connection connection, CountDownLatch locking) {
        final AtomicBoolean signalled = new AtomicBoolean();
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
            if ("prepareStatement".equals(method.getName())) {
                final String sql = String.valueOf(args[0]);
                if (sql.contains(LOCK_TABLE) && !sql.contains("1 = 0") && signalled.compareAndSet(false, true)) {
                    locking.countDown();
                }
            }
            try {
                return method.invoke(connection, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }


    /**
     * Wrap a connection: before it creates a table, it waits until all others want to create it, too.
     *
     * @param connection the connection
     * @param creating the barrier
     * @return the wrapped connection
     */
    private static Connection waitBeforeCreateTable(Connection connection, CyclicBarrier creating) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
            if ("prepareStatement".equals(method.getName()) && String.valueOf(args[0]).startsWith("CREATE TABLE")) {
                creating.await(30, TimeUnit.SECONDS);
            }
            try {
                return method.invoke(connection, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }


    /**
     * Wait until the database reports that sessions wait for a lock, at most 30 seconds or until a write has ended.
     *
     * @param query the query which counts these sessions
     * @param writers the writes
     * @return the number of waiting sessions
     * @throws Exception in case of an error
     */
    private int awaitBlockedSessions(String query, List<? extends Future<Integer>> writers) throws Exception {
        int blocked = 0;
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try (Connection monitor = createConnection(); PreparedStatement statement = monitor.prepareStatement(query)) {
            while (blocked < writers.size() && writers.stream().noneMatch(Future::isDone) && System.nanoTime() < end) {
                Thread.sleep(50);
                try (ResultSet resultSet = statement.executeQuery()) {
                    assertTrue(resultSet.next());
                    blocked = resultSet.getInt(1);
                }
            }
        }
        return blocked;
    }


    /**
     * Check that writes wait for a lock: all of them have reached the lock, and the database reports that they wait. If the test can not ask the
     * database, none of them may end within a second.
     *
     * @param locking signals that the writes have reached the lock, see {@link #signalLock(Connection, CountDownLatch)}
     * @param writers the writes
     * @throws Exception in case of an error, also of a write
     */
    private void assertWaiting(CountDownLatch locking, List<? extends Future<Integer>> writers) throws Exception {
        assertTrue(locking.await(30, TimeUnit.SECONDS), "the writes did not reach the lock");
        final String query = getBlockedSessionsQuery();
        int blocked = writers.size();
        if (query == null) {
            Thread.sleep(1000);
        } else {
            blocked = awaitBlockedSessions(query, writers);
        }
        for (Future<Integer> writer : writers) {
            if (writer.isDone()) {
                // shows the error, if there is one
                fail("the write must wait for the lock, but returned " + writer.get());
            }
        }
        assertTrue(blocked >= writers.size(), "waiting sessions: " + blocked);
    }


    /**
     * Get the text of a row of the data key {@link #KEY}, see {@link #readAll(String, boolean)}.
     *
     * @param value the payload
     * @param validFrom the valid from
     * @param validTill the valid till
     * @return the text
     */
    private static String row(String value, Instant validFrom, Instant validTill) {
        return KEY + SEPARATOR + value + SEPARATOR + validFrom + SEPARATOR + validTill;
    }


    /**
     * Wrap a connection, so it has no savepoints.
     *
     * @param connection the connection
     * @return the wrapped connection
     */
    private static Connection withoutSavepoints(Connection connection) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
            if ("setSavepoint".equals(method.getName())) {
                throw new SQLException("no savepoint in a distributed transaction");
            }
            try {
                return method.invoke(connection, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }


    /**
     * Create the error which the database reports for a deadlock.
     *
     * @return the error
     * @throws SQLException in case of an error
     */
    private SQLException deadlock() throws SQLException {
        final String message = "deadlock";
        final String state = "40001";
        switch (TemporalityJdbcDialect.detect(connection)) {
            case MYSQL:
                return new SQLException(message, state, 1213);
            case ORACLE:
                return new SQLException(message, "61000", 60);
            case SQL_SERVER:
                return new SQLException(message, state, 1205);
            case POSTGRESQL:
                return new SQLException(message, "40P01");
            default:
                return new SQLException(message, state);
        }
    }


    /**
     * Create a payload which is longer than its column.
     *
     * @return the payload
     */
    private String tooLongPayload() {
        return String.join("", Collections.nCopies(200, "x"));
    }


    /**
     * Write a record with large objects with both handlers and compare the results.
     *
     * @param record the record
     * @return the result of the JDBC handler
     * @throws SQLException in case of an error
     */
    private String assertLobWrite(MyLobRecord record) throws SQLException {
        String expected = run(() -> referenceHandler.writeTemporalityRecord(record.clone(), referenceLobDao));
        String actual = run(() -> jdbcHandler.writeTemporalityRecord(record.clone(), lobDao));
        assertEquals(expected, actual, "Result of " + record);
        assertEquals(readLobs(REFERENCE_LOB_TABLE), readLobs(LOB_TABLE), "Rows after " + record);
        return actual;
    }


    /**
     * Read all rows of a table with large objects as text, ordered; the large objects as length and hash code.
     *
     * @param tableName the table name
     * @return the rows
     * @throws SQLException in case of an error
     */
    private List<String> readLobs(String tableName) throws SQLException {
        final TemporalityJdbcDialect dialect = TemporalityJdbcDialect.detect(connection);
        List<String> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT data_key, payload_text, payload_data, payload_code, valid_from, valid_till FROM " + tableName);
             ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                String text = resultSet.getString("payload_text");
                String textSummary = "null";
                if (text != null) {
                    textSummary = text.length() + ":" + text.hashCode();
                }
                byte[] data = resultSet.getBytes("payload_data");
                String dataSummary = "null";
                if (data != null) {
                    dataSummary = data.length + ":" + Arrays.hashCode(data);
                }
                result.add(resultSet.getString("data_key") + SEPARATOR + textSummary + SEPARATOR + dataSummary + SEPARATOR + resultSet.getString("payload_code") + SEPARATOR
                           + dialect.readTimestamp(resultSet, 5) + SEPARATOR + dialect.readTimestamp(resultSet, 6));
            }
        }
        Collections.sort(result);
        return result;
    }


    /**
     * Create a record with large objects of the data key {@link #KEY}.
     *
     * @param text the large text
     * @param data the large binary
     * @param code the fixed length text
     * @param validFrom the valid from
     * @param validTill the valid till
     * @return the record
     */
    private MyLobRecord lob(String text, byte[] data, String code, Instant validFrom, Instant validTill) {
        return new MyLobRecord(null, KEY, text, data, code, validFrom, validTill);
    }


    /**
     * Insert a row directly, without the temporality handler.
     *
     * @param dao the DAO
     * @param dataKey the data key
     * @param payload the payload
     * @param validFrom the valid from
     * @param validTill the valid till, may be null
     */
    private void insertRow(MyRecordJdbcDAO dao, String dataKey, String payload, Instant validFrom, Instant validTill) {
        dao.write(TemporalityActionType.CREATE, new MyRecord(dataKey, payload, validFrom, validTill));
    }


    /**
     * Read all rows of a table as text, ordered.
     *
     * @param tableName the table name
     * @param withPrimaryKey true to include the primary key
     * @return the rows
     * @throws SQLException in case of an error
     */
    private List<String> readAll(String tableName, boolean withPrimaryKey) throws SQLException {
        final TemporalityJdbcDialect dialect = TemporalityJdbcDialect.detect(connection);
        List<String> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT id, data_key, payload, valid_from, valid_till FROM " + tableName);
             ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                String text = resultSet.getString("data_key") + SEPARATOR + resultSet.getString("payload") + SEPARATOR + dialect.readTimestamp(resultSet, 4)
                              + SEPARATOR + dialect.readTimestamp(resultSet, 5);
                if (withPrimaryKey) {
                    text = resultSet.getLong("id") + SEPARATOR + text;
                }
                result.add(text);
            }
        }
        Collections.sort(result);
        return result;
    }


    /**
     * Read the rows of one data key of a table, without the data key and the primary key.
     *
     * @param tableName the table name
     * @param dataKey the data key
     * @return the rows
     * @throws SQLException in case of an error
     */
    private List<String> rowsOf(String tableName, String dataKey) throws SQLException {
        final String prefix = dataKey + SEPARATOR;
        List<String> result = new ArrayList<>();
        for (String row : readAll(tableName, false)) {
            if (row.startsWith(prefix)) {
                result.add(row.substring(prefix.length()));
            }
        }
        return result;
    }


    /**
     * Write a record with both handlers and compare the results.
     *
     * @param record the record
     * @return the result of the JDBC handler
     * @throws SQLException in case of an error
     */
    private String assertWrite(MyRecord record) throws SQLException {
        String expected = run(() -> referenceHandler.writeTemporalityRecord(record.clone(), referenceDao));
        String actual = run(() -> jdbcHandler.writeTemporalityRecord(record.clone(), jdbcDao));
        assertEquals(expected, actual, "Result of " + record);
        assertEquals(readAll(REFERENCE_TABLE, false), readAll(JDBC_TABLE, false), "Rows after " + record);
        return actual;
    }


    /**
     * Run a write and convert its result or its exception into a text.
     *
     * @param write the write
     * @return the text
     */
    private String run(Supplier<Integer> write) {
        try {
            return "result " + write.get();
        } catch (IllegalArgumentException e) {
            return e.getClass().getName() + ": " + e.getMessage();
        }
    }


    /**
     * Wrap a connection: the calls which end a transaction are recorded, the commit fails, and optionally the rollback.
     *
     * @param connection the connection
     * @param calls the recorded calls
     * @param commitFailure creates the failure of the commit, null if it succeeds
     * @param rollbackFailure creates the failure of the rollback, null if the rollback succeeds
     * @return the wrapped connection
     */
    private static Connection interceptConnection(Connection connection, List<String> calls, Supplier<Throwable> commitFailure, Supplier<Throwable> rollbackFailure) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
            String call = method.getName();
            if ("setAutoCommit".equals(call) || "setTransactionIsolation".equals(call)) {
                call += " " + args[0];
            }
            // not the rollback to a savepoint
            if (args == null || args.length == 0 || !ROLLBACK.equals(call)) {
                calls.add(call);
                if ("commit".equals(call)) {
                    Throwable failure = commitFailure.get();
                    if (failure != null) {
                        throw failure;
                    }
                }
                if (ROLLBACK.equals(call) && rollbackFailure != null) {
                    // end the transaction of the database, so its locks do not block the next test
                    connection.rollback();
                    throw rollbackFailure.get();
                }
            }
            try {
                return method.invoke(connection, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }


    /**
     * Wrap a connection, so its prepared statements and the query timeouts set on them are recorded.
     *
     * @param connection the connection
     * @param statements the SQL text of the prepared statements
     * @param timeouts the recorded timeouts
     * @return the wrapped connection
     */
    private static Connection recordQueryTimeouts(Connection connection, List<String> statements, List<Integer> timeouts) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
            Object result;
            try {
                result = method.invoke(connection, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
            if (result instanceof PreparedStatement) {
                statements.add(String.valueOf(args[0]));
                PreparedStatement preparedStatement = (PreparedStatement) result;
                return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(), new Class<?>[] {PreparedStatement.class}, (p, m, a) -> {
                    if ("setQueryTimeout".equals(m.getName())) {
                        timeouts.add((Integer) a[0]);
                    }
                    try {
                        return m.invoke(preparedStatement, a);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
            }
            return result;
        });
    }


    /**
     * Create a record of the data key {@link #KEY}.
     *
     * @param value the value
     * @param validFrom the valid from
     * @param validTill the valid till
     * @return the record
     */
    private MyRecord record(String value, Instant validFrom, Instant validTill) {
        return new MyRecord(KEY, value, validFrom, validTill);
    }


    /**
     * The id of a distributed transaction.
     */
    private static final class TestXid implements Xid {
        private final byte[] id = Long.toString(System.nanoTime()).getBytes(StandardCharsets.US_ASCII);


        /**
         * @see javax.transaction.xa.Xid#getFormatId()
         */
        @Override
        public int getFormatId() {
            return 1;
        }


        /**
         * @see javax.transaction.xa.Xid#getGlobalTransactionId()
         */
        @Override
        public byte[] getGlobalTransactionId() {
            return id.clone();
        }


        /**
         * @see javax.transaction.xa.Xid#getBranchQualifier()
         */
        @Override
        public byte[] getBranchQualifier() {
            return new byte[] {1};
        }
    }
}
