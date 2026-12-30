/*
 * TemporalityHandlerFactory.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler;

import com.github.toolarium.temporality.handler.impl.TemporalityHandlerImpl;
import com.github.toolarium.temporality.handler.impl.jdbc.TemporalityJdbcHandler;
import com.github.toolarium.temporality.handler.impl.normalizer.TemporalityNormalizerImpl;
import com.github.toolarium.temporality.handler.jdbc.TemporalityLockTable;
import java.time.Duration;
import javax.sql.DataSource;

/**
 * Defines the temporality handler factory. The factory, its handlers and its normalizer can be used by several threads at the same time.
 */
public final class TemporalityHandlerFactory {
    /** The default query timeout of the JDBC temporality handler: 30 seconds. */
    public static final Duration DEFAULT_QUERY_TIMEOUT = Duration.ofSeconds(30);
    private final TemporalityHandlerImpl handler = new TemporalityHandlerImpl();
    private final ITemporalityNormalizer normalizer = new TemporalityNormalizerImpl(handler::getMaxValidTill);

    /**
     * Holds the instance: it is created at the first access.
     */
    private static final class Holder {
        private static final TemporalityHandlerFactory INSTANCE = new TemporalityHandlerFactory();
    }


    /**
     * Constructor
     */
    private TemporalityHandlerFactory() {
        // NOP
    }


    /**
     * Get the factory instance
     *
     * @return the instance
     */
    public static TemporalityHandlerFactory getInstance() {
        return Holder.INSTANCE;
    }


    /**
     * Get the temporality handler
     *
     * @return the temporality handler
     */
    public ITemporalityHandler getTemporalityHandler() {
        return handler;
    }


    /**
     * Create a JDBC temporality handler of a data source with the query timeout {@link #DEFAULT_QUERY_TIMEOUT}; to set another one, see
     * {@link #getTemporalityJdbcHandler(DataSource, Duration)}. The handler runs a write directly in the database,
     * without loading the stored records. Each call creates a new handler; keep and reuse it, so the column types of a
     * table are not read on each write. The factory keeps no reference to the handler or the data source.
     * The table of a record is declared with annotations on its class, see
     * {@link com.github.toolarium.temporality.handler.jdbc.TemporalityTable}. If the DAO passed to a write is an
     * {@link com.github.toolarium.temporality.handler.jdbc.AbstractJdbcDaoService}, its table is used; otherwise the DAO is not used.
     * It uses the same maximum validTill as {@link #getTemporalityHandler()}, or the default if the maximum is after the year 9999.
     * This call accesses the database: it creates the lock table {@value TemporalityLockTable#DEFAULT_TABLE_NAME} if it is missing.
     * It needs a connection in another thread, so do not call it inside of a transaction or a static initializer.
     *
     * @param dataSource the data source
     * @return the JDBC temporality handler
     * @throws IllegalArgumentException if dataSource is null
     * @throws IllegalStateException if the database is not supported
     * @throws com.github.toolarium.temporality.handler.jdbc.TemporalityDatabaseException if the lock table is missing and can not be created, or if the check takes longer than a minute
     */
    public ITemporalityHandler getTemporalityJdbcHandler(DataSource dataSource) {
        return getTemporalityJdbcHandler(dataSource, DEFAULT_QUERY_TIMEOUT, null);
    }


    /**
     * Create a JDBC temporality handler of a data source with another query timeout, see {@link #getTemporalityJdbcHandler(DataSource)}.
     * A statement which takes longer, e.g. because it waits for the lock of another transaction, fails, and the write
     * throws a {@link com.github.toolarium.temporality.handler.jdbc.TemporalityDatabaseException}.
     *
     * @param dataSource the data source
     * @param queryTimeout the maximum time a statement may take, including the wait for a lock (rounded up to seconds); null for no timeout
     * @return the JDBC temporality handler
     * @throws IllegalArgumentException if dataSource is null, or queryTimeout is zero or negative
     * @throws IllegalStateException if the database is not supported
     * @throws com.github.toolarium.temporality.handler.jdbc.TemporalityDatabaseException if the lock table is missing and can not be created, or if the check takes longer than a minute
     */
    public ITemporalityHandler getTemporalityJdbcHandler(DataSource dataSource, Duration queryTimeout) {
        return getTemporalityJdbcHandler(dataSource, queryTimeout, null);
    }


    /**
     * Create a JDBC temporality handler of a data source with a query timeout and an own lock table, e.g. with another name, see
     * {@link #getTemporalityJdbcHandler(DataSource, Duration)}.
     *
     * @param dataSource the data source
     * @param queryTimeout the maximum time a statement may take, including the wait for a lock (rounded up to seconds); null for no timeout
     * @param lockTable the settings of the lock table, null for the default
     * @return the JDBC temporality handler
     * @throws IllegalArgumentException if dataSource is null, or queryTimeout is zero or negative
     * @throws IllegalStateException if the database is not supported
     * @throws com.github.toolarium.temporality.handler.jdbc.TemporalityDatabaseException if the lock table is missing and can not or must not be created, or if the check takes longer than a minute
     */
    public ITemporalityHandler getTemporalityJdbcHandler(DataSource dataSource, Duration queryTimeout, TemporalityLockTable lockTable) {
        if (dataSource == null) {
            throw new IllegalArgumentException("dataSource must not be null");
        }
        return new TemporalityJdbcHandler(dataSource, handler::getMaxValidTill, queryTimeout, lockTable);
    }


    /**
     * Get the temporality normalizer.
     *
     * @return the temporality normalizer
     */
    public ITemporalityNormalizer getTemporalityNormalizer() {
        return normalizer;
    }


    /**
     * Get the canonical maximum validTill value.
     *
     * @return the maximum validTill instant
     */
    public java.time.Instant getMaxValidTill() {
        return handler.getMaxValidTill();
    }


    /**
     * Set the canonical maximum validTill value. Any record whose validTill is strictly after
     * this instant is capped to this value before processing. Defaults to 9999-12-31T12:00:00Z.
     *
     * @param maxValidTill the maximum validTill instant; must not be null and must be after the epoch (1970-01-01T00:00:00Z)
     * @return this factory, for chaining
     * @throws IllegalArgumentException if maxValidTill is null or not after the epoch
     */
    public TemporalityHandlerFactory setMaxValidTill(java.time.Instant maxValidTill) {
        handler.setMaxValidTill(maxValidTill);
        return this;
    }
}
