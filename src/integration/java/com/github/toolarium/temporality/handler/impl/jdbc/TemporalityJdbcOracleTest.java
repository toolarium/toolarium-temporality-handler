/*
 * TemporalityJdbcOracleTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.toolarium.temporality.handler.ITemporalityHandler;
import com.github.toolarium.temporality.handler.MyRecord;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.sql.XADataSource;
import oracle.jdbc.xa.client.OracleXADataSource;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.OracleContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;


/**
 * Runs the parity tests of the {@link TemporalityJdbcHandler} on Oracle XE.
 */
@Testcontainers
public class TemporalityJdbcOracleTest extends AbstractTemporalityJdbcParityTest {

    @Container
    private static final OracleContainer ORACLE = new OracleContainer("gvenzl/oracle-xe:21.3.0-slim");


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#createConnection()
     */
    @Override
    protected Connection createConnection() throws SQLException {
        return DriverManager.getConnection(ORACLE.getJdbcUrl(), ORACLE.getUsername(), ORACLE.getPassword());
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#createXADataSource()
     */
    @Override
    protected XADataSource createXADataSource() throws SQLException {
        OracleXADataSource dataSource = new OracleXADataSource();
        dataSource.setURL(ORACLE.getJdbcUrl());
        dataSource.setUser(ORACLE.getUsername());
        dataSource.setPassword(ORACLE.getPassword());
        return dataSource;
    }


    /**
     * An unchanged record with an empty binary and a text of only spaces is not written again, but the change of null to spaces is.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void emptyValues() throws SQLException {
        final Instant start = Instant.parse("2024-01-01T00:00:00Z");
        final Instant end = Instant.parse("2025-01-01T00:00:00Z");
        final String tableName = "empty_record";
        final byte[] empty = new byte[0];
        try (Connection connection = createConnection(); Statement statement = connection.createStatement()) {
            statement.execute(getCreateTableStatements(tableName, "payload_text CHAR(5), payload_data RAW(10), payload_code VARCHAR2(10)").get(0));
            try {
                TemporalityJdbcHandler handler = new TemporalityJdbcHandler(TestDataSource.newConnections(this::createConnection), () -> ITemporalityHandler.DEFAULT_MAX_VALID_TILL);
                MyLobRecordJdbcDAO dao = new MyLobRecordJdbcDAO(TestDataSource.newConnections(this::createConnection), tableName);
                assertEquals(1, handler.writeTemporalityRecord(new MyLobRecord(null, "empty", null, empty, "", start, end), dao));
                assertEquals(0, handler.writeTemporalityRecord(new MyLobRecord(null, "empty", null, empty, "", start, end), dao));
                assertEquals(1, handler.writeTemporalityRecord(new MyLobRecord(null, "empty", "  ", empty, "", start, end), dao));
                assertEquals(0, handler.writeTemporalityRecord(new MyLobRecord(null, "empty", "  ", empty, "", start, end), dao));
            } finally {
                statement.execute(getDropTableStatements(tableName).get(0));
            }
        }
    }


    /**
     * Validity columns WITH LOCAL TIME ZONE store an exact point in time, too.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void localTimeZoneColumns() throws SQLException {
        final Instant start = Instant.parse("2024-07-01T00:00:00Z");
        final Instant next = Instant.parse("2025-01-01T00:00:00Z");
        final String tableName = "local_zone_record";
        try (Connection connection = createConnection(); Statement statement = connection.createStatement()) {
            statement.execute(getCreateTableStatements(tableName, "payload VARCHAR2(100)").get(0).replace("WITH TIME ZONE", "WITH LOCAL TIME ZONE"));
            try {
                TemporalityJdbcHandler handler = new TemporalityJdbcHandler(TestDataSource.newConnections(this::createConnection), () -> ITemporalityHandler.DEFAULT_MAX_VALID_TILL);
                MyRecordJdbcDAO dao = new MyRecordJdbcDAO(TestDataSource.newConnections(this::createConnection), tableName);
                assertEquals(1, handler.writeTemporalityRecord(new MyRecord("local", "a", start, Instant.MAX), dao));
                assertEquals(0, handler.writeTemporalityRecord(new MyRecord("local", "a", start, Instant.MAX), dao));
                assertEquals(2, handler.writeTemporalityRecord(new MyRecord("local", "b", next, Instant.MAX), dao));
                List<MyRecord> stored = new ArrayList<>(dao.search(new MyRecord("local", null, null, null)));
                stored.sort((a, b) -> a.getValidFrom().compareTo(b.getValidFrom()));
                assertEquals(2, stored.size());
                assertEquals(start, stored.get(0).getValidFrom());
                assertEquals(next, stored.get(0).getValidTill());
                assertEquals(next, stored.get(1).getValidFrom());
                assertEquals(ITemporalityHandler.DEFAULT_MAX_VALID_TILL, stored.get(1).getValidTill());
            } finally {
                statement.execute(getDropTableStatements(tableName).get(0));
            }
        }
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getCreateTableStatements(java.lang.String, java.lang.String)
     */
    @Override
    protected List<String> getCreateTableStatements(String tableName, String payloadColumns) {
        return Arrays.asList("CREATE TABLE " + tableName + " (id NUMBER(19) GENERATED BY DEFAULT ON NULL AS IDENTITY PRIMARY KEY, data_key VARCHAR2(100), " + payloadColumns + ", "
                             + "valid_from TIMESTAMP(6) WITH TIME ZONE NOT NULL, valid_till TIMESTAMP(6) WITH TIME ZONE)");
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getDropTableStatements(java.lang.String)
     */
    @Override
    protected List<String> getDropTableStatements(String tableName) {
        return Arrays.asList("DROP TABLE " + tableName + " PURGE");
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getColumnType(com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest.ColumnType)
     */
    @Override
    protected String getColumnType(ColumnType columnType) {
        switch (columnType) {
            case TEXT:
                return "VARCHAR2(100)";
            case CLOB:
                return "CLOB";
            case BLOB:
                return "BLOB";
            case CHAR:
                return "CHAR(5)";
            case FLOAT:
                return "BINARY_DOUBLE";
            default:
                return super.getColumnType(columnType);
        }
    }
}
