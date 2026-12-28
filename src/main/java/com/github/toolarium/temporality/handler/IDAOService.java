/*
 * IDAOService.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;


/**
 * Defines an abstraction of a DAO service
 *
 * <p><b>Transactions:</b> one call of the temporality handler or normalizer can result in several
 * {@code search}, {@code write} and {@code delete} calls. Run each such call in one transaction, so a failure
 * rolls back all of its changes. Concurrent calls for the same data key must be serialized, e.g. by locking
 * the records of the data key in {@link #search(Object)} ({@code SELECT ... FOR UPDATE}); otherwise
 * concurrent writes can overwrite each other.</p>
 *
 * @param <R> the generic record type.
 */
public interface IDAOService<R> {
    /**
     * Write the record
     *
     * @param temporalityActionType the temporality action type
     * @param record the record
     */
    void write(TemporalityActionType temporalityActionType, R record);


    /**
     * Delete record
     *
     * @param record the record
     */
    void delete(R record);


    /**
     * Search
     *
     * @param recordFilter the record for filtering
     * @return the record list
     */
    List<R> search(R recordFilter);


    /**
     * Search the records of the data key of the filter, restricted to the records which are still relevant for a write:
     * the records whose {@code validTill} is {@code null} or not before {@code validTillFrom}. Records which ended
     * earlier are pure history and need no change by the temporality handler.
     *
     * <p>The default implementation returns all records of {@link #search(Object)}. Override it to avoid loading the
     * whole history on every write, e.g. with {@code WHERE validTill IS NULL OR validTill >= :validTillFrom}.</p>
     *
     * <p><b>Note:</b> when only history records exist, an overriding implementation returns an empty list, and the
     * temporality handler then writes the new record with {@link TemporalityActionType#CREATE} instead of
     * {@link TemporalityActionType#UPDATE}.</p>
     *
     * @param recordFilter the record for filtering
     * @param validTillFrom the earliest validTill of the returned records (inclusive)
     * @return the record list, at least all records of the data key with validTill {@code null} or not before validTillFrom
     */
    default List<R> search(R recordFilter, Instant validTillFrom) {
        return search(recordFilter);
    }


    /**
     * Get the precision in which the storage keeps {@code validFrom} and {@code validTill}. The temporality handler truncates
     * a new record to it before it compares the record with the stored records. Override it if the storage keeps less than
     * nanoseconds (e.g. {@link ChronoUnit#MICROS}); otherwise writing the same record again is not recognised as unchanged.
     *
     * @return the precision, at most {@link ChronoUnit#DAYS}; the default is {@link ChronoUnit#NANOS} (nothing is truncated)
     */
    default ChronoUnit getTimestampPrecision() {
        return ChronoUnit.NANOS;
    }
}
