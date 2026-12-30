/*
 * TemporalityBatchNormalizerTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;


/**
 * Test of the temporality normalizer with an {@link IDAOService} which writes many records at once.
 */
public class TemporalityBatchNormalizerTest {
    private static final Instant START = Instant.parse("2024-01-01T00:00:00Z");
    private static final String KEY = "key";


    /**
     * The changes are the same, and in the same order, as with single writes, but consecutive ones with the same action type come together.
     */
    @Test
    public void sameChangesAsSingleWrites() {
        final BatchDAO single = new BatchDAO();
        final BatchDAO batch = new BatchDAO();
        for (int i = 0; i < 10; i++) {
            Instant validTill = START.plusSeconds(1000);
            if (i % 4 == 0) {
                validTill = null;
            }
            MyRecord record = new MyRecord(KEY, "value" + i, START.plusSeconds(i), validTill);
            single.write(TemporalityActionType.CREATE, record);
            batch.write(TemporalityActionType.CREATE, record);
        }
        single.changes.clear();
        batch.changes.clear();

        // without an own method for several records
        IDAOService<MyRecord> singleOnly = new IDAOService<MyRecord>() {
            /**
             * @see com.github.toolarium.temporality.handler.IDAOService#write(com.github.toolarium.temporality.handler.TemporalityActionType, java.lang.Object)
             */
            @Override
            public void write(TemporalityActionType temporalityActionType, MyRecord record) {
                single.write(temporalityActionType, record);
            }


            /**
             * @see com.github.toolarium.temporality.handler.IDAOService#delete(java.lang.Object)
             */
            @Override
            public void delete(MyRecord record) {
                single.delete(record);
            }


            /**
             * @see com.github.toolarium.temporality.handler.IDAOService#search(java.lang.Object)
             */
            @Override
            public List<MyRecord> search(MyRecord recordFilter) {
                return single.search(recordFilter);
            }
        };
        final MyRecord filter = new MyRecord(KEY, null, null, null);
        final ITemporalityNormalizer normalizer = TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
        normalizer.normalize(single.search(filter), singleOnly);
        normalizer.normalize(batch.search(filter), batch);

        assertTrue(single.batches.isEmpty());
        assertEquals(single.changes, batch.changes);
        assertEquals(single.search(filter), batch.search(filter));
        assertTrue(batch.batches.size() < batch.changes.size(), batch.batches.toString());
        for (int i = 1; i < batch.batches.size(); i++) {
            assertNotEquals(batch.batches.get(i - 1), batch.batches.get(i));
        }
    }


    /**
     * A DAO which records its changes and batches.
     */
    private static final class BatchDAO extends MyRecordDAO {
        private final List<String> changes = new ArrayList<>();
        private final List<TemporalityActionType> batches = new ArrayList<>();


        /**
         * @see com.github.toolarium.temporality.handler.MyRecordDAO#write(com.github.toolarium.temporality.handler.TemporalityActionType, com.github.toolarium.temporality.handler.MyRecord)
         */
        @Override
        public synchronized void write(TemporalityActionType temporalityActionType, MyRecord inputRecord) {
            changes.add(temporalityActionType + " " + inputRecord.getPrimaryKey() + " " + inputRecord);
            super.write(temporalityActionType, inputRecord);
        }


        /**
         * @see com.github.toolarium.temporality.handler.IDAOService#write(com.github.toolarium.temporality.handler.TemporalityActionType, java.util.List)
         */
        @Override
        public void write(TemporalityActionType temporalityActionType, List<MyRecord> records) {
            batches.add(temporalityActionType);
            for (MyRecord record : records) {
                write(temporalityActionType, record);
            }
        }
    }
}
