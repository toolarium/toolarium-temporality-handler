/*
 * TemporalityJdbcMappingTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.toolarium.temporality.handler.jdbc.TemporalityColumn;
import com.github.toolarium.temporality.handler.jdbc.TemporalityTable;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;


/**
 * Test of {@link TemporalityJdbcMapping}.
 */
public class TemporalityJdbcMappingTest {

    /**
     * A precision longer than a day is rejected when the annotations are read, with the record class and the precision.
     */
    @Test
    public void precisionLongerThanDay() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> TemporalityJdbcMapping.of(MonthRecord.class));
        assertTrue(e.getMessage().contains(MonthRecord.class.getName()), e.getMessage());
        assertTrue(e.getMessage().contains(ChronoUnit.MONTHS.toString()), e.getMessage());
    }


    /**
     * A precision of a day is accepted.
     */
    @Test
    public void precisionOfDay() {
        assertEquals(ChronoUnit.DAYS, TemporalityJdbcMapping.of(DayRecord.class).getTimestampPrecision());
    }


    /**
     * A record class without payload columns is rejected: its payload would not be stored.
     */
    @Test
    public void noPayloadColumn() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> TemporalityJdbcMapping.of(EmptyRecord.class));
        assertTrue(e.getMessage().contains("TemporalityColumn"), e.getMessage());
    }


    /**
     * A column which is used more than once is rejected, also in upper and lower case and for the columns of the table annotation.
     */
    @Test
    public void duplicateColumn() {
        for (Class<?> recordClass : new Class<?>[] {DuplicateRecord.class, DataKeyRecord.class}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> TemporalityJdbcMapping.of(recordClass));
            assertTrue(e.getMessage().contains("more than once"), e.getMessage());
        }
    }


    /**
     * Two record classes with other validity columns of the same table do not share the checked column types.
     */
    @Test
    public void otherValidityColumns() {
        final TemporalityJdbcMapping mapping = TemporalityJdbcMapping.of(DayRecord.class);
        assertNotEquals(mapping.getTableKey(), TemporalityJdbcMapping.of(OtherFromRecord.class).getTableKey());
        assertNotEquals(mapping.getTableKey(), TemporalityJdbcMapping.of(OtherTillRecord.class).getTableKey());
    }


    /**
     * A record class with a precision which is too long.
     */
    @TemporalityTable(value = "month_record", precision = ChronoUnit.MONTHS)
    private static final class MonthRecord {
    }


    /**
     * A record class with the longest precision.
     */
    @TemporalityTable(value = "day_record", precision = ChronoUnit.DAYS)
    private static final class DayRecord {
        @TemporalityColumn("payload")
        private String payload;
    }


    /**
     * A record class with the table of {@link DayRecord}, but another validFrom column.
     */
    @TemporalityTable(value = "day_record", validFrom = "other_from")
    private static final class OtherFromRecord {
        @TemporalityColumn("payload")
        private String payload;
    }


    /**
     * A record class with the table of {@link DayRecord}, but another validTill column.
     */
    @TemporalityTable(value = "day_record", validTill = "other_till")
    private static final class OtherTillRecord {
        @TemporalityColumn("payload")
        private String payload;
    }


    /**
     * A record class without payload columns.
     */
    @TemporalityTable("empty_record")
    private static final class EmptyRecord {
    }


    /**
     * A record class with two fields of the same column.
     */
    @TemporalityTable("duplicate_record")
    private static final class DuplicateRecord {
        @TemporalityColumn("payload")
        private String first;
        @TemporalityColumn("PAYLOAD")
        private String second;
    }


    /**
     * A record class whose payload uses the data key column.
     */
    @TemporalityTable("data_key_record")
    private static final class DataKeyRecord {
        @TemporalityColumn("data_key")
        private String payload;
    }
}
