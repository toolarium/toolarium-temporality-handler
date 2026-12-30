/*
 * TemporalityJdbcColumnsTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import org.junit.jupiter.api.Test;


/**
 * Test of {@link TemporalityJdbcColumns}.
 */
public class TemporalityJdbcColumnsTest {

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
}
