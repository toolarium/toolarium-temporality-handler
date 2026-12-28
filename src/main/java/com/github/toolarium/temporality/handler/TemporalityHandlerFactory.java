/*
 * TemporalityHandlerFactory.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler;

import com.github.toolarium.temporality.handler.impl.TemporalityHandlerImpl;
import com.github.toolarium.temporality.handler.impl.jdbc.TemporalityJdbcHandler;
import com.github.toolarium.temporality.handler.impl.normalizer.TemporalityNormalizerImpl;
import java.time.Duration;
import javax.sql.DataSource;

/**
 * Defines the temporality handler factory.
 */
public final class TemporalityHandlerFactory {
    private final TemporalityHandlerImpl handler = new TemporalityHandlerImpl();
    private final ITemporalityNormalizer normalizer = new TemporalityNormalizerImpl(handler::getMaxValidTill);

    private static final class Holder {
        static final TemporalityHandlerFactory INSTANCE = new TemporalityHandlerFactory();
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
     * Create a JDBC temporality handler of a data source, without query timeout: it runs a write directly in the database,
     * without loading the stored records. Each call creates a new handler; keep and reuse it, so the column types of a
     * table are read only once. The factory keeps no reference to the handler or the data source.
     * The table of a record is declared with annotations on its class, see
     * {@link com.github.toolarium.temporality.handler.jdbc.TemporalityTable}. If the DAO passed to a write is an
     * {@link com.github.toolarium.temporality.handler.jdbc.AbstractJdbcDaoService}, its table is used; otherwise the DAO is not used.
     * It uses the same maximum validTill as {@link #getTemporalityHandler()}, or the default if the maximum is after the year 9999.
     *
     * @param dataSource the data source
     * @return the JDBC temporality handler
     * @throws IllegalArgumentException if dataSource is null
     */
    public ITemporalityHandler getTemporalityJdbcHandler(DataSource dataSource) {
        return getTemporalityJdbcHandler(dataSource, null);
    }


    /**
     * Create a JDBC temporality handler of a data source with a query timeout, see {@link #getTemporalityJdbcHandler(DataSource)}.
     * A statement which takes longer, e.g. because it waits for the lock of another transaction, fails, and the write
     * throws a {@link com.github.toolarium.temporality.handler.jdbc.TemporalityDatabaseException}.
     *
     * @param dataSource the data source
     * @param queryTimeout the maximum time a statement may take, including the wait for a lock (rounded up to seconds); null for no timeout
     * @return the JDBC temporality handler
     * @throws IllegalArgumentException if dataSource is null, or queryTimeout is zero or negative
     */
    public ITemporalityHandler getTemporalityJdbcHandler(DataSource dataSource, Duration queryTimeout) {
        if (dataSource == null) {
            throw new IllegalArgumentException("dataSource must not be null");
        }
        return new TemporalityJdbcHandler(dataSource, handler::getMaxValidTill, queryTimeout);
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
