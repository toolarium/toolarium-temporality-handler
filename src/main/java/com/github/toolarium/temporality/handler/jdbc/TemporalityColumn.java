/*
 * TemporalityColumn.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.jdbc;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;


/**
 * Declares a payload field of a temporality record class ({@link TemporalityTable}) and its column. The payload fields
 * must be exactly the fields besides primary key, data key and validity which {@link Object#equals(Object)} of the record
 * compares: two records with the same validity and payload are identical.
 *
 * <p>The field needs a type which the JDBC driver can bind: {@link String}, {@code byte[]}, {@link Boolean}, integer types,
 * {@link java.math.BigDecimal}, {@link java.util.UUID}, {@link java.time.LocalDate}, {@link java.time.LocalDateTime} or {@link java.time.OffsetDateTime}
 * (depending on the database). An enum or an {@link java.time.Instant} is rejected with an {@link IllegalArgumentException}; this
 * also applies to the primary key and the data key.</p>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface TemporalityColumn {

    /**
     * The column name.
     *
     * @return the column name
     */
    String value();
}
