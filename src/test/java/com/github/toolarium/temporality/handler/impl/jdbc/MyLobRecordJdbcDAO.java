/*
 * MyLobRecordJdbcDAO.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import com.github.toolarium.temporality.handler.jdbc.AbstractJdbcDaoService;
import java.sql.ResultSet;
import java.sql.SQLException;
import javax.sql.DataSource;


/**
 * The JDBC DAO of {@link MyLobRecord}.
 */
public class MyLobRecordJdbcDAO extends AbstractJdbcDaoService<MyLobRecord> {

    /**
     * Constructor
     *
     * @param dataSource the data source
     * @param tableName the table name, null for the one of the annotation
     */
    public MyLobRecordJdbcDAO(DataSource dataSource, String tableName) {
        super(dataSource, MyLobRecord.class, tableName);
    }


    /**
     * @see com.github.toolarium.temporality.handler.jdbc.AbstractJdbcDaoService#toRecord(java.sql.ResultSet)
     */
    @Override
    protected MyLobRecord toRecord(ResultSet resultSet) throws SQLException {
        return new MyLobRecord(resultSet.getLong("id"), resultSet.getString("data_key"), resultSet.getString("payload_text"), resultSet.getBytes("payload_data"),
                               resultSet.getString("payload_code"), getInstant(resultSet, "valid_from"), getInstant(resultSet, "valid_till"));
    }
}
