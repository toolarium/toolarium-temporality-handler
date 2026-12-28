/*
 * MyLobRecord.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import com.github.toolarium.temporality.handler.ITemporalityRecord;
import com.github.toolarium.temporality.handler.jdbc.TemporalityColumn;
import com.github.toolarium.temporality.handler.jdbc.TemporalityTable;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;


/**
 * A record with a large text ({@code CLOB}), large binary ({@code BLOB}) and fixed length text ({@code CHAR}) payload.
 * The equals method compares the binary content and ignores trailing spaces of the fixed length text, like the database.
 */
@TemporalityTable("lob_record")
public class MyLobRecord implements ITemporalityRecord<MyLobRecord, Long, String>, Cloneable {
    private Long primaryKey;
    private String key;
    @TemporalityColumn("payload_text")
    private String text;
    @TemporalityColumn("payload_data")
    private byte[] data;
    @TemporalityColumn("payload_code")
    private String code;
    private Instant validFrom;
    private Instant validTill;


    /**
     * Constructor
     *
     * @param primaryKey the primary key
     * @param key the data key
     * @param text the large text
     * @param data the large binary
     * @param code the fixed length text
     * @param validFrom the valid from
     * @param validTill the valid till
     */
    public MyLobRecord(Long primaryKey, String key, String text, byte[] data, String code, Instant validFrom, Instant validTill) {
        this.primaryKey = primaryKey;
        this.key = key;
        this.text = text;
        this.data = data;
        this.code = code;
        this.validFrom = validFrom;
        this.validTill = validTill;
    }


    /**
     * @see com.github.toolarium.temporality.handler.ITemporalityRecord#getPrimaryKey()
     */
    @Override
    public Long getPrimaryKey() {
        return primaryKey;
    }


    /**
     * @see com.github.toolarium.temporality.handler.ITemporalityRecord#setPrimaryKey(java.lang.Object)
     */
    @Override
    public void setPrimaryKey(Long primaryKey) {
        this.primaryKey = primaryKey;
    }


    /**
     * @see com.github.toolarium.temporality.handler.ITemporalityRecord#getDataKey()
     */
    @Override
    public String getDataKey() {
        return key;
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
     * Get the large text.
     *
     * @return the large text
     */
    public String getText() {
        return text;
    }


    /**
     * Get the large binary.
     *
     * @return the large binary
     */
    public byte[] getData() {
        return data;
    }


    /**
     * Get the fixed length text.
     *
     * @return the fixed length text
     */
    public String getCode() {
        return code;
    }


    /**
     * @see java.lang.Object#hashCode()
     */
    @Override
    public int hashCode() {
        return Objects.hash(key, primaryKey, validFrom, validTill, text, Arrays.hashCode(data), trim(code));
    }


    /**
     * @see java.lang.Object#equals(java.lang.Object)
     */
    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (obj == null || getClass() != obj.getClass()) {
            return false;
        }
        MyLobRecord other = (MyLobRecord) obj;
        return Objects.equals(key, other.key) && Objects.equals(primaryKey, other.primaryKey) && Objects.equals(validFrom, other.validFrom)
               && Objects.equals(validTill, other.validTill) && Objects.equals(text, other.text) && Arrays.equals(data, other.data)
               && Objects.equals(trim(code), trim(other.code));
    }


    /**
     * @see java.lang.Object#clone()
     */
    @Override
    public MyLobRecord clone() {
        try {
            return (MyLobRecord) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }


    /**
     * @see java.lang.Object#toString()
     */
    @Override
    public String toString() {
        int textLength = 0;
        if (text != null) {
            textLength = text.length();
        }
        int dataLength = 0;
        if (data != null) {
            dataLength = data.length;
        }
        return "MyLobRecord [primaryKey=" + primaryKey + ", key=" + key + ", text=" + textLength + " characters, data=" + dataLength + " bytes, code=" + code
               + ", validFrom=" + validFrom + ", validTill=" + validTill + "]";
    }


    /**
     * Remove the trailing spaces.
     *
     * @param value the value, may be null
     * @return the value without trailing spaces, null if the value is null
     */
    private static String trim(String value) {
        if (value == null) {
            return null;
        }
        return value.replaceAll("\\s+$", "");
    }
}
