/*
 * TemporalityJdbcColumns.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;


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
 * <tr><td>{@code TEXT}, {@code NTEXT} on SQL Server</td><td>{@code CAST(column AS NVARCHAR(MAX)) = ?}</td></tr>
 * <tr><td>{@code IMAGE} on SQL Server</td><td>{@code CAST(column AS VARBINARY(MAX)) = ?}</td></tr>
 * <tr><td>floating point, {@code JSON}, {@code XML}</td><td>rejected: the database can not compare them exactly</td></tr>
 * <tr><td>any other type</td><td>{@code column = ?}</td></tr>
 * </table>
 *
 * <p>SQL Server, MySQL and MariaDB ignore trailing spaces in {@code column = ?}, SQL Server also trailing zeros of binaries.
 * There the length of a text or binary of variable length is compared, too.</p>
 */
public final class TemporalityJdbcColumns {
    private final String tableName;
    private final TemporalityJdbcDialect dialect;
    private final List<String> columnNames;
    private final List<String> typeNames;
    private final List<Integer> types;
    private final List<Comparison> comparisons;
    private final List<Boolean> largeObjects;
    private String dataKeyCollation;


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
         * {@code CAST(column AS NVARCHAR(MAX)) = ?}
         */
        CAST_NVARCHAR,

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
    }


    /**
     * Read the types of the data key and payload columns of a table.
     *
     * @param connection the connection
     * @param mapping the mapping
     * @param tableName the table name
     * @param queryTimeoutSeconds the query timeout in seconds, 0 for no timeout
     * @return the columns
     * @throws SQLException in case of an error
     */
    public static TemporalityJdbcColumns read(Connection connection, TemporalityJdbcMapping mapping, String tableName, int queryTimeoutSeconds) throws SQLException {
        final TemporalityJdbcDialect dialect = TemporalityJdbcDialect.detect(connection);
        TemporalityJdbcColumns result = new TemporalityJdbcColumns(tableName, dialect);
        final List<String> payloadColumns = mapping.getPayloadColumns();
        final String dataKeyColumn = mapping.getDataKeyColumns().get(0);

        // the data key first, then the payload columns
        List<String> columns = new ArrayList<>();
        columns.add(dataKeyColumn);
        columns.addAll(payloadColumns);
        SqlStatement statement = new SqlStatement().append("SELECT ").append(String.join(", ", columns)).append(" FROM ").append(tableName).append(" WHERE 1 = 0");
        boolean singleByteDataKey;
        try (PreparedStatement preparedStatement = statement.prepare(connection, queryTimeoutSeconds); ResultSet resultSet = preparedStatement.executeQuery()) {
            ResultSetMetaData metaData = resultSet.getMetaData();
            final String dataKeyTypeName = String.valueOf(metaData.getColumnTypeName(1)).toUpperCase(Locale.ROOT);
            singleByteDataKey = "VARCHAR".equals(dataKeyTypeName) || "CHAR".equals(dataKeyTypeName);
            for (int i = 0; i < payloadColumns.size(); i++) {
                int type = metaData.getColumnType(i + 2);
                String typeName = String.valueOf(metaData.getColumnTypeName(i + 2));
                result.columnNames.add(payloadColumns.get(i));
                result.typeNames.add(typeName);
                result.types.add(type);
                result.comparisons.add(toComparison(dialect, type, typeName.toUpperCase(Locale.ROOT)));
                result.largeObjects.add(type == Types.CLOB || type == Types.NCLOB || type == Types.BLOB);
            }
        }
        if (singleByteDataKey && TemporalityJdbcDialect.SQL_SERVER.equals(dialect)) {
            result.dataKeyCollation = readCollation(connection, tableName, dataKeyColumn, queryTimeoutSeconds);
        }
        return result;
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
     * @param statement the statement
     * @param column the data key column
     * @param value the data key
     */
    public void appendDataKeyEquals(SqlStatement statement, String column, Object value) {
        if (value == null) {
            statement.append(column).append(" IS NULL");
            return;
        }
        if (dataKeyCollation != null && value instanceof String) {
            statement.append(column).append(" = CAST(").param(value).append(" COLLATE ").append(dataKeyCollation).append(" AS VARCHAR(8000)) AND ");
        }
        statement.append(column).append(" = ").param(value);
    }


    /**
     * Check that a value which the database found with {@code column = ?} is also equal in Java. Only texts are checked,
     * other types are compared exactly by the database. The trailing spaces of a fixed length text are ignored: the database
     * adds them.
     *
     * @param value the value searched for
     * @param resultSet the result set, positioned on the row
     * @param index the index of the column in the result set
     * @param type the JDBC type of the column
     * @param typeName the database type name of the column
     * @return true if the value is the same
     * @throws SQLException in case of an error
     */
    public static boolean isSameValue(Object value, ResultSet resultSet, int index, int type, String typeName) throws SQLException {
        if (!(value instanceof String)) {
            return true;
        }
        if (isVariableText(type)) {
            return value.equals(resultSet.getString(index));
        }
        if (isFixedText(type, typeName)) {
            return trimTrailing((String) value).equals(trimTrailing(resultSet.getString(index)));
        }
        return true;
    }


    /**
     * Remove the trailing spaces of a text.
     *
     * @param text the text
     * @return the text without trailing spaces
     */
    private static String trimTrailing(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == ' ') {
            end--;
        }
        return text.substring(0, end);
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
     * {@code null} value is compared with {@code IS NULL}.
     *
     * @param statement the statement
     * @param payloadValues the payload values
     * @throws IllegalArgumentException if the payload values do not match the payload columns
     */
    public void appendEquals(SqlStatement statement, List<Object> payloadValues) {
        if (payloadValues == null || payloadValues.size() != columnNames.size()) {
            throw new IllegalArgumentException("The payload values must match the payload columns");
        }

        for (int i = 0; i < payloadValues.size(); i++) {
            String column = columnNames.get(i);
            Object value = payloadValues.get(i);
            statement.append(" AND ");
            if (value == null) {
                statement.append(column).append(" IS NULL");
            } else {
                appendComparison(statement, comparisons.get(i), column, toBindValue(i, value));
                appendLengthComparison(statement, types.get(i), column, value);
            }
        }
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
            case CAST_NVARCHAR:
                statement.append("CAST(").append(column).append(" AS NVARCHAR(MAX)) = ").param(value);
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
            if ("TEXT".equals(typeName) || "NTEXT".equals(typeName)) {
                return Comparison.CAST_NVARCHAR;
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
