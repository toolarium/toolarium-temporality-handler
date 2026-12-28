/*
 * TemporalityActionType.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler;


/**
 * Defines the temporality action types.
 */
public enum TemporalityActionType {
    /** A new record without primary key: the new record if the search found no stored record to consider, or the rest of a split or trimmed record. */
    CREATE,

    /**
     * The new record if there are stored records to consider: insert it if it has no primary key, otherwise replace the stored
     * record. The normalizer uses it for a stored record whose validTill is set to the maximum.
     */
    UPDATE,

    /** A stored record changes: its validity is shortened, or it is replaced by the new record with the same validFrom. */
    TERMINATE;
}
