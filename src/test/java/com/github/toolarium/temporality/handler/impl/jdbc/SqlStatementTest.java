/*
 * SqlStatementTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.toolarium.temporality.handler.TemporalityActionType;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;


/**
 * Test of {@link SqlStatement}.
 */
public class SqlStatementTest {

    /**
     * An enum or an instant is rejected with its type, as single parameter, in a list and as large object.
     */
    @Test
    public void unsupportedTypes() {
        SqlStatement statement = new SqlStatement();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> statement.param(TemporalityActionType.CREATE));
        assertTrue(e.getMessage().contains(TemporalityActionType.class.getName()), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> statement.param(Instant.EPOCH));
        assertThrows(IllegalArgumentException.class, () -> statement.params(Collections.singletonList(Instant.EPOCH)));
        assertThrows(IllegalArgumentException.class, () -> SqlStatement.largeObject(TemporalityActionType.CREATE));
    }


    /**
     * Other types and null are accepted.
     */
    @Test
    public void supportedTypes() {
        SqlStatement statement = new SqlStatement().params(Arrays.asList("a", 1L, null, new byte[] {1}, OffsetDateTime.now()));
        assertEquals("?, ?, ?, ?, ?", statement.getSql());
    }
}
