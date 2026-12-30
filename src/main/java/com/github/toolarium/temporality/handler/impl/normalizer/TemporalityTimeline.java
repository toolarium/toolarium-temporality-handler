/*
 * TemporalityTimeline.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.normalizer;

import com.github.toolarium.temporality.handler.ITemporalityRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.TreeSet;


/**
 * Computes the consistent timeline of the records of <b>one data key</b>, which may overlap: for every point in time
 * the record with the highest priority covering it wins, a record with lower priority stays where no higher one covers
 * it. The validity is {@code validFrom <= t < validTill}; records with zero length or null temporal fields are ignored.
 *
 * <p>The same semantics as writing the records with the temporality handler in ascending priority, but computed as
 * plain interval arithmetic: deterministic and independent of the case logic of the temporality handler.
 */
public final class TemporalityTimeline {

    /**
     * Constructor
     */
    private TemporalityTimeline() {
        // utility class
    }


    /**
     * Computes the timeline.
     *
     * @param records the records of one data key
     * @param priority the priority order, the highest priority first
     * @param <R> the record type
     * @return the segments of the timeline ordered by validity; each segment is a clone of the winning record with the
     *         validity of the segment and the primary key of the record only if the segment has exactly the validity of
     *         the record (the record stays unchanged), otherwise without primary key (a new record)
     * @throws IllegalArgumentException if records or priority is null, or records contains null
     */
    public static <R extends ITemporalityRecord<R, ?, ?>> List<R> compute(List<R> records, Comparator<? super R> priority) {
        if (records == null) {
            throw new IllegalArgumentException("records must not be null");
        }
        if (priority == null) {
            throw new IllegalArgumentException("priority must not be null");
        }

        List<R> visible = new ArrayList<>();
        for (R record : records) {
            if (record == null) {
                throw new IllegalArgumentException("records must not contain null");
            }
            if (record.getValidFrom() != null && record.getValidTill() != null
                    && record.getValidFrom().isBefore(record.getValidTill())) {
                visible.add(record);
            }
        }

        TreeSet<Instant> boundarySet = new TreeSet<>();
        for (R record : visible) {
            boundarySet.add(record.getValidFrom());
            boundarySet.add(record.getValidTill());
        }
        List<Instant> boundaries = new ArrayList<>(boundarySet);

        // record indexes ordered by start, to activate the records while sweeping over the boundaries
        List<Integer> byStart = new ArrayList<>();
        for (int i = 0; i < visible.size(); i++) {
            byStart.add(i);
        }
        byStart.sort(Comparator.comparing((Integer i) -> visible.get(i).getValidFrom()));

        // active records, the highest priority first; equal priority: the first in the list wins
        Comparator<Integer> byPriority = (a, b) -> priority.compare(visible.get(a), visible.get(b));
        PriorityQueue<Integer> active = new PriorityQueue<>(byPriority.thenComparing(Comparator.naturalOrder()));

        List<R> segments = new ArrayList<>();
        R currentWinner = null;
        Instant segmentStart = null;
        int nextStart = 0;
        for (int b = 0; b + 1 < boundaries.size(); b++) {
            Instant from = boundaries.get(b);

            // activate the records starting at or before this boundary
            while (nextStart < byStart.size() && !visible.get(byStart.get(nextStart)).getValidFrom().isAfter(from)) {
                active.add(byStart.get(nextStart));
                nextStart++;
            }

            // drop ended records from the top (lazy removal: an ended record never becomes active again)
            while (!active.isEmpty() && !visible.get(active.peek()).getValidTill().isAfter(from)) {
                active.poll();
            }

            R winner = null;
            if (!active.isEmpty()) {
                winner = visible.get(active.peek());
            }
            if (winner != currentWinner) {
                addSegment(segments, currentWinner, segmentStart, from);
                currentWinner = winner;
                segmentStart = from;
            }
        }
        if (!boundaries.isEmpty()) {
            addSegment(segments, currentWinner, segmentStart, boundaries.get(boundaries.size() - 1));
        }
        return segments;
    }


    /**
     * Adds the segment of a winning record.
     *
     * @param segments the segments
     * @param winner the winning record, {@code null} for a gap
     * @param from the start of the segment
     * @param till the end of the segment
     * @param <R> the record type
     */
    private static <R extends ITemporalityRecord<R, ?, ?>> void addSegment(List<R> segments, R winner, Instant from, Instant till) {
        if (winner == null) {
            return;
        }
        R segment = winner.clone();
        boolean unchanged = winner.getValidFrom().equals(from) && winner.getValidTill().equals(till);
        if (!unchanged) {
            segment.setPrimaryKey(null);
        }
        segment.setValidFrom(from);
        segment.setValidTill(till);
        segments.add(segment);
    }
}
