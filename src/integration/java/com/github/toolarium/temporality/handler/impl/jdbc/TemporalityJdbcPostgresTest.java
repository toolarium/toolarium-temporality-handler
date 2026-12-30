/*
 * TemporalityJdbcPostgresTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import javax.sql.XADataSource;
import org.postgresql.xa.PGXADataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitAllStrategy;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;


/**
 * Runs the parity tests of the {@link TemporalityJdbcHandler} on PostgreSQL.
 */
@Testcontainers
public class TemporalityJdbcPostgresTest extends AbstractTemporalityJdbcParityTest {

    // wait for the log line and for the published port: with some Docker engines (e.g. on WSL2) the port is reachable later
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16.16-alpine")
            .waitingFor(new WaitAllStrategy()
                .withStrategy(Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2))
                .withStrategy(Wait.forListeningPort())
                .withStartupTimeout(Duration.ofMinutes(2)));


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#createConnection()
     */
    @Override
    protected Connection createConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#createXADataSource()
     */
    @Override
    protected XADataSource createXADataSource() throws SQLException {
        PGXADataSource dataSource = new PGXADataSource();
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUser(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getBlockedSessionsQuery()
     */
    @Override
    protected String getBlockedSessionsQuery() {
        return "SELECT COUNT(*) FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid)) > 0";
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getColumnType(com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest.ColumnType)
     */
    @Override
    protected String getColumnType(ColumnType columnType) {
        switch (columnType) {
            case CLOB:
                return "TEXT";
            case BLOB:
                return "BYTEA";
            default:
                return super.getColumnType(columnType);
        }
    }
}
