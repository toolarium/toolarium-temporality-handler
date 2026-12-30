/*
 * TemporalityJdbcLockTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.toolarium.temporality.handler.jdbc.TemporalityDatabaseException;
import com.github.toolarium.temporality.handler.jdbc.TemporalityLockTable;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;


/**
 * Test of {@link TemporalityJdbcLock} and its settings {@link TemporalityLockTable}.
 */
public class TemporalityJdbcLockTest {
    private static final String TABLE = "my_record";
    private static final String KEY = "key";


    /**
     * Different tables, data keys and the data key null have different locks.
     */
    @Test
    public void differentLockKeys() {
        final String lockKey = TemporalityJdbcLock.createLockKey(TABLE, KEY);
        assertEquals(64, lockKey.length());
        assertNotEquals(lockKey, TemporalityJdbcLock.createLockKey(TABLE, "key2"));
        assertNotEquals(lockKey, TemporalityJdbcLock.createLockKey("other_record", KEY));
        assertNotEquals(TemporalityJdbcLock.createLockKey(TABLE, "null"), TemporalityJdbcLock.createLockKey(TABLE, null));
        assertNotEquals(TemporalityJdbcLock.createLockKey(TABLE, new byte[] {1}), TemporalityJdbcLock.createLockKey(TABLE, new byte[] {2}));
    }


    /**
     * What a database can treat as equal has the same lock.
     */
    @Test
    public void sameLockKeys() {
        final String lockKey = TemporalityJdbcLock.createLockKey(TABLE, KEY);
        assertEquals(lockKey, TemporalityJdbcLock.createLockKey("app.MY_RECORD", KEY));
        assertEquals(lockKey, TemporalityJdbcLock.createLockKey(TABLE, "KEY "));
        assertEquals(TemporalityJdbcLock.createLockKey(TABLE, 1), TemporalityJdbcLock.createLockKey(TABLE, "01.0"));
        assertEquals(TemporalityJdbcLock.createLockKey(TABLE, new byte[] {1}), TemporalityJdbcLock.createLockKey(TABLE, new byte[] {1, 0}));
        assertEquals(TemporalityJdbcLock.createLockKey(TABLE, 10L), TemporalityJdbcLock.createLockKey(TABLE, new BigDecimal("10.00")));
        assertEquals(TemporalityJdbcLock.createLockKey(TABLE, "100"), TemporalityJdbcLock.createLockKey(TABLE, new BigDecimal("1E+2")));
        assertEquals(TemporalityJdbcLock.createLockKey(TABLE, 100L), TemporalityJdbcLock.createLockKey(TABLE, "1E+2"));
        assertEquals(TemporalityJdbcLock.createLockKey(TABLE, 10000000000L), TemporalityJdbcLock.createLockKey(TABLE, 1.0E10));
        assertEquals(TemporalityJdbcLock.createLockKey(TABLE, 0), TemporalityJdbcLock.createLockKey(TABLE, new BigDecimal("0.00")));
        // the plain notation would have a billion digits
        assertNotEquals(TemporalityJdbcLock.createLockKey(TABLE, new BigDecimal("1E+1000000000")), TemporalityJdbcLock.createLockKey(TABLE, new BigDecimal("2E+1000000000")));
        assertEquals(TemporalityJdbcLock.createLockKey(TABLE, new byte[] {1}), TemporalityJdbcLock.createLockKey(TABLE, new byte[] {1}));
        assertEquals(TemporalityJdbcLock.createLockKey(TABLE, OffsetDateTime.parse("2024-01-01T01:00:00+01:00")), TemporalityJdbcLock.createLockKey(TABLE, OffsetDateTime.parse("2024-01-01T00:00:00Z")));
    }


    /**
     * The check of the lock table does not wait without end for a connection, and its thread is interrupted.
     *
     * @throws InterruptedException if the test is interrupted
     */
    @Test
    public void initializeTimeout() throws InterruptedException {
        final CountDownLatch interrupted = new CountDownLatch(1);
        TestDataSource dataSource = TestDataSource.newConnections(() -> {
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
            throw new SQLException("no connection");
        });
        TemporalityJdbcLock lock = new TemporalityJdbcLock(new TemporalityLockTable(), 0);
        TemporalityDatabaseException e = assertThrows(TemporalityDatabaseException.class, () -> lock.initialize(dataSource, Duration.ofSeconds(1)));
        assertTrue(e.getMessage().contains("within 1 seconds"), e.getMessage());
        assertTrue(interrupted.await(10, TimeUnit.SECONDS));
    }


    /**
     * If the database does not answer, the connection of the check is aborted, so its thread ends and the connection is closed.
     *
     * @throws InterruptedException if the test is interrupted
     */
    @Test
    public void hangingDatabase() throws InterruptedException {
        final CountDownLatch aborted = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final ClassLoader classLoader = getClass().getClassLoader();
        DatabaseMetaData metaData = (DatabaseMetaData) Proxy.newProxyInstance(classLoader, new Class<?>[] {DatabaseMetaData.class}, (proxy, method, args) -> "H2");
        Connection connection = (Connection) Proxy.newProxyInstance(classLoader, new Class<?>[] {Connection.class}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getMetaData":
                    return metaData;
                case "getAutoCommit":
                    return true;
                case "abort":
                    aborted.countDown();
                    return null;
                case "close":
                    closed.countDown();
                    return null;
                default:
                    // like a socket read: an interrupt does not end it
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    while (aborted.getCount() > 0 && System.nanoTime() < end) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                    }
                    throw new SQLException("connection aborted", "08006");
            }
        });
        TemporalityJdbcLock lock = new TemporalityJdbcLock(new TemporalityLockTable(), 0);
        assertThrows(TemporalityDatabaseException.class, () -> lock.initialize(TestDataSource.newConnections(() -> connection), Duration.ofSeconds(1)));
        assertTrue(aborted.await(10, TimeUnit.SECONDS));
        assertTrue(closed.await(10, TimeUnit.SECONDS));
    }


    /**
     * The connection of the check is never aborted after its close, and a check which got its connection too late does not start.
     *
     * @throws InterruptedException if the test is interrupted
     */
    @Test
    public void connectionOfCancelledCheck() throws InterruptedException {
        Connection connection = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> null);
        TemporalityJdbcLock.CheckConnection finished = new TemporalityJdbcLock.CheckConnection();
        assertTrue(finished.open(connection));
        finished.release();
        assertNull(finished.cancel());
        assertFalse(finished.open(connection));

        final TemporalityJdbcLock.CheckConnection cancelled = new TemporalityJdbcLock.CheckConnection();
        assertTrue(cancelled.open(connection));
        assertNotNull(cancelled.cancel());
        Thread thread = new Thread(cancelled::release);
        thread.start();
        thread.join(300);
        assertTrue(thread.isAlive());
        cancelled.setAborted();
        thread.join(10_000);
        assertFalse(thread.isAlive());
    }


    /**
     * The settings: defaults, an own name, and invalid names.
     */
    @Test
    public void settings() {
        TemporalityLockTable lockTable = new TemporalityLockTable();
        assertEquals("temporality_lock", lockTable.getTableName());
        assertTrue(lockTable.isAllowDdl());
        assertEquals(new TemporalityLockTable(), lockTable);
        assertEquals("app.my_lock", lockTable.setTableName("app.my_lock").getTableName());
        assertFalse(lockTable.setAllowDdl(false).isAllowDdl());
        assertNotEquals(new TemporalityLockTable(), lockTable);
        assertThrows(IllegalArgumentException.class, () -> lockTable.setTableName(null));
        assertThrows(IllegalArgumentException.class, () -> lockTable.setTableName("my_lock; DROP TABLE my_record"));
        assertEquals("app.my_lock", lockTable.getTableName());
    }
}
