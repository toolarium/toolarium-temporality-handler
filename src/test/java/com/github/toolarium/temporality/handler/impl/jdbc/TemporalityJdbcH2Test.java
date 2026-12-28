/*
 * TemporalityJdbcH2Test.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import javax.sql.XADataSource;
import org.h2.jdbcx.JdbcDataSource;


/**
 * Runs the parity tests of the {@link TemporalityJdbcHandler} on H2 (in memory).
 */
public class TemporalityJdbcH2Test extends AbstractTemporalityJdbcParityTest {
    private static final String URL = "jdbc:h2:mem:temporality;DB_CLOSE_DELAY=-1;DEFAULT_LOCK_TIMEOUT=10000";


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#createConnection()
     */
    @Override
    protected Connection createConnection() throws SQLException {
        return DriverManager.getConnection(URL);
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#createXADataSource()
     */
    @Override
    protected XADataSource createXADataSource() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL(URL);
        return dataSource;
    }


    /**
     * H2 ends the wait for a lock only after its lock timeout, not after the query timeout.
     *
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#isQueryTimeoutOnLockWait()
     */
    @Override
    protected boolean isQueryTimeoutOnLockWait() {
        return false;
    }
}
