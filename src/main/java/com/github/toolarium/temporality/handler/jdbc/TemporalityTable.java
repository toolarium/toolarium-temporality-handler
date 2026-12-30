/*
 * TemporalityTable.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.jdbc;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.time.temporal.ChronoUnit;


/**
 * Declares the table of a temporality record class for the JDBC temporality handler. The payload fields of the record
 * are declared with {@link TemporalityColumn}.
 *
 * <p><b>Table requirements:</b> the {@code validFrom} column must be {@code NOT NULL}; the {@code validTill} column may be
 * {@code NULL} (open-ended, treated as ending at the maximum validTill). Text columns must compare case-sensitively,
 * like Java does. Use {@code TIMESTAMP WITH TIME ZONE} for the timestamp columns ({@code DATETIMEOFFSET} on SQL Server), or
 * {@code DATETIME(6)} on MySQL and MariaDB, where they contain UTC. The database must generate the primary key.</p>
 *
 * <p>The table and column names are put into the SQL as they are; only plain SQL names are accepted.
 * Each column can be used only once, and at least one field must be declared with {@link TemporalityColumn}. A record class which
 * does not follow these rules is rejected with an {@link IllegalArgumentException}.</p>
 */
@Documented
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface TemporalityTable {

    /**
     * The table name.
     *
     * @return the table name
     */
    String value();


    /**
     * The primary key column.
     *
     * @return the primary key column
     */
    String primaryKey() default "id";


    /**
     * The data key column, it holds {@code getDataKey()} of the record.
     *
     * @return the data key column
     */
    String dataKey() default "data_key";


    /**
     * The validFrom column.
     *
     * @return the validFrom column
     */
    String validFrom() default "valid_from";


    /**
     * The validTill column.
     *
     * @return the validTill column
     */
    String validTill() default "valid_till";


    /**
     * The precision of the timestamp columns: validFrom and validTill of a new record are truncated to it.
     *
     * @return the precision, at most {@link ChronoUnit#DAYS}; a longer one is rejected with an {@link IllegalArgumentException}
     */
    ChronoUnit precision() default ChronoUnit.MICROS;
}
