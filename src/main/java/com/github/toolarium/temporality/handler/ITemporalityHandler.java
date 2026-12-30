/*
 * ITemporalityHandler.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler;

import java.time.Instant;

/**
 * Defines the temporality handler interface.
 *
 * <p><b>Action types</b> passed to {@link IDAOService#write(TemporalityActionType, Object)}:</p>
 * <ul>
 *   <li>{@link TemporalityActionType#CREATE}: a new record, without primary key. The new record itself is written with
 *       {@code CREATE} only if the search returned no record of its data key, or only records which start at or after the maximum
 *       {@code validTill} and are deleted therefore.</li>
 *   <li>{@link TemporalityActionType#UPDATE}: the new record, if the search returned other records of its data key. The
 *       record can have no primary key yet; the DAO must then insert it.</li>
 *   <li>{@link TemporalityActionType#TERMINATE}: an existing record changes. Its {@code validTill} is shortened, its {@code validFrom}
 *       moves later because the new record covers its beginning, or it is replaced by the new record with the same
 *       {@code validFrom} (then the record contains the new values). The record carries the primary key of the existing record.</li>
 * </ul>
 *
 * <p><b>Thread safety:</b> several threads can use the handlers of the {@link TemporalityHandlerFactory} at the same time, if the DAO or the
 * data source supports it. For writes of the same data key see {@link IDAOService}.</p>
 */
public interface ITemporalityHandler {
    /**
     * The default canonical maximum validTill: 9999-12-31T12:00:00Z. The current value is
     * {@code TemporalityHandlerFactory.getMaxValidTill()}.
     */
    Instant DEFAULT_MAX_VALID_TILL = Instant.parse("9999-12-31T12:00:00Z");


    /**
     * Writes a temporality record and handling behavior.
     *
     * <p>The default implementation delegates to {@link #writeTemporlityRecord(ITemporalityRecord, IDAOService)}, so
     * existing implementations keep working; new implementations should override this method.</p>
     *
     * @param <R> the generic record type.
     * @param <K> the generic primary type.
     * @param <D> the generic data key type.
     * @param record the record to write.
     * @param daoService the data access service.
     * @return the number of updated records.
     * @throws IllegalArgumentException if record, daoService, validFrom or validTill is null, or if validFrom is not before
     *         validTill (both are truncated to the precision of the storage and validTill is limited to the maximum before)
     * @throws IllegalStateException if the DAO returns null as stored record or a stored record without primary key
     */
    @SuppressWarnings("deprecation")
    default <R extends ITemporalityRecord<R, K, D>, K, D> int writeTemporalityRecord(R record, IDAOService<R> daoService) {
        return writeTemporlityRecord(record, daoService);
    }


    /**
     * Writes a temporality record and handling behavior.
     *
     * @param <R> the generic record type.
     * @param <K> the generic primary type.
     * @param <D> the generic data key type.
     * @param record the record to write.
     * @param daoService the data access service.
     * @return the number of updated records.
     * @throws IllegalArgumentException if record, daoService, validFrom or validTill is null, or if validFrom is not before
     *         validTill (both are truncated to the precision of the storage and validTill is limited to the maximum before)
     * @deprecated misspelled name, since 1.1.2; use {@link #writeTemporalityRecord(ITemporalityRecord, IDAOService)}.
     */
    @Deprecated
    <R extends ITemporalityRecord<R, K, D>, K, D> int writeTemporlityRecord(R record, IDAOService<R> daoService);
}
