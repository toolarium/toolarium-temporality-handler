/*
 * TemporalityBinaryKeyTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.toolarium.temporality.handler.impl.TemporalityHandlerImpl;
import com.github.toolarium.temporality.handler.impl.TemporalityKeys;
import com.github.toolarium.temporality.handler.impl.normalizer.TemporalityNormalizerImpl;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Test;


/**
 * Test of the in-memory temporality handler and the normalizer with keys which are equal by value, but not with
 * {@link Object#equals(Object)}: the storage returns a new array, or the same number or time in another notation.
 */
public class TemporalityBinaryKeyTest {
    private static final Instant T1 = Instant.parse("2024-01-01T00:00:00Z");
    private static final Instant T2 = Instant.parse("2024-02-01T00:00:00Z");
    private static final Instant T3 = Instant.parse("2024-03-01T00:00:00Z");
    private static final String VALUE_A = "a";
    private static final String VALUE_B = "b";


    /**
     * A stored record is found by a binary data key with the same content.
     */
    @Test
    public void binaryDataKey() {
        assertSecondWriteEndsFirst(new byte[] {1, 2}, new byte[] {1, 2});
    }


    /**
     * A stored record is found by a number with another scale.
     */
    @Test
    public void decimalDataKey() {
        assertSecondWriteEndsFirst(new BigDecimal("1.0"), new BigDecimal("1.00"));
    }


    /**
     * A stored record is found by the same time with another offset.
     */
    @Test
    public void timeDataKey() {
        assertSecondWriteEndsFirst(OffsetDateTime.parse("2024-01-01T01:00:00+01:00"), OffsetDateTime.parse("2024-01-01T00:00:00Z"));
    }


    /**
     * Arrays of every type are compared by their content, also in a set and nested, so the normalizer keeps unchanged records.
     */
    @Test
    public void arrayKeys() {
        assertSameKey(new Object[] {1L, VALUE_A, null}, new Object[] {1L, VALUE_A, null});
        assertSameKey(new String[] {VALUE_A, VALUE_B}, new String[] {VALUE_A, VALUE_B});
        assertSameKey(new long[] {1, 2}, new long[] {1, 2});
        assertSameKey(new Object[] {new byte[] {1}, new BigDecimal("1.0")}, new Object[] {new byte[] {1}, new BigDecimal("1.00")});
        assertFalse(TemporalityKeys.isSame(new String[] {VALUE_A}, new String[] {VALUE_B}));
        assertFalse(new HashSet<>(List.of(TemporalityKeys.toComparable(new long[] {1}))).contains(TemporalityKeys.toComparable(new long[] {2})));
    }


    /**
     * Check that two keys are the same, also as elements of a set.
     *
     * @param first the first key
     * @param second the second key
     */
    private static void assertSameKey(Object first, Object second) {
        assertTrue(TemporalityKeys.isSame(first, second));
        assertTrue(new HashSet<>(List.of(TemporalityKeys.toComparable(first))).contains(TemporalityKeys.toComparable(second)));
    }


    /**
     * Records of another binary data key are still ignored.
     */
    @Test
    public void otherBinaryDataKey() {
        KeyRecordDAO<byte[]> dao = new KeyRecordDAO<>();
        dao.write(TemporalityActionType.CREATE, new KeyRecord<>(null, new byte[] {1}, VALUE_A, T1, T3));
        assertEquals(1, new TemporalityHandlerImpl().writeTemporalityRecord(new KeyRecord<>(null, new byte[] {2}, VALUE_B, T2, T3), dao));
        assertEquals(T3, dao.records.get(0).getValidTill());
    }


    /**
     * A loaded record with a binary primary key replaces its stored record (Case H), and the rest stays.
     */
    @Test
    public void binaryPrimaryKey() {
        KeyRecordDAO<String> dao = new KeyRecordDAO<>();
        dao.write(TemporalityActionType.CREATE, new KeyRecord<>(null, "key", VALUE_A, T1, T3));
        final byte[] primaryKey = dao.records.get(0).getPrimaryKey();
        assertEquals(2, new TemporalityHandlerImpl().writeTemporalityRecord(new KeyRecord<>(primaryKey.clone(), "key", VALUE_B, T1, T2), dao));
        assertEquals(2, dao.records.size());
        assertTrue(Arrays.equals(primaryKey, dao.records.get(0).getPrimaryKey()));
        assertEquals(VALUE_B, dao.records.get(0).value);
        assertEquals(T2, dao.records.get(0).getValidTill());
        assertEquals(VALUE_A, dao.records.get(1).value);
        assertEquals(T2, dao.records.get(1).getValidFrom());
    }


    /**
     * The normalizer does not write a record without overlap, also with a binary primary key.
     */
    @Test
    public void normalizeUnchangedRecord() {
        KeyRecordDAO<byte[]> dao = new KeyRecordDAO<>();
        new TemporalityNormalizerImpl().normalize(Arrays.asList(new KeyRecord<>(new byte[] {1}, new byte[] {9}, VALUE_A, T1, T2)), dao);
        assertTrue(dao.actions.isEmpty(), "actions: " + dao.actions);
    }


    /**
     * The normalizer accepts records with equal binary data keys and changes only the overlapped one.
     */
    @Test
    public void normalizeOverlap() {
        KeyRecordDAO<byte[]> dao = new KeyRecordDAO<>();
        KeyRecord<byte[]> first = new KeyRecord<>(new byte[] {1}, new byte[] {9}, VALUE_A, T1, T3);
        KeyRecord<byte[]> second = new KeyRecord<>(new byte[] {2}, new byte[] {9}, VALUE_B, T2, T3);
        new TemporalityNormalizerImpl().normalize(Arrays.asList(first, second), dao);
        assertEquals(Arrays.asList(TemporalityActionType.TERMINATE, TemporalityActionType.CREATE), dao.actions);
        assertTrue(Arrays.equals(new byte[] {1}, dao.records.get(0).getPrimaryKey()));
        assertEquals(T1, dao.records.get(1).getValidFrom());
        assertEquals(T2, dao.records.get(1).getValidTill());
    }


    /**
     * Write two records with equal data keys, the second starting later: the first one ends at the start of the second one.
     *
     * @param first the data key of the first record
     * @param second the data key of the second record
     * @param <D> the data key type
     */
    private <D> void assertSecondWriteEndsFirst(D first, D second) {
        KeyRecordDAO<D> dao = new KeyRecordDAO<>();
        ITemporalityHandler handler = new TemporalityHandlerImpl();
        assertEquals(1, handler.writeTemporalityRecord(new KeyRecord<>(null, first, VALUE_A, T1, T3), dao));
        assertEquals(2, handler.writeTemporalityRecord(new KeyRecord<>(null, second, VALUE_B, T2, T3), dao));
        assertEquals(2, dao.records.size());
        assertEquals(T2, dao.records.get(0).getValidTill());
        assertEquals(T2, dao.records.get(1).getValidFrom());
    }


    /**
     * A record with a binary primary key; its copy has copies of binary keys.
     *
     * @param <D> the data key type
     */
    private static final class KeyRecord<D> implements ITemporalityRecord<KeyRecord<D>, byte[], D> {
        private byte[] primaryKey;
        private final D dataKey;
        private final String value;
        private Instant validFrom;
        private Instant validTill;


        /**
         * Constructor
         *
         * @param primaryKey the primary key
         * @param dataKey the data key
         * @param value the value
         * @param validFrom the valid from
         * @param validTill the valid till
         */
        KeyRecord(byte[] primaryKey, D dataKey, String value, Instant validFrom, Instant validTill) {
            this.primaryKey = primaryKey;
            this.dataKey = dataKey;
            this.value = value;
            this.validFrom = validFrom;
            this.validTill = validTill;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#getPrimaryKey()
         */
        @Override
        public byte[] getPrimaryKey() {
            return primaryKey;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#setPrimaryKey(java.lang.Object)
         */
        @Override
        public void setPrimaryKey(byte[] primaryKey) {
            this.primaryKey = primaryKey;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#getDataKey()
         */
        @Override
        public D getDataKey() {
            return dataKey;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#getValidFrom()
         */
        @Override
        public Instant getValidFrom() {
            return validFrom;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#setValidFrom(java.time.Instant)
         */
        @Override
        public void setValidFrom(Instant validFrom) {
            this.validFrom = validFrom;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#getValidTill()
         */
        @Override
        public Instant getValidTill() {
            return validTill;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#setValidTill(java.time.Instant)
         */
        @Override
        public void setValidTill(Instant validTill) {
            this.validTill = validTill;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#clone()
         */
        @Override
        public KeyRecord<D> clone() {
            byte[] primaryKeyCopy = null;
            if (primaryKey != null) {
                primaryKeyCopy = primaryKey.clone();
            }
            return new KeyRecord<>(primaryKeyCopy, copy(dataKey), value, validFrom, validTill);
        }


        /**
         * Copy a data key if it is binary.
         *
         * @param key the data key
         * @param <T> the data key type
         * @return the copy, or the data key itself
         */
        @SuppressWarnings("unchecked")
        private static <T> T copy(T key) {
            if (key instanceof byte[]) {
                return (T) ((byte[]) key).clone();
            }
            return key;
        }
    }


    /**
     * A DAO which, like a database, stores and returns copies; its search returns all records.
     *
     * @param <D> the data key type
     */
    private static final class KeyRecordDAO<D> implements IDAOService<KeyRecord<D>> {
        private final List<KeyRecord<D>> records = new ArrayList<>();
        private final List<TemporalityActionType> actions = new ArrayList<>();


        /**
         * @see com.github.toolarium.temporality.handler.IDAOService#write(com.github.toolarium.temporality.handler.TemporalityActionType, java.lang.Object)
         */
        @Override
        public void write(TemporalityActionType temporalityActionType, KeyRecord<D> record) {
            actions.add(temporalityActionType);
            KeyRecord<D> stored = record.clone();
            if (stored.getPrimaryKey() == null) {
                stored.setPrimaryKey(new byte[] {(byte) (100 + actions.size())});
            }
            for (int i = 0; i < records.size(); i++) {
                if (Arrays.equals(records.get(i).getPrimaryKey(), stored.getPrimaryKey())) {
                    records.set(i, stored);
                    return;
                }
            }
            records.add(stored);
        }


        /**
         * @see com.github.toolarium.temporality.handler.IDAOService#delete(java.lang.Object)
         */
        @Override
        public void delete(KeyRecord<D> record) {
            records.removeIf(r -> Arrays.equals(r.getPrimaryKey(), record.getPrimaryKey()));
        }


        /**
         * @see com.github.toolarium.temporality.handler.IDAOService#search(java.lang.Object)
         */
        @Override
        public List<KeyRecord<D>> search(KeyRecord<D> recordFilter) {
            List<KeyRecord<D>> result = new ArrayList<>();
            for (KeyRecord<D> record : records) {
                result.add(record.clone());
            }
            return result;
        }
    }
}
