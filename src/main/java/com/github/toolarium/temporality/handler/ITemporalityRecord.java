/*
 * ITemporalityRecord.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler;


import java.time.Instant;


/**
 * Defines a temporality record.
 *
 * <p><b>equals contract:</b> {@link Object#equals(Object)} must compare the data key, the primary key,
 * {@code validFrom}, {@code validTill} and all payload fields. The temporality handler uses {@code equals}
 * to detect an identical, already stored record and skips the write in that case. An {@code equals} that
 * compares only the primary key (a common JPA pattern) makes changed records look identical, and their
 * writes are silently skipped. {@link Object#hashCode()} must be consistent with {@code equals}.</p>
 *
 * <p><b>Data key type:</b> data keys are compared by their value. An own class as data key must implement {@code equals} and
 * {@code hashCode} by value; otherwise the stored records are not found, and overlapping records are saved. Arrays,
 * {@code BigDecimal} and {@code OffsetDateTime} need nothing special.</p>
 *
 * @param <R> the generic record type.
 * @param <P> the generic primary type.
 * @param <D> the generic data key type.
 */
public interface ITemporalityRecord<R, P, D> extends Cloneable {

    /**
     * Get the primary key of the record
     *
     * @return the primary key
     */
    P getPrimaryKey();


    /**
     * Set the primary key of the record
     *
     * @param key the primary key to set
     */
    void setPrimaryKey(P key);


    /**
     * Get the data key. All records without data key ({@code null}) belong together like the records of any other data key, with
     * one difference: a stored record with the same {@code validFrom} which ends later is not replaced by a new record (Case H), it then
     * starts at the end of the new record.
     *
     * @return the data key, may be null
     */
    D getDataKey();


    /**
     * Get the valid from
     *
     * @return the vaild from
     */
    Instant getValidFrom();


    /**
     * Set the valid from
     *
     * @param validFrom the valid from
     */
    void setValidFrom(Instant validFrom);


    /**
     * Get the valid till
     *
     * @return the valid till
     */
    Instant getValidTill();


    /**
     * Set the valid till
     *
     * @param validTill the valid till
     */
    void setValidTill(Instant validTill);


    /**
     * Clone this record.
     *
     * <p>Implementors must return a copy that is independent from this instance: mutations of
     * {@code validFrom}, {@code validTill}, and {@code primaryKey} on the clone must not affect
     * the original, and vice versa. Because {@link java.time.Instant} is immutable these fields
     * are inherently safe; all other mutable payload fields must be copied deeply enough to
     * preserve this invariant.</p>
     *
     * @return a copy of this record
     */
    R clone();
}
