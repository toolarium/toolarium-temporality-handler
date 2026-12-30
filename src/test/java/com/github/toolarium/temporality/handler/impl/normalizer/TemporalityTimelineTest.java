/*
 * TemporalityTimelineTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.normalizer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.toolarium.temporality.handler.MyRecord;
import com.github.toolarium.temporality.handler.util.TemporalityOverlapCheck;
import com.github.toolarium.temporality.handler.util.TemporalityPriority;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;


/**
 * Tests for {@link TemporalityTimeline}, {@link TemporalityOverlapCheck} and {@link TemporalityPriority}.
 */
public class TemporalityTimelineTest {

    private static final Instant T0 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2024-02-01T00:00:00Z");
    private static final Instant T2 = Instant.parse("2024-03-01T00:00:00Z");
    private static final Instant T3 = Instant.parse("2024-04-01T00:00:00Z");
    private static final String KEY = "cfg";
    private static final String VAL_A = "a";
    private static final String VAL_B = "b";
    private static final String RECORDS = "records";


    // ---------------------------------------------------------------------------
    // TemporalityOverlapCheck: argument validation
    // ---------------------------------------------------------------------------

    /**
     * Null records argument must throw.
     */
    @Test
    public void findOverlapsNullRecordsThrows() {
        assertNullRejected(RECORDS, () -> TemporalityOverlapCheck.findOverlaps(null));
    }


    /**
     * Assert that a null parameter is rejected.
     *
     * @param name the name of the parameter
     * @param call the call with the null parameter
     */
    private static void assertNullRejected(String name, Executable call) {
        assertEquals(name + " must not be null", assertThrows(IllegalArgumentException.class, call).getMessage());
    }


    /**
     * An element which is null is ignored, records without data key belong together.
     */
    @Test
    public void findOverlapsWithNull() {
        final MyRecord a = new MyRecord(1L, null, VAL_A, T0, T2);
        final MyRecord b = new MyRecord(2L, null, VAL_B, T1, T3);
        assertEquals(1, TemporalityOverlapCheck.findOverlaps(Arrays.asList(null, a, null, b)).size());
        assertTrue(TemporalityOverlapCheck.findOverlaps(Arrays.asList(a, new MyRecord(2L, KEY, VAL_B, T1, T3))).isEmpty());
    }


    // ---------------------------------------------------------------------------
    // TemporalityOverlapCheck: no overlap
    // ---------------------------------------------------------------------------

    /**
     * A record without validFrom has the lowest priority, a null record is rejected.
     */
    @Test
    public void priorityOfIncompleteRecords() {
        final MyRecord complete = new MyRecord(1L, KEY, VAL_A, T0, T1);
        final MyRecord incomplete = new MyRecord(2L, KEY, VAL_A, null, T1);
        for (Comparator<MyRecord> priority : List.of(TemporalityPriority.<MyRecord>latestStart(), TemporalityPriority.byGroup(MyRecord::getValue, Comparator.<String>naturalOrder()))) {
            assertTrue(priority.compare(complete, incomplete) < 0);
            assertThrows(IllegalArgumentException.class, () -> priority.compare(complete, null));
        }
        final List<MyRecord> withNull = Arrays.asList(complete, null);
        assertThrows(IllegalArgumentException.class, () -> TemporalityPriority.groupsByCurrentStart(withNull, MyRecord::getValue, T0, Comparator.naturalOrder()));
        assertThrows(IllegalArgumentException.class, () -> TemporalityTimeline.compute(withNull, TemporalityPriority.latestStart()));
    }


    /**
     * The overlaps are the same, and in the same order, as if all pairs were compared.
     */
    @Test
    public void findOverlapsLikeAllPairs() {
        final Random random = new Random(42);
        for (int round = 0; round < 200; round++) {
            List<MyRecord> records = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                Instant validTill = T0.plusSeconds(random.nextInt(20));
                if (random.nextInt(5) == 0) {
                    validTill = null;
                }
                records.add(new MyRecord((long) i, KEY + random.nextInt(2), VAL_A, T0.plusSeconds(random.nextInt(20)), validTill));
            }
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < records.size(); i++) {
                for (int j = i + 1; j < records.size(); j++) {
                    if (TemporalityOverlapCheck.overlap(records.get(i), records.get(j))) {
                        expected.add(i + "-" + j);
                    }
                }
            }
            List<String> actual = new ArrayList<>();
            for (Map.Entry<MyRecord, MyRecord> pair : TemporalityOverlapCheck.findOverlaps(records)) {
                actual.add(pair.getKey().getPrimaryKey() + "-" + pair.getValue().getPrimaryKey());
            }
            assertEquals(expected, actual);
        }
    }


    /**
     * With a maximum, the check stops early: 10,000 open-ended records would have about 50 million pairs.
     */
    @Test
    public void findOverlapsWithMaximum() {
        List<MyRecord> records = new ArrayList<>();
        for (int i = 0; i < 10000; i++) {
            records.add(new MyRecord((long) i, KEY, VAL_A, T0.plusSeconds(i), null));
        }
        List<Map.Entry<MyRecord, MyRecord>> overlaps = TemporalityOverlapCheck.findOverlaps(records, 5);
        assertEquals(5, overlaps.size());
        for (Map.Entry<MyRecord, MyRecord> pair : overlaps) {
            assertTrue(TemporalityOverlapCheck.overlap(pair.getKey(), pair.getValue()));
        }
        assertEquals(1, TemporalityOverlapCheck.findOverlaps(records.subList(0, 2), 5).size());
        assertNullRejected(RECORDS, () -> TemporalityOverlapCheck.findOverlaps(null, 5));
        assertThrows(IllegalArgumentException.class, () -> TemporalityOverlapCheck.findOverlaps(records, 0));
    }


    /**
     * Records with a gap between them do not overlap.
     */
    @Test
    public void findOverlapsNoOverlap() {
        MyRecord a = new MyRecord(1L, KEY, VAL_A, T0, T1);
        MyRecord b = new MyRecord(2L, KEY, VAL_B, T2, T3);
        assertTrue(TemporalityOverlapCheck.findOverlaps(list(a, b)).isEmpty());
    }


    /**
     * Two records sharing only a boundary instant do not overlap.
     */
    @Test
    public void findOverlapsTouchingBoundaryIsNotOverlap() {
        MyRecord a = new MyRecord(1L, KEY, VAL_A, T0, T1);
        MyRecord b = new MyRecord(2L, KEY, VAL_B, T1, T2);
        assertTrue(TemporalityOverlapCheck.findOverlaps(list(a, b)).isEmpty());
    }


    // ---------------------------------------------------------------------------
    // TemporalityOverlapCheck: with overlap
    // ---------------------------------------------------------------------------

    /**
     * Two overlapping records are detected.
     */
    @Test
    public void findOverlapsDetectsOverlap() {
        MyRecord a = new MyRecord(1L, KEY, VAL_A, T0, T2);
        MyRecord b = new MyRecord(2L, KEY, VAL_B, T1, T3);
        List<Map.Entry<MyRecord, MyRecord>> overlaps = TemporalityOverlapCheck.findOverlaps(list(a, b));
        assertEquals(1, overlaps.size());
        assertSame(a, overlaps.get(0).getKey());
        assertSame(b, overlaps.get(0).getValue());
    }


    /**
     * A zero-length record never overlaps with another record.
     */
    @Test
    public void findOverlapsZeroLengthRecordNeverOverlaps() {
        MyRecord a = new MyRecord(1L, KEY, VAL_A, T0, T2);
        MyRecord b = new MyRecord(2L, KEY, VAL_B, T1, T1);
        assertTrue(TemporalityOverlapCheck.findOverlaps(list(a, b)).isEmpty());
    }


    /**
     * An open-ended record (validTill null) overlaps with every record which ends after its start, not with an earlier one or a
     * record without validFrom.
     */
    @Test
    public void findOverlapsOpenEndedRecord() {
        MyRecord open = new MyRecord(1L, KEY, VAL_A, T1, null);
        assertEquals(1, TemporalityOverlapCheck.findOverlaps(list(open, new MyRecord(2L, KEY, VAL_B, T2, T3))).size());
        assertEquals(1, TemporalityOverlapCheck.findOverlaps(list(new MyRecord(2L, KEY, VAL_B, T2, null), open)).size());
        assertTrue(TemporalityOverlapCheck.findOverlaps(list(open, new MyRecord(2L, KEY, VAL_B, T0, T1))).isEmpty());
        assertTrue(TemporalityOverlapCheck.findOverlaps(list(open, new MyRecord(2L, KEY, VAL_B, null, null))).isEmpty());
    }


    /**
     * Null arguments to overlap() return false.
     */
    @Test
    public void overlapReturnsFalseForNullArguments() {
        MyRecord a = new MyRecord(1L, KEY, VAL_A, T0, T2);
        assertTrue(!TemporalityOverlapCheck.overlap(a, null));
        assertTrue(!TemporalityOverlapCheck.overlap(null, a));
        assertTrue(!TemporalityOverlapCheck.overlap(null, null));
    }


    // ---------------------------------------------------------------------------
    // TemporalityTimeline: argument validation
    // ---------------------------------------------------------------------------

    /**
     * Null records argument must throw.
     */
    @Test
    public void computeNullRecordsThrows() {
        assertNullRejected(RECORDS, () -> TemporalityTimeline.<MyRecord>compute(null, TemporalityPriority.latestStart()));
    }


    /**
     * Null priority argument must throw.
     */
    @Test
    public void computeNullPriorityThrows() {
        assertNullRejected("priority", () -> TemporalityTimeline.compute(new ArrayList<MyRecord>(), null));
    }


    // ---------------------------------------------------------------------------
    // TemporalityTimeline: basic scenarios
    // ---------------------------------------------------------------------------

    /**
     * Empty records produce empty timeline.
     */
    @Test
    public void computeEmptyReturnsEmpty() {
        List<MyRecord> result = TemporalityTimeline.compute(new ArrayList<MyRecord>(), TemporalityPriority.latestStart());
        assertTrue(result.isEmpty());
    }


    /**
     * A single record produces a single unchanged timeline segment.
     */
    @Test
    public void computeSingleRecordReturnsItself() {
        MyRecord rec = new MyRecord(1L, KEY, "v", T0, T2);
        List<MyRecord> result = TemporalityTimeline.compute(list(rec), TemporalityPriority.latestStart());
        assertEquals(1, result.size());
        assertEquals(T0, result.get(0).getValidFrom());
        assertEquals(T2, result.get(0).getValidTill());
        assertEquals(Long.valueOf(1L), result.get(0).getPrimaryKey());
    }


    /**
     * Two non-overlapping records produce two unchanged segments.
     */
    @Test
    public void computeNonOverlappingRecordsPreservedAsTwoSegments() {
        MyRecord a = new MyRecord(1L, KEY, VAL_A, T0, T1);
        MyRecord b = new MyRecord(2L, KEY, VAL_B, T1, T2);
        List<MyRecord> result = TemporalityTimeline.compute(list(a, b), TemporalityPriority.latestStart());
        assertEquals(Arrays.asList(a, b), result);
    }


    /**
     * Overlapping records are merged: [T0,T1) from A (trimmed), [T1,T2) from B (unchanged).
     */
    @Test
    public void computeOverlappingRecordsMergedToConsistentTimeline() {
        MyRecord a = new MyRecord(1L, KEY, VAL_A, T0, T2);
        MyRecord b = new MyRecord(2L, KEY, VAL_B, T1, T2);
        List<MyRecord> result = TemporalityTimeline.compute(list(a, b), TemporalityPriority.latestStart());

        assertEquals(2, result.size());

        MyRecord first = result.get(0);
        assertEquals(T0, first.getValidFrom());
        assertEquals(T1, first.getValidTill());
        assertEquals(VAL_A, first.getValue());

        MyRecord second = result.get(1);
        assertEquals(T1, second.getValidFrom());
        assertEquals(T2, second.getValidTill());
        assertEquals(VAL_B, second.getValue());
        assertEquals(Long.valueOf(2L), second.getPrimaryKey());
    }


    /**
     * A zero-length record is filtered out and the remaining record spans the full timeline.
     */
    @Test
    public void computeZeroLengthRecordIgnored() {
        MyRecord valid = new MyRecord(1L, KEY, "v", T0, T2);
        MyRecord zero = new MyRecord(2L, KEY, "z", T1, T1);
        List<MyRecord> result = TemporalityTimeline.compute(list(valid, zero), TemporalityPriority.latestStart());
        assertEquals(1, result.size());
        assertEquals(T0, result.get(0).getValidFrom());
        assertEquals(T2, result.get(0).getValidTill());
    }


    // ---------------------------------------------------------------------------
    // TemporalityPriority: argument validation
    // ---------------------------------------------------------------------------

    /**
     * Null records argument must throw.
     */
    @Test
    public void groupsByCurrentStartNullRecordsThrows() {
        assertNullRejected(RECORDS, () -> TemporalityPriority.groupsByCurrentStart(null, MyRecord::getDataKey, T0, Comparator.naturalOrder()));
    }


    /**
     * Null group function must throw.
     */
    @Test
    public void groupsByCurrentStartNullGroupThrows() {
        assertNullRejected("group", () -> TemporalityPriority.<MyRecord, String>groupsByCurrentStart(new ArrayList<>(), null, T0, Comparator.naturalOrder()));
    }


    /**
     * Null now instant must throw.
     */
    @Test
    public void groupsByCurrentStartNullNowThrows() {
        assertNullRejected("now", () -> TemporalityPriority.<MyRecord, String>groupsByCurrentStart(new ArrayList<>(), MyRecord::getDataKey, null, Comparator.naturalOrder()));
    }


    /**
     * Null tieBreaker must throw.
     */
    @Test
    public void groupsByCurrentStartNullTieBreakerThrows() {
        assertNullRejected("tieBreaker", () -> TemporalityPriority.<MyRecord, String>groupsByCurrentStart(new ArrayList<>(), MyRecord::getDataKey, T0, null));
    }


    /**
     * Groups are ordered by the start of their currently valid record; a record with validTill null is open-ended. Groups
     * with only ended, zero-length or future records come last, ordered by the tie-breaker.
     */
    @Test
    public void groupsByCurrentStartOrder() {
        List<MyRecord> records = Arrays.asList(new MyRecord(1L, "early", VAL_A, T0, T3),
                                               new MyRecord(2L, "open", VAL_A, T1, null),
                                               new MyRecord(3L, "future", VAL_A, T3, null),
                                               new MyRecord(4L, "ended", VAL_A, T0, T2),
                                               new MyRecord(5L, "empty", VAL_A, T2, T2));
        List<String> groups = Arrays.asList("future", "ended", "early", "open", "empty");
        groups.sort(TemporalityPriority.groupsByCurrentStart(records, MyRecord::getDataKey, T2, Comparator.<String>naturalOrder()));
        assertEquals(Arrays.asList("open", "early", "empty", "ended", "future"), groups);
    }


    /**
     * Null group function in byGroup must throw.
     */
    @Test
    public void byGroupNullGroupThrows() {
        assertNullRejected("group", () -> TemporalityPriority.<MyRecord, String>byGroup(null, Comparator.naturalOrder()));
    }


    /**
     * Null groupOrder in byGroup must throw.
     */
    @Test
    public void byGroupNullGroupOrderThrows() {
        assertNullRejected("groupOrder", () -> TemporalityPriority.<MyRecord, String>byGroup(MyRecord::getDataKey, null));
    }


    // ---------------------------------------------------------------------------
    // TemporalityPriority: latestStart
    // ---------------------------------------------------------------------------

    /**
     * latestStart orders the record with the newer validFrom before the older one.
     */
    @Test
    public void latestStartOrdersNewerStartFirst() {
        MyRecord older = new MyRecord(1L, KEY, VAL_A, T0, T2);
        MyRecord newer = new MyRecord(2L, KEY, VAL_B, T1, T2);
        Comparator<MyRecord> cmp = TemporalityPriority.latestStart();
        assertTrue(cmp.compare(newer, older) < 0);
        assertTrue(cmp.compare(older, newer) > 0);
        assertEquals(0, cmp.compare(newer, newer));
    }


    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    /**
     * Create a mutable list from the given items.
     *
     * @param items the items
     * @param <R> the item type
     * @return the list
     */
    @SafeVarargs
    private static <R> List<R> list(R... items) {
        return new ArrayList<>(Arrays.asList(items));
    }


    // ---------------------------------------------------------------------------
    // TemporalityTimeline: equivalence with the straightforward algorithm
    // ---------------------------------------------------------------------------

    /**
     * The timeline must be identical to the result of the straightforward algorithm (for each interval between two
     * boundaries, the highest-priority covering record wins; equal priority: the first in the list), on random data
     * with many overlaps, equal starts, equal priorities and zero-length records.
     */
    @Test
    public void computeMatchesStraightforwardAlgorithm() {
        Random random = new Random(4711);
        Comparator<MyRecord> byValue = Comparator.comparing(MyRecord::getValue);
        for (int run = 0; run < 500; run++) {
            List<MyRecord> records = new ArrayList<>();
            int count = random.nextInt(30);
            for (int i = 0; i < count; i++) {
                Instant from = T0.plusSeconds(86400L * random.nextInt(20));
                Instant till = from.plusSeconds(86400L * random.nextInt(10));
                records.add(new MyRecord((long) i, KEY, "v" + random.nextInt(4), from, till));
            }

            assertSameTimeline(straightforwardTimeline(records, TemporalityPriority.latestStart()),
                               TemporalityTimeline.compute(records, TemporalityPriority.latestStart()));
            assertSameTimeline(straightforwardTimeline(records, byValue),
                               TemporalityTimeline.compute(records, byValue));
        }
    }


    /**
     * Asserts that two timelines are identical, including the primary keys.
     *
     * @param expected the expected timeline
     * @param actual the actual timeline
     */
    private static void assertSameTimeline(List<MyRecord> expected, List<MyRecord> actual) {
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i).toString(), actual.get(i).toString());
            assertEquals(expected.get(i).getPrimaryKey(), actual.get(i).getPrimaryKey());
        }
    }


    /**
     * The straightforward O(n^2) timeline algorithm, used as reference.
     *
     * @param records the records
     * @param priority the priority, the highest first
     * @return the timeline
     */
    private static List<MyRecord> straightforwardTimeline(List<MyRecord> records, Comparator<? super MyRecord> priority) {
        List<MyRecord> visible = new ArrayList<>();
        TreeSet<Instant> boundaries = new TreeSet<>();
        for (MyRecord record : records) {
            if (record.getValidFrom().isBefore(record.getValidTill())) {
                visible.add(record);
                boundaries.add(record.getValidFrom());
                boundaries.add(record.getValidTill());
            }
        }

        List<MyRecord> segments = new ArrayList<>();
        MyRecord currentWinner = null;
        Instant segmentStart = null;
        Instant previous = null;
        for (Instant boundary : boundaries) {
            if (previous != null) {
                MyRecord winner = null;
                for (MyRecord record : visible) {
                    boolean covers = !record.getValidFrom().isAfter(previous) && !record.getValidTill().isBefore(boundary);
                    if (covers && (winner == null || priority.compare(record, winner) < 0)) {
                        winner = record;
                    }
                }
                if (winner != currentWinner) {
                    addReferenceSegment(segments, currentWinner, segmentStart, previous);
                    currentWinner = winner;
                    segmentStart = previous;
                }
            }
            previous = boundary;
        }
        addReferenceSegment(segments, currentWinner, segmentStart, previous);
        return segments;
    }


    /**
     * Adds a segment of the reference algorithm.
     *
     * @param segments the segments
     * @param winner the winner, null for a gap
     * @param from the start
     * @param till the end
     */
    private static void addReferenceSegment(List<MyRecord> segments, MyRecord winner, Instant from, Instant till) {
        if (winner == null) {
            return;
        }
        MyRecord segment = winner.clone();
        if (!(winner.getValidFrom().equals(from) && winner.getValidTill().equals(till))) {
            segment.setPrimaryKey(null);
        }
        segment.setValidFrom(from);
        segment.setValidTill(till);
        segments.add(segment);
    }
}
