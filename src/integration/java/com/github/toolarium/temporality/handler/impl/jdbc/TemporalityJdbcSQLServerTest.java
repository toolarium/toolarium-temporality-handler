/*
 * TemporalityJdbcSQLServerTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.toolarium.temporality.handler.ITemporalityHandler;
import com.github.toolarium.temporality.handler.MyRecord;
import com.github.toolarium.temporality.handler.TemporalityActionType;
import com.github.toolarium.temporality.handler.jdbc.TemporalityDatabaseException;
import com.microsoft.sqlserver.jdbc.SQLServerConnection;
import com.microsoft.sqlserver.jdbc.SQLServerXADataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.XADataSource;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MSSQLServerContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;


/**
 * Runs the parity tests of the {@link TemporalityJdbcHandler} on SQL Server. The primary keys come from a sequence (an
 * identity column does not accept the given primary keys of the tests), the text columns compare case-sensitively.
 */
@Testcontainers
public class TemporalityJdbcSQLServerTest extends AbstractTemporalityJdbcParityTest {

    // the ports of the transaction coordinator, needed for distributed transactions
    @Container
    private static final MSSQLServerContainer<?> SQLSERVER = new MSSQLServerContainer<>("mcr.microsoft.com/mssql/server:2022-CU27-ubuntu-22.04").acceptLicense()
            .withEnv("MSSQL_RPC_PORT", "135").withEnv("MSSQL_DTC_TCP_PORT", "51000");


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#createConnection()
     */
    @Override
    protected Connection createConnection() throws SQLException {
        return DriverManager.getConnection(SQLSERVER.getJdbcUrl(), SQLSERVER.getUsername(), SQLSERVER.getPassword());
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#createXADataSource()
     */
    @Override
    protected XADataSource createXADataSource() throws SQLException {
        try (Connection connection = createConnection(); Statement statement = connection.createStatement()) {
            statement.execute("EXEC sp_sqljdbc_xa_install");
        }
        SQLServerXADataSource dataSource = new SQLServerXADataSource();
        dataSource.setURL(SQLSERVER.getJdbcUrl());
        dataSource.setUser(SQLSERVER.getUsername());
        dataSource.setPassword(SQLSERVER.getPassword());
        return dataSource;
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getBlockedSessionsQuery()
     */
    @Override
    protected String getBlockedSessionsQuery() {
        return "SELECT COUNT(*) FROM sys.dm_exec_requests WHERE blocking_session_id <> 0";
    }


    /**
     * SNAPSHOT isolation; REPEATABLE READ locks on SQL Server, so the data is never outdated. The tests run in the database
     * master, which always allows it.
     *
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getOutdatedIsolation(java.sql.Connection)
     */
    @Override
    protected int getOutdatedIsolation(Connection connection) throws SQLException {
        return SQLServerConnection.TRANSACTION_SNAPSHOT;
    }


    /**
     * A {@code VARCHAR} primary key is searched with its index: a write is not blocked by a locked row of another data key. With an
     * SQL collation, a plain comparison with the {@code NVARCHAR} texts of the driver reads the whole table and is blocked.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void textPrimaryKey() throws SQLException {
        final String tableName = "text_key_record";
        final Instant start = Instant.parse("2024-01-01T00:00:00Z");
        final MyRecordJdbcDAO dao = new MyRecordJdbcDAO(TestDataSource.newConnections(this::createConnection), tableName);
        try (Connection first = createConnection(); Connection second = createConnection(); Statement firstStatement = first.createStatement(); Statement secondStatement = second.createStatement()) {
            firstStatement.execute("DROP TABLE IF EXISTS " + tableName);
            firstStatement.execute("CREATE TABLE " + tableName + " (id VARCHAR(36) COLLATE " + getCollation() + " NOT NULL DEFAULT CONVERT(VARCHAR(36), NEWID()) PRIMARY KEY, data_key VARCHAR(100) COLLATE " + getCollation()
                                   + ", payload VARCHAR(100) COLLATE " + getCollation() + ", valid_from DATETIMEOFFSET(6) NOT NULL, valid_till DATETIMEOFFSET(6))");
            firstStatement.execute("INSERT INTO " + tableName + " (data_key, payload, valid_from) SELECT TOP 5000 CONCAT('other', ROW_NUMBER() OVER (ORDER BY a.object_id)), 'a', '2024-01-01T00:00:00Z'"
                                   + " FROM sys.all_objects a CROSS JOIN sys.all_objects b");
            firstStatement.execute("INSERT INTO " + tableName + " (id, data_key, payload, valid_from) VALUES ('known', 'known', 'a', '2024-01-01T00:00:00Z')");
            firstStatement.execute("CREATE INDEX " + tableName + "_idx ON " + tableName + " (data_key, valid_till)");
            TemporalityJdbcHandler handler = new TemporalityJdbcHandler(TestDataSource.newConnections(this::createConnection), () -> ITemporalityHandler.DEFAULT_MAX_VALID_TILL, Duration.ofSeconds(10));
            assertEquals(1, handler.writeTemporalityRecord(new MyRecord("key", "a", start, Instant.MAX), dao));

            first.setAutoCommit(false);
            // validTill is also part of the index of the data key, so each scan of the table or of this index is blocked
            assertEquals(1, firstStatement.executeUpdate("UPDATE " + tableName + " SET valid_till = '2030-01-01T00:00:00Z' WHERE data_key = 'other2500'"));

            // split (Case F), then delete all three records (Case G)
            assertEquals(3, handler.writeTemporalityRecord(new MyRecord("key", "b", start.plusSeconds(10), start.plusSeconds(20)), dao));
            assertEquals(4, handler.writeTemporalityRecord(new MyRecord("key", "c", start.minusSeconds(10), Instant.MAX), dao));

            secondStatement.execute("SET LOCK_TIMEOUT 3000");
            TemporalityJdbcColumns columns = TemporalityJdbcColumns.read(second, TemporalityJdbcMapping.of(MyRecord.class).withTableName(tableName), tableName, 0);
            SqlStatement update = new SqlStatement().append("UPDATE " + tableName + " SET payload = 'c' WHERE ");
            columns.appendPrimaryKeyEquals(update, "id", "known");
            try (PreparedStatement statement = update.prepare(second, 0)) {
                assertEquals(1, statement.executeUpdate());
            }
            if (getCollation().startsWith("SQL_")) {
                try (PreparedStatement statement = new SqlStatement().append("UPDATE " + tableName + " SET payload = 'd' WHERE id = ").param("known").prepare(second, 0)) {
                    assertEquals(1222, assertThrows(SQLException.class, statement::executeUpdate).getErrorCode());
                }
            }
            first.rollback();
        }
    }


    /**
     * With XACT_ABORT ON, another write inserts the lock row of the same new data key just before this write does: the
     * transaction goes on, in auto-commit mode and in a transaction of the caller, and the setting is kept.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void firstWriteWithXactAbort() throws SQLException {
        final Instant start = Instant.parse("2024-01-01T00:00:00Z");
        final TestDataSource otherDataSource = TestDataSource.newConnections(this::createConnection);
        final TemporalityJdbcHandler other = new TemporalityJdbcHandler(otherDataSource, () -> ITemporalityHandler.DEFAULT_MAX_VALID_TILL);
        for (boolean autoCommit : new boolean[] {true, false}) {
            final String key = "xact" + autoCommit;
            try (Connection own = createConnection(); Statement statement = own.createStatement()) {
                statement.execute("SET XACT_ABORT ON");
                own.setAutoCommit(autoCommit);
                final AtomicInteger inserts = new AtomicInteger();
                Connection intercepted = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                    if ("prepareStatement".equals(method.getName()) && String.valueOf(args[0]).contains("INSERT INTO temporality_lock") && inserts.incrementAndGet() == 1) {
                        other.writeTemporalityRecord(new MyRecord(key, "a", start, Instant.MAX), new MyRecordJdbcDAO(otherDataSource, null));
                    }
                    try {
                        return method.invoke(own, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
                TestDataSource dataSource = TestDataSource.shared(intercepted);
                TemporalityJdbcHandler handler = new TemporalityJdbcHandler(dataSource, () -> ITemporalityHandler.DEFAULT_MAX_VALID_TILL);
                assertEquals(2, handler.writeTemporalityRecord(new MyRecord(key, "b", start.plusSeconds(10), Instant.MAX), new MyRecordJdbcDAO(dataSource, null)));
                assertEquals(1, inserts.get());
                try (ResultSet resultSet = statement.executeQuery("SELECT @@OPTIONS & 16384")) {
                    assertTrue(resultSet.next());
                    assertEquals(16384, resultSet.getInt(1));
                }
                if (!autoCommit) {
                    own.commit();
                }
            }
            assertEquals(2, new MyRecordJdbcDAO(otherDataSource, null).search(new MyRecord(key, null, start, Instant.MAX)).size());
        }
    }


    /**
     * With XACT_ABORT ON, a duplicate primary key ends the transaction of the caller: the DAO reports it, so the lost earlier change
     * of the caller is not hidden.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void duplicateKeyWithXactAbort() throws SQLException {
        final Instant start = Instant.parse("2024-01-01T00:00:00Z");
        final MyRecordJdbcDAO other = new MyRecordJdbcDAO(TestDataSource.newConnections(this::createConnection), null);
        try (Connection own = createConnection(); Statement statement = own.createStatement()) {
            statement.execute("SET XACT_ABORT ON");
            own.setAutoCommit(false);
            new MyRecordJdbcDAO(TestDataSource.shared(own), null).write(TemporalityActionType.CREATE, new MyRecord(700L, "earlier", "a", start, Instant.MAX));
            Connection before = beforeInsert(own, "my_record", () -> other.write(TemporalityActionType.CREATE, new MyRecord(701L, "later", "a", start, Instant.MAX)));
            MyRecordJdbcDAO dao = new MyRecordJdbcDAO(TestDataSource.shared(before), null);
            assertThrows(TemporalityDatabaseException.class, () -> dao.write(TemporalityActionType.CREATE, new MyRecord(701L, "later", "b", start, Instant.MAX)));
            own.rollback();
        }
        assertEquals("a", other.search(new MyRecord("later", null, start, Instant.MAX)).get(0).getValue());
    }


    /**
     * A changed text in an {@code NVARCHAR} or {@code NCHAR} column is written, although the collation treats both texts as equal: full-width and
     * normal characters, or two emojis.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void changedUnicodeText() throws SQLException {
        final String tableName = "unicode_record";
        final Instant start = Instant.parse("2024-01-01T00:00:00Z");
        final String[][] changes = {{"A", Character.toString(0xff21)}, {Character.toString(0x30ab), Character.toString(0xff76)}, {Character.toString(0x1f600), Character.toString(0x1f601)},
                                    {"m2", "m" + Character.toString(0xb2)}};
        List<String> lost = new ArrayList<>();
        for (String type : new String[] {"NVARCHAR(100)", "NCHAR(10)", "NTEXT"}) {
            try (Connection own = createConnection(); Statement statement = own.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS " + tableName);
                statement.execute("CREATE TABLE " + tableName + " (id BIGINT IDENTITY PRIMARY KEY, data_key NVARCHAR(100) COLLATE " + getCollation() + ", payload " + type + " COLLATE " + getCollation()
                                  + ", valid_from DATETIMEOFFSET(6) NOT NULL, valid_till DATETIMEOFFSET(6))");
            }
            TestDataSource dataSource = TestDataSource.newConnections(this::createConnection);
            MyRecordJdbcDAO dao = new MyRecordJdbcDAO(dataSource, tableName);
            TemporalityJdbcHandler handler = new TemporalityJdbcHandler(dataSource, () -> ITemporalityHandler.DEFAULT_MAX_VALID_TILL);
            for (int i = 0; i < changes.length; i++) {
                final String key = "key" + i;
                assertEquals(1, handler.writeTemporalityRecord(new MyRecord(key, changes[i][0], start, Instant.MAX), dao));
                if (handler.writeTemporalityRecord(new MyRecord(key, changes[i][1], start, Instant.MAX), dao) != 1) {
                    lost.add(type + " change " + i);
                }
                assertEquals(0, handler.writeTemporalityRecord(new MyRecord(key, changes[i][1], start, Instant.MAX), dao));
            }
        }
        assertEquals(new ArrayList<>(), lost);
    }


    /**
     * Get the collation of the text columns.
     *
     * @return the collation
     */
    protected String getCollation() {
        return "Latin1_General_CS_AS";
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getCreateTableStatements(java.lang.String, java.lang.String)
     */
    @Override
    protected List<String> getCreateTableStatements(String tableName, String payloadColumns) {
        return Arrays.asList("CREATE SEQUENCE " + tableName + "_seq AS BIGINT START WITH 1",
                             "CREATE TABLE " + tableName + " (id BIGINT NOT NULL DEFAULT (NEXT VALUE FOR " + tableName + "_seq) PRIMARY KEY, "
                             + "data_key VARCHAR(100) COLLATE " + getCollation() + ", " + payloadColumns + ", "
                             + "valid_from DATETIMEOFFSET(6) NOT NULL, valid_till DATETIMEOFFSET(6))");
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getDropTableStatements(java.lang.String)
     */
    @Override
    protected List<String> getDropTableStatements(String tableName) {
        return Arrays.asList("DROP TABLE " + tableName, "DROP SEQUENCE " + tableName + "_seq");
    }


    /**
     * @see com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest#getColumnType(com.github.toolarium.temporality.handler.impl.jdbc.AbstractTemporalityJdbcParityTest.ColumnType)
     */
    @Override
    protected String getColumnType(ColumnType columnType) {
        switch (columnType) {
            case TEXT:
                return "VARCHAR(100) COLLATE " + getCollation();
            case CLOB:
                return "TEXT COLLATE " + getCollation();
            case BLOB:
                return "IMAGE";
            case CHAR:
                return "CHAR(5) COLLATE " + getCollation();
            case FLOAT:
                return "FLOAT";
            default:
                return super.getColumnType(columnType);
        }
    }
}
