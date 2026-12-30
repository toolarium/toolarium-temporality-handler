/*
 * TemporalityNormalizerTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.toolarium.temporality.handler.util.TemporalityPriority;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;


/**
 * Tests for {@link ITemporalityNormalizer} via the factory.
 */
public class TemporalityNormalizerTest {

    private static final Instant T0 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant T1 = Instant.parse("2024-02-01T00:00:00Z");
    private static final Instant T2 = Instant.parse("2024-03-01T00:00:00Z");
    private static final String KEY = "cfg";
    private static final String VAL_A = "a";
    private static final String VAL_B = "b";


    // ---------------------------------------------------------------------------
    // Argument validation
    // ---------------------------------------------------------------------------

    /**
     * Null records must throw.
     */
    @Test
    public void normalizeNullRecordsThrows() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        MyRecordDAO store = new MyRecordDAO();
        assertEquals("records must not be null", assertThrows(IllegalArgumentException.class, () -> normalizer.normalize(null, store)).getMessage());
    }


    /**
     * Null daoService must throw.
     */
    @Test
    public void normalizeNullDaoServiceThrows() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        List<MyRecord> records = new ArrayList<>();
        assertEquals("daoService must not be null", assertThrows(IllegalArgumentException.class, () -> normalizer.normalize(records, null)).getMessage());
    }


    /**
     * Null priority must throw.
     */
    @Test
    public void normalizeNullPriorityThrows() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        MyRecordDAO store = new MyRecordDAO();
        List<MyRecord> records = new ArrayList<>();
        assertEquals("priority must not be null", assertThrows(IllegalArgumentException.class, () -> normalizer.normalize(records, store, null)).getMessage());
    }


    /**
     * A null record in the list must throw.
     */
    @Test
    public void normalizeNullElementThrows() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        MyRecordDAO store = new MyRecordDAO();
        List<MyRecord> records = Arrays.asList(new MyRecord(1L, KEY, VAL_A, T0, T2), null);
        assertEquals("records must not contain null", assertThrows(IllegalArgumentException.class, () -> normalizer.normalize(records, store)).getMessage());
    }


    /**
     * Records with different data keys must throw and must not cause any DAO call.
     */
    @Test
    public void normalizeMixedDataKeysThrows() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        MyRecordDAO store = new MyRecordDAO();
        List<MyRecord> records = Arrays.asList(new MyRecord(1L, KEY, VAL_A, T0, T2), new MyRecord(2L, "other", VAL_B, T1, T2));
        assertThrows(IllegalArgumentException.class,
            () -> normalizer.normalize(records, store));
        assertEquals(0, store.getNumberOfRecords());
    }


    // ---------------------------------------------------------------------------
    // Empty input
    // ---------------------------------------------------------------------------

    /**
     * Empty record list produces no DAO calls.
     */
    @Test
    public void normalizeEmptyRecordsDoesNothing() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        MyRecordDAO store = new MyRecordDAO();
        normalizer.normalize(new ArrayList<>(), store);
        assertTrue(store.getUpdated().isEmpty());
        assertTrue(store.getTerminated().isEmpty());
        assertTrue(store.getCreated().isEmpty());
    }


    // ---------------------------------------------------------------------------
    // Single record
    // ---------------------------------------------------------------------------

    /**
     * A single record with no overlap is left unchanged: it is not written.
     */
    @Test
    public void normalizeSingleRecordUnchanged() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        MyRecord rec = new MyRecord(1L, KEY, "v", T0, T2);
        MyRecordDAO store = new MyRecordDAO();
        normalizer.normalize(list(rec), store);

        assertTrue(store.getUpdated().isEmpty());
        assertTrue(store.getTerminated().isEmpty());
        assertTrue(store.getCreated().isEmpty());
        assertEquals(T0, rec.getValidFrom());
        assertEquals(T2, rec.getValidTill());
    }


    // ---------------------------------------------------------------------------
    // Two non-overlapping records
    // ---------------------------------------------------------------------------

    /**
     * Two adjacent non-overlapping records are left unchanged: they are not written.
     */
    @Test
    public void normalizeTwoNonOverlappingRecordsUnchanged() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        MyRecord a = new MyRecord(1L, KEY, VAL_A, T0, T1);
        MyRecord b = new MyRecord(2L, KEY, VAL_B, T1, T2);
        MyRecordDAO store = new MyRecordDAO();
        normalizer.normalize(list(a, b), store);

        assertTrue(store.getUpdated().isEmpty());
        assertTrue(store.getTerminated().isEmpty());
        assertTrue(store.getCreated().isEmpty());
    }


    // ---------------------------------------------------------------------------
    // Overlapping records: higher-priority wins
    // ---------------------------------------------------------------------------

    /**
     * When A and B overlap and B starts later, B is kept unchanged (not written), A is terminated,
     * and a trimmed [T0,T1) segment is created.
     */
    @Test
    public void normalizeOverlappingRecordsHigherPriorityWins() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        MyRecord a = new MyRecord(1L, KEY, VAL_A, T0, T2);
        MyRecord b = new MyRecord(2L, KEY, VAL_B, T1, T2);
        MyRecordDAO store = new MyRecordDAO();
        normalizer.normalize(list(a, b), store);

        assertTrue(store.getUpdated().isEmpty());

        assertEquals(1, store.getTerminated().size());
        MyRecord terminated = store.getTerminated().get(0);
        assertEquals(Long.valueOf(1L), terminated.getPrimaryKey());
        assertEquals(terminated.getValidFrom(), terminated.getValidTill());

        assertEquals(1, store.getCreated().size());
        MyRecord created = store.getCreated().get(0);
        assertEquals(T0, created.getValidFrom());
        assertEquals(T1, created.getValidTill());
        assertEquals(VAL_A, created.getValue());
    }


    // ---------------------------------------------------------------------------
    // Zero-length input record
    // ---------------------------------------------------------------------------

    /**
     * A zero-length record is already terminated: it is not written again, because nothing would change.
     */
    @Test
    public void normalizeZeroLengthRecordIsNotWrittenAgain() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        MyRecord rec = new MyRecord(1L, KEY, "v", T0, T0);
        MyRecordDAO store = new MyRecordDAO();
        normalizer.normalize(list(rec), store);

        assertTrue(store.getUpdated().isEmpty());
        assertTrue(store.getTerminated().isEmpty());
        assertTrue(store.getCreated().isEmpty());
    }


    // ---------------------------------------------------------------------------
    // Custom priority
    // ---------------------------------------------------------------------------

    /**
     * With earliest-start-wins priority, A [T0] beats B [T1]: A is kept unchanged (not written), B terminated, no creates.
     */
    @Test
    public void normalizeWithCustomPriority() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        MyRecord a = new MyRecord(1L, KEY, VAL_A, T0, T2);
        MyRecord b = new MyRecord(2L, KEY, VAL_B, T1, T2);
        MyRecordDAO store = new MyRecordDAO();
        normalizer.normalize(list(a, b), store, TemporalityPriority.<MyRecord>latestStart().reversed());

        assertTrue(store.getUpdated().isEmpty());

        assertEquals(1, store.getTerminated().size());
        assertEquals(Long.valueOf(2L), store.getTerminated().get(0).getPrimaryKey());

        assertTrue(store.getCreated().isEmpty());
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


    /**
     * A record without validFrom is not terminated, so its validTill is not lost.
     */
    @Test
    public void recordWithoutValidFromKeepsValidTill() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        MyRecordDAO store = new MyRecordDAO();
        MyRecord noValidFrom = new MyRecord(2L, KEY, VAL_A, null, T2);
        MyRecord active = new MyRecord(3L, KEY, VAL_B, T0, T2);

        normalizer.normalize(Arrays.asList(noValidFrom, active), store);

        assertTrue(store.getTerminated().isEmpty());
        assertTrue(store.getUpdated().isEmpty());
        assertEquals(T2, noValidFrom.getValidTill());
    }


    /**
     * The input records are not modified: a terminated record is written as a copy, so a retry with the same list
     * after a failed DAO write terminates it again.
     */
    @Test
    public void inputRecordsAreNotModifiedAndRetryTerminatesAgain() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        MyRecord a = new MyRecord(1L, KEY, VAL_A, T0, T2);
        MyRecord b = new MyRecord(2L, KEY, VAL_B, T0, T2);
        MyRecordDAO failingStore = new MyRecordDAO() {
            /**
             * @see com.github.toolarium.temporality.handler.IDAOService#write(com.github.toolarium.temporality.handler.TemporalityActionType, java.lang.Object)
             */
            @Override
            public synchronized void write(TemporalityActionType temporalityActionType, MyRecord inputRecord) {
                if (TemporalityActionType.TERMINATE.equals(temporalityActionType)) {
                    throw new IllegalStateException("simulated failure");
                }
                super.write(temporalityActionType, inputRecord);
            }
        };
        List<MyRecord> records = list(a, b);
        assertThrows(IllegalStateException.class, () -> normalizer.normalize(records, failingStore));
        assertEquals(T2, b.getValidTill());

        MyRecordDAO store = new MyRecordDAO();
        normalizer.normalize(records, store);
        assertEquals(1, store.getTerminated().size());
        assertEquals(Long.valueOf(2L), store.getTerminated().get(0).getPrimaryKey());
        assertEquals(T0, store.getTerminated().get(0).getValidTill());
        assertEquals(T2, b.getValidTill());
    }


    /**
     * An open-ended record (validTill null) is treated like the temporality handler does: as ending at the maximum
     * validTill. It is kept and written with the maximum, not terminated.
     */
    @Test
    public void openEndedRecordIsKeptWithMaxValidTill() {
        ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        MyRecord open = new MyRecord(1L, KEY, VAL_A, T0, null);
        MyRecordDAO store = new MyRecordDAO();
        normalizer.normalize(list(open), store);

        assertTrue(store.getTerminated().isEmpty());
        assertEquals(1, store.getUpdated().size());
        assertEquals(TemporalityHandlerFactory.getInstance().getMaxValidTill(), store.getUpdated().get(0).getValidTill());
        assertEquals(null, open.getValidTill());
    }


    /**
     * An open-ended record which starts exactly at the maximum validTill is terminated, like one which starts after it.
     */
    @Test
    public void openEndedRecordAtMaxValidTillIsTerminated() {
        TemporalityHandlerFactory factory = TemporalityHandlerFactory.getInstance();
        Instant max = factory.getMaxValidTill();
        MyRecordDAO store = new MyRecordDAO();
        Instant later = max.plusSeconds(1);
        factory.getTemporalityNormalizer().normalize(list(new MyRecord(1L, KEY, VAL_A, max, null), new MyRecord(2L, KEY, VAL_B, max, max), new MyRecord(3L, KEY, VAL_B, later, later)), store);

        // the others are terminated already
        assertEquals(1, store.getTerminated().size());
        assertEquals(Long.valueOf(1L), store.getTerminated().get(0).getPrimaryKey());
        assertEquals(max, store.getTerminated().get(0).getValidTill());
    }
}
