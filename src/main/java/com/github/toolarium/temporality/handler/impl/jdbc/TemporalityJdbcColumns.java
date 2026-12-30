/*
 * TemporalityJdbcColumns.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import com.github.toolarium.temporality.handler.impl.TemporalityKeys;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;


/**
 * The data key and payload columns of a table with their database types: decides per column how a value is bound and how it is
 * compared with a stored value, so the database decides like {@link Object#equals(Object)} of the record. Internal: used
 * by the JDBC temporality handler and {@link com.github.toolarium.temporality.handler.jdbc.AbstractJdbcDaoService}.
 *
 * <table>
 * <caption>Comparison per column type</caption>
 * <tr><th>Column type</th><th>Comparison</th></tr>
 * <tr><td>{@code CHAR}, {@code NCHAR}</td><td>{@code RTRIM(column) = RTRIM(?)}: trailing spaces are ignored</td></tr>
 * <tr><td>{@code CLOB}, {@code NCLOB}, {@code BLOB} on Oracle</td><td>{@code DBMS_LOB.COMPARE(column, ?) = 0}</td></tr>
 * <tr><td>any text on SQL Server</td><td>{@code CAST(column AS NVARCHAR(MAX)) = ?} in a binary collation; {@code CHAR} and {@code NCHAR} without trailing spaces</td></tr>
 * <tr><td>{@code BINARY(n)} on MySQL, MariaDB and H2</td><td>{@code column = ?}, the value is filled up with zeros</td></tr>
 * <tr><td>{@code IMAGE} on SQL Server</td><td>{@code CAST(column AS VARBINARY(MAX)) = ?}</td></tr>
 * <tr><td>floating point, {@code JSON}, {@code XML}</td><td>rejected: the database can not compare them exactly</td></tr>
 * <tr><td>any other type</td><td>{@code column = ?}</td></tr>
 * </table>
 *
 * <p>SQL Server, MySQL and MariaDB ignore trailing spaces in {@code column = ?}, SQL Server also trailing zeros of binaries.
 * There the length of a text or binary of variable length is compared, too.</p>
 */
public final class TemporalityJdbcColumns {
    private static final String BINARY_COLLATION = "Latin1_General_BIN2";
    private static final String BINARY_TYPE = "BINARY";
    private static final int NANOS_PER_MICRO = 1000;
    private static final long MAX_AGE_NANOS = TimeUnit.MINUTES.toNanos(10);
    private final String tableName;
    private final TemporalityJdbcDialect dialect;
    private final List<String> columnNames;
    private final List<String> typeNames;
    private final List<Integer> types;
    private final List<Comparison> comparisons;
    private final List<Boolean> largeObjects;
    private final List<Integer> binaryLengths;
    private int dataKeyBinaryLength;
    private final long readNanos = System.nanoTime();
    private String dataKeyCollation;
    private String primaryKeyCollation;
    private String fixedDataKeyType;


    /**
     * How a column is compared.
     */
    private enum Comparison {
        /**
         * {@code column = ?}
         */
        EQUALS,

        /**
         * {@code RTRIM(column) = RTRIM(?)}
         */
        TRIMMED,

        /**
         * {@code DBMS_LOB.COMPARE(column, ?) = 0}
         */
        LOB_COMPARE,

        /**
         * SQL Server: a text is compared in a binary collation. Others treat different characters as equal, e.g. two emojis.
         */
        EXACT_TEXT,

        /**
         * Like {@link #EXACT_TEXT}, but without trailing spaces.
         */
        EXACT_TRIMMED,

        /**
         * {@code CAST(column AS VARBINARY(MAX)) = ?}
         */
        CAST_VARBINARY,

        /** Can not be compared exactly. */
        REJECTED;
    }


    /**
     * Constructor
     *
     * @param tableName the table name
     * @param dialect the dialect
     */
    private TemporalityJdbcColumns(String tableName, TemporalityJdbcDialect dialect) {
        this.tableName = tableName;
        this.dialect = dialect;
        this.columnNames = new ArrayList<>();
        this.typeNames = new ArrayList<>();
        this.types = new ArrayList<>();
        this.comparisons = new ArrayList<>();
        this.largeObjects = new ArrayList<>();
        this.binaryLengths = new ArrayList<>();
    }


    /**
     * Read the types of the data key and payload columns of a table, and check the types of its validity columns.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param tableName the table name
     * @param queryTimeoutSeconds the query timeout in seconds, 0 for no timeout
     * @return the columns
     * @throws SQLException in case of an error
     * @throws IllegalArgumentException if connection, mapping or tableName is null, or the database does not accept a name
     * @throws IllegalStateException if the database is not supported, or a validity column has a type which does not store an exact point in time
     */
    public static TemporalityJdbcColumns read(Connection connection, TemporalityJdbcMapping mapping, String tableName, int queryTimeoutSeconds) throws SQLException {
        checkNotNull("mapping", mapping);
        checkNotNull("tableName", tableName);
        final TemporalityJdbcDialect dialect = TemporalityJdbcDialect.detect(connection);
        dialect.checkName(tableName);
        mapping.getTableKey().forEach(dialect::checkName);
        TemporalityJdbcColumns result = new TemporalityJdbcColumns(tableName, dialect);
        final List<String> payloadColumns = mapping.getPayloadColumns();
        final String dataKeyColumn = mapping.getDataKeyColumns().get(0);

        // the data key first, then the payload columns, the primary key and the validity columns
        List<String> columns = new ArrayList<>();
        columns.add(dataKeyColumn);
        columns.addAll(payloadColumns);
        columns.add(mapping.getPrimaryKeyColumn());
        final int primaryKeyIndex = columns.size();
        columns.add(mapping.getValidFromColumn());
        columns.add(mapping.getValidTillColumn());
        SqlStatement statement = new SqlStatement().append("SELECT ").append(String.join(", ", columns)).append(" FROM ").append(tableName).append(" WHERE 1 = 0");
        boolean singleByteDataKey;
        boolean singleBytePrimaryKey;
        try (PreparedStatement preparedStatement = statement.prepare(connection, queryTimeoutSeconds); ResultSet resultSet = preparedStatement.executeQuery()) {
            ResultSetMetaData metaData = resultSet.getMetaData();
            for (int i = primaryKeyIndex + 1; i <= columns.size(); i++) {
                dialect.checkValidityColumn(tableName, columns.get(i - 1), metaData.getColumnType(i), metaData.getColumnTypeName(i));
            }
            final String dataKeyTypeName = String.valueOf(metaData.getColumnTypeName(1)).toUpperCase(Locale.ROOT);
            if (isFixedText(metaData.getColumnType(1), dataKeyTypeName)) {
                result.fixedDataKeyType = getFixedType(dialect, metaData.getColumnType(1), dataKeyTypeName, metaData.getPrecision(1));
            }
            result.dataKeyBinaryLength = getBinaryLength(dialect, dataKeyTypeName, metaData.getPrecision(1));
            singleByteDataKey = isSingleByteText(dataKeyTypeName);
            singleBytePrimaryKey = isSingleByteText(String.valueOf(metaData.getColumnTypeName(primaryKeyIndex)).toUpperCase(Locale.ROOT));
            for (int i = 0; i < payloadColumns.size(); i++) {
                int type = metaData.getColumnType(i + 2);
                String typeName = String.valueOf(metaData.getColumnTypeName(i + 2));
                result.columnNames.add(payloadColumns.get(i));
                result.typeNames.add(typeName);
                result.types.add(type);
                result.comparisons.add(toComparison(dialect, type, typeName.toUpperCase(Locale.ROOT)));
                result.binaryLengths.add(getBinaryLength(dialect, typeName, metaData.getPrecision(i + 2)));
                result.largeObjects.add(type == Types.CLOB || type == Types.NCLOB || type == Types.BLOB);
            }
        }
        if (singleByteDataKey && TemporalityJdbcDialect.SQL_SERVER.equals(dialect)) {
            result.dataKeyCollation = readCollation(connection, tableName, dataKeyColumn, queryTimeoutSeconds);
        }
        if (singleBytePrimaryKey && TemporalityJdbcDialect.SQL_SERVER.equals(dialect)) {
            result.primaryKeyCollation = readCollation(connection, tableName, mapping.getPrimaryKeyColumn(), queryTimeoutSeconds);
        }
        return result;
    }


    /**
     * Tells whether the columns were read more than ten minutes ago. Then they are read again, because the type of a column can
     * be changed without an error in the statements.
     *
     * @return true if they should be read again
     */
    public boolean isOutdated() {
        return isOutdated(System.nanoTime());
    }


    /**
     * Tells whether the columns are outdated at a time.
     *
     * @param nanoTime the time, see {@link System#nanoTime()}
     * @return true if they should be read again
     */
    boolean isOutdated(long nanoTime) {
        return nanoTime - readNanos > MAX_AGE_NANOS;
    }


    /**
     * Tells whether a column type is a text which SQL Server does not store as Unicode.
     *
     * @param typeName the database type name, upper case
     * @return true for {@code VARCHAR} and {@code CHAR}
     */
    private static boolean isSingleByteText(String typeName) {
        return "VARCHAR".equals(typeName) || "CHAR".equals(typeName);
    }


    /**
     * Get the type into which a data key is converted, so it is compared with a column of fixed length without regard to the
     * trailing spaces and the index of the column is used.
     *
     * @param dialect the dialect
     * @param type the JDBC type of the column
     * @param typeName the database type name of the column, upper case
     * @param length the length of the column
     * @return the type, empty if the database needs no conversion
     */
    private static String getFixedType(TemporalityJdbcDialect dialect, int type, String typeName, int length) {
        if (TemporalityJdbcDialect.POSTGRESQL.equals(dialect)) {
            return "BPCHAR";
        }
        if (TemporalityJdbcDialect.ORACLE.equals(dialect)) {
            if (type == Types.NCHAR || typeName.contains("NCHAR")) {
                return "NCHAR(" + length + ")";
            }
            // in characters, so a text which fits into the column is never cut off
            return "CHAR(" + length + " CHAR)";
        }
        return "";
    }


    /**
     * Read the collation of a column on SQL Server.
     *
     * @param connection the connection
     * @param tableName the table name
     * @param column the column
     * @param queryTimeoutSeconds the query timeout in seconds, 0 for no timeout
     * @return the collation, null if it is not known (e.g. a synonym as table name)
     * @throws SQLException in case of an error
     */
    private static String readCollation(Connection connection, String tableName, String column, int queryTimeoutSeconds) throws SQLException {
        SqlStatement statement = new SqlStatement().append("SELECT collation_name FROM sys.columns WHERE object_id = OBJECT_ID(").param(tableName).append(") AND name = ").param(column);
        try (PreparedStatement preparedStatement = statement.prepare(connection, queryTimeoutSeconds); ResultSet resultSet = preparedStatement.executeQuery()) {
            if (resultSet.next()) {
                String collation = resultSet.getString(1);
                // it becomes part of the SQL text
                if (collation != null && collation.matches("\\w+")) {
                    return collation;
                }
            }
        }
        return null;
    }


    /**
     * Append the comparison of the data key column with a data key; a {@code null} value is compared with {@code IS NULL}.
     *
     * <p>The SQL Server driver sends a text as {@code NVARCHAR}. Compared with a {@code VARCHAR} column with an SQL collation
     * ({@code SQL_...}) the database converts the column and can not use its index: a write would lock far more rows than those
     * of its data key. So the value is also compared in the type and collation of the column; the plain comparison stays,
     * because characters which the column can not store are replaced by the conversion.</p>
     *
     * <p>A column of fixed length ({@code CHAR(n)}) is filled with spaces by the database, so trailing spaces are ignored: Oracle and
     * PostgreSQL ignore them if both sides have such a type, for the others they are removed from the value. A binary is filled with zeros
     * to the length of its column.</p>
     *
     * @param statement the statement
     * @param column the data key column
     * @param value the data key
     * @throws IllegalArgumentException if statement or column is null, if the data key is an empty text on Oracle (it is stored as null, so it could not be found again),
     *         or if it is a time which is more precise than microseconds
     */
    public void appendDataKeyEquals(SqlStatement statement, String column, Object value) {
        checkNotNull("statement", statement);
        checkNotNull("column", column);
        if (value == null) {
            statement.append(column).append(" IS NULL");
            return;
        }
        if (TemporalityJdbcDialect.ORACLE.equals(dialect) && "".equals(value)) {
            throw new IllegalArgumentException("The data key must not be empty: Oracle stores an empty text as null");
        }
        checkPrecision(value);
        Object dataKey = fillUp(value, dataKeyBinaryLength);
        if (fixedDataKeyType != null && value instanceof String) {
            if (!fixedDataKeyType.isEmpty()) {
                statement.append(column).append(" = CAST(").param(value).append(" AS ").append(fixedDataKeyType).append(")");
                return;
            }
            dataKey = TemporalityKeys.trimTrailing((String) value);
        }
        appendTextEquals(statement, column, dataKey, dataKeyCollation);
    }


    /**
     * Reject a time as data key which is more precise than microseconds: most databases round it. Then two different data keys could become the
     * same stored one, or the stored records would not be found again; both would lead to overlaps.
     *
     * @param dataKey the data key, may be null
     * @throws IllegalArgumentException if it is a time with nanoseconds
     */
    public static void checkPrecision(Object dataKey) {
        int nanos = 0;
        if (dataKey instanceof Timestamp) {
            nanos = ((Timestamp) dataKey).getNanos();
        } else if (dataKey instanceof TemporalAccessor && ((TemporalAccessor) dataKey).isSupported(ChronoField.NANO_OF_SECOND)) {
            nanos = ((TemporalAccessor) dataKey).get(ChronoField.NANO_OF_SECOND);
        }
        if (nanos % NANOS_PER_MICRO != 0) {
            throw new IllegalArgumentException("A time as data key must not be more precise than microseconds, because databases round it: truncate it first");
        }
    }


    /**
     * Append the comparison of the primary key column with a primary key, so the index is used, see
     * {@link #appendDataKeyEquals(SqlStatement, String, Object)}.
     *
     * @param statement the statement
     * @param column the primary key column
     * @param value the primary key
     * @throws IllegalArgumentException if a parameter is null
     */
    public void appendPrimaryKeyEquals(SqlStatement statement, String column, Object value) {
        checkNotNull("statement", statement);
        checkNotNull("column", column);
        checkNotNull("value", value);
        appendTextEquals(statement, column, value, primaryKeyCollation);
    }


    /**
     * Append the comparison of the primary key column with primary keys which were read from the table, so the index is used.
     *
     * @param statement the statement
     * @param column the primary key column
     * @param values the primary keys, not empty
     */
    void appendPrimaryKeyIn(SqlStatement statement, String column, List<Object> values) {
        statement.append(column).append(" IN (");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                statement.append(", ");
            }
            if (primaryKeyCollation != null && values.get(i) instanceof String) {
                appendConverted(statement, values.get(i), primaryKeyCollation);
            } else {
                statement.param(values.get(i));
            }
        }
        statement.append(")");
    }


    /**
     * Append the comparison of a key column with a value. If the collation is known, the value is also compared in the type and
     * collation of the column.
     *
     * @param statement the statement
     * @param column the column
     * @param value the value
     * @param collation the collation of a {@code VARCHAR} column on SQL Server, otherwise null
     */
    private static void appendTextEquals(SqlStatement statement, String column, Object value, String collation) {
        if (collation != null && value instanceof String) {
            statement.append(column).append(" = ");
            appendConverted(statement, value, collation);
            statement.append(" AND ");
        }
        statement.append(column).append(" = ").param(value);
    }


    /**
     * Append a text in the type and collation of a {@code VARCHAR} column on SQL Server.
     *
     * @param statement the statement
     * @param value the text
     * @param collation the collation
     */
    private static void appendConverted(SqlStatement statement, Object value, String collation) {
        statement.append("CAST(").param(value).append(" COLLATE ").append(collation).append(" AS VARCHAR(8000))");
    }


    /**
     * Check that a value which the database found with {@code column = ?} is also equal in Java. Only texts, binaries and numbers in a text
     * column are checked, other types are compared exactly by the database. The trailing spaces of a fixed length text and the trailing zeros
     * of a fixed length binary are ignored: the database adds them. For a number, MySQL and MariaDB convert the text and ignore what
     * follows the digits, so {@code 1abc} would be equal to 1.
     *
     * @param value the value searched for
     * @param resultSet the result set, positioned on the row
     * @param index the index of the column in the result set
     * @param type the JDBC type of the column
     * @param typeName the database type name of the column
     * @return true if the value is the same
     * @throws SQLException in case of an error
     * @throws IllegalArgumentException if resultSet is null
     */
    public static boolean isSameValue(Object value, ResultSet resultSet, int index, int type, String typeName) throws SQLException {
        checkNotNull("resultSet", resultSet);
        if (value instanceof byte[]) {
            final byte[] stored = resultSet.getBytes(index);
            if (type == Types.BINARY || BINARY_TYPE.equalsIgnoreCase(typeName)) {
                return Arrays.equals(trimTrailing((byte[]) value), trimTrailing(stored));
            }
            return Arrays.equals((byte[]) value, stored);
        }
        if (value instanceof Number && (isVariableText(type) || isFixedText(type, typeName))) {
            return isSameNumber((Number) value, resultSet.getString(index));
        }
        if (!(value instanceof String)) {
            return true;
        }
        if (isVariableText(type)) {
            return value.equals(resultSet.getString(index));
        }
        if (isFixedText(type, typeName)) {
            return TemporalityKeys.isSameFixedText(value, resultSet.getString(index));
        }
        return true;
    }


    /**
     * Tells whether a stored text is a notation of a number.
     *
     * @param value the number
     * @param stored the stored text, may be null
     * @return true if the text is the same number
     */
    private static boolean isSameNumber(Number value, String stored) {
        if (stored == null) {
            return false;
        }
        try {
            final BigDecimal number = new BigDecimal(stored.strip());
            if (value instanceof Double) {
                return number.doubleValue() == value.doubleValue();
            }
            if (value instanceof Float) {
                return number.floatValue() == value.floatValue();
            }
            return number.compareTo(new BigDecimal(value.toString())) == 0;
        } catch (NumberFormatException e) {
            // another text, e.g. 1abc
            return false;
        }
    }


    /**
     * Reject a null parameter.
     *
     * @param name the name of the parameter
     * @param value the value
     * @throws IllegalArgumentException if the value is null
     */
    private static void checkNotNull(String name, Object value) {
        if (value == null) {
            throw new IllegalArgumentException(name + " must not be null");
        }
    }


    /**
     * Remove the trailing zeros of a binary.
     *
     * @param data the binary
     * @return the binary without trailing zeros
     */
    static byte[] trimTrailing(byte[] data) {
        int end = data.length;
        while (end > 0 && data[end - 1] == 0) {
            end--;
        }
        return Arrays.copyOf(data, end);
    }


    /**
     * Tells whether a column type is a text of variable length: its trailing spaces are part of the value.
     *
     * @param type the JDBC type
     * @return true for a text of variable length
     */
    static boolean isVariableText(int type) {
        return type == Types.VARCHAR || type == Types.LONGVARCHAR || type == Types.NVARCHAR || type == Types.LONGNVARCHAR || type == Types.CLOB || type == Types.NCLOB;
    }


    /**
     * Tells whether a column type is a text of fixed length, which the database fills with trailing spaces.
     *
     * @param type the JDBC type
     * @param typeName the database type name
     * @return true for a text of fixed length
     */
    static boolean isFixedText(int type, String typeName) {
        // SQL Server reports UNIQUEIDENTIFIER as CHAR
        return (type == Types.CHAR || type == Types.NCHAR) && !String.valueOf(typeName).toUpperCase(Locale.ROOT).contains("UNIQUEIDENTIFIER");
    }


    /**
     * Check that all payload columns can be compared exactly.
     *
     * @throws IllegalStateException if a payload column has a type which the database can not compare exactly
     */
    public void checkComparable() {
        for (int i = 0; i < comparisons.size(); i++) {
            if (Comparison.REJECTED.equals(comparisons.get(i))) {
                throw new IllegalStateException("The payload column " + columnNames.get(i) + " of the table " + tableName + " has the type " + typeNames.get(i)
                                                + ", which the database can not compare exactly (floating point, JSON or XML)");
            }
        }
    }


    /**
     * Convert the payload values into the values to bind, in the order of the payload columns.
     *
     * @param payloadValues the payload values
     * @return the values to bind
     * @throws IllegalArgumentException if the payload values do not match the payload columns
     */
    public List<Object> toBindValues(List<Object> payloadValues) {
        if (payloadValues == null || payloadValues.size() != columnNames.size()) {
            throw new IllegalArgumentException("The payload values must match the payload columns");
        }

        List<Object> result = new ArrayList<>();
        for (int i = 0; i < payloadValues.size(); i++) {
            result.add(toBindValue(i, payloadValues.get(i)));
        }
        return Collections.unmodifiableList(result);
    }


    /**
     * Append the conditions which compare the payload columns with payload values, each starting with {@code AND}. A
     * {@code null} value is compared with {@code IS NULL}, on Oracle also an empty text or binary: Oracle stores it as null.
     *
     * @param statement the statement
     * @param payloadValues the payload values
     * @throws IllegalArgumentException if statement is null, or the payload values do not match the payload columns
     */
    public void appendEquals(SqlStatement statement, List<Object> payloadValues) {
        checkNotNull("statement", statement);
        if (payloadValues == null || payloadValues.size() != columnNames.size()) {
            throw new IllegalArgumentException("The payload values must match the payload columns");
        }

        for (int i = 0; i < payloadValues.size(); i++) {
            String column = columnNames.get(i);
            Object value = payloadValues.get(i);
            statement.append(" AND ");
            if (value == null || (isEmpty(value) && TemporalityJdbcDialect.ORACLE.equals(dialect) && !largeObjects.get(i))) {
                statement.append(column).append(" IS NULL");
            } else if (Comparison.TRIMMED.equals(comparisons.get(i)) && TemporalityJdbcDialect.ORACLE.equals(dialect) && String.valueOf(value).chars().allMatch(c -> c == ' ')) {
                // Oracle trims a text of only spaces to null
                statement.append(column).append(" IS NOT NULL AND RTRIM(").append(column).append(") IS NULL");
            } else {
                appendComparison(statement, comparisons.get(i), column, toBindValue(i, value));
                appendLengthComparison(statement, types.get(i), column, value);
            }
        }
    }


    /**
     * Tells whether a value is an empty text or an empty binary.
     *
     * @param value the value, not null
     * @return true if it is empty
     */
    private static boolean isEmpty(Object value) {
        return "".equals(value) || (value instanceof byte[] && ((byte[]) value).length == 0);
    }


    /**
     * Append the comparison of the length of a column with the length of a value, on databases which ignore trailing spaces
     * or zeros in a comparison. Without it a change of only trailing spaces would be treated as unchanged.
     *
     * @param statement the statement
     * @param type the JDBC type of the column
     * @param column the column
     * @param value the payload value, not null
     */
    private void appendLengthComparison(SqlStatement statement, int type, String column, Object value) {
        if (value instanceof String && isVariableText(type)) {
            final String text = (String) value;
            if (TemporalityJdbcDialect.MYSQL.equals(dialect)) {
                // characters, independent of the character set of the column
                statement.append(" AND CHAR_LENGTH(").append(column).append(") = ").param(text.codePointCount(0, text.length()));
            } else if (TemporalityJdbcDialect.SQL_SERVER.equals(dialect)) {
                // LEN ignores trailing spaces; NVARCHAR has two bytes per Java char
                statement.append(" AND DATALENGTH(CAST(").append(column).append(" AS NVARCHAR(MAX))) = ").param(2L * text.length());
            }
        } else if (value instanceof byte[] && TemporalityJdbcDialect.SQL_SERVER.equals(dialect) && (type == Types.VARBINARY || type == Types.LONGVARBINARY || type == Types.BLOB)) {
            statement.append(" AND DATALENGTH(").append(column).append(") = ").param((long) ((byte[]) value).length);
        }
    }


    /**
     * Append the comparison of a column with a value which is not null.
     *
     * @param statement the statement
     * @param comparison the comparison
     * @param column the column
     * @param value the value to bind
     */
    private static void appendComparison(SqlStatement statement, Comparison comparison, String column, Object value) {
        switch (comparison) {
            case TRIMMED:
                statement.append("RTRIM(").append(column).append(") = RTRIM(").param(value).append(")");
                break;
            case LOB_COMPARE:
                statement.append("DBMS_LOB.COMPARE(").append(column).append(", ").param(value).append(") = 0");
                break;
            case EXACT_TEXT:
                statement.append("CAST(").append(column).append(" AS NVARCHAR(MAX)) COLLATE ").append(BINARY_COLLATION).append(" = ").param(value);
                break;
            case EXACT_TRIMMED:
                statement.append("RTRIM(CAST(").append(column).append(" AS NVARCHAR(MAX))) COLLATE ").append(BINARY_COLLATION).append(" = RTRIM(").param(value).append(")");
                break;
            case CAST_VARBINARY:
                statement.append("CAST(").append(column).append(" AS VARBINARY(MAX)) = ").param(value);
                break;
            default:
                statement.append(column).append(" = ").param(value);
                break;
        }
    }


    /**
     * Convert a payload value into the value to bind.
     *
     * @param index the index of the payload column
     * @param value the value
     * @return the value to bind
     */
    private Object toBindValue(int index, Object value) {
        if (value == null) {
            return SqlStatement.nullValue(types.get(index));
        }
        if (largeObjects.get(index)) {
            return SqlStatement.largeObject(value);
        }
        return fillUp(value, binaryLengths.get(index));
    }


    /**
     * Get the length to which the database fills a binary with zeros and then compares all of them: MySQL, MariaDB and H2. SQL Server ignores the
     * zeros in a comparison, the other databases have no binary type of fixed length. The JDBC type is not reliable: the MariaDB driver reports
     * {@code VARBINARY}, and the MySQL driver reports other types, e.g. {@code GEOMETRY}, as {@code BINARY}.
     *
     * @param dialect the dialect
     * @param typeName the database type name of the column
     * @param length the length of the column
     * @return the length, 0 if the column is not filled
     */
    private static int getBinaryLength(TemporalityJdbcDialect dialect, String typeName, int length) {
        if (BINARY_TYPE.equalsIgnoreCase(typeName) && (TemporalityJdbcDialect.MYSQL.equals(dialect) || TemporalityJdbcDialect.STANDARD.equals(dialect))) {
            return length;
        }
        return 0;
    }


    /**
     * Fill a binary with zeros to the length of its column, like the database does.
     *
     * @param value the value
     * @param length the length, 0 if the column is not filled
     * @return the value, or a longer copy of the binary
     */
    private static Object fillUp(Object value, int length) {
        if (value instanceof byte[] && ((byte[]) value).length < length) {
            return Arrays.copyOf((byte[]) value, length);
        }
        return value;
    }


    /**
     * Decide how a column is compared.
     *
     * @param dialect the dialect
     * @param type the JDBC type
     * @param typeName the database type name, upper case
     * @return the comparison
     */
    private static Comparison toComparison(TemporalityJdbcDialect dialect, int type, String typeName) {
        if (type == Types.FLOAT || type == Types.REAL || type == Types.DOUBLE || typeName.contains("FLOAT") || typeName.contains("DOUBLE") || typeName.contains("REAL")) {
            return Comparison.REJECTED;
        }
        if (type == Types.SQLXML || typeName.contains("XML") || typeName.contains("JSON")) {
            return Comparison.REJECTED;
        }
        if (TemporalityJdbcDialect.SQL_SERVER.equals(dialect)) {
            if (isVariableText(type)) {
                return Comparison.EXACT_TEXT;
            }
            if (isFixedText(type, typeName)) {
                return Comparison.EXACT_TRIMMED;
            }
            if ("IMAGE".equals(typeName)) {
                return Comparison.CAST_VARBINARY;
            }
        }
        if (TemporalityJdbcDialect.ORACLE.equals(dialect) && (type == Types.CLOB || type == Types.NCLOB || type == Types.BLOB)) {
            return Comparison.LOB_COMPARE;
        }
        if (isFixedText(type, typeName)) {
            return Comparison.TRIMMED;
        }
        return Comparison.EQUALS;
    }
}
