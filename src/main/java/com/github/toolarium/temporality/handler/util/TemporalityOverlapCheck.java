/*
 * TemporalityOverlapCheck.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.util;

import com.github.toolarium.temporality.handler.ITemporalityRecord;
import com.github.toolarium.temporality.handler.impl.TemporalityKeys;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;


/**
 * Finds records of the same data key whose validities overlap ({@code validFrom <= t < validTill}, records with zero
 * length never overlap). A record whose validTill is {@code null} is open-ended; a record without validFrom is ignored, and so is
 * {@code null} instead of a record. Records without data key belong together. Used to find data which needs a cleanup and to verify a migration.
 */
public final class TemporalityOverlapCheck {

    /**
     * Constructor
     */
    private TemporalityOverlapCheck() {
        // utility class
    }


    /**
     * Finds the overlapping pairs of records of the same data key, in the order of the records. The records of a data key are ordered
     * by their start, so each one is compared only with those which have not ended before.
     *
     * @param records the records; an element which is null is ignored
     * @param <R> the record type
     * @return the overlapping pairs, empty if no two records overlap
     * @throws IllegalArgumentException if records is null
     */
    public static <R extends ITemporalityRecord<R, ?, ?>> List<Map.Entry<R, R>> findOverlaps(Collection<R> records) {
        if (records == null) {
            throw new IllegalArgumentException("records must not be null");
        }

        final List<R> list = new ArrayList<>(records);
        Map<Integer, List<Integer>> indexesByKey = new HashMap<>();
        for (int i = 0; i < list.size(); i++) {
            R record = list.get(i);
            if (record != null && record.getValidFrom() != null) {
                // different data keys with the same hash code are told apart by the comparison
                int hash = Arrays.deepHashCode(new Object[] {TemporalityKeys.toComparable(record.getDataKey())});
                indexesByKey.computeIfAbsent(hash, k -> new ArrayList<>()).add(i);
            }
        }

        List<int[]> pairs = new ArrayList<>();
        for (List<Integer> indexes : indexesByKey.values()) {
            indexes.sort(Comparator.comparing((Integer i) -> list.get(i).getValidFrom()));
            List<Integer> active = new ArrayList<>();
            for (Integer index : indexes) {
                final R record = list.get(index);
                active.removeIf(i -> !startsBeforeEnd(record, list.get(i)));
                for (Integer other : active) {
                    if (overlap(list.get(other), record)) {
                        pairs.add(new int[] {Math.min(other, index), Math.max(other, index)});
                    }
                }
                active.add(index);
            }
        }
        pairs.sort(Comparator.comparingInt((int[] pair) -> pair[0]).thenComparingInt(pair -> pair[1]));

        List<Map.Entry<R, R>> overlaps = new ArrayList<>(pairs.size());
        for (int[] pair : pairs) {
            overlaps.add(new AbstractMap.SimpleImmutableEntry<>(list.get(pair[0]), list.get(pair[1])));
        }
        return overlaps;
    }


    /**
     * Checks if two records of the same data key overlap.
     *
     * @param a the first record, may be null
     * @param b the second record, may be null
     * @param <R> the record type
     * @return true if both have the same data key, a validity of non-zero length and a common point in time; false if a record or its
     *         validFrom is null
     */
    public static <R extends ITemporalityRecord<R, ?, ?>> boolean overlap(R a, R b) {
        if (a == null || b == null) {
            return false;
        }
        if (a.getValidFrom() == null || b.getValidFrom() == null) {
            return false;
        }
        return TemporalityKeys.isSame(a.getDataKey(), b.getDataKey())
            && startsBeforeEnd(a, a) && startsBeforeEnd(b, b) && startsBeforeEnd(a, b) && startsBeforeEnd(b, a);
    }


    /**
     * Checks if a record starts before the end of another one.
     *
     * @param start the record which starts
     * @param end the record which ends, open-ended if its validTill is null
     * @param <R> the record type
     * @return true if it starts before the end
     */
    private static <R extends ITemporalityRecord<R, ?, ?>> boolean startsBeforeEnd(R start, R end) {
        return end.getValidTill() == null || start.getValidFrom().isBefore(end.getValidTill());
    }
}
