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
import com.github.toolarium.temporality.handler.util.TemporalityPriority;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;


/**
 * Default implementation of {@link ITemporalityNormalizer}.
 */
public final class TemporalityNormalizerImpl implements ITemporalityNormalizer {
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
        if (!records.isEmpty()) {
            Object dataKey = records.get(0).getDataKey();
            for (R record : records) {
                if (!Objects.equals(dataKey, record.getDataKey())) {
                    throw new IllegalArgumentException("records must all have the same data key");
                }
            }
        }

        // Work on copies where needed, the input records are never modified: an open-ended (null) validTill or one
        // after the maximum is treated as ending at the maximum, like the temporality handler does.
        Instant maxValidTill = maxValidTillSupplier.get();
        List<R> working = new ArrayList<>(records.size());
        Set<R> cappedRecords = Collections.newSetFromMap(new IdentityHashMap<>());
        for (R record : records) {
            if (record.getValidTill() == null || record.getValidTill().isAfter(maxValidTill)) {
                R capped = record.clone();
                capped.setValidTill(maxValidTill);
                working.add(capped);
                cappedRecords.add(capped);
            } else {
                working.add(record);
            }
        }

        List<R> timeline = TemporalityTimeline.compute(working, priority);

        // The timeline must be overlap-free; checked before any DAO write, so a failure leaves the store untouched.
        List<Map.Entry<R, R>> overlaps = findAdjacentOverlaps(timeline);
        if (!overlaps.isEmpty()) {
            throw new IllegalStateException("Timeline has overlaps after normalization: " + overlaps);
        }

        // Collect the primary keys of records that survived unchanged in the timeline.
        Set<Object> keptKeys = new HashSet<>();
        for (R segment : timeline) {
            if (segment.getPrimaryKey() != null) {
                keptKeys.add(segment.getPrimaryKey());
            }
        }

        // Update kept records only if their validTill was capped (a copy); terminate replaced records.
        for (R record : working) {
            if (record.getPrimaryKey() == null) {
                continue;
            }
            if (keptKeys.contains(record.getPrimaryKey())) {
                if (cappedRecords.contains(record)) {
                    daoService.write(TemporalityActionType.UPDATE, record);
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
                daoService.write(TemporalityActionType.TERMINATE, terminated);
            }
        }

        // Insert new trimmed segments that have no primary key.
        for (R segment : timeline) {
            if (segment.getPrimaryKey() == null) {
                daoService.write(TemporalityActionType.CREATE, segment);
            }
        }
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
