/*
 * MyRecordJdbcDAO.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import com.github.toolarium.temporality.handler.MyRecord;
import com.github.toolarium.temporality.handler.jdbc.AbstractJdbcDaoService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import javax.sql.DataSource;


/**
 * The JDBC DAO of {@link MyRecord}.
 */
public class MyRecordJdbcDAO extends AbstractJdbcDaoService<MyRecord> {

    /**
     * Constructor
     *
     * @param dataSource the data source
     * @param tableName the table name, null for the one of the annotation
     */
    public MyRecordJdbcDAO(DataSource dataSource, String tableName) {
        super(dataSource, MyRecord.class, tableName);
    }


    /**
     * Constructor
     *
     * @param dataSource the data source
     * @param tableName the table name, null for the one of the annotation
     * @param queryTimeout the query timeout
     */
    public MyRecordJdbcDAO(DataSource dataSource, String tableName, Duration queryTimeout) {
        super(dataSource, MyRecord.class, tableName, queryTimeout);
    }


    /**
     * @see com.github.toolarium.temporality.handler.jdbc.AbstractJdbcDaoService#toRecord(java.sql.ResultSet)
     */
    @Override
    protected MyRecord toRecord(ResultSet resultSet) throws SQLException {
        return new MyRecord(resultSet.getLong("id"), resultSet.getString("data_key"), resultSet.getString("payload"), getInstant(resultSet, "valid_from"), getInstant(resultSet, "valid_till"));
    }
}
