/*
 * TestDataSource.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.impl.jdbc;

import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.logging.Logger;
import javax.sql.DataSource;


/**
 * A data source for the tests: either it hands out a shared connection of a running transaction (like a
 * transaction-aware data source, closing it does nothing), or a new connection per call.
 */
public final class TestDataSource implements DataSource {
    private final ConnectionFactory connectionFactory;
    private final List<Connection> connections;


    /**
     * Creates a connection.
     */
    @FunctionalInterface
    public interface ConnectionFactory {
        /**
         * Create a connection.
         *
         * @return the connection
         * @throws SQLException in case of an error
         */
        Connection create() throws SQLException;
    }


    /**
     * Constructor
     *
     * @param connectionFactory the connection factory
     */
    private TestDataSource(ConnectionFactory connectionFactory) {
        this.connectionFactory = connectionFactory;
        this.connections = Collections.synchronizedList(new ArrayList<>());
    }


    /**
     * Create a data source which hands out the shared connection; closing it does nothing.
     *
     * @param connection the shared connection
     * @return the data source
     */
    public static TestDataSource shared(Connection connection) {
        Connection notClosing = (Connection) Proxy.newProxyInstance(TestDataSource.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
            if ("close".equals(method.getName())) {
                return null;
            }
            try {
                return method.invoke(connection, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
        return new TestDataSource(() -> notClosing);
    }


    /**
     * Create a data source which creates a new connection per call.
     *
     * @param connectionFactory the connection factory
     * @return the data source
     */
    public static TestDataSource newConnections(ConnectionFactory connectionFactory) {
        return new TestDataSource(connectionFactory);
    }


    /**
     * Get the handed out connections.
     *
     * @return the connections
     */
    public List<Connection> getConnections() {
        return connections;
    }


    /**
     * @see javax.sql.DataSource#getConnection()
     */
    @Override
    public Connection getConnection() throws SQLException {
        Connection connection = connectionFactory.create();
        connections.add(connection);
        return connection;
    }


    /**
     * @see javax.sql.DataSource#getConnection(java.lang.String, java.lang.String)
     */
    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return getConnection();
    }


    /**
     * @see javax.sql.CommonDataSource#getLogWriter()
     */
    @Override
    public PrintWriter getLogWriter() {
        return null;
    }


    /**
     * @see javax.sql.CommonDataSource#setLogWriter(java.io.PrintWriter)
     */
    @Override
    public void setLogWriter(PrintWriter out) {
        // NOP
    }


    /**
     * @see javax.sql.CommonDataSource#setLoginTimeout(int)
     */
    @Override
    public void setLoginTimeout(int seconds) {
        // NOP
    }


    /**
     * @see javax.sql.CommonDataSource#getLoginTimeout()
     */
    @Override
    public int getLoginTimeout() {
        return 0;
    }


    /**
     * @see javax.sql.CommonDataSource#getParentLogger()
     */
    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException();
    }


    /**
     * @see java.sql.Wrapper#unwrap(java.lang.Class)
     */
    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        throw new SQLException("Not a wrapper");
    }


    /**
     * @see java.sql.Wrapper#isWrapperFor(java.lang.Class)
     */
    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return false;
    }
}
