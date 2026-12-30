/*
 * TemporalityJdbcDialectTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.toolarium.temporality.handler.MyRecord;
import com.github.toolarium.temporality.handler.TemporalityHandlerFactory;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;


/**
 * Test of {@link TemporalityJdbcDialect}.
 */
public class TemporalityJdbcDialectTest {

    /**
     * Conflicts, timeouts and lost connections are temporary.
     */
    @Test
    public void temporaryErrors() {
        assertTrue(TemporalityJdbcDialect.isTemporary(TemporalityJdbcDialect.POSTGRESQL, new SQLException("shutdown", "57P01")));
        assertTrue(TemporalityJdbcDialect.isTemporary(TemporalityJdbcDialect.POSTGRESQL, new SQLException("deadlock", "40P01")));
        assertTrue(TemporalityJdbcDialect.isTemporary(TemporalityJdbcDialect.ORACLE, new SQLException("distributed lock timeout", "42000", 2049)));
        assertTrue(TemporalityJdbcDialect.isTemporary(TemporalityJdbcDialect.SQL_SERVER, new SQLException("lock timeout", "S0001", 1222)));
        assertTrue(TemporalityJdbcDialect.isTemporary(null, new SQLException("connection lost", "08006")));
        assertTrue(TemporalityJdbcDialect.isTemporary(null, new SQLException("starting up", "57P03")));
    }


    /**
     * An overloaded database is temporary, also if the dialect is not known because there was no connection.
     */
    @Test
    public void overloadedDatabase() {
        for (TemporalityJdbcDialect dialect : new TemporalityJdbcDialect[] {null, TemporalityJdbcDialect.POSTGRESQL}) {
            assertTrue(TemporalityJdbcDialect.isTemporary(dialect, new SQLException("too many connections", "53300")));
            assertFalse(TemporalityJdbcDialect.isTemporary(dialect, new SQLException("disk full", "53100")));
        }
        for (TemporalityJdbcDialect dialect : new TemporalityJdbcDialect[] {null, TemporalityJdbcDialect.MYSQL}) {
            assertTrue(TemporalityJdbcDialect.isTemporary(dialect, new SQLException("max_user_connections", "42000", 1203)));
            assertFalse(TemporalityJdbcDialect.isTemporary(dialect, new SQLException("syntax", "42000", 1064)));
        }
        for (TemporalityJdbcDialect dialect : new TemporalityJdbcDialect[] {null, TemporalityJdbcDialect.ORACLE}) {
            assertTrue(TemporalityJdbcDialect.isTemporary(dialect, new SQLException("ORA-00018: maximum number of sessions exceeded", "99999", 18)));
            assertFalse(TemporalityJdbcDialect.isTemporary(dialect, new SQLException("ORA-40501: other", "99999", 40501)));
        }
        for (TemporalityJdbcDialect dialect : new TemporalityJdbcDialect[] {null, TemporalityJdbcDialect.SQL_SERVER}) {
            assertTrue(TemporalityJdbcDialect.isTemporary(dialect, new SQLException("service is busy", "S0001", 40501)));
        }
        // no memory, e.g. for locks
        assertTrue(TemporalityJdbcDialect.isTemporary(TemporalityJdbcDialect.POSTGRESQL, new SQLException("out of shared memory", "53200")));
        assertTrue(TemporalityJdbcDialect.isTemporary(TemporalityJdbcDialect.MYSQL, new SQLException("lock table full", "HY000", 1206)));
        assertFalse(TemporalityJdbcDialect.isTemporary(TemporalityJdbcDialect.SQL_SERVER, new SQLException("other", "S0001", 1206)));
        for (int code : new int[] {701, 1204, 8645, 8651}) {
            assertTrue(TemporalityJdbcDialect.isTemporary(TemporalityJdbcDialect.SQL_SERVER, new SQLException("no memory", "S0001", code)));
            assertFalse(TemporalityJdbcDialect.isTemporary(TemporalityJdbcDialect.MYSQL, new SQLException("other", "HY000", code)));
        }
        assertTrue(TemporalityJdbcDialect.isTemporary(TemporalityJdbcDialect.STANDARD, new SQLException("connection broken", "90067", 90067)));
        assertFalse(TemporalityJdbcDialect.isTemporary(TemporalityJdbcDialect.STANDARD, new SQLException("other", "HY000", 40501)));
    }


    /**
     * A database which is not supported is rejected by the handler and the DAO, and the connection is closed.
     */
    @Test
    public void unsupportedDatabase() {
        for (String productName : new String[] {"DB2/LINUXX8664", null}) {
            List<String> calls = Collections.synchronizedList(new ArrayList<>());
            DatabaseMetaData metaData = (DatabaseMetaData) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DatabaseMetaData.class}, (proxy, method, args) -> productName);
            Connection connection = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                calls.add(method.getName());
                if ("getMetaData".equals(method.getName())) {
                    return metaData;
                }
                return null;
            });
            TestDataSource dataSource = TestDataSource.newConnections(() -> connection);
            final MyRecordJdbcDAO dao = new MyRecordJdbcDAO(dataSource, null);
            final MyRecord filter = new MyRecord("key", null, null, null);
            for (Executable call : List.<Executable>of(() -> TemporalityHandlerFactory.getInstance().getTemporalityJdbcHandler(dataSource), () -> dao.search(filter))) {
                calls.clear();
                IllegalStateException e = assertThrows(IllegalStateException.class, call);
                assertTrue(e.getMessage().startsWith("The database " + productName + " is not supported"), e.getMessage());
                assertEquals(List.of("getMetaData", "close"), calls);
            }
        }
    }


    /**
     * On MySQL and MariaDB a name with # is rejected, because it starts a comment there.
     */
    @Test
    public void namesWithHash() {
        assertThrows(IllegalArgumentException.class, () -> TemporalityJdbcDialect.MYSQL.checkName("my#record"));
        assertDoesNotThrow(() -> TemporalityJdbcDialect.MYSQL.checkName("my_record"));
        assertDoesNotThrow(() -> TemporalityJdbcDialect.ORACLE.checkName("my#record"));
    }


    /**
     * Null parameters are rejected.
     */
    @Test
    public void nullParameters() {
        assertNullRejected("connection", () -> TemporalityJdbcDialect.detect(null));
        assertNullRejected("preparedStatement", () -> TemporalityJdbcDialect.ORACLE.queryRecords(null));
        assertNullRejected("recordClass", () -> TemporalityJdbcMapping.of(null));
        assertNullRejected("instant", () -> TemporalityJdbcMapping.limit(null));
        assertNullRejected("mapping", () -> TemporalityJdbcColumns.read(null, null, null, 0));
        SqlStatement statement = new SqlStatement();
        assertNullRejected("text", () -> statement.append(null));
        assertNullRejected("values", () -> statement.params(null));
        assertNullRejected("preparedStatement", () -> statement.bind(null));
        assertNullRejected("connection", () -> statement.prepare(null, 0));
    }


    /**
     * Assert that a null parameter is rejected.
     *
     * @param name the name of the parameter
     * @param call the call with the null parameter
     */
    private static void assertNullRejected(String name, Executable call) {
        assertEquals(name + " must not be null", assertThrows(IllegalArgumentException.class, call).getMessage());
    }


    /**
     * Only on Oracle a fetch size is set: some other drivers would read the result in another way.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void fetchSize() throws SQLException {
        List<String> calls = new ArrayList<>();
        PreparedStatement preparedStatement = (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
            calls.add(method.getName());
            return null;
        });
        for (TemporalityJdbcDialect dialect : TemporalityJdbcDialect.values()) {
            calls.clear();
            dialect.queryRecords(preparedStatement);
            if (TemporalityJdbcDialect.ORACLE.equals(dialect)) {
                assertEquals(List.of("setFetchSize", "executeQuery"), calls);
            } else {
                assertEquals(List.of("executeQuery"), calls);
            }
        }
    }


    /**
     * Only a lost connection leaves open whether the last statement was executed.
     */
    @Test
    public void lostConnection() {
        assertTrue(TemporalityJdbcDialect.isConnectionLost(new SQLException("connection lost", "08006")));
        assertTrue(TemporalityJdbcDialect.isConnectionLost(new SQLException("connection broken", "90067", 90067)));
        assertTrue(TemporalityJdbcDialect.isConnectionLost(new SQLException("error processing the request", "S0001", 40197)));
        assertFalse(TemporalityJdbcDialect.isConnectionLost(new SQLException("deadlock", "40P01")));
        assertFalse(TemporalityJdbcDialect.isConnectionLost(new SQLException("no state")));
        assertThrows(IllegalArgumentException.class, () -> TemporalityJdbcDialect.isConnectionLost(null));
    }


    /**
     * The validity is sent in UTC; on MySQL and MariaDB without time zone, so the driver does not convert it.
     */
    @Test
    public void timestamps() {
        final Instant instant = Instant.parse("2025-10-26T01:30:00Z");
        assertEquals(LocalDateTime.parse("2025-10-26T01:30:00"), TemporalityJdbcDialect.MYSQL.toJdbcTimestamp(instant));
        assertEquals(OffsetDateTime.parse("2025-10-26T01:30:00Z"), TemporalityJdbcDialect.POSTGRESQL.toJdbcTimestamp(instant));
        assertThrows(IllegalArgumentException.class, () -> TemporalityJdbcDialect.MYSQL.toJdbcTimestamp(null));
        assertThrows(IllegalArgumentException.class, () -> TemporalityJdbcDialect.MYSQL.readTimestamp(null, 1));
    }


    /**
     * Other errors are not temporary; the error must not be null.
     */
    @Test
    public void permanentErrors() {
        assertFalse(TemporalityJdbcDialect.isTemporary(TemporalityJdbcDialect.POSTGRESQL, new SQLException("no such table", "42P01")));
        assertFalse(TemporalityJdbcDialect.isTemporary(TemporalityJdbcDialect.MYSQL, new SQLException("no state")));
        assertFalse(TemporalityJdbcDialect.isTemporary(null, new SQLException("no such table", "42P01")));
        assertThrows(IllegalArgumentException.class, () -> TemporalityJdbcDialect.isTemporary(null, null));
    }
}
