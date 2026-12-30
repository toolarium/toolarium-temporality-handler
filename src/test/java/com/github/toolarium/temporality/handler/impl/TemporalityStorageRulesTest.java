/*
 * TemporalityStorageRulesTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.toolarium.temporality.handler.MyRecord;
import com.github.toolarium.temporality.handler.MyRecordDAO;
import com.github.toolarium.temporality.handler.TemporalityActionType;
import com.github.toolarium.temporality.handler.impl.normalizer.TemporalityNormalizerImpl;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;


/**
 * Test of the rules of {@link AbstractTemporalityHandler} which the handlers and the normalizer share: the order of the primary keys
 * and the precision of the storage.
 */
public class TemporalityStorageRulesTest {
    private static final String KEY = "key";
    private static final Instant START = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant MAX = Instant.parse("2030-01-01T00:00:00Z");


    /**
     * Mixed primary keys have a consistent order, so a long list can be sorted; a missing one comes last.
     */
    @Test
    public void mixedPrimaryKeys() {
        List<Object> primaryKeys = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            primaryKeys.addAll(Arrays.asList((long) i, null, "text" + i, new byte[] {(byte) i}, new UUID(i, -i), i));
        }
        final Random random = new Random(42);
        for (int round = 0; round < 50; round++) {
            Collections.shuffle(primaryKeys, random);
            primaryKeys.sort(AbstractTemporalityHandler::comparePrimaryKeys);
            for (int i = 0; i < primaryKeys.size(); i++) {
                assertEquals(i >= 250, primaryKeys.get(i) == null);
                for (int j = i + 1; j < primaryKeys.size(); j++) {
                    assertTrue(AbstractTemporalityHandler.comparePrimaryKeys(primaryKeys.get(i), primaryKeys.get(j)) <= 0);
                }
            }
        }
    }


    /**
     * UUIDs have the same order as their text in upper case, which SQL Server returns.
     */
    @Test
    public void uuidLikeText() {
        final UUID first = UUID.fromString("0a000000-0000-0000-0000-000000000000");
        final UUID second = UUID.fromString("fa000000-0000-0000-0000-000000000000");
        assertTrue(AbstractTemporalityHandler.comparePrimaryKeys(first, second) < 0);
        assertTrue(AbstractTemporalityHandler.comparePrimaryKeys(first.toString().toUpperCase(), second.toString().toUpperCase()) < 0);
    }


    /**
     * The normalizer uses the precision of the storage: the maximum is truncated, and a new record which is empty after the truncation is
     * not stored.
     */
    @Test
    public void normalizerPrecision() {
        final MyRecord open = new MyRecord(1L, KEY, "a", START, null);
        final MyRecord atMaximum = new MyRecord(2L, KEY, "b", MAX, null);
        final MyRecord empty = new MyRecord(null, KEY, "c", START.plusNanos(100), START.plusNanos(200));
        final List<String> writes = new ArrayList<>();
        new TemporalityNormalizerImpl(() -> MAX.plusNanos(500)).normalize(Arrays.asList(open, atMaximum, empty), createDao(writes, ChronoUnit.MICROS));
        assertEquals(Arrays.asList("UPDATE key / a / " + START + " - " + MAX, "TERMINATE key / b / " + MAX + " - " + MAX), writes);
    }


    /**
     * A new record which starts later wins, also if both start at the same time after the truncation to the precision of the storage.
     */
    @Test
    public void normalizerComparesExactStart() {
        final MyRecord stored = new MyRecord(1L, KEY, "a", START, MAX);
        final MyRecord later = new MyRecord(null, KEY, "b", START.plusMillis(900), MAX);
        final List<String> writes = new ArrayList<>();
        new TemporalityNormalizerImpl(() -> MAX).normalize(Arrays.asList(stored, later), createDao(writes, ChronoUnit.SECONDS));
        assertEquals(Arrays.asList("TERMINATE key / a / " + START + " - " + START, "CREATE key / b / " + START + " - " + MAX), writes);
        assertEquals(START.plusMillis(900), later.getValidFrom(), "the input is not modified");
    }


    /**
     * Create a DAO which only records the writes.
     *
     * @param writes the writes
     * @param precision the precision of the storage
     * @return the DAO
     */
    private static MyRecordDAO createDao(List<String> writes, ChronoUnit precision) {
        return new MyRecordDAO() {
            /**
             * @see com.github.toolarium.temporality.handler.MyRecordDAO#write(com.github.toolarium.temporality.handler.TemporalityActionType, com.github.toolarium.temporality.handler.MyRecord)
             */
            @Override
            public void write(TemporalityActionType temporalityActionType, MyRecord record) {
                writes.add(temporalityActionType + " " + record);
            }


            /**
             * @see com.github.toolarium.temporality.handler.IDAOService#getTimestampPrecision()
             */
            @Override
            public ChronoUnit getTimestampPrecision() {
                return precision;
            }
        };
    }


    /**
     * Null parameters are rejected.
     */
    @Test
    public void nullParameters() {
        assertEquals("daoService must not be null", assertThrows(IllegalArgumentException.class, () -> AbstractTemporalityHandler.getPrecision(null)).getMessage());
        assertEquals("maxValidTill must not be null", assertThrows(IllegalArgumentException.class, () -> AbstractTemporalityHandler.getStorableMaximum(new MyRecordDAO(), null)).getMessage());
    }
}
