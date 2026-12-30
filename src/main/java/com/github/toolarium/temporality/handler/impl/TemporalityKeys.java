/*
 * TemporalityKeys.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;


/**
 * Compares primary keys and data keys by their value, like a database does. {@link Object#equals(Object)} is not enough: two
 * arrays with the same content are not equal, neither are 1.0 and 1.00 or the same time with another offset.
 */
public final class TemporalityKeys {

    /**
     * Constructor
     */
    private TemporalityKeys() {
        // utility class
    }


    /**
     * Tells whether two keys have the same value.
     *
     * @param first the first key, may be null
     * @param second the second key, may be null
     * @return true if both have the same value, or both are null
     */
    public static boolean isSame(Object first, Object second) {
        return Objects.deepEquals(toComparable(first), toComparable(second));
    }


    /**
     * Tells whether two keys are texts which differ at most in their trailing spaces, e.g. because a database column of fixed
     * length added them.
     *
     * @param first the first key, may be null
     * @param second the second key, may be null
     * @return true if both are the same text without trailing spaces
     */
    public static boolean isSameFixedText(Object first, Object second) {
        return first instanceof String && second instanceof String && trimTrailing((String) first).equals(trimTrailing((String) second));
    }


    /**
     * Convert a key into an object whose {@link Object#equals(Object)} and {@link Object#hashCode()} depend only on the value,
     * e.g. to put it into a set. The key must not be changed as long as the result is used.
     *
     * @param key the key, may be null
     * @return the object, null if the key is null
     */
    public static Object toComparable(Object key) {
        if (key instanceof byte[]) {
            return ByteBuffer.wrap((byte[]) key);
        }
        if (key != null && key.getClass().isArray()) {
            List<Object> elements = new ArrayList<>();
            for (int i = 0; i < Array.getLength(key); i++) {
                elements.add(toComparable(Array.get(key, i)));
            }
            return elements;
        }
        if (key instanceof BigDecimal) {
            return ((BigDecimal) key).stripTrailingZeros();
        }
        if (key instanceof OffsetDateTime) {
            return ((OffsetDateTime) key).toInstant();
        }
        return key;
    }


    /**
     * Remove the trailing spaces of a text.
     *
     * @param text the text
     * @return the text without trailing spaces
     * @throws IllegalArgumentException if text is null
     */
    public static String trimTrailing(String text) {
        if (text == null) {
            throw new IllegalArgumentException("text must not be null");
        }
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == ' ') {
            end--;
        }
        return text.substring(0, end);
    }
}
