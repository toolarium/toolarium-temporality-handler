/*
 * TemporalityHandlerTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.toolarium.temporality.handler.impl.TemporalityHandlerImpl;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;


/**
 * Test the temporality handler:
 * 
 * <code>
 * Case A: 1) <--(A)-->
 *         2) <--(A)-->
 * Case B: 1) <--(A)-->
 *         2) <--(A)--> <--(B)-->
 *
 * Case C: 1)           <--(A)-->
 *         2) <--(B)--> <--(A)-->
 *
 * Case D: 1) <--(A)----->
 *         2) <--(A)--><--(B)-->
 *
 * Case E: 1)       <------(A)-->
 *         2) <--(B)--><---(A)-->
 *
 * Case F: 1) <------(A)-------->
 *         2) <-(A)-><-(B)-><(A)>
 *
 * Case G: 1) <-(A)-><-(B)-><-C->
 *         2) <-------(D)------->
 *
 * Case H: 1) <---(A)--->
 *         2) <---(A)-->
 * </code>
 */
public class TemporalityHandlerTest {
    private static final String KEY2 = "key2";
    private static final String VALUE = "value";
    private static final String KEY = "key";
    private static final String NEW = "new";
    private static final String SEP = " - ";
    private static final String SMTP_HOST = "smtpHost";
    private static final String NOW_DATE = "2026-01-01T00:00:00Z";
    private static final String VAL_A = "a";
    private Instant referenceTimestamp;


    /**
     * Constructor
     */
    public TemporalityHandlerTest() {
        referenceTimestamp = DateTimeFormatter.ISO_DATE_TIME.parse("2014-05-26T13:11:10Z", Instant::from);
    }


    /**
     * Write records test
     */
    @Test
    public void writeRecords() {
        int size = 100;
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        createDataEntries(daoService, size, referenceTimestamp, Instant.MAX);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size);
    }


    /**
     * Write records test
     */
    @Test
    public void writeTwoRecords() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        createDataEntries(daoService, 1, referenceTimestamp, Instant.MAX);
        createDataEntries(daoService, 1, referenceTimestamp.plus(100, ChronoUnit.SECONDS), Instant.MAX);
        createDataEntries(daoService, 1, referenceTimestamp.plus(200, ChronoUnit.SECONDS), Instant.MAX);
        
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), 3);
    }


    /**
     * A stored record without validFrom has an open start: it is kept if it ends before the new record, it ends at the start
     * of the new record if they overlap, and its rest after the new record is kept, too.
     */
    @Test
    public void storedRecordWithoutValidFrom() {
        final Instant t2 = referenceTimestamp.plus(2, ChronoUnit.DAYS);
        final Instant t3 = referenceTimestamp.plus(3, ChronoUnit.DAYS);
        final Instant t4 = referenceTimestamp.plus(4, ChronoUnit.DAYS);
        final Instant t5 = referenceTimestamp.plus(5, ChronoUnit.DAYS);
        final Instant t10 = referenceTimestamp.plus(10, ChronoUnit.DAYS);

        // ends before the new record
        assertEquals("[null - " + t2 + ", " + t3 + SEP + t5 + "]", writeAfterOpenStart(t2, t3, t5));
        // ends inside the new record, also at the same time
        assertEquals("[null - " + t3 + ", " + t3 + SEP + t5 + "]", writeAfterOpenStart(t4, t3, t5));
        assertEquals("[null - " + t3 + ", " + t3 + SEP + t5 + "]", writeAfterOpenStart(t5, t3, t5));
        // ends after the new record
        assertEquals("[null - " + t3 + ", " + t3 + SEP + t5 + ", " + t5 + SEP + t10 + "]", writeAfterOpenStart(t10, t3, t5));
    }


    /**
     * Write identical record, which means do nothing
     * <pre>
     * Case A: 1) <--(A)-->
     *         2) <--(A)-->
     * </pre>
     */
    @Test
    public void writeIdenticalRecord() {
        int size = 100;
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        createDataEntries(daoService, size, referenceTimestamp, Instant.MAX);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size);

        int i = 2;
        TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(new MyRecord(KEY + i, VALUE + i, referenceTimestamp, Instant.MAX), daoService);

        assertEquals(((MyRecordDAO)daoService).getData().size(), size);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY2);
        assertEquals(recordList.size(), 1);
        assertEquals("key2 / value2 / 2014-05-26T13:11:10Z - 9999-12-31T12:00:00Z", recordList.get(0).toString());
    }


    /**
     * Write record in later time range
     * <pre>
     * Case B: 1) <--(A)-->
     *         2) <--(A)--> <--(B)-->
     * </pre>
     */
    @Test
    public void writeRecordLaterTimeRange() {
        int size = 4;
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        createDataEntries(daoService, size, referenceTimestamp, DateTimeFormatter.ISO_DATE_TIME.parse("2014-05-28T13:11:10Z", Instant::from));
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size);

        int i = 3;
        TemporalityHandlerFactory.getInstance()
                .getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(KEY + i,
                                                    VALUE + i,
                                                    DateTimeFormatter.ISO_DATE_TIME.parse("2014-05-30T13:11:10Z", Instant::from),
                                                    DateTimeFormatter.ISO_DATE_TIME.parse("2014-05-31T13:11:10Z", Instant::from)),
                                       daoService);

        assertEquals(((MyRecordDAO)daoService).getData().size(), size);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size + 1);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY2);
        assertEquals("key2 / value2 / 2014-05-26T13:11:10Z - 2014-05-28T13:11:10Z", recordList.get(0).toString());

        recordList = ((MyRecordDAO)daoService).getData().get("key3");
        assertEquals(recordList.size(), 2);
        assertEquals("key3 / value3 / 2014-05-26T13:11:10Z - 2014-05-28T13:11:10Z", recordList.get(0).toString());
        assertEquals("key3 / value3 / 2014-05-30T13:11:10Z - 2014-05-31T13:11:10Z", recordList.get(1).toString());
    }


    /**
     * Write record in earlier time range
     * <pre>
     * Case C: 1)           <--(A)-->
     *         2) <--(B)--> <--(A)-->
     * </pre>
     */
    @Test
    public void writeRecordEarlierTimeRange() {
        int size = 100;
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        createDataEntries(daoService, size, referenceTimestamp, Instant.MAX);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size);

        int i = 3;
        TemporalityHandlerFactory.getInstance()
                .getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(KEY + i,
                                                    VALUE + i,
                                                    DateTimeFormatter.ISO_DATE_TIME.parse("2014-05-01T13:11:10Z", Instant::from),
                                                    DateTimeFormatter.ISO_DATE_TIME.parse("2014-05-16T13:11:10Z", Instant::from)),
                                       daoService);

        assertEquals(((MyRecordDAO)daoService).getData().size(), size);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size + 1);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY2);
        assertEquals("key2 / value2 / 2014-05-26T13:11:10Z - 9999-12-31T12:00:00Z", recordList.get(0).toString());

        recordList = ((MyRecordDAO)daoService).getData().get("key3");
        assertEquals(recordList.size(), 2);
        assertEquals("key3 / value3 / 2014-05-26T13:11:10Z - 9999-12-31T12:00:00Z", recordList.get(0).toString());
        assertEquals("key3 / value3 / 2014-05-01T13:11:10Z - 2014-05-16T13:11:10Z", recordList.get(1).toString());
    }


    /**
     * Write record in later time range
     * <pre>
     * Case D: 1) <--(A)----->
     *         2) <--(A)--><--(B)-->
     * </pre>
     */
    @Test
    public void writeRecordWithSameDataKeyAndOtherValidTill() {
        int size = 100;
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        createDataEntries(daoService, size, referenceTimestamp, referenceTimestamp.plus(5, ChronoUnit.DAYS));
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size);

        int i = 2;
        TemporalityHandlerFactory.getInstance()
                .getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(KEY + i,
                                                    NEW,
                                                    referenceTimestamp.plus(4, ChronoUnit.DAYS),
                                                    Instant.MAX),
                                       daoService);

        assertEquals(((MyRecordDAO)daoService).getData().size(), size);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size + 1);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY2);
        assertEquals(recordList.size(), 2);
        assertEquals("key2 / value2 / 2014-05-26T13:11:10Z - 2014-05-30T13:11:10Z", recordList.get(0).toString());
        assertEquals("key2 / new / 2014-05-30T13:11:10Z - 9999-12-31T12:00:00Z", recordList.get(1).toString());
    }


    /**
     * Write record in earlier time range
     * <pre>
     * Case E: 1)       <------(A)-->
     *         2) <--(B)--><---(A)-->
     * </pre>
     */
    @Test
    public void writeRecordWithEarlierValidFrom() {
        int size = 100;
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        createDataEntries(daoService, size, referenceTimestamp, Instant.MAX);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size);

        int i = 2;
        TemporalityHandlerFactory.getInstance()
                .getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(KEY + i,
                                                    NEW,
                                                    referenceTimestamp.minus(1, ChronoUnit.DAYS),
                                                    referenceTimestamp.plus(1, ChronoUnit.DAYS)),
                                       daoService);

        assertEquals(((MyRecordDAO)daoService).getData().size(), size);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size + 1);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY2);
        assertEquals(recordList.size(), 2);
        assertEquals("key2 / value2 / 2014-05-27T13:11:10Z - 9999-12-31T12:00:00Z", recordList.get(0).toString());
        assertEquals("key2 / new / 2014-05-25T13:11:10Z - 2014-05-27T13:11:10Z", recordList.get(1).toString());
    }

    /**
     * Write record in earlier time range
     * <pre>
     * Case E: 1)       <------(A)-->
     *         2) <--(B)--><---(A)-->
     *         Input:
     *              Existing record: validFrom: 2014-05-26T13:11:10  - validTill: 2014-05-27T13:11:10
     *              Editing record: validFrom: 2014-05-25T13:11:10  - validTill: 2014-05-27T13:11:10
     *         Output:
     *              Updated existing record: validFrom: 2014-05-25T13:11:10  - validTill: 2014-05-27T13:11:10
     *              BUT current implementation the result like this:
     *                  Update Existing record: validFrom: 2014-05-27T13:11:10  - validTill: 2014-05-27T13:11:10 (not make sense with this case validFrom the same with validTill)
     *                  Create Editing record: validFrom: 2014-05-25T13:11:10  - validTill: 2014-05-27T13:11:10
     * </pre>
     */
    @Test
    public void writeRecordWithEarlierValidFromAndSameValidTill() {
        int size = 100;
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        createDataEntries(daoService, size, referenceTimestamp, referenceTimestamp.plus(1, ChronoUnit.DAYS));
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size);

        int i = 2;
        TemporalityHandlerFactory.getInstance()
                .getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(KEY + i,
                                                    NEW,
                                                    referenceTimestamp.minus(1, ChronoUnit.DAYS),
                                                    referenceTimestamp.plus(1, ChronoUnit.DAYS)),
                                       daoService);

        assertEquals(((MyRecordDAO)daoService).getData().size(), size);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY2);
        assertEquals(recordList.size(), 1);
        assertEquals("key2 / new / 2014-05-25T13:11:10Z - 2014-05-27T13:11:10Z", recordList.get(0).toString());
    }


    /**
     * Write record test
     * -> terminate current entry and add new entry
     * <pre>
     * Case F: 1) <------(A)-------->
     *         2) <-(A)-><-(B)-><(A)>
     * </pre>
     */
    @Test
    public void writeRecordInsertBetween() {
        int size = 100;
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        createDataEntries(daoService, size, referenceTimestamp, Instant.MAX);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size);

        int i = 2;
        TemporalityHandlerFactory.getInstance()
                .getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(KEY + i,
                                                    VALUE + i + NEW,
                                                    referenceTimestamp.plus(3, ChronoUnit.DAYS),
                                                    referenceTimestamp.plus(5, ChronoUnit.DAYS)),
                                       daoService);

        assertEquals(((MyRecordDAO)daoService).getData().size(), size);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size + 2);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY2);
        assertEquals(recordList.size(), 3);

        assertEquals("key2 / value2 / 2014-05-26T13:11:10Z - 2014-05-29T13:11:10Z", recordList.get(0).toString());
        assertEquals("key2 / value2new / 2014-05-29T13:11:10Z - 2014-05-31T13:11:10Z", recordList.get(2).toString());
        assertEquals("key2 / value2 / 2014-05-31T13:11:10Z - 9999-12-31T12:00:00Z", recordList.get(1).toString());
    }


    /**
     * Write record test
     * -> terminate current entry and add new entry
     * <pre>
     * Case G: 1) <-(A)-><-(B)-><-C->
     *         2) <-------(D)------->
     * </pre>
     */
    @Test
    public void combineRecord() {
        int size = 100;
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        createDataEntries(daoService, size, referenceTimestamp, referenceTimestamp.plus(1, ChronoUnit.DAYS));
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size);

        int i = 2;
        TemporalityHandlerFactory.getInstance()
                .getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(KEY + i,
                                                    VALUE + i + "new1",
                                                    referenceTimestamp.plus(2, ChronoUnit.DAYS),
                                                    referenceTimestamp.plus(3, ChronoUnit.DAYS)),
                                       daoService);

        TemporalityHandlerFactory.getInstance()
                .getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(KEY + i,
                                                    VALUE + i + "new2",
                                                    referenceTimestamp.plus(4, ChronoUnit.DAYS),
                                                    referenceTimestamp.plus(5, ChronoUnit.DAYS)),
                                       daoService);

        TemporalityHandlerFactory.getInstance()
                .getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(KEY + i,
                                                    VALUE + i + NEW,
                                                    referenceTimestamp,
                                                    referenceTimestamp.plus(6, ChronoUnit.DAYS)),
                                       daoService);

        assertEquals(((MyRecordDAO)daoService).getData().size(), size);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY2);
        assertEquals(recordList.size(), 1);

        assertEquals("key2 / value2new / 2014-05-26T13:11:10Z - 2014-06-01T13:11:10Z", recordList.get(0).toString());
    }


    /**
     * Terminate record test (delete)
     * <pre>
     * Case H: 1) <---(A)--->
     *         2) <---(A)-->
     * </pre>
     */
    @Test
    public void deleteRecord() {
        int size = 100;
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        createDataEntries(daoService, size, referenceTimestamp, referenceTimestamp.plus(5, ChronoUnit.DAYS));
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY2);
        assertEquals(recordList.size(), 1);

        int i = 2;

        TemporalityHandlerFactory.getInstance()
                .getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(KEY + i,
                                                    VALUE + i + "new2",
                                                    referenceTimestamp,
                                                    referenceTimestamp.plus(3, ChronoUnit.DAYS)),
                                       daoService);

        assertEquals(((MyRecordDAO)daoService).getData().size(), size);
        assertEquals(((MyRecordDAO)daoService).getNumberOfRecords(), size + 1);

        recordList = ((MyRecordDAO)daoService).getData().get(KEY2);
        assertEquals(recordList.size(), 2);

        assertEquals("key2 / value2new2 / 2014-05-26T13:11:10Z - 2014-05-29T13:11:10Z", recordList.get(0).toString());
        assertEquals("key2 / value2 / 2014-05-29T13:11:10Z - 2014-05-31T13:11:10Z", recordList.get(1).toString());
    }


    /**
     * Write record with same validFrom but earlier validTill: the remainder of the existing record must be preserved.
     * <pre>
     * Case H (remainder): 1) <---------(A)---------->
     *                     2) <--(B)--><-----(A)----->
     * </pre>
     */
    @Test
    public void writeRecordWithSameValidFromAndEarlierValidTill() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        Instant start = DateTimeFormatter.ISO_DATE_TIME.parse("2025-01-01T00:00:00Z", Instant::from);
        Instant mid   = DateTimeFormatter.ISO_DATE_TIME.parse(NOW_DATE, Instant::from);

        // record a: [2025-01-01, MAX)
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(SMTP_HOST, "mail.example.com", start, Instant.MAX), daoService);

        // record b: [2025-01-01, 2026-01-01), same start, earlier end
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(SMTP_HOST, "new-mail.example.com", start, mid), daoService);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(SMTP_HOST);
        assertEquals(2, recordList.size());
        assertEquals("smtpHost / new-mail.example.com / 2025-01-01T00:00:00Z - 2026-01-01T00:00:00Z", recordList.get(0).toString());
        assertEquals("smtpHost / mail.example.com / 2026-01-01T00:00:00Z - 9999-12-31T12:00:00Z", recordList.get(1).toString());
    }


    /**
     * Writing a record whose validTill is exactly the validFrom of an existing future record must
     * keep both records without any DAO side-effect on the existing one (Case C adjacent boundary).
     * <pre>
     * existing: smtpHost = a   valid from 2030 until MAX
     * new:      smtpHost = b   valid from now  until 2030
     * expected: both kept, no overlap (adjacent)
     * </pre>
     */
    @Test
    public void writeRecordAdjacentToFutureRecord() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        Instant now    = DateTimeFormatter.ISO_DATE_TIME.parse(NOW_DATE, Instant::from);
        Instant future = DateTimeFormatter.ISO_DATE_TIME.parse("2030-01-01T00:00:00Z", Instant::from);

        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(SMTP_HOST, VAL_A, future, Instant.MAX), daoService);

        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(SMTP_HOST, "b", now, future), daoService);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(SMTP_HOST);
        assertEquals(2, recordList.size());
        assertEquals("smtpHost / a / 2030-01-01T00:00:00Z - 9999-12-31T12:00:00Z", recordList.get(0).toString());
        assertEquals("smtpHost / b / 2026-01-01T00:00:00Z - 2030-01-01T00:00:00Z", recordList.get(1).toString());
    }


    /**
     * Writing a new [now, MAX] record must supersede a future [2030, MAX] record so that only one
     * value exists at every point in time (regression for the 1.0.2 Case G / Case E overlap bug).
     * <pre>
     * Before: smtpHost = a   valid from 2030 until MAX
     * Write:  smtpHost = b   valid from now  until MAX
     * After:  smtpHost = b   valid from now  until MAX  (only one record)
     * </pre>
     */
    @Test
    public void writePresentRecordSupersedesFutureRecord() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        Instant now    = DateTimeFormatter.ISO_DATE_TIME.parse(NOW_DATE, Instant::from);
        Instant future = DateTimeFormatter.ISO_DATE_TIME.parse("2030-01-01T00:00:00Z", Instant::from);

        // future-only record written first
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(SMTP_HOST, VAL_A, future, Instant.MAX), daoService);

        // present record supersedes it
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(SMTP_HOST, "b", now, Instant.MAX), daoService);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(SMTP_HOST);
        assertEquals(1, recordList.size(), "only one smtpHost value must exist at any point in time");
        assertEquals("smtpHost / b / 2026-01-01T00:00:00Z - 9999-12-31T12:00:00Z", recordList.get(0).toString());
    }


    /**
     * An existing DB entry with validTill beyond maxValidTill that is kept by Case C (future entry,
     * not touched by the new write) must still be written back immediately with the capped validTill
     * so the DB never retains a too-large value.
     */
    @Test
    public void existingEntryWithExcessiveValidTillIsNormalizedEvenUnderCaseC() {
        Instant customMax = DateTimeFormatter.ISO_DATE_TIME.parse("2099-12-31T00:00:00Z", Instant::from);
        Instant start     = DateTimeFormatter.ISO_DATE_TIME.parse(NOW_DATE, Instant::from);
        Instant mid       = DateTimeFormatter.ISO_DATE_TIME.parse("2050-01-01T00:00:00Z", Instant::from);
        Instant future    = DateTimeFormatter.ISO_DATE_TIME.parse("2060-01-01T00:00:00Z", Instant::from);

        TemporalityHandlerImpl handler = new TemporalityHandlerImpl();
        handler.setMaxValidTill(customMax);
        IDAOService<MyRecord> daoService = new MyRecordDAO();

        // manually-inserted future entry with too-large validTill
        daoService.write(TemporalityActionType.CREATE, new MyRecord(SMTP_HOST, "future", future, Instant.MAX));

        // new write ends before the future entry starts → Case C keeps it, but validTill must be capped in DB
        handler.writeTemporalityRecord(new MyRecord(SMTP_HOST, VAL_A, start, mid), daoService);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(SMTP_HOST);
        assertEquals(2, recordList.size());
        // future entry must now have capped validTill in the DB
        assertEquals("smtpHost / future / 2060-01-01T00:00:00Z - 2099-12-31T00:00:00Z", recordList.get(0).toString());
        assertEquals("smtpHost / a / 2026-01-01T00:00:00Z - 2050-01-01T00:00:00Z", recordList.get(1).toString());
    }


    /**
     * An existing DB entry whose validFrom is at or beyond maxValidTill is entirely out of the
     * valid time range and must be deleted when the next write touches that key.
     */
    @Test
    public void outOfRangeExistingEntryIsDeleted() {
        Instant customMax = DateTimeFormatter.ISO_DATE_TIME.parse("2099-12-31T00:00:00Z", Instant::from);
        Instant beyond    = DateTimeFormatter.ISO_DATE_TIME.parse("2150-01-01T00:00:00Z", Instant::from);
        Instant start     = DateTimeFormatter.ISO_DATE_TIME.parse(NOW_DATE, Instant::from);

        TemporalityHandlerImpl handler = new TemporalityHandlerImpl();
        handler.setMaxValidTill(customMax);
        IDAOService<MyRecord> daoService = new MyRecordDAO();

        // simulate a manually-inserted entry whose validFrom is beyond maxValidTill
        daoService.write(TemporalityActionType.CREATE, new MyRecord(SMTP_HOST, "stale", beyond, Instant.MAX));

        // a normal write must clean up the out-of-range entry
        handler.writeTemporalityRecord(new MyRecord(SMTP_HOST, VAL_A, start, customMax), daoService);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(SMTP_HOST);
        assertEquals(1, recordList.size());
        assertEquals("smtpHost / a / 2026-01-01T00:00:00Z - 2099-12-31T00:00:00Z", recordList.get(0).toString());
    }


    /**
     * The canonical max date can be overridden via the factory; records with validTill beyond the
     * custom max are capped accordingly, and the previous value is restored afterwards. No other test runs at the same time, because
     * they share the factory.
     */
    @Test
    @ResourceLock(Resources.GLOBAL)
    public void customMaxValidTillIsRespected() {
        final Instant previousMax = TemporalityHandlerFactory.getInstance().getMaxValidTill();
        Instant customMax = DateTimeFormatter.ISO_DATE_TIME.parse("2099-12-31T00:00:00Z", Instant::from);
        Instant beyond    = DateTimeFormatter.ISO_DATE_TIME.parse("2150-01-01T00:00:00Z", Instant::from);
        Instant start     = DateTimeFormatter.ISO_DATE_TIME.parse(NOW_DATE, Instant::from);

        TemporalityHandlerFactory.getInstance().setMaxValidTill(customMax);
        try {
            IDAOService<MyRecord> daoService = new MyRecordDAO();
            TemporalityHandlerFactory.getInstance().getTemporalityHandler()
                    .writeTemporalityRecord(new MyRecord(SMTP_HOST, VAL_A, start, beyond), daoService);

            List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(SMTP_HOST);
            assertEquals(1, recordList.size());
            assertEquals("smtpHost / a / 2026-01-01T00:00:00Z - 2099-12-31T00:00:00Z", recordList.get(0).toString());
        } finally {
            TemporalityHandlerFactory.getInstance().setMaxValidTill(previousMax);
        }
    }


    /**
     * Any validTill strictly greater than the canonical max (9999-12-31T12:00:00Z), whether
     * Instant.MAX or an arbitrary far-future date, is capped to the canonical max before processing.
     */
    @Test
    public void validTillBeyondCanonicalMaxIsCapped() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        Instant start = DateTimeFormatter.ISO_DATE_TIME.parse(NOW_DATE, Instant::from);
        Instant beyondMax = LocalDateTime.of(10000, Month.JANUARY, 15, 0, 0, 0).toInstant(ZoneOffset.UTC);

        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(SMTP_HOST, VAL_A, start, beyondMax), daoService);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(SMTP_HOST);
        assertEquals(1, recordList.size());
        assertEquals("smtpHost / a / 2026-01-01T00:00:00Z - 9999-12-31T12:00:00Z", recordList.get(0).toString());
    }


    /**
     * Null record throws IllegalArgumentException
     */
    @Test
    public void writeNullRecordThrows() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
            TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(null, daoService));
        assertEquals("record must not be null", e.getMessage());
    }


    /**
     * Null dao service throws IllegalArgumentException
     */
    @Test
    public void writeNullDaoServiceThrows() {
        MyRecord record = new MyRecord(KEY, VALUE, referenceTimestamp, Instant.MAX);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
            TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(record, null));
        assertEquals("daoService must not be null", e.getMessage());
    }


    /**
     * Null validFrom throws IllegalArgumentException
     */
    @Test
    public void writeRecordWithNullValidFromThrows() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        MyRecord record = new MyRecord(KEY, VALUE, null, Instant.MAX);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
            TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(record, daoService));
        assertEquals("validFrom must not be null", e.getMessage());
    }


    /**
     * Null validTill throws IllegalArgumentException
     */
    @Test
    public void writeRecordWithNullValidTillThrows() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        MyRecord record = new MyRecord(KEY, VALUE, referenceTimestamp, null);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () ->
            TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(record, daoService));
        assertEquals("validTill must not be null", e.getMessage());
    }


    /**
     * Reversed interval (validFrom >= validTill) throws IllegalArgumentException
     */
    @Test
    public void writeRecordWithReversedIntervalThrows() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        MyRecord reversed = new MyRecord(KEY, VALUE, referenceTimestamp.plus(1, ChronoUnit.DAYS), referenceTimestamp);
        assertThrows(IllegalArgumentException.class, () ->
            TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(reversed, daoService));
    }


    /**
     * Zero-length interval (validFrom == validTill) throws IllegalArgumentException
     */
    @Test
    public void writeRecordWithZeroLengthIntervalThrows() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        MyRecord zero = new MyRecord(KEY, VALUE, referenceTimestamp, referenceTimestamp);
        assertThrows(IllegalArgumentException.class, () ->
            TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(zero, daoService));
    }


    /**
     * A validFrom at or after maxValidTill with validTill Instant.MAX throws IllegalArgumentException: after capping
     * validTill to maxValidTill the interval is empty or reversed.
     */
    @Test
    public void writeRecordWithValidFromAtOrAfterMaxAndInstantMaxThrows() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        Instant max = DateTimeFormatter.ISO_DATE_TIME.parse("9999-12-31T12:00:00Z", Instant::from);
        MyRecord atMax = new MyRecord(KEY, VALUE, max, Instant.MAX);
        assertThrows(IllegalArgumentException.class, () ->
            TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(atMax, daoService));
        MyRecord afterMax = new MyRecord(KEY, VALUE, max.plusSeconds(1), Instant.MAX);
        assertThrows(IllegalArgumentException.class, () ->
            TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(afterMax, daoService));
        assertNull(((MyRecordDAO)daoService).getData().get(KEY));
    }


    /**
     * A validFrom after maxValidTill with a validTill after it throws IllegalArgumentException: after capping
     * validTill to maxValidTill the interval is reversed.
     */
    @Test
    public void writeRecordWithValidFromAndValidTillAfterMaxThrows() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        Instant max = DateTimeFormatter.ISO_DATE_TIME.parse("9999-12-31T12:00:00Z", Instant::from);
        MyRecord record = new MyRecord(KEY, VALUE, max.plusSeconds(1), max.plusSeconds(2));
        assertThrows(IllegalArgumentException.class, () ->
            TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(record, daoService));
    }


    /**
     * Exception thrown by search() propagates to the caller
     */
    @Test
    public void searchExceptionPropagates() {
        IDAOService<MyRecord> daoService = new MyRecordDAO() {
            /**
             * @see com.github.toolarium.temporality.handler.IDAOService#search(java.lang.Object)
             */
            @Override
            public synchronized List<MyRecord> search(MyRecord recordFilter) {
                throw new RuntimeException("search failed");
            }
        };
        MyRecord record = new MyRecord(KEY, VALUE, referenceTimestamp, Instant.MAX);
        RuntimeException e = assertThrows(RuntimeException.class, () ->
            TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(record, daoService));
        assertEquals("search failed", e.getMessage());
    }


    /**
     * Null result from search() is treated as empty: a single CREATE is issued
     */
    @Test
    public void searchNullResultTreatedAsEmpty() {
        IDAOService<MyRecord> daoService = new MyRecordDAO() {
            /**
             * @see com.github.toolarium.temporality.handler.IDAOService#search(java.lang.Object)
             */
            @Override
            public synchronized List<MyRecord> search(MyRecord recordFilter) {
                return null;
            }
        };
        MyRecord record = new MyRecord(KEY, VALUE, referenceTimestamp, Instant.MAX);
        int result = TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(record, daoService);
        assertEquals(1, result);
    }


    /**
     * A stored record without primary key, or null instead of a record, is rejected before anything is changed. A record of another data
     * key is ignored, also without primary key.
     */
    @Test
    public void invalidSearchResultIsRejected() {
        final Instant end = referenceTimestamp.plus(2, ChronoUnit.DAYS);
        final MyRecord valid = new MyRecord(1L, KEY, VALUE, referenceTimestamp, end);
        final List<MyRecord> stored = new ArrayList<>();
        MyRecordDAO daoService = new MyRecordDAO() {
            /**
             * @see com.github.toolarium.temporality.handler.IDAOService#search(java.lang.Object)
             */
            @Override
            public synchronized List<MyRecord> search(MyRecord recordFilter) {
                return stored;
            }
        };
        final MyRecord record = new MyRecord(KEY, VALUE + NEW, referenceTimestamp.plus(1, ChronoUnit.DAYS), end);
        final ITemporalityHandler handler = TemporalityHandlerFactory.getInstance().getTemporalityHandler();
        for (MyRecord invalid : new MyRecord[] {null, new MyRecord(KEY, VALUE, referenceTimestamp, end)}) {
            stored.clear();
            stored.addAll(Arrays.asList(invalid, valid));
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> handler.writeTemporalityRecord(record, daoService));
            assertTrue(e.getMessage().startsWith("The search of the DAO must"), e.getMessage());
            assertEquals(0, daoService.getNumberOfRecords());
        }

        stored.clear();
        stored.addAll(Arrays.asList(new MyRecord("other", VALUE, referenceTimestamp, end), valid));
        assertEquals(2, handler.writeTemporalityRecord(record, daoService));
    }


    /**
     * Exception thrown by write() propagates to the caller
     */
    @Test
    public void writeExceptionPropagates() {
        IDAOService<MyRecord> daoService = new MyRecordDAO() {
            /**
             * @see com.github.toolarium.temporality.handler.IDAOService#write(com.github.toolarium.temporality.handler.TemporalityActionType, java.lang.Object)
             */
            @Override
            public synchronized void write(TemporalityActionType temporalityActionType, MyRecord record) {
                throw new RuntimeException("write failed");
            }
        };
        MyRecord record = new MyRecord(KEY, VALUE, referenceTimestamp, Instant.MAX);
        RuntimeException e = assertThrows(RuntimeException.class, () ->
            TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(record, daoService));
        assertEquals("write failed", e.getMessage());
    }


    /**
     * Exception thrown by delete() propagates to the caller (Case G)
     */
    @Test
    public void deleteExceptionPropagates() {
        IDAOService<MyRecord> daoService = new MyRecordDAO() {
            /**
             * @see com.github.toolarium.temporality.handler.IDAOService#delete(java.lang.Object)
             */
            @Override
            public synchronized void delete(MyRecord record) {
                throw new RuntimeException("delete failed");
            }
        };

        // Setup: write an initial record; write() is not overridden, so storage works
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE,
                                               referenceTimestamp,
                                               referenceTimestamp.plus(1, ChronoUnit.DAYS)), daoService);

        // Spanning record triggers Case G → delete() throws
        RuntimeException e = assertThrows(RuntimeException.class, () ->
            TemporalityHandlerFactory.getInstance().getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(KEY, VALUE + NEW,
                                                   referenceTimestamp,
                                                   referenceTimestamp.plus(2, ChronoUnit.DAYS)), daoService));
        assertEquals("delete failed", e.getMessage());
    }


    /**
     * Same interval, different data: record is updated in-place without creating a remainder (Case H, same validTill)
     */
    @Test
    public void writeRecordWithSameIntervalDifferentData() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();

        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE, referenceTimestamp, Instant.MAX), daoService);

        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE + NEW, referenceTimestamp, Instant.MAX), daoService);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY);
        assertEquals(1, recordList.size());
        assertEquals("key / valuenew / 2014-05-26T13:11:10Z - 9999-12-31T12:00:00Z", recordList.get(0).toString());
    }


    /**
     * Case D with finite new validTill: existing record is terminated, new record appended
     * <pre>
     * Case D: 1) <------(A)-------->
     *         2) <-(A)-><----(B)---->
     * </pre>
     */
    @Test
    public void writeRecordCaseDWithFiniteValidTill() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        Instant t1 = referenceTimestamp;
        Instant t2 = t1.plus(3, ChronoUnit.DAYS);
        Instant t3 = t1.plus(5, ChronoUnit.DAYS);
        Instant t4 = t1.plus(7, ChronoUnit.DAYS);

        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE, t1, t3), daoService);

        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE + NEW, t2, t4), daoService);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY);
        assertEquals(2, recordList.size());
        assertEquals("key / value / " + t1 + SEP + t2, recordList.get(0).toString());
        assertEquals("key / valuenew / " + t2 + SEP + t4, recordList.get(1).toString());
    }


    /**
     * Case E with finite existing validTill: existing record's start is shifted forward
     * <pre>
     * Case E: 1)       <------(A)-->
     *         2) <--(B)--><---(A)-->
     * </pre>
     */
    @Test
    public void writeRecordCaseEWithFiniteExisting() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        Instant t1 = referenceTimestamp;
        Instant t2 = t1.plus(2, ChronoUnit.DAYS);
        Instant t3 = t1.plus(3, ChronoUnit.DAYS);
        Instant t4 = t1.plus(5, ChronoUnit.DAYS);

        // Existing: [t2, t4)
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE, t2, t4), daoService);

        // New: [t1, t3), starts before existing, ends within existing
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE + NEW, t1, t3), daoService);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY);
        assertEquals(2, recordList.size());
        assertEquals("key / value / " + t3 + SEP + t4, recordList.get(0).toString());
        assertEquals("key / valuenew / " + t1 + SEP + t3, recordList.get(1).toString());
    }


    /**
     * Case F with finite existing validTill: existing record is split around the new record
     * <pre>
     * Case F: 1) <-----------(A)----------->
     *         2) <-(A)-><-(B)-><-----(A)--->
     * </pre>
     */
    @Test
    public void writeRecordCaseFWithFiniteBounds() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        Instant t1 = referenceTimestamp;
        Instant t2 = t1.plus(2, ChronoUnit.DAYS);
        Instant t3 = t1.plus(4, ChronoUnit.DAYS);
        Instant t4 = t1.plus(6, ChronoUnit.DAYS);

        // Existing: [t1, t4), finite both ends
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE, t1, t4), daoService);

        // New: [t2, t3), fully within existing
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE + NEW, t2, t3), daoService);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY);
        assertEquals(3, recordList.size());
        assertEquals("key / value / " + t1 + SEP + t2, recordList.get(0).toString());
        assertEquals("key / value / " + t3 + SEP + t4, recordList.get(1).toString());
        assertEquals("key / valuenew / " + t2 + SEP + t3, recordList.get(2).toString());
    }


    /**
     * Case G with exactly two existing records: both are deleted and replaced by the spanning record
     * <pre>
     * Case G: 1) <-(A)-><-(B)->
     *         2) <-----(C)---->
     * </pre>
     */
    @Test
    public void combineRecordTwoExisting() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        Instant t1 = referenceTimestamp;
        Instant t2 = t1.plus(2, ChronoUnit.DAYS);
        Instant t3 = t1.plus(4, ChronoUnit.DAYS);
        Instant t4 = t1.plus(6, ChronoUnit.DAYS);

        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE + "1", t1, t2), daoService);
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE + "2", t2, t3), daoService);

        // Spanning record covers both existing records
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE + NEW, t1, t4), daoService);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY);
        assertEquals(1, recordList.size());
        assertEquals("key / valuenew / " + t1 + SEP + t4, recordList.get(0).toString());
    }


    /**
     * Both Instant.MAX and near-max (a later time on Dec-31-9999) are accepted as open-ended sentinel values and
     * normalised to the canonical DB max (9999-12-31T12:00:00Z) before any logic runs.
     * A new record whose validTill is near-max therefore fully supersedes an existing future record
     * (Case G), leaving exactly one value at every point in time.
     */
    @Test
    public void nearMaxValidTillNormalizedToCanonicalMax() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();
        Instant t1 = referenceTimestamp;
        Instant t2 = t1.plus(2, ChronoUnit.DAYS);
        Instant nearMax = LocalDateTime.of(9999, Month.DECEMBER, 31, 23, 59, 59).toInstant(ZoneOffset.UTC);

        // existing written with Instant.MAX, normalised to canonical max on read
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE, t2, Instant.MAX), daoService);

        // new record uses near-max sentinel, also normalised → supersedes existing via Case G
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE + NEW, t1, nearMax), daoService);

        List<MyRecord> recordList = ((MyRecordDAO)daoService).getData().get(KEY);
        assertEquals(1, recordList.size());
        assertEquals("key / valuenew / " + t1 + " - 9999-12-31T12:00:00Z", recordList.get(0).toString());
    }


    /**
     * Verify return values: CREATE returns 1, Case A (no-op) returns 0, Case F returns 3
     */
    @Test
    public void writeReturnValue() {
        IDAOService<MyRecord> daoService = new MyRecordDAO();

        // First write: CREATE → 1
        int result = TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE, referenceTimestamp, Instant.MAX), daoService);
        assertEquals(1, result);

        // Identical record: Case A → 0
        result = TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE, referenceTimestamp, Instant.MAX), daoService);
        assertEquals(0, result);

        // Case F: insert within existing → 3 (terminate left + create right + update new)
        IDAOService<MyRecord> daoService2 = new MyRecordDAO();
        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE, referenceTimestamp, Instant.MAX), daoService2);
        result = TemporalityHandlerFactory.getInstance().getTemporalityHandler()
            .writeTemporalityRecord(new MyRecord(KEY, VALUE + NEW,
                                               referenceTimestamp.plus(1, ChronoUnit.DAYS),
                                               referenceTimestamp.plus(3, ChronoUnit.DAYS)), daoService2);
        assertEquals(3, result);
    }


    /**
     * A specific RuntimeException subtype thrown by search() must reach the caller with its original type intact,
     * not wrapped in a generic RuntimeException (regression for R-1 fix).
     */
    @Test
    public void searchExceptionTypeIsPreserved() {
        IDAOService<MyRecord> daoService = new MyRecordDAO() {
            /**
             * @see com.github.toolarium.temporality.handler.IDAOService#search(java.lang.Object)
             */
            @Override
            public synchronized List<MyRecord> search(MyRecord recordFilter) {
                throw new IllegalStateException("search failed with specific type");
            }
        };
        MyRecord record = new MyRecord(KEY, VALUE, referenceTimestamp, Instant.MAX);
        assertThrows(IllegalStateException.class, () ->
            TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(record, daoService));
    }


    /**
     * Factory always returns the same singleton instance
     */
    @Test
    public void factoryReturnsSameInstance() {
        TemporalityHandlerFactory instance1 = TemporalityHandlerFactory.getInstance();
        TemporalityHandlerFactory instance2 = TemporalityHandlerFactory.getInstance();
        assertSame(instance1, instance2);
    }


    /**
     * Create data entries
     *
     * @param daoService the dao service
     * @param size the size
     * @param from the from date
     * @param to the to date
     */
    private void createDataEntries(IDAOService<MyRecord> daoService, int size, Instant from, Instant to) {
        ITemporalityHandler h = TemporalityHandlerFactory.getInstance().getTemporalityHandler();

        for (int i = 1; i <= size; i++) {
            h.writeTemporalityRecord(new MyRecord(KEY + i, VALUE + i, from, to), daoService);
        }

        assertEquals(((MyRecordDAO)daoService).getData().size(), size);
    }




    /**
     * Records of another data key returned by a too loose DAO search must not be touched.
     */
    @Test
    public void entriesOfOtherDataKeyFromSearchAreIgnored() {
        Instant start = DateTimeFormatter.ISO_DATE_TIME.parse(NOW_DATE, Instant::from);
        MyRecord foreign = new MyRecord(4711L, "smtpHostBackup", "foreign", start, Instant.MAX);
        MyRecordDAO daoService = new MyRecordDAO() {
            /**
             * @see com.github.toolarium.temporality.handler.IDAOService#search(java.lang.Object)
             */
            @Override
            public synchronized List<MyRecord> search(MyRecord recordFilter) {
                List<MyRecord> result = new ArrayList<>();
                List<MyRecord> own = super.search(recordFilter);
                if (own != null) {
                    result.addAll(own);
                }
                result.add(foreign);
                return result;
            }
        };

        TemporalityHandlerFactory.getInstance().getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(SMTP_HOST, VAL_A, start, Instant.MAX), daoService);

        assertEquals(1, daoService.getNumberOfRecords());
        assertEquals(1, daoService.getCreated().size());
        assertEquals(0, daoService.getTerminated().size());
        assertEquals(0, daoService.getUpdated().size());
        assertEquals(Instant.MAX, foreign.getValidTill());
    }


    /**
     * A DAO which restricts the search to the relevant records (validTill not before the new validFrom) must lead to
     * the same stored data as a DAO which returns the whole history.
     */
    @Test
    public void rangedSearchStoresSameDataAsFullSearch() {
        Instant start = DateTimeFormatter.ISO_DATE_TIME.parse(NOW_DATE, Instant::from);
        java.util.Random random = new java.util.Random(4711);
        for (int run = 0; run < 200; run++) {
            MyRecordDAO fullDao = new MyRecordDAO();
            MyRecordDAO rangedDao = new MyRecordDAO() {
                /**
                 * @see com.github.toolarium.temporality.handler.IDAOService#search(java.lang.Object, java.time.Instant)
                 */
                @Override
                public synchronized List<MyRecord> search(MyRecord recordFilter, Instant validTillFrom) {
                    List<MyRecord> result = new ArrayList<>();
                    List<MyRecord> all = search(recordFilter);
                    if (all != null) {
                        for (MyRecord r : all) {
                            if (r.getValidTill() == null || !r.getValidTill().isBefore(validTillFrom)) {
                                result.add(r);
                            }
                        }
                    }
                    return result;
                }
            };

            int writes = 1 + random.nextInt(8);
            for (int i = 0; i < writes; i++) {
                Instant from = start.plus(random.nextInt(20), ChronoUnit.DAYS);
                Instant till = Instant.MAX;
                if (random.nextBoolean()) {
                    till = from.plus(1 + random.nextInt(10), ChronoUnit.DAYS);
                }
                String value = "v" + random.nextInt(3);
                TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(new MyRecord(SMTP_HOST, value, from, till), fullDao);
                TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(new MyRecord(SMTP_HOST, value, from, till), rangedDao);
            }

            assertEquals(sortedRecords(fullDao), sortedRecords(rangedDao));
        }
    }


    /**
     * Write a record after a stored record without validFrom and get the stored intervals.
     *
     * @param storedValidTill the validTill of the stored record
     * @param validFrom the validFrom of the new record
     * @param validTill the validTill of the new record
     * @return the stored intervals, ordered by their end
     */
    private static String writeAfterOpenStart(Instant storedValidTill, Instant validFrom, Instant validTill) {
        MyRecordDAO daoService = new MyRecordDAO();
        daoService.write(TemporalityActionType.CREATE, new MyRecord(KEY, VAL_A, null, storedValidTill));
        TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(new MyRecord(KEY, NEW, validFrom, validTill), daoService);

        List<MyRecord> records = new ArrayList<>(daoService.getData().get(KEY));
        records.sort(java.util.Comparator.comparing(MyRecord::getValidTill));
        List<String> result = new ArrayList<>();
        for (MyRecord r : records) {
            result.add(r.getValidFrom() + SEP + r.getValidTill());
        }
        return result.toString();
    }


    /**
     * Get the stored records of the smtp host key as sorted strings (without primary keys).
     *
     * @param dao the dao
     * @return the sorted records
     */
    private static List<String> sortedRecords(MyRecordDAO dao) {
        List<String> result = new ArrayList<>();
        List<MyRecord> records = dao.getData().get(SMTP_HOST);
        if (records != null) {
            for (MyRecord r : records) {
                result.add(r.toString());
            }
        }
        java.util.Collections.sort(result);
        return result;
    }


    /**
     * An existing entry which ends exactly where the new entry starts is kept unchanged and not written again.
     */
    @Test
    public void touchingPredecessorIsNotWrittenAgain() {
        Instant start = DateTimeFormatter.ISO_DATE_TIME.parse(NOW_DATE, Instant::from);
        Instant end   = start.plus(10, ChronoUnit.DAYS);
        MyRecordDAO daoService = new MyRecordDAO();
        daoService.write(TemporalityActionType.CREATE, new MyRecord(SMTP_HOST, VAL_A, start, end));

        int result = TemporalityHandlerFactory.getInstance().getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(SMTP_HOST, "b", end, Instant.MAX), daoService);

        assertEquals(1, result);
        assertEquals(0, daoService.getTerminated().size());
        assertEquals(2, daoService.getNumberOfRecords());
    }


    /**
     * The correctly spelled method writes a new record.
     */
    @Test
    public void writeTemporalityRecordWritesLikeDeprecatedMethod() {
        Instant start = DateTimeFormatter.ISO_DATE_TIME.parse(NOW_DATE, Instant::from);
        MyRecordDAO daoService = new MyRecordDAO();

        int result = TemporalityHandlerFactory.getInstance().getTemporalityHandler()
                .writeTemporalityRecord(new MyRecord(SMTP_HOST, VAL_A, start, Instant.MAX), daoService);

        assertEquals(1, result);
        assertEquals(1, daoService.getCreated().size());
        assertEquals(1, daoService.getNumberOfRecords());
    }


    /**
     * The deprecated, misspelled method still works and writes like the new one (backward compatibility).
     */
    @Test
    @SuppressWarnings("deprecation")
    public void deprecatedWriteTemporlityRecordStillWorks() {
        Instant start = DateTimeFormatter.ISO_DATE_TIME.parse(NOW_DATE, Instant::from);
        MyRecordDAO daoService = new MyRecordDAO();

        int result = TemporalityHandlerFactory.getInstance().getTemporalityHandler()
                .writeTemporlityRecord(new MyRecord(SMTP_HOST, VAL_A, start, Instant.MAX), daoService);

        assertEquals(1, result);
        assertEquals(1, daoService.getCreated().size());
        assertEquals(1, daoService.getNumberOfRecords());
    }


    /**
     * A record with the primary key of a stored record which it does not replace (Case D) is saved as a new record: the
     * DAO gets a copy without primary key, the stored record keeps its primary key and the record of the caller is
     * not modified.
     */
    @Test
    public void writeRecordWithPrimaryKeyOfOtherRecord() {
        MyRecordDAO daoService = new MyRecordDAO();
        Instant validFrom = referenceTimestamp;
        Instant validTill = validFrom.plus(10, ChronoUnit.DAYS);
        TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(new MyRecord(KEY, VAL_A, validFrom, validTill), daoService);
        Long primaryKey = daoService.getData().get(KEY).get(0).getPrimaryKey();

        MyRecord record = new MyRecord(primaryKey, KEY, NEW, validFrom.plus(5, ChronoUnit.DAYS), validTill.plus(5, ChronoUnit.DAYS));
        TemporalityHandlerFactory.getInstance().getTemporalityHandler().writeTemporalityRecord(record, daoService);
        assertEquals(primaryKey, record.getPrimaryKey());
        assertEquals(NEW, record.getValue());

        // written with action type UPDATE, because the data key has stored records
        MyRecord written = daoService.getUpdated().get(daoService.getUpdated().size() - 1);
        assertNull(written.getPrimaryKey());
        assertNotSame(record, written);

        List<MyRecord> recordList = daoService.getData().get(KEY);
        assertEquals(2, recordList.size());
        for (MyRecord stored : recordList) {
            if (primaryKey.equals(stored.getPrimaryKey())) {
                assertEquals(VAL_A, stored.getValue());
                assertEquals(validFrom.plus(5, ChronoUnit.DAYS), stored.getValidTill());
            } else {
                assertEquals(NEW, stored.getValue());
            }
        }
    }
}
