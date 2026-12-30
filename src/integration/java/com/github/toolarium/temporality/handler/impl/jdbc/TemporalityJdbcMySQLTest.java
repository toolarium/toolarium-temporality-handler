/*
 * TemporalityJdbcMySQLTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import com.mysql.cj.jdbc.MysqlXADataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import javax.sql.XADataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;


/**
 * Runs the parity tests of the {@link TemporalityJdbcHandler} on MySQL. The validity columns are {@code DATETIME(6)}
 * ({@code TIMESTAMP} ends in 2038) in UTC, the text columns compare case-sensitively ({@code utf8mb4_bin}).
 */
@Testcontainers
public class TemporalityJdbcMySQLTest extends AbstractTemporalityJdbcParityTest {

    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.46").withCommand("--default-time-zone=+00:00");


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#createConnection()
     */
    @Override
    protected Connection createConnection() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#createXADataSource()
     */
    @Override
    protected XADataSource createXADataSource() {
        MysqlXADataSource dataSource = new MysqlXADataSource();
        dataSource.setUrl(MYSQL.getJdbcUrl());
        dataSource.setUser(MYSQL.getUsername());
        dataSource.setPassword(MYSQL.getPassword());
        return dataSource;
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getCreateTableStatements(java.lang.String, java.lang.String)
     */
    @Override
    protected List<String> getCreateTableStatements(String tableName, String payloadColumns) {
        return Arrays.asList("CREATE TABLE " + tableName + " (id BIGINT AUTO_INCREMENT PRIMARY KEY, data_key VARCHAR(100) COLLATE utf8mb4_bin, " + payloadColumns + ", "
                             + "valid_from DATETIME(6) NOT NULL, valid_till DATETIME(6))");
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getColumnType(com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest.ColumnType)
     */
    @Override
    protected String getColumnType(ColumnType columnType) {
        switch (columnType) {
            case TEXT:
                return "VARCHAR(100) COLLATE utf8mb4_bin";
            case CLOB:
                return "LONGTEXT COLLATE utf8mb4_bin";
            case BLOB:
                return "LONGBLOB";
            case CHAR:
                return "CHAR(5) COLLATE utf8mb4_bin";
            case FLOAT:
                return "DOUBLE";
            default:
                return super.getColumnType(columnType);
        }
    }
}
