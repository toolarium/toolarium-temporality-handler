/*
 * AbstractTemporalityHandler.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl;

import com.github.toolarium.temporality.handler.IDAOService;
import com.github.toolarium.temporality.handler.ITemporalityHandler;
import com.github.toolarium.temporality.handler.ITemporalityRecord;
import java.time.format.DateTimeFormatter;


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
     * Compare two primary keys, so both temporality handlers choose the same record if several are equivalent.
     *
     * @param first the first primary key
     * @param second the second primary key
     * @return the result of the comparison, 0 if they can not be compared
     */
    @SuppressWarnings("unchecked")
    protected static int comparePrimaryKeys(Object first, Object second) {
        if (first instanceof Comparable && second != null && first.getClass().equals(second.getClass())) {
            return ((Comparable<Object>) first).compareTo(second);
        }
        return 0;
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
