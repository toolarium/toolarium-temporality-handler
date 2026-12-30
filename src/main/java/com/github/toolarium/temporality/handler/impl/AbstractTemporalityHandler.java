/*
 * AbstractTemporalityHandler.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl;

import com.github.toolarium.temporality.handler.IDAOService;
import com.github.toolarium.temporality.handler.ITemporalityHandler;
import com.github.toolarium.temporality.handler.ITemporalityRecord;
import com.github.toolarium.temporality.handler.impl.jdbc.TemporalityJdbcMapping;
import com.github.toolarium.temporality.handler.jdbc.AbstractJdbcDaoService;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;


/**
 * Base class of the temporality handlers: the deprecated method, the checks of the input and the log text of a record.
 */
public abstract class AbstractTemporalityHandler implements ITemporalityHandler {

    /**
     * @see com.github.toolarium.temporality.handler.ITemporalityHandler#writeTemporlityRecord(com.github.toolarium.temporality.handler.ITemporalityRecord, com.github.toolarium.temporality.handler.IDAOService)
     * @deprecated misspelled name, since 1.1.2; use {@link #writeTemporalityRecord(ITemporalityRecord, IDAOService)}.
     */
    @Deprecated
    @Override
    public <R extends ITemporalityRecord<R, P, D>, P, D> int writeTemporlityRecord(R record, IDAOService<R> daoService) {
        return writeTemporalityRecord(record, daoService);
    }


    /**
     * Check the input of a write: record, daoService, validFrom and validTill must not be null.
     *
     * @param <R> the generic record type.
     * @param record the record
     * @param daoService the dao service
     * @throws IllegalArgumentException if record, daoService, validFrom or validTill is null
     */
    protected <R extends ITemporalityRecord<R, ?, ?>> void validate(R record, IDAOService<R> daoService) {
        if (record == null) {
            throw new IllegalArgumentException("record must not be null");
        }
        if (daoService == null) {
            throw new IllegalArgumentException("daoService must not be null");
        }
        if (record.getValidFrom() == null) {
            throw new IllegalArgumentException("validFrom must not be null");
        }
        if (record.getValidTill() == null) {
            throw new IllegalArgumentException("validTill must not be null");
        }
    }


    /**
     * Compare two primary keys, so both temporality handlers choose the same record if several are equivalent. A missing primary key
     * comes last. A text and a UUID are compared as text without regard to the case, because a database can return a UUID as text.
     *
     * @param first the first primary key
     * @param second the second primary key
     * @return the result of the comparison, 0 if they have the same type and can not be compared
     */
    @SuppressWarnings("unchecked")
    protected static int comparePrimaryKeys(Object first, Object second) {
        if (first == null || second == null) {
            return Boolean.compare(first == null, second == null);
        }
        if (isText(first) && isText(second)) {
            int result = first.toString().toLowerCase(Locale.ROOT).compareTo(second.toString().toLowerCase(Locale.ROOT));
            if (result == 0) {
                result = first.toString().compareTo(second.toString());
            }
            return result;
        }
        if (first instanceof byte[] && second instanceof byte[]) {
            return Arrays.compareUnsigned((byte[]) first, (byte[]) second);
        }
        if (first instanceof Comparable && first.getClass().equals(second.getClass())) {
            return ((Comparable<Object>) first).compareTo(second);
        }
        return getTypeName(first).compareTo(getTypeName(second));
    }


    /**
     * Tells whether a primary key is compared as text.
     *
     * @param primaryKey the primary key
     * @return true for a text or a UUID
     */
    private static boolean isText(Object primaryKey) {
        return primaryKey instanceof String || primaryKey instanceof UUID;
    }


    /**
     * Get the name which orders primary keys of different types.
     *
     * @param primaryKey the primary key
     * @return the class name, empty for a text or a UUID
     */
    private static String getTypeName(Object primaryKey) {
        if (isText(primaryKey)) {
            return "";
        }
        return primaryKey.getClass().getName();
    }


    /**
     * Get the precision in which a DAO stores the validity.
     *
     * @param daoService the DAO service
     * @return the precision, nanoseconds if the DAO returns none
     * @throws IllegalArgumentException if daoService is null
     */
    public static ChronoUnit getPrecision(IDAOService<?> daoService) {
        if (daoService == null) {
            throw new IllegalArgumentException("daoService must not be null");
        }
        ChronoUnit precision = daoService.getTimestampPrecision();
        if (precision == null) {
            precision = ChronoUnit.NANOS;
        }
        return precision;
    }


    /**
     * Get the maximum validTill as a DAO can store it: truncated to its precision, and at most the default maximum for a database.
     *
     * @param daoService the DAO service
     * @param maxValidTill the maximum validTill
     * @return the maximum validTill for this DAO
     * @throws IllegalArgumentException if daoService or maxValidTill is null
     */
    public static Instant getStorableMaximum(IDAOService<?> daoService, Instant maxValidTill) {
        if (maxValidTill == null) {
            throw new IllegalArgumentException("maxValidTill must not be null");
        }
        final ChronoUnit precision = getPrecision(daoService);
        Instant max = maxValidTill;
        if (daoService instanceof AbstractJdbcDaoService) {
            // the databases can not store a later maximum
            max = TemporalityJdbcMapping.limit(max);
        }
        return max.truncatedTo(precision);
    }


    /**
     * Convert a temporality record into a string
     *
     * @param record the record
     * @return the srting representation
     */
    protected String toString(ITemporalityRecord<?, ?, ?> record) {
        String dataKey = "(n/a)";
        if (record.getDataKey() != null) {
            dataKey = record.getDataKey().toString();
        }

        String primaryKey = "(n/a)";
        if (record.getPrimaryKey() != null) {
            primaryKey = "(" + record.getPrimaryKey().toString() + ")";
        }

        String from = "(n/a)";
        if (record.getValidFrom() != null)  {
            from = DateTimeFormatter.ISO_INSTANT.format(record.getValidFrom());
        }

        String to = "(n/a)";
        if (record.getValidTill() != null) {
            to = DateTimeFormatter.ISO_INSTANT.format(record.getValidTill());
        }

        return "" + dataKey + " " + primaryKey + ", " + from + " - " + to;

    }
}
