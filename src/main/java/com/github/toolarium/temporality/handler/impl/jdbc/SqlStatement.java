/*
 * SqlStatement.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;


/**
 * Collects the SQL text of a statement together with its parameters, so every {@code ?} is added with its value.
 */
public final class SqlStatement {
    private final StringBuilder sql;
    private final List<Object> parameters;


    /**
     * Constructor
     */
    public SqlStatement() {
        sql = new StringBuilder();
        parameters = new ArrayList<>();
    }


    /**
     * Append SQL text.
     *
     * @param text the text
     * @return this statement
     * @throws IllegalArgumentException if text is null
     */
    public SqlStatement append(String text) {
        checkNotNull("text", text);
        sql.append(text);
        return this;
    }


    /**
     * Append a parameter: adds a {@code ?} to the SQL text and the value to the parameters.
     *
     * @param value the value
     * @return this statement
     * @throws IllegalArgumentException if the value is an enum or an instant
     */
    public SqlStatement param(Object value) {
        checkSupported(value);
        sql.append('?');
        parameters.add(value);
        return this;
    }


    /**
     * Append a comma separated list of parameters.
     *
     * @param values the values
     * @return this statement
     * @throws IllegalArgumentException if values is null, or a value is an enum or an instant
     */
    public SqlStatement params(List<?> values) {
        checkNotNull("values", values);
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            param(values.get(i));
        }
        return this;
    }


    /**
     * Bind the parameters.
     *
     * @param preparedStatement the prepared statement of {@link #getSql()}
     * @throws SQLException in case of an error
     * @throws IllegalArgumentException if preparedStatement is null
     */
    public void bind(PreparedStatement preparedStatement) throws SQLException {
        checkNotNull("preparedStatement", preparedStatement);
        for (int i = 0; i < parameters.size(); i++) {
            Object parameter = parameters.get(i);
            if (parameter instanceof LargeObject) {
                ((LargeObject) parameter).bind(preparedStatement, i + 1);
            } else if (parameter instanceof NullValue) {
                preparedStatement.setNull(i + 1, ((NullValue) parameter).sqlType);
            } else {
                preparedStatement.setObject(i + 1, parameter);
            }
        }
    }


    /**
     * Prepare this statement and bind its parameters. If that fails, the prepared statement is closed.
     *
     * @param connection the connection
     * @param queryTimeoutSeconds the query timeout in seconds, 0 for no timeout
     * @return the prepared statement
     * @throws SQLException in case of an error
     * @throws IllegalArgumentException if connection is null
     */
    public PreparedStatement prepare(Connection connection, int queryTimeoutSeconds) throws SQLException {
        checkNotNull("connection", connection);
        PreparedStatement preparedStatement = connection.prepareStatement(getSql());
        try {
            if (queryTimeoutSeconds > 0) {
                preparedStatement.setQueryTimeout(queryTimeoutSeconds);
            }
            bind(preparedStatement);
            return preparedStatement;
        } catch (SQLException | RuntimeException e) {
            try {
                preparedStatement.close();
            } catch (SQLException closeException) {
                e.addSuppressed(closeException);
            }
            throw e;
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
     * Convert a query timeout into seconds, rounded up; a very long timeout is limited to {@link Integer#MAX_VALUE}
     * milliseconds (about 24 days), because some drivers convert it into milliseconds.
     *
     * @param queryTimeout the query timeout, null for no timeout
     * @return the seconds, 0 for no timeout
     * @throws IllegalArgumentException if queryTimeout is zero or negative
     */
    public static int toTimeoutSeconds(Duration queryTimeout) {
        if (queryTimeout == null) {
            return 0;
        }
        if (queryTimeout.isZero() || queryTimeout.isNegative()) {
            throw new IllegalArgumentException("queryTimeout must be positive");
        }
        long seconds = queryTimeout.getSeconds();
        if (queryTimeout.getNano() > 0 && seconds < Long.MAX_VALUE) {
            seconds++;
        }
        return (int) Math.min(seconds, Integer.MAX_VALUE / 1000);
    }


    /**
     * Tells whether a parameter is bound as stream. Not every driver supports streams in a batch.
     *
     * @return true if there is a value of a large object column
     */
    public boolean hasLargeObject() {
        return parameters.stream().anyMatch(LargeObject.class::isInstance);
    }


    /**
     * Get the SQL text.
     *
     * @return the SQL text
     */
    public String getSql() {
        return sql.toString();
    }


    /**
     * The SQL text and the number of parameters; the values are left out, they may contain personal data.
     *
     * @see java.lang.Object#toString()
     */
    @Override
    public String toString() {
        return sql.toString() + " (" + parameters.size() + " parameters)";
    }


    /**
     * Wrap a value of a large object column ({@code CLOB}, {@code NCLOB}, {@code BLOB}), so it is bound as stream: a
     * {@link String} as character stream, a {@code byte[]} as binary stream, anything else as object.
     *
     * @param value the value, not null
     * @return the parameter
     * @throws IllegalArgumentException if the value is an enum or an instant
     */
    public static Object largeObject(Object value) {
        checkSupported(value);
        return new LargeObject(value);
    }


    /**
     * Create a null value of a column type, so it is bound with its type (some databases reject an untyped null, e.g. SQL
     * Server for {@code IMAGE} columns).
     *
     * @param sqlType the type of the column, see {@link java.sql.Types}
     * @return the parameter
     */
    public static Object nullValue(int sqlType) {
        return new NullValue(sqlType);
    }


    /**
     * Check that the drivers can bind a value: not every driver accepts an enum or an instant.
     *
     * @param value the value, may be null
     * @throws IllegalArgumentException if the value is an enum or an instant
     */
    private static void checkSupported(Object value) {
        if (value instanceof Enum) {
            throw new IllegalArgumentException("The enum type " + ((Enum<?>) value).getDeclaringClass().getName() + " is not supported as key or payload, use e.g. its name as String");
        }
        if (value instanceof Instant) {
            throw new IllegalArgumentException("The type " + Instant.class.getName() + " is not supported as key or payload, use an OffsetDateTime");
        }
    }


    /**
     * A null value of a column type.
     */
    private static final class NullValue {
        private final int sqlType;


        /**
         * Constructor
         *
         * @param sqlType the type of the column
         */
        NullValue(int sqlType) {
            this.sqlType = sqlType;
        }
    }


    /**
     * A value of a large object column.
     */
    private static final class LargeObject {
        private final Object value;


        /**
         * Constructor
         *
         * @param value the value
         */
        LargeObject(Object value) {
            this.value = value;
        }


        /**
         * Bind the value.
         *
         * @param preparedStatement the prepared statement
         * @param index the index
         * @throws SQLException in case of an error
         */
        void bind(PreparedStatement preparedStatement, int index) throws SQLException {
            if (value instanceof String) {
                String text = (String) value;
                preparedStatement.setClob(index, new StringReader(text), text.length());
            } else if (value instanceof byte[]) {
                byte[] data = (byte[]) value;
                preparedStatement.setBlob(index, new ByteArrayInputStream(data), data.length);
            } else {
                preparedStatement.setObject(index, value);
            }
        }
    }
}
