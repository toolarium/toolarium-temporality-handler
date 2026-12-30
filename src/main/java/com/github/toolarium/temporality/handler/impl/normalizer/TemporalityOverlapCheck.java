/*
 * TemporalityOverlapCheck.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.normalizer;

import com.github.toolarium.temporality.handler.ITemporalityRecord;
import java.util.Collection;
import java.util.List;
import java.util.Map;


/**
 * The overlap check under its former name.
 *
 * @deprecated since 1.2.0, this package is internal; use {@link com.github.toolarium.temporality.handler.util.TemporalityOverlapCheck}.
 */
@Deprecated
public final class TemporalityOverlapCheck {

    /**
     * Constructor
     */
    private TemporalityOverlapCheck() {
        // utility class
    }


    /**
     * Finds the overlapping pairs of records of the same data key.
     *
     * @param records the records
     * @param <R> the record type
     * @return the overlapping pairs, empty if no two records overlap
     * @throws IllegalArgumentException if records is null
     */
    public static <R extends ITemporalityRecord<R, ?, ?>> List<Map.Entry<R, R>> findOverlaps(Collection<R> records) {
        return com.github.toolarium.temporality.handler.util.TemporalityOverlapCheck.findOverlaps(records);
    }


    /**
     * Checks if two records of the same data key overlap.
     *
     * @param a the first record
     * @param b the second record
     * @param <R> the record type
     * @return true if both have the same data key, a validity of non-zero length and a common point in time
     */
    public static <R extends ITemporalityRecord<R, ?, ?>> boolean overlap(R a, R b) {
        return com.github.toolarium.temporality.handler.util.TemporalityOverlapCheck.overlap(a, b);
    }
}
