/*
 * TemporalityJdbcSQLServerTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import com.microsoft.sqlserver.jdbc.SQLServerConnection;
import com.microsoft.sqlserver.jdbc.SQLServerXADataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import javax.sql.XADataSource;
import org.testcontainers.containers.MSSQLServerContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;


/**
 * Runs the parity tests of the {@link TemporalityJdbcHandler} on SQL Server. The primary keys come from a sequence (an
 * identity column does not accept the given primary keys of the tests), the text columns compare case-sensitively.
 */
@Testcontainers
public class TemporalityJdbcSQLServerTest extends AbstractTemporalityJdbcParityTest {

    // the ports of the transaction coordinator, needed for distributed transactions
    @Container
    private static final MSSQLServerContainer<?> SQLSERVER = new MSSQLServerContainer<>("mcr.microsoft.com/mssql/server:2022-latest").acceptLicense()
            .withEnv("MSSQL_RPC_PORT", "135").withEnv("MSSQL_DTC_TCP_PORT", "51000");


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#createConnection()
     */
    @Override
    protected Connection createConnection() throws SQLException {
        return DriverManager.getConnection(SQLSERVER.getJdbcUrl(), SQLSERVER.getUsername(), SQLSERVER.getPassword());
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#createXADataSource()
     */
    @Override
    protected XADataSource createXADataSource() throws SQLException {
        try (Connection connection = createConnection(); Statement statement = connection.createStatement()) {
            statement.execute("EXEC sp_sqljdbc_xa_install");
        }
        SQLServerXADataSource dataSource = new SQLServerXADataSource();
        dataSource.setURL(SQLSERVER.getJdbcUrl());
        dataSource.setUser(SQLSERVER.getUsername());
        dataSource.setPassword(SQLSERVER.getPassword());
        return dataSource;
    }


    /**
     * SNAPSHOT isolation; REPEATABLE READ locks on SQL Server, so the data is never outdated. The tests run in the database
     * master, which always allows it.
     *
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getOutdatedIsolation(java.sql.Connection)
     */
    @Override
    protected int getOutdatedIsolation(Connection connection) throws SQLException {
        return SQLServerConnection.TRANSACTION_SNAPSHOT;
    }


    /**
     * Get the collation of the text columns.
     *
     * @return the collation
     */
    protected String getCollation() {
        return "Latin1_General_CS_AS";
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getCreateTableStatements(java.lang.String, java.lang.String)
     */
    @Override
    protected List<String> getCreateTableStatements(String tableName, String payloadColumns) {
        return Arrays.asList("CREATE SEQUENCE " + tableName + "_seq AS BIGINT START WITH 1",
                             "CREATE TABLE " + tableName + " (id BIGINT NOT NULL DEFAULT (NEXT VALUE FOR " + tableName + "_seq) PRIMARY KEY, "
                             + "data_key VARCHAR(100) COLLATE " + getCollation() + ", " + payloadColumns + ", "
                             + "valid_from DATETIMEOFFSET(6) NOT NULL, valid_till DATETIMEOFFSET(6))");
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getDropTableStatements(java.lang.String)
     */
    @Override
    protected List<String> getDropTableStatements(String tableName) {
        return Arrays.asList("DROP TABLE " + tableName, "DROP SEQUENCE " + tableName + "_seq");
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getColumnType(com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest.ColumnType)
     */
    @Override
    protected String getColumnType(ColumnType columnType) {
        switch (columnType) {
            case TEXT:
                return "VARCHAR(100) COLLATE " + getCollation();
            case CLOB:
                return "TEXT COLLATE " + getCollation();
            case BLOB:
                return "IMAGE";
            case CHAR:
                return "CHAR(5) COLLATE " + getCollation();
            case FLOAT:
                return "FLOAT";
            default:
                return super.getColumnType(columnType);
        }
    }
}
