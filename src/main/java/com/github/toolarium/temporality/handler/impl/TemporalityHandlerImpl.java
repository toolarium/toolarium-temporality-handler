/*
 * TemporalityHandlerImpl.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl;

import com.github.toolarium.temporality.handler.IDAOService;
import com.github.toolarium.temporality.handler.ITemporalityHandler;
import com.github.toolarium.temporality.handler.ITemporalityRecord;
import com.github.toolarium.temporality.handler.TemporalityActionType;
import com.github.toolarium.temporality.handler.jdbc.AbstractJdbcDaoService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;



/**
 * Implements {@link ITemporalityHandler}.
 *
 * <code>
 * {@code
 * Case A: 1) <--(A)-->
 *         2) <--(A)-->
 *
 * Case B: 1) <--(A)-->
 *         2) <--(A)--> <--(B)-->
 *
 * Case C: 1)           <--(A)-->
 *         2) <--(B)--> <--(A)-->
 *
 * Case D: 1) <--(A)----->
 *         2) <--(A)--><--(B)-->
 *
 * Case E: 1)       <------(A)-->
 *         2) <--(B)--><---(A)-->
 *
 * Case F: 1) <------(A)-------->
 *         2) <-(A)-><-(B)-><(A)>
 *
 * Case G: 1) <-(A)-><-(B)-><-C->
 *         2) <-------(D)------->
 *
 * Case H: 1) <---(A)--->
 *         2) <---(A)-->
 *
 * Case E1: 1)      <------(A)-->
 *          2)     <---(B)------>
 * }</code>
 */
public final class TemporalityHandlerImpl extends AbstractTemporalityHandler {
    /** The default canonical maximum validTill: 9999-12-31T12:00:00Z. */
    public static final Instant DEFAULT_MAX_VALID_TILL = ITemporalityHandler.DEFAULT_MAX_VALID_TILL;
    private static final Logger log = LoggerFactory.getLogger(TemporalityHandlerImpl.class);
    private volatile Instant maxValidTill = DEFAULT_MAX_VALID_TILL;


    /**
     * @see com.github.toolarium.temporality.handler.ITemporalityHandler#writeTemporalityRecord(com.github.toolarium.temporality.handler.ITemporalityRecord, com.github.toolarium.temporality.handler.IDAOService)
     */
    @Override
    public <R extends ITemporalityRecord<R, P, D>, P, D> int writeTemporalityRecord(R record, IDAOService<R> daoService) {
        validate(record, daoService);

        // truncate to the precision of the storage and cap validTill first, then check the interval: a validFrom at or after
        // maxValidTill is always rejected
        final ChronoUnit precision = getPrecision(daoService);
        final Instant localMax = getStorableMaximum(daoService, maxValidTill);
        final Instant validFrom = record.getValidFrom().truncatedTo(precision);
        Instant validTill = record.getValidTill().truncatedTo(precision);
        if (validTill.isAfter(localMax)) {
            validTill = localMax;
        }
        final R effectiveRecord;
        if (!validFrom.equals(record.getValidFrom()) || !validTill.equals(record.getValidTill())) {
            R cloned = record.clone();
            cloned.setValidFrom(validFrom);
            cloned.setValidTill(validTill);
            effectiveRecord = cloned;
        } else {
            effectiveRecord = record;
        }
        if (!effectiveRecord.getValidFrom().isBefore(effectiveRecord.getValidTill())) {
            throw new IllegalArgumentException("validFrom must be before validTill");
        }
        if (log.isDebugEnabled()) {
            log.debug("Write temporality record: {}", toString(effectiveRecord));
        }
        int result = 0;

        List<R> resultList = new ArrayList<>(readTemporalityRecordList(daoService, effectiveRecord, effectiveRecord.getValidFrom()));
        checkStoredRecords(daoService, effectiveRecord, resultList);
        for (int i = resultList.size() - 1; i >= 0; i--) {
            R entry = resultList.get(i);
            if (!isSameDataKey(daoService, entry, effectiveRecord)) {
                // defensive: never touch records of another data key, even if the DAO search returns them
                if (log.isDebugEnabled()) {
                    log.debug("Ignore entry of another data key: {}", toString(entry));
                }
                resultList.remove(i);
            } else if (entry.getValidFrom() != null && !entry.getValidFrom().isBefore(localMax)) {
                result += deleteTemporalRecord(daoService, entry, () -> "Delete out-of-range entry (validFrom >= maxValidTill): " + toString(entry));
                resultList.remove(i);
            } else if (entry.getValidTill() == null || entry.getValidTill().isAfter(localMax)) {
                R normalized = entry.clone();
                normalized.setValidTill(localMax);
                result += writeTemporalRecord(daoService, TemporalityActionType.TERMINATE, normalized, () -> "Normalize validTill to maxValidTill: " + toString(normalized));
                resultList.set(i, normalized);
            }
        }
        if (!resultList.isEmpty()) {
            // terminate entries
            final KeyValueHolder<Integer, Boolean> sameStart = resolveSameStart(daoService, effectiveRecord, resultList);
            result += sameStart.getKey();
            boolean ignore = Boolean.TRUE.equals(sameStart.getValue());
            List<R> compareEntryCache = new ArrayList<>(1); // one copy of the record per write, created lazily for Case A
            for (R existingEntry : resultList) {
                if (log.isDebugEnabled()) {
                    log.debug("Check record {} ({}) for update...", effectiveRecord.getDataKey(), effectiveRecord.getPrimaryKey());
                }

                KeyValueHolder<Integer, Boolean> k = updateExistingRecords(daoService, effectiveRecord, existingEntry, compareEntryCache);
                result += k.getKey();
                if (Boolean.TRUE.equals(k.getValue())) {
                    ignore = true;
                }
            }

            // write the temporal record
            if (!ignore) {
                final R newRecord = withoutPrimaryKey(effectiveRecord);
                result += writeTemporalRecord(daoService, TemporalityActionType.UPDATE, newRecord, () -> "Update entry: " + toString(newRecord));
            }

        } else {
            final R newRecord = withoutPrimaryKey(effectiveRecord);
            result += writeTemporalRecord(daoService, TemporalityActionType.CREATE, newRecord, () -> "Create entry: " + toString(newRecord));
        }

        return result;
    }


    /**
     * Check the records returned by the DAO before the first change: without primary key a stored record can not be changed, writing it
     * would insert another one, which overlaps.
     *
     * @param <R> the record type.
     * @param daoService the dao service
     * @param record the new record
     * @param entries the stored records
     * @throws IllegalStateException if a record is null or has no primary key
     */
    private <R extends ITemporalityRecord<R, ?, ?>> void checkStoredRecords(IDAOService<R> daoService, R record, List<R> entries) {
        for (R entry : entries) {
            if (entry == null) {
                throw new IllegalStateException("The search of the DAO must not return null as record");
            }
            if (entry.getPrimaryKey() == null && isSameDataKey(daoService, entry, record)) {
                throw new IllegalStateException("The search of the DAO must return each stored record with its primary key");
            }
        }
    }


    /**
     * Get the record to save as a new row: without primary key. The primary key of a record is only used for the stored
     * record it replaces (Case H, E1); otherwise saving it with its primary key would overwrite the row with this primary
     * key, e.g. a record ended just before, a history record or a record of another data key.
     *
     * @param <R> the record type.
     * @param <P> the generic primary key type.
     * @param <D> the generic data key type.
     * @param record the record
     * @return the record, or a copy without primary key
     */
    private <R extends ITemporalityRecord<R, P, D>, P, D> R withoutPrimaryKey(R record) {
        if (record.getPrimaryKey() == null) {
            return record;
        }
        R result = record.clone();
        result.setPrimaryKey(null);
        return result;
    }


    /**
     * Get the canonical maximum validTill value.
     *
     * @return the maximum validTill instant
     */
    public Instant getMaxValidTill() {
        return maxValidTill;
    }


    /**
     * Set the canonical maximum validTill value. Any record whose validTill is strictly after
     * this instant is capped to this value before processing. Defaults to 9999-12-31T12:00:00Z.
     *
     * @param maxValidTill the maximum validTill instant; must not be null and must be after the epoch (1970-01-01T00:00:00Z)
     * @throws IllegalArgumentException if maxValidTill is null or not after the epoch
     */
    public void setMaxValidTill(Instant maxValidTill) {
        if (maxValidTill == null) {
            throw new IllegalArgumentException("maxValidTill must not be null");
        }
        if (!maxValidTill.isAfter(Instant.EPOCH)) {
            throw new IllegalArgumentException("maxValidTill must be after the epoch (1970-01-01T00:00:00Z)");
        }
        this.maxValidTill = maxValidTill;
    }


    /**
     * Resolve stored records which already overlap: several records start with the new record and end with or after it.
     * Without this, each of them would be replaced by the new record. At most two of them stay: the one which is identical to the
     * new record or has its primary key becomes the new record, and the one which ends last keeps its rest after the new
     * record; the others are deleted. If it is the same one, it stays in the list and is handled like a single record.
     *
     * @param <R> the record type.
     * @param <P> the generic primary key type.
     * @param <D> the generic data key type.
     * @param daoService the dao service
     * @param record the record
     * @param existingEntries the existing records; the ones handled here are removed
     * @return the number of changed records, and true if the new record is stored already
     */
    private <R extends ITemporalityRecord<R, P, D>, P, D> KeyValueHolder<Integer, Boolean> resolveSameStart(IDAOService<R> daoService, R record, List<R> existingEntries) {
        List<R> entries = new ArrayList<>();
        for (R entry : existingEntries) {
            if (record.getValidFrom().equals(entry.getValidFrom()) && !entry.getValidTill().isBefore(record.getValidTill())) {
                entries.add(entry);
            }
        }
        if (entries.size() < 2) {
            return new KeyValueHolder<Integer, Boolean>(0, Boolean.FALSE);
        }

        // if several end last, the one with the lowest primary key counts
        entries.sort((first, second) -> comparePrimaryKeys(first.getPrimaryKey(), second.getPrimaryKey()));
        R last = entries.get(0);
        R identical = null;
        R samePrimaryKey = null;
        final R compareEntry = record.clone();
        for (R entry : entries) {
            if (entry.getValidTill().isAfter(last.getValidTill())) {
                last = entry;
            }
            compareEntry.setPrimaryKey(entry.getPrimaryKey());
            if (identical == null && entry.equals(compareEntry)) {
                identical = entry;
            }
            if (record.getPrimaryKey() != null && record.getDataKey() != null && TemporalityKeys.isSame(record.getPrimaryKey(), entry.getPrimaryKey())) {
                samePrimaryKey = entry;
            }
        }
        R current = identical;
        if (current == null) {
            current = samePrimaryKey;
        }
        if (current != null && !last.getValidTill().isAfter(current.getValidTill())) {
            last = current;
        }

        int result = 0;
        for (R entry : entries) {
            if (entry != last && entry != current) {
                result += deleteTemporalRecord(daoService, entry, () -> "Delete entry, because it overlaps an entry with the same start: " + toString(entry));
                removeEntry(existingEntries, entry);
            }
        }
        if (current == null || current == last) {
            return new KeyValueHolder<Integer, Boolean>(result, Boolean.FALSE);
        }

        final R rest = last.clone();
        rest.setValidFrom(record.getValidTill());
        result += writeTemporalRecord(daoService, TemporalityActionType.TERMINATE, rest, () -> "Terminate entry, because it overlaps an entry with the same start: " + toString(rest));
        removeEntry(existingEntries, last);
        if (identical == null) {
            result += writeTemporalRecord(daoService, TemporalityActionType.TERMINATE, record.clone(), () -> "Terminate entry (Case H): " + toString(record));
        }
        removeEntry(existingEntries, current);
        return new KeyValueHolder<Integer, Boolean>(result, Boolean.TRUE);
    }


    /**
     * Tells whether a stored record has the data key of the new record. An {@link AbstractJdbcDaoService} returns only records of
     * this data key, but the database can return it in another form, e.g. filled up to the length of the column.
     *
     * @param daoService the dao service
     * @param entry the stored record
     * @param record the new record
     * @return true if it is the same data key
     */
    private boolean isSameDataKey(IDAOService<?> daoService, ITemporalityRecord<?, ?, ?> entry, ITemporalityRecord<?, ?, ?> record) {
        return daoService instanceof AbstractJdbcDaoService || TemporalityKeys.isSame(entry.getDataKey(), record.getDataKey());
    }


    /**
     * Remove an entry from a list by its identity, not with equals.
     *
     * @param <R> the record type.
     * @param entries the list
     * @param entry the entry
     */
    private <R> void removeEntry(List<R> entries, R entry) {
        entries.removeIf(e -> e == entry);
    }


    /**
     * Update existing records
     *
     * @param <R> the record type.
     * @param <P> the generic primary key type.
     * @param <D> the generic data key type.
     * @param daoService the dao service
     * @param record the record
     * @param existingEntry the existing record
     * @param compareEntryCache holds the reusable copy of the record for the comparison (Case A), empty until first needed
     * @return the number of updated records
     */
    protected <R extends ITemporalityRecord<R, P, D>, P, D> KeyValueHolder<Integer, Boolean> updateExistingRecords(IDAOService<R> daoService, R record, R existingEntry, List<R> compareEntryCache) {
        int result = 0;
        Boolean ignoreRecord = Boolean.FALSE;

        if (!isNotEmpty(existingEntry.getValidFrom())
            || (isNotEmpty(record.getValidFrom()) && existingEntry.getValidFrom().isBefore(record.getValidFrom()))) { // <
            // existing entries starting earlier; an entry without validFrom has an open start, so it always starts earlier
            if (!existingEntry.getValidTill().isAfter(record.getValidFrom())) { // <= (ends before or exactly at the start: nothing to change)
                // Case B: Add
                if (log.isDebugEnabled()) {
                    log.debug("Keep original entry, because it is before (Case B): {}", toString(existingEntry));
                }
            } else if (existingEntry.getValidTill().isAfter(record.getValidTill())) { // >
                // Case F: Insert
                if (log.isDebugEnabled()) {
                    log.debug("Insert entry, because it is before and after (Case F): {}", toString(existingEntry));
                }
                R entry1 = existingEntry.clone();
                entry1.setValidTill(record.getValidFrom());
                result += writeTemporalRecord(daoService, TemporalityActionType.TERMINATE, entry1, () -> "Terminate entry (Case F): " + toString(entry1));

                R entry2 = existingEntry.clone();
                entry2.setPrimaryKey(null); // get new primary key for this entry
                entry2.setValidFrom(record.getValidTill());
                result += writeTemporalRecord(daoService, TemporalityActionType.CREATE, entry2, () -> "Add new entry at the end (Case F): " + toString(entry2));
            } else {
                // Case D: Terminate
                R entry = existingEntry.clone();
                entry.setValidTill(record.getValidFrom());
                result += writeTemporalRecord(daoService, TemporalityActionType.TERMINATE, entry, () -> "Terminate entry (Case D): " + toString(entry));
            }
        } else {
            // existing entries which starting now or in future
            if (existingEntry.getValidTill().isBefore(record.getValidTill()) // <
                || (isNotEmpty(existingEntry.getValidFrom()) && existingEntry.getValidFrom().isAfter(record.getValidFrom()) && !existingEntry.getValidTill().isAfter(record.getValidTill()))) {
                // Case G: Reduce
                // delete entries which are part of the current entry (including entries that start later but end at the same time)
                result += deleteTemporalRecord(daoService, existingEntry, () -> "Delete entry, because new entry valid till has changed (Case G): " + toString(existingEntry));
            } else if (isNotEmpty(existingEntry.getValidFrom()) && !existingEntry.getValidFrom().isBefore(record.getValidTill())) { // >=
                // Case C: Add
                // ignore entries which starting in future or exactly at the new entry's end
                if (log.isDebugEnabled()) {
                    log.debug("Keep original entry, because it is in future (Case C): {}", toString(existingEntry));
                }
            } else {
                // check if it is the same
                if (compareEntryCache.isEmpty()) {
                    compareEntryCache.add(record.clone());
                }
                R compareEntry = compareEntryCache.get(0);
                compareEntry.setPrimaryKey(existingEntry.getPrimaryKey());

                if (existingEntry.equals(compareEntry)) {
                    // Case A: same record
                    // ignore already existing entry!
                    if (log.isDebugEnabled()) {
                        log.debug("Identical entry found on database, ignore writing (Case A): [{}] == [{}].", toString(record), toString(existingEntry));
                    }
                    ignoreRecord = Boolean.TRUE;
                } else if (isNotEmpty(existingEntry.getValidFrom()) && isNotEmpty(record.getValidFrom())
                          && isNotEmpty(existingEntry.getDataKey()) && isSameDataKey(daoService, existingEntry, record)
                          && existingEntry.getValidFrom().equals(record.getValidFrom())
                          && (record.getPrimaryKey() == null || TemporalityKeys.isSame(existingEntry.getPrimaryKey(), record.getPrimaryKey()))) {
                    // Case H: terminate -> delete
                    R entry = record.clone();
                    entry.setPrimaryKey(existingEntry.getPrimaryKey());
                    result += writeTemporalRecord(daoService, TemporalityActionType.TERMINATE, entry, () -> "Terminate entry (Case H): " + toString(existingEntry) + " -> " + toString(record));
                    if (existingEntry.getValidTill().isAfter(record.getValidTill())) {
                        R remainder = existingEntry.clone();
                        remainder.setPrimaryKey(null);
                        remainder.setValidFrom(record.getValidTill());
                        result += writeTemporalRecord(daoService, TemporalityActionType.CREATE, remainder, () -> "Add remainder entry (Case H): " + toString(remainder));
                    }
                    ignoreRecord = Boolean.TRUE;
                } else {
                    // Case E: terminate
                    if (existingEntry.getValidTill().equals(record.getValidTill())) { // ==
                        R entry = record.clone();
                        entry.setPrimaryKey(existingEntry.getPrimaryKey());
                        result += writeTemporalRecord(daoService, TemporalityActionType.UPDATE, entry, () -> "Terminate entry (Case E1): " + toString(existingEntry) + " -> " + toString(record));
                        ignoreRecord = Boolean.TRUE;
                    } else {
                        R entry = existingEntry.clone();
                        entry.setValidFrom(record.getValidTill());

                        // write the temporal record
                        result += writeTemporalRecord(daoService, TemporalityActionType.TERMINATE, entry, () -> "Terminate entry (Case E): " + toString(existingEntry) + " -> " + toString(entry));
                    }
                }
            }
        }

        return new KeyValueHolder<Integer, Boolean>(result, ignoreRecord);
    }


    /**
     * Write a temporal record
     *
     * @param <R> the generic record type.
     * @param daoService the dao service
     * @param temporalityActionType the temporality action type
     * @param record the record
     * @param logComment the log comment
     * @return the number of written entries
     */
    protected <R extends ITemporalityRecord<R, ?, ?>> int writeTemporalRecord(IDAOService<R> daoService, TemporalityActionType temporalityActionType, R record, Supplier<String> logComment) {
        try {
            if (log.isDebugEnabled() && logComment != null) {
                log.debug(logComment.get());
            }

            daoService.write(temporalityActionType, record);
            return 1;
        } catch (RuntimeException e) {
            if (log.isDebugEnabled()) {
                log.debug("Could not write: {}\n-> {}", toString(record), e.getMessage(), e);
            }
            throw e;
        }
    }


    /**
     * Delete a temporal record
     *
     * @param <T> the generic type
     * @param daoService the dao service
     * @param record the record
     * @param logComment the log comment
     * @return the number of written entries
     */
    protected <T extends ITemporalityRecord<T, ?, ?>> int deleteTemporalRecord(IDAOService<T> daoService, T record, Supplier<String> logComment) {
        try {
            if (log.isDebugEnabled() && logComment != null) {
                log.debug(logComment.get());
            }

            daoService.delete(record);
            return 1;
        } catch (RuntimeException e) {
            if (log.isDebugEnabled()) {
                log.debug("Could not delete: {}\n-> {}", toString(record), e.getMessage(), e);
            }
            throw e;
        }
    }


    /**
     * Read the temporality records
     *
     * @param <T> the generic type
     * @param recordFilter the record
     * @param daoService the service
     * @param validTillFrom the earliest validTill of the relevant records (inclusive)
     * @return the result
     * @throws RuntimeException if the DAO search fails
     */
    protected <T> List<T> readTemporalityRecordList(IDAOService<T> daoService, T recordFilter, Instant validTillFrom) {
        try {
            List<T> result = daoService.search(recordFilter, validTillFrom);
            if (result == null) {
                return Collections.emptyList();
            }
            return result;
        } catch (RuntimeException ex) {
            if (log.isDebugEnabled()) {
                log.debug("Could not read current configuration: {}", ex.getMessage(), ex);
            }
            throw ex;
        }
    }


    /**
     * Check if given object is not empty
     *
     * @param obj the object
     * @return true if it is not empty
     */
    protected boolean isNotEmpty(Object obj) {
        return obj != null;
    }
}
