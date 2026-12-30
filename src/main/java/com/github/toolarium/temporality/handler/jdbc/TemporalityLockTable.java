/*
 * TemporalityLockTable.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.jdbc;

import com.github.toolarium.temporality.handler.impl.jdbc.TemporalityJdbcMapping;
import java.util.Objects;


/**
 * The settings of the lock table of the JDBC temporality handler. All writes of the same data key lock the same row of this
 * table until the end of their transaction, so they run one after the other. One lock table is used for all record tables.
 *
 * <p>All applications and instances which write into the same record tables must use the same lock table; otherwise their writes
 * do not wait for each other.</p>
 */
public class TemporalityLockTable {
    /** The default table name. */
    public static final String DEFAULT_TABLE_NAME = "temporality_lock";

    private String tableName;
    private boolean allowDdl;


    /**
     * Constructor: the default table name, and the table is created if it is missing.
     */
    public TemporalityLockTable() {
        tableName = DEFAULT_TABLE_NAME;
        allowDdl = true;
    }


    /**
     * Get the table name.
     *
     * @return the table name
     */
    public String getTableName() {
        return tableName;
    }


    /**
     * Set the table name.
     *
     * @param tableName the table name, optionally with a schema ({@code schema.table})
     * @return this instance, for chaining
     * @throws IllegalArgumentException if the table name is null or not a plain SQL name
     */
    public TemporalityLockTable setTableName(String tableName) {
        this.tableName = TemporalityJdbcMapping.checkName(tableName);
        return this;
    }


    /**
     * Tells whether the table is created if it is missing.
     *
     * @return true if it is created, false if a missing table is an error
     */
    public boolean isAllowDdl() {
        return allowDdl;
    }


    /**
     * Set whether the table is created if it is missing. Set it to {@code false} if the database user is not allowed to create
     * tables, or if a tool like Flyway or Liquibase creates them. If the table is missing then, the creation of the handler
     * fails, and the message contains the SQL statement which creates the table.
     *
     * @param allowDdl true (default) to create a missing table
     * @return this instance, for chaining
     */
    public TemporalityLockTable setAllowDdl(boolean allowDdl) {
        this.allowDdl = allowDdl;
        return this;
    }


    /**
     * @see java.lang.Object#hashCode()
     */
    @Override
    public int hashCode() {
        return Objects.hash(tableName, allowDdl);
    }


    /**
     * @see java.lang.Object#equals(java.lang.Object)
     */
    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (obj == null || getClass() != obj.getClass()) {
            return false;
        }
        TemporalityLockTable other = (TemporalityLockTable) obj;
        return allowDdl == other.allowDdl && tableName.equals(other.tableName);
    }


    /**
     * @see java.lang.Object#toString()
     */
    @Override
    public String toString() {
        return "TemporalityLockTable [tableName=" + tableName + ", allowDdl=" + allowDdl + "]";
    }
}
