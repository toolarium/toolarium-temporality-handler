/*
 * TemporalityJdbcSQLServerCollationTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import org.testcontainers.junit.jupiter.Testcontainers;


/**
 * Runs the tests on SQL Server with an SQL collation: there a comparison of a {@code VARCHAR} column with the
 * {@code NVARCHAR} texts of the driver does not use the index.
 */
@Testcontainers
public class TemporalityJdbcSQLServerCollationTest extends TemporalityJdbcSQLServerTest {

    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.TemporalityJdbcSQLServerTest#getCollation()
     */
    @Override
    protected String getCollation() {
        return "SQL_Latin1_General_CP1_CS_AS";
    }
}
