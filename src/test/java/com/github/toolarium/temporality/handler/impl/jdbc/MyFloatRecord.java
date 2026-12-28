/*
 * MyFloatRecord.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import com.github.toolarium.temporality.handler.MyRecord;
import com.github.toolarium.temporality.handler.jdbc.TemporalityTable;
import java.time.Instant;


/**
 * A record whose payload column is a floating point column, which the JDBC temporality handler rejects.
 */
@TemporalityTable("float_record")
public class MyFloatRecord extends MyRecord {

    /**
     * Constructor
     *
     * @param key the data key
     * @param value the value
     * @param validFrom the valid from
     * @param validTill the valid till
     */
    public MyFloatRecord(String key, String value, Instant validFrom, Instant validTill) {
        super(key, value, validFrom, validTill);
    }
}
