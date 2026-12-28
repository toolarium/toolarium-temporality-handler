/*
 * ITemporalityNormalizer.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler;

import java.util.Comparator;
import java.util.List;


/**
 * Removes the overlaps between the stored records of <b>one data key</b>: at each point in time only the record with the highest
 * priority stays valid. A record without such an overlap is kept. A record which is covered completely or partly by a record with a
 * higher priority is terminated ({@code validTill} set to {@code validFrom}), and the periods it keeps are inserted as new records.
 *
 * <p>A record without {@code validFrom} is ignored and stays as it is.</p>
 *
 * <p><b>Input records are not modified:</b> terminated and capped records are written as copies, so the
 * caller's objects stay unchanged and a retry after a failed DAO write sees the original state.</p>
 *
 * <p><b>Transaction:</b> call it in a transaction. The replaced records are terminated before the periods they keep are
 * inserted. Without a transaction, a failure in between loses these periods: loading the records again and repeating the call does
 * not bring them back.</p>
 *
 * <p><b>Open-ended records:</b> like the temporality handler, a record whose {@code validTill} is {@code null}
 * or after the canonical maximum validTill is treated as ending at that maximum; if it is kept, it is
 * written with the maximum as {@code validTill}.</p>
 *
 * <p>Input records are expected to carry a non-null primary key (i.e. they already exist in the store).
 * Records with a {@code null} primary key are never updated or terminated themselves, but they still take
 * part in the timeline: they can replace other records, and each period in which they have the highest
 * priority is inserted as a new record ({@link com.github.toolarium.temporality.handler.TemporalityActionType#CREATE}).</p>
 */
public interface ITemporalityNormalizer {

    /**
     * Normalizes the records of one data key against the consistent timeline using the default priority (latest start wins).
     *
     * <ol>
     *   <li>Computes the timeline.</li>
     *   <li>Asserts that the timeline has no overlaps, before any DAO write.</li>
     *   <li>Keeps every record that survived unchanged. Only a record whose {@code validTill} was open-ended or after the maximum is written, with
     *       the maximum as {@code validTill} ({@link com.github.toolarium.temporality.handler.TemporalityActionType#UPDATE}).</li>
     *   <li>Terminates every record which is covered completely or partly by a record with a higher priority ({@link com.github.toolarium.temporality.handler.TemporalityActionType#TERMINATE}, {@code validTill = validFrom}).</li>
     *   <li>Inserts the periods which the terminated records keep ({@link com.github.toolarium.temporality.handler.TemporalityActionType#CREATE}).</li>
     * </ol>
     *
     * @param records the records of one data key
     * @param daoService the DAO service to apply changes to
     * @param <R> the record type
     * @param <K> the primary key type
     * @param <D> the data key type
     * @throws IllegalArgumentException if records or daoService is null, or the records have different data keys
     * @throws IllegalStateException if the computed timeline still has overlaps (indicates a bug)
     */
    <R extends ITemporalityRecord<R, K, D>, K, D> void normalize(List<R> records, IDAOService<R> daoService);


    /**
     * Normalizes the records of one data key against the consistent timeline.
     *
     * <ol>
     *   <li>Computes the timeline.</li>
     *   <li>Asserts that the timeline has no overlaps, before any DAO write.</li>
     *   <li>Keeps every record that survived unchanged. Only a record whose {@code validTill} was open-ended or after the maximum is written, with
     *       the maximum as {@code validTill} ({@link com.github.toolarium.temporality.handler.TemporalityActionType#UPDATE}).</li>
     *   <li>Terminates every record which is covered completely or partly by a record with a higher priority ({@link com.github.toolarium.temporality.handler.TemporalityActionType#TERMINATE}, {@code validTill = validFrom}).</li>
     *   <li>Inserts the periods which the terminated records keep ({@link com.github.toolarium.temporality.handler.TemporalityActionType#CREATE}).</li>
     * </ol>
     *
     * @param records the records of one data key
     * @param daoService the DAO service to apply changes to
     * @param priority the priority order, the highest priority first
     * @param <R> the record type
     * @param <K> the primary key type
     * @param <D> the data key type
     * @throws IllegalArgumentException if records, daoService or priority is null, or the records have different data keys
     * @throws IllegalStateException if the computed timeline still has overlaps (indicates a bug)
     */
    <R extends ITemporalityRecord<R, K, D>, K, D> void normalize(List<R> records, IDAOService<R> daoService, Comparator<? super R> priority);
}
