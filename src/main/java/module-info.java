/*
 * module-info.java
 *
 * Copyright by toolarium, all rights reserved.
 */

/**
 * The temporality handler. Only the API packages are exported; the implementation packages ({@code impl}) are internal.
 *
 * <p>The JDBC temporality handler reads the payload fields of a record class by reflection: a module with record classes
 * must open their package to this module, e.g. {@code opens com.example.records to com.github.toolarium.temporality.handler;}.</p>
 */
module com.github.toolarium.temporality.handler {
    requires transitive java.sql;
    requires org.slf4j;

    exports com.github.toolarium.temporality.handler;
    exports com.github.toolarium.temporality.handler.jdbc;
    exports com.github.toolarium.temporality.handler.util;
}
