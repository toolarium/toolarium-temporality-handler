/*
 * TemporalityNormalizerImpl.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.normalizer;

import com.github.toolarium.temporality.handler.IDAOService;
import com.github.toolarium.temporality.handler.ITemporalityHandler;
import com.github.toolarium.temporality.handler.ITemporalityNormalizer;
import com.github.toolarium.temporality.handler.ITemporalityRecord;
import com.github.toolarium.temporality.handler.TemporalityActionType;
import com.github.toolarium.temporality.handler.impl.AbstractTemporalityHandler;
import com.github.toolarium.temporality.handler.impl.TemporalityKeys;
import com.github.toolarium.temporality.handler.util.TemporalityOverlapCheck;
import com.github.toolarium.temporality.handler.util.TemporalityPriority;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Default implementation of {@link ITemporalityNormalizer}.
 */
public final class TemporalityNormalizerImpl implements ITemporalityNormalizer {
    private static final Logger log = LoggerFactory.getLogger(TemporalityNormalizerImpl.class);
    private final Supplier<Instant> maxValidTillSupplier;


    /**
     * Constructor, using the default maximum validTill ({@link ITemporalityHandler#DEFAULT_MAX_VALID_TILL}).
     */
    public TemporalityNormalizerImpl() {
        this(() -> ITemporalityHandler.DEFAULT_MAX_VALID_TILL);
    }


    /**
     * Constructor
     *
     * @param maxValidTillSupplier supplies the canonical maximum validTill: a record whose validTill is {@code null}
     *        (open-ended) or after it is treated as ending at this maximum, like the temporality handler does
     * @throws IllegalArgumentException if maxValidTillSupplier is null
     */
    public TemporalityNormalizerImpl(Supplier<Instant> maxValidTillSupplier) {
        if (maxValidTillSupplier == null) {
            throw new IllegalArgumentException("maxValidTillSupplier must not be null");
        }
        this.maxValidTillSupplier = maxValidTillSupplier;
    }


    /**
     * @see com.github.toolarium.temporality.handler.ITemporalityNormalizer#normalize(List, IDAOService)
     */
    @Override
    public <R extends ITemporalityRecord<R, K, D>, K, D> void normalize(List<R> records, IDAOService<R> daoService) {
        normalize(records, daoService, TemporalityPriority.latestStart());
    }


    /**
     * @see com.github.toolarium.temporality.handler.ITemporalityNormalizer#normalize(List, IDAOService, Comparator)
     */
    @Override
    public <R extends ITemporalityRecord<R, K, D>, K, D> void normalize(List<R> records, IDAOService<R> daoService, Comparator<? super R> priority) {
        if (records == null) {
            throw new IllegalArgumentException("records must not be null");
        }
        if (daoService == null) {
            throw new IllegalArgumentException("daoService must not be null");
        }
        if (priority == null) {
            throw new IllegalArgumentException("priority must not be null");
        }
        for (R record : records) {
            if (record == null) {
                throw new IllegalArgumentException("records must not contain null");
            }
        }
        if (!records.isEmpty()) {
            Object dataKey = records.get(0).getDataKey();
            for (R record : records) {
                if (!TemporalityKeys.isSame(dataKey, record.getDataKey())) {
                    throw new IllegalArgumentException("records must all have the same data key");
                }
            }
        }

        // Work on copies where needed, the input records are never modified: an open-ended (null) validTill or one
        // after the maximum is treated as ending at the maximum, like the temporality handler does. An already terminated
        // record (validTill == validFrom) is not capped, otherwise it would be terminated again.
        final ChronoUnit precision = AbstractTemporalityHandler.getPrecision(daoService);
        final Instant maxValidTill = AbstractTemporalityHandler.getStorableMaximum(daoService, maxValidTillSupplier.get());
        List<R> working = new ArrayList<>(records.size());
        Set<R> cappedRecords = Collections.newSetFromMap(new IdentityHashMap<>());
        int ignored = 0;
        Map<R, R> exactRecords = new IdentityHashMap<>();
        for (R input : records) {
            R exact = input;
            if (exact.getValidTill() == null || (exact.getValidTill().isAfter(maxValidTill) && !exact.getValidTill().equals(exact.getValidFrom()))) {
                exact = input.clone();
                exact.setValidTill(maxValidTill);
            }
            final R record = truncateNewRecord(exact, precision);
            exactRecords.put(record, exact);
            if (exact != input) {
                cappedRecords.add(record);
            }
            working.add(record);
            if (record.getPrimaryKey() == null && (record.getValidFrom() == null || !record.getValidFrom().isBefore(maxValidTill)
                    || !record.getValidFrom().isBefore(record.getValidTill()))) {
                ignored++;
            }
        }

        if (ignored > 0) {
            log.warn("Ignored {} records without primary key, because they have no usable validity.", ignored);
        }

        // the priority compares the records before the truncation: otherwise nearly equal starts would become equal
        List<R> timeline = TemporalityTimeline.compute(working, (a, b) -> priority.compare(exactRecords.get(a), exactRecords.get(b)));

        // The timeline must be overlap-free; checked before any DAO write, so a failure leaves the store untouched.
        List<Map.Entry<R, R>> overlaps = findAdjacentOverlaps(timeline);
        if (!overlaps.isEmpty()) {
            throw new IllegalStateException("Timeline has overlaps after normalization: " + overlaps);
        }

        // Collect the primary keys of records that survived unchanged in the timeline.
        Set<Object> keptKeys = new HashSet<>();
        for (R segment : timeline) {
            if (segment.getPrimaryKey() != null) {
                keptKeys.add(TemporalityKeys.toComparable(segment.getPrimaryKey()));
            }
        }

        // Update kept records only if their validTill was capped (a copy); terminate replaced records.
        final List<Map.Entry<TemporalityActionType, R>> changes = new ArrayList<>();
        for (R record : working) {
            if (record.getPrimaryKey() == null) {
                continue;
            }
            if (keptKeys.contains(TemporalityKeys.toComparable(record.getPrimaryKey()))) {
                if (cappedRecords.contains(record)) {
                    changes.add(Map.entry(TemporalityActionType.UPDATE, record));
                }
            } else if (record.getValidFrom() == null) {
                // incomplete record: terminating would set validTill to null and lose it, keep it untouched
                continue;
            } else if (record.getValidFrom().equals(record.getValidTill()) && !cappedRecords.contains(record)) {
                // already terminated (validTill == validFrom): terminating again would change nothing; a capped record is stored
                // with another validTill, so it must be terminated
                continue;
            } else {
                // terminate a copy: the input record stays unchanged, so a retry after a failed write sees the original
                R terminated = record.clone();
                terminated.setValidTill(terminated.getValidFrom());
                changes.add(Map.entry(TemporalityActionType.TERMINATE, terminated));
            }
        }

        // Insert new trimmed segments that have no primary key.
        for (R segment : timeline) {
            if (segment.getPrimaryKey() == null) {
                changes.add(Map.entry(TemporalityActionType.CREATE, segment));
            }
        }
        writeChanges(changes, daoService);
    }


    /**
     * Write the changes in their order; consecutive changes with the same action type are passed together to the DAO.
     *
     * @param changes the changes
     * @param daoService the DAO
     * @param <R> the record type
     */
    private static <R> void writeChanges(List<Map.Entry<TemporalityActionType, R>> changes, IDAOService<R> daoService) {
        int index = 0;
        while (index < changes.size()) {
            final TemporalityActionType actionType = changes.get(index).getKey();
            List<R> records = new ArrayList<>();
            while (index < changes.size() && actionType.equals(changes.get(index).getKey())) {
                records.add(changes.get(index).getValue());
                index++;
            }
            daoService.write(actionType, records);
        }
    }


    /**
     * Truncate the validity of a record which is not stored yet to the precision of the storage; stored records have it already.
     *
     * @param record the record, with a validTill
     * @param precision the precision of the storage
     * @param <R> the record type
     * @return the record if nothing changes, otherwise a truncated copy
     */
    private static <R extends ITemporalityRecord<R, ?, ?>> R truncateNewRecord(R record, ChronoUnit precision) {
        if (record.getPrimaryKey() != null || record.getValidFrom() == null) {
            return record;
        }
        final Instant validFrom = record.getValidFrom().truncatedTo(precision);
        final Instant validTill = record.getValidTill().truncatedTo(precision);
        if (validFrom.equals(record.getValidFrom()) && validTill.equals(record.getValidTill())) {
            return record;
        }
        R result = record.clone();
        result.setValidFrom(validFrom);
        result.setValidTill(validTill);
        return result;
    }


    /**
     * Finds overlaps in a timeline. The timeline is ordered by validFrom and its segments have a non-zero length, so any
     * overlap also shows up between two neighbours: comparing neighbours is enough (O(n) instead of O(n^2)).
     *
     * @param timeline the timeline, ordered by validFrom
     * @param <R> the record type
     * @return the overlapping neighbour pairs, empty if the timeline is overlap-free
     */
    private static <R extends ITemporalityRecord<R, ?, ?>> List<Map.Entry<R, R>> findAdjacentOverlaps(List<R> timeline) {
        List<Map.Entry<R, R>> overlaps = new ArrayList<>();
        for (int i = 0; i + 1 < timeline.size(); i++) {
            if (TemporalityOverlapCheck.overlap(timeline.get(i), timeline.get(i + 1))) {
                overlaps.add(new AbstractMap.SimpleImmutableEntry<>(timeline.get(i), timeline.get(i + 1)));
            }
        }
        return overlaps;
    }
}
