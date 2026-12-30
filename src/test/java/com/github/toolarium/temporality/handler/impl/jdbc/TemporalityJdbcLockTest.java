/*
 * TemporalityJdbcLockTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.toolarium.temporality.handler.jdbc.TemporalityDatabaseException;
import com.github.toolarium.temporality.handler.jdbc.TemporalityLockTable;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
