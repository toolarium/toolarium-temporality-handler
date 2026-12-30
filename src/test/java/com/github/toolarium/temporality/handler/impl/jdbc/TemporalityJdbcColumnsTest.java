/*
 * TemporalityJdbcColumnsTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;


/**
 * Test of {@link TemporalityJdbcColumns}.
 */
public class TemporalityJdbcColumnsTest {
    private static final String TEXT_TYPE = "VARCHAR";


    /**
     * Binary data keys which differ only in trailing zeros are different, except in a column of fixed length.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void binaryDataKey() throws SQLException {
        final byte[] stored = {1, 0};
        ResultSet resultSet = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] {ResultSet.class}, (proxy, method, args) -> stored);
        assertTrue(TemporalityJdbcColumns.isSameValue(new byte[] {1, 0}, resultSet, 1, Types.VARBINARY, "VARBINARY"));
        assertFalse(TemporalityJdbcColumns.isSameValue(new byte[] {1}, resultSet, 1, Types.VARBINARY, "VARBINARY"));
        assertTrue(TemporalityJdbcColumns.isSameValue(new byte[] {1}, resultSet, 1, Types.BINARY, "BINARY"));
        assertFalse(TemporalityJdbcColumns.isSameValue(new byte[] {2}, resultSet, 1, Types.BINARY, "BINARY"));
    }


    /**
     * A number as data key is the same as each notation of it in a text column, but not as a text which only starts with it.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void numberDataKeyInTextColumn() throws SQLException {
        AtomicReference<String> stored = new AtomicReference<>();
        ResultSet resultSet = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(), new Class<?>[] {ResultSet.class}, (proxy, method, args) -> stored.get());
        for (Number value : new Number[] {1, 1L, 1.0, 1.0f, new BigDecimal("1.00")}) {
            for (String same : new String[] {"1", "01", "1.0", "1  "}) {
                stored.set(same);
                assertTrue(TemporalityJdbcColumns.isSameValue(value, resultSet, 1, Types.VARCHAR, TEXT_TYPE), same);
                assertTrue(TemporalityJdbcColumns.isSameValue(value, resultSet, 1, Types.CHAR, "CHAR"), same);
            }
            for (String other : new String[] {"1abc", "2", "", null}) {
                stored.set(other);
                assertFalse(TemporalityJdbcColumns.isSameValue(value, resultSet, 1, Types.VARCHAR, TEXT_TYPE), other);
            }
        }
        // the database compares a numeric column exactly
        assertTrue(TemporalityJdbcColumns.isSameValue(1L, resultSet, 1, Types.BIGINT, "BIGINT"));
        stored.set("9007199254740993");
        assertFalse(TemporalityJdbcColumns.isSameValue(9007199254740992L, resultSet, 1, Types.VARCHAR, TEXT_TYPE));
        stored.set("0.1");
        assertTrue(TemporalityJdbcColumns.isSameValue(0.1f, resultSet, 1, Types.VARCHAR, TEXT_TYPE));
    }


    /**
     * A time as data key is accepted up to microseconds; with nanoseconds the database would round it.
     */
    @Test
    public void precisionOfDataKey() {
        final LocalDateTime time = LocalDateTime.parse("2024-01-01T00:00:00.123456");
        for (Object valid : new Object[] {null, "text", 1L, LocalDate.EPOCH, time, time.atOffset(ZoneOffset.UTC), Timestamp.valueOf(time)}) {
            assertDoesNotThrow(() -> TemporalityJdbcColumns.checkPrecision(valid));
        }
        final LocalDateTime nanos = time.plusNanos(1);
        for (Object invalid : new Object[] {nanos, nanos.toLocalTime(), nanos.atOffset(ZoneOffset.UTC), Timestamp.valueOf(nanos)}) {
            assertThrows(IllegalArgumentException.class, () -> TemporalityJdbcColumns.checkPrecision(invalid));
            assertThrows(IllegalArgumentException.class, () -> TemporalityJdbcLock.createLockKey("my_record", invalid));
        }
    }
}
