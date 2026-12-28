/*
 * MyUnlockedRecord.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import com.github.toolarium.temporality.handler.MyRecord;
import com.github.toolarium.temporality.handler.jdbc.TemporalityTable;
import java.time.Instant;


/**
 * A record of the same table as {@link MyRecord}, but without a lock table.
 */
@TemporalityTable("my_record")
public class MyUnlockedRecord extends MyRecord {

    /**
     * Constructor
     *
     * @param key the data key
     * @param value the value
     * @param validFrom the valid from
     * @param validTill the valid till
     */
    public MyUnlockedRecord(String key, String value, Instant validFrom, Instant validTill) {
        super(key, value, validFrom, validTill);
    }
}
