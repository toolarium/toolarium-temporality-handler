/*
 * TemporalityJdbcMapping.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import com.github.toolarium.temporality.handler.ITemporalityHandler;
import com.github.toolarium.temporality.handler.jdbc.TemporalityColumn;
import com.github.toolarium.temporality.handler.jdbc.TemporalityTable;
import java.lang.reflect.Field;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;


/**
 * The table of a temporality record class, read from its {@link TemporalityTable} and {@link TemporalityColumn}
 * annotations. Internal: used by the JDBC temporality handler and {@link com.github.toolarium.temporality.handler.jdbc.AbstractJdbcDaoService}.
 */
public final class TemporalityJdbcMapping {
    private static final Instant YEAR_10000 = Instant.parse("+10000-01-01T00:00:00Z");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_$#]*(\\.[A-Za-z_][A-Za-z0-9_$#]*)?");
    private static final ClassValue<TemporalityJdbcMapping> MAPPINGS = new ClassValue<TemporalityJdbcMapping>() {
        /**
         * @see java.lang.ClassValue#computeValue(java.lang.Class)
         */
        @Override
        protected TemporalityJdbcMapping computeValue(Class<?> type) {
            return create(type);
        }
    };
    private final TemporalityTable table;
    private final String tableName;
    private final List<Field> payloadFields;
    private final List<String> payloadColumns;
    private final List<String> tableKey;


    /**
     * Constructor
     *
     * @param table the table annotation
     * @param tableName the table name
     * @param payloadFields the payload fields
     * @param payloadColumns the payload columns
     */
    private TemporalityJdbcMapping(TemporalityTable table, String tableName, List<Field> payloadFields, List<String> payloadColumns) {
        this.table = table;
        this.tableName = tableName;
        this.payloadFields = payloadFields;
        this.payloadColumns = payloadColumns;
        List<String> key = new ArrayList<>(Arrays.asList(tableName, table.primaryKey(), table.dataKey(), table.validFrom(), table.validTill()));
        key.addAll(payloadColumns);
        this.tableKey = Collections.unmodifiableList(key);
    }


    /**
     * Get the mapping of a record class. It is cached with the class (a {@link ClassValue}), so the cache does not keep the class loaded.
     *
     * @param recordClass the record class
     * @return the mapping
     * @throws IllegalArgumentException if recordClass is null, has no {@link TemporalityTable} annotation, or its annotations are
     *         not valid, see {@link TemporalityTable}
     */
    public static TemporalityJdbcMapping of(Class<?> recordClass) {
        if (recordClass == null) {
            throw new IllegalArgumentException("recordClass must not be null");
        }
        return MAPPINGS.get(recordClass);
    }


    /**
     * Get the mapping with another table name, e.g. a table with the same columns.
     *
     * @param otherTableName the table name, null for the one of the annotation
     * @return the mapping
     * @throws IllegalArgumentException if the table name is not a valid SQL name
     */
    public TemporalityJdbcMapping withTableName(String otherTableName) {
        if (otherTableName == null || otherTableName.equals(tableName)) {
            return this;
        }
        return new TemporalityJdbcMapping(table, checkName(otherTableName), payloadFields, payloadColumns);
    }


    /**
     * Get the table name.
     *
     * @return the table name
     */
    public String getTableName() {
        return tableName;
    }


    /**
     * Get the names on which the column types of the table depend: the table, the primary key, the data key, the validity and the
     * payload columns. As key of a cache it does not keep the record class loaded.
     *
     * @return the names
     */
    List<String> getTableKey() {
        return tableKey;
    }


    /**
     * Get the primary key column.
     *
     * @return the primary key column
     */
    public String getPrimaryKeyColumn() {
        return table.primaryKey();
    }


    /**
     * Get the data key columns.
     *
     * @return the data key columns
     */
    public List<String> getDataKeyColumns() {
        return Arrays.asList(table.dataKey());
    }


    /**
     * Get the values of the data key columns.
     *
     * @param dataKey the data key
     * @return the values
     */
    public List<Object> getDataKeyValues(Object dataKey) {
        return Arrays.asList(dataKey);
    }


    /**
     * Get the validFrom column.
     *
     * @return the validFrom column
     */
    public String getValidFromColumn() {
        return table.validFrom();
    }


    /**
     * Get the validTill column.
     *
     * @return the validTill column
     */
    public String getValidTillColumn() {
        return table.validTill();
    }


    /**
     * Get the payload columns.
     *
     * @return the payload columns
     */
    public List<String> getPayloadColumns() {
        return payloadColumns;
    }


    /**
     * Get the payload values of a record, in the order of {@link #getPayloadColumns()}.
     *
     * @param record the record
     * @return the values
     * @throws IllegalStateException if a payload field can not be read
     * @throws IllegalArgumentException if record is null
     */
    public List<Object> getPayloadValues(Object record) {
        if (record == null) {
            throw new IllegalArgumentException("record must not be null");
        }
        List<Object> result = new ArrayList<>();
        for (Field field : payloadFields) {
            try {
                result.add(field.get(record));
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("Could not read the field " + field.getName() + ": " + e.getMessage(), e);
            }
        }
        return result;
    }


    /**
     * Get the precision of the timestamp columns.
     *
     * @return the precision
     */
    public ChronoUnit getTimestampPrecision() {
        return table.precision();
    }


    /**
     * Limit an instant to what the databases can store: they store dates up to the year 9999, so a later instant (e.g.
     * {@link Instant#MAX}) is replaced by {@link ITemporalityHandler#DEFAULT_MAX_VALID_TILL}.
     *
     * @param instant the instant
     * @return the instant, or the default maximum
     * @throws IllegalArgumentException if instant is null
     */
    public static Instant limit(Instant instant) {
        if (instant == null) {
            throw new IllegalArgumentException("instant must not be null");
        }
        if (instant.isBefore(YEAR_10000)) {
            return instant;
        }
        return ITemporalityHandler.DEFAULT_MAX_VALID_TILL;
    }


    /**
     * Create the mapping of a record class.
     *
     * @param recordClass the record class
     * @return the mapping
     * @throws IllegalArgumentException if the record class has no {@link TemporalityTable} annotation, or its annotations are
     *         not valid, see {@link TemporalityTable}
     */
    private static TemporalityJdbcMapping create(Class<?> recordClass) {
        TemporalityTable table = recordClass.getAnnotation(TemporalityTable.class);
        if (table == null) {
            throw new IllegalArgumentException("The record class " + recordClass.getName() + " has no @" + TemporalityTable.class.getSimpleName() + " annotation");
        }
        if (table.precision().compareTo(ChronoUnit.DAYS) > 0) {
            throw new IllegalArgumentException("The precision of the record class " + recordClass.getName() + " must not be longer than a day: " + table.precision());
        }

        // the fields of the super classes first
        List<Class<?>> classes = new ArrayList<>();
        for (Class<?> c = recordClass; c != null && c != Object.class; c = c.getSuperclass()) {
            classes.add(0, c);
        }
        List<Field> payloadFields = new ArrayList<>();
        for (Class<?> c : classes) {
            for (Field field : c.getDeclaredFields()) {
                if (field.isAnnotationPresent(TemporalityColumn.class)) {
                    field.setAccessible(true);
                    payloadFields.add(field);
                }
            }
        }
        List<String> columns = new ArrayList<>();
        for (Field field : payloadFields) {
            columns.add(checkName(field.getAnnotation(TemporalityColumn.class).value()));
        }
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("The record class " + recordClass.getName() + " has no field with @" + TemporalityColumn.class.getSimpleName() + ": its payload would not be stored");
        }
        List<String> allColumns = new ArrayList<>(Arrays.asList(checkName(table.primaryKey()), checkName(table.dataKey()), checkName(table.validFrom()), checkName(table.validTill())));
        allColumns.addAll(columns);
        Set<String> uniqueColumns = new HashSet<>();
        for (String column : allColumns) {
            // the databases do not distinguish upper and lower case in a name which is not quoted
            if (!uniqueColumns.add(column.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("The record class " + recordClass.getName() + " uses the column " + column + " more than once");
            }
        }
        return new TemporalityJdbcMapping(table, checkName(table.value()), Collections.unmodifiableList(payloadFields), Collections.unmodifiableList(columns));
    }


    /**
     * Check that a table or column name is a plain SQL name: letters, digits, {@code _}, {@code $} and {@code #}, not
     * starting with a digit, optionally with a schema ({@code schema.table}). The names are put into the SQL text, so
     * nothing else is accepted.
     *
     * @param name the name
     * @return the name
     * @throws IllegalArgumentException if the name is not a valid SQL name
     */
    public static String checkName(String name) {
        if (name == null || !IDENTIFIER.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid table or column name: " + name);
        }
        return name;
    }


    /**
     * @see java.lang.Object#hashCode()
     */
    @Override
    public int hashCode() {
        return Objects.hash(table, tableName, payloadFields);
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
        TemporalityJdbcMapping other = (TemporalityJdbcMapping) obj;
        return table.equals(other.table) && tableName.equals(other.tableName) && payloadFields.equals(other.payloadFields);
    }
}
