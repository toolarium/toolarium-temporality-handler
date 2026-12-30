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
 * rolls back all of its changes.</p>
 *
 * <p><b>Concurrency:</b> concurrent calls for the same data key must run one after the other, otherwise the stored records can
 * overlap. The JDBC temporality handler ensures this itself. With the other handler and the normalizer, take a lock per data key
 * before the call and keep it until the end of the transaction, e.g. the row of the data key in a separate table. Locking the records
 * in {@link #search(Object)} ({@code SELECT ... FOR UPDATE}) is not enough: a new data key has no records to lock yet. If the JDBC
 * temporality handler writes the same records, take this lock before its calls, too: the others do not wait for its own lock.</p>
 *
 * @param <R> the generic record type.
 */
public interface IDAOService<R> {
    /**
     * Write the record.
     *
     * <p>The record can be the object which was passed to the temporality handler, or a copy of it. So a primary key which the DAO sets
     * on it does not always reach the caller: search the stored record to get its primary key.</p>
     *
     * @param temporalityActionType the temporality action type
     * @param record the record
     */
    void write(TemporalityActionType temporalityActionType, R record);


    /**
     * Write several records. The temporality normalizer passes consecutive changes with the same action type together.
     *
     * <p>The default implementation calls {@link #write(TemporalityActionType, Object)} for each record. Override it to write many records
     * faster, e.g. as JDBC batch; the result must be the same.</p>
     *
     * @param temporalityActionType the temporality action type of all records
     * @param records the records
     */
    default void write(TemporalityActionType temporalityActionType, List<R> records) {
        for (R record : records) {
            write(temporalityActionType, record);
        }
    }


    /**
     * Delete record
     *
     * @param record the record
     */
    void delete(R record);


    /**
     * Search the records of the data key of the filter.
     *
     * <p>The data key can be {@code null}, then the records without data key are searched. In SQL this needs {@code IS NULL}: a
     * comparison with {@code =} finds nothing, and each write would store an overlapping record.</p>
     *
     * <p>Each record must have its primary key, and the list must not contain {@code null}; otherwise the temporality handler throws an
     * {@link IllegalStateException} before it changes anything.</p>
     *
     * @param recordFilter the record for filtering
     * @return the record list, empty or null if there are no records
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
