/*
 * ReadmeExampleTest.java
 *
 * Copyright by toolarium, all rights reserved.
 */
package com.github.toolarium.temporality.handler.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.toolarium.temporality.handler.ITemporalityHandler;
import com.github.toolarium.temporality.handler.ITemporalityRecord;
import com.github.toolarium.temporality.handler.TemporalityHandlerFactory;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;


/**
 * Test the complete JDBC example of the README. If you change it here, change it in the README, too.
 */
public class ReadmeExampleTest {
    private static final String ARTICLE = "apple";
    private static final String CURRENCY = "CHF";


    /**
     * The second price ends the first one.
     *
     * @throws SQLException in case of an error
     */
    @Test
    public void completeExample() throws SQLException {
        final JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:readme_example;DB_CLOSE_DELAY=-1");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE price ("
                + "id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, "
                + "data_key VARCHAR(100) NOT NULL, "
                + "amount DECIMAL(10, 2), "
                + "currency VARCHAR(3), "
                + "valid_from TIMESTAMP(6) WITH TIME ZONE NOT NULL, "
                + "valid_till TIMESTAMP(6) WITH TIME ZONE)");
            statement.execute("CREATE INDEX price_idx ON price (data_key, valid_till)");
        }

        final PriceDAO dao = new PriceDAO(dataSource);
        final ITemporalityHandler handler = TemporalityHandlerFactory.getInstance().getTemporalityJdbcHandler(dataSource);
        final Instant first = Instant.parse("2027-01-01T00:00:00Z");
        final Instant second = Instant.parse("2027-06-01T00:00:00Z");
        handler.writeTemporalityRecord(new PriceRecord(null, ARTICLE, new BigDecimal("1.20"), CURRENCY, first, Instant.MAX), dao);
        handler.writeTemporalityRecord(new PriceRecord(null, ARTICLE, new BigDecimal("1.50"), CURRENCY, second, Instant.MAX), dao);

        final List<PriceRecord> records = dao.search(new PriceRecord(null, ARTICLE, null, null, null, null));
        records.sort((a, b) -> a.getValidFrom().compareTo(b.getValidFrom()));
        assertEquals(List.of(
            new PriceRecord(1L, ARTICLE, new BigDecimal("1.20"), CURRENCY, first, second),
            new PriceRecord(2L, ARTICLE, new BigDecimal("1.50"), CURRENCY, second, ITemporalityHandler.DEFAULT_MAX_VALID_TILL)), records);
    }


    /**
     * The DAO of the example.
     */
    private static final class PriceDAO extends AbstractJdbcDaoService<PriceRecord> {

        /**
         * Constructor
         *
         * @param dataSource the data source
         */
        private PriceDAO(DataSource dataSource) {
            super(dataSource, PriceRecord.class);
        }


        /**
         * @see com.github.toolarium.temporality.handler.jdbc.AbstractJdbcDaoService#toRecord(java.sql.ResultSet)
         */
        @Override
        protected PriceRecord toRecord(ResultSet resultSet) throws SQLException {
            return new PriceRecord(resultSet.getLong("id"), resultSet.getString("data_key"),
                                   resultSet.getBigDecimal("amount"), resultSet.getString("currency"),
                                   getInstant(resultSet, "valid_from"), getInstant(resultSet, "valid_till"));
        }
    }


    /**
     * The record class of the example.
     */
    @TemporalityTable("price")
    private static final class PriceRecord implements ITemporalityRecord<PriceRecord, Long, String>, Cloneable {
        private Long primaryKey;
        private String article;
        private Instant validFrom;
        private Instant validTill;
        @TemporalityColumn("amount")
        private BigDecimal amount;
        @TemporalityColumn("currency")
        private String currency;


        /**
         * Constructor
         *
         * @param primaryKey the primary key
         * @param article the article
         * @param amount the amount
         * @param currency the currency
         * @param validFrom the valid from
         * @param validTill the valid till
         */
        private PriceRecord(Long primaryKey, String article, BigDecimal amount, String currency, Instant validFrom, Instant validTill) {
            this.primaryKey = primaryKey;
            this.article = article;
            this.amount = amount;
            this.currency = currency;
            this.validFrom = validFrom;
            this.validTill = validTill;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#getPrimaryKey()
         */
        @Override
        public Long getPrimaryKey() {
            return primaryKey;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#setPrimaryKey(java.lang.Object)
         */
        @Override
        public void setPrimaryKey(Long primaryKey) {
            this.primaryKey = primaryKey;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#getDataKey()
         */
        @Override
        public String getDataKey() {
            return article;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#getValidFrom()
         */
        @Override
        public Instant getValidFrom() {
            return validFrom;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#setValidFrom(java.time.Instant)
         */
        @Override
        public void setValidFrom(Instant validFrom) {
            this.validFrom = validFrom;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#getValidTill()
         */
        @Override
        public Instant getValidTill() {
            return validTill;
        }


        /**
         * @see com.github.toolarium.temporality.handler.ITemporalityRecord#setValidTill(java.time.Instant)
         */
        @Override
        public void setValidTill(Instant validTill) {
            this.validTill = validTill;
        }


        /**
         * @see java.lang.Object#clone()
         */
        @Override
        public PriceRecord clone() {
            try {
                return (PriceRecord) super.clone();
            } catch (CloneNotSupportedException e) {
                throw new InternalError(e);
            }
        }


        /**
         * @see java.lang.Object#hashCode()
         */
        @Override
        public int hashCode() {
            return Objects.hash(primaryKey, article, amount, currency, validFrom, validTill);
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
            PriceRecord other = (PriceRecord) obj;
            return Objects.equals(primaryKey, other.primaryKey) && Objects.equals(article, other.article)
                && Objects.equals(amount, other.amount) && Objects.equals(currency, other.currency)
                && Objects.equals(validFrom, other.validFrom) && Objects.equals(validTill, other.validTill);
        }


        /**
         * @see java.lang.Object#toString()
         */
        @Override
        public String toString() {
            return "PriceRecord [" + primaryKey + ", " + article + ", " + amount + ", " + currency + ", " + validFrom + ", " + validTill + "]";
        }
    }
}
