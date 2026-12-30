[![License](https://img.shields.io/github/license/toolarium/toolarium-temporality-handler)](https://github.com/toolarium/toolarium-temporality-handler/blob/master/LICENSE)
[![Maven Central](https://img.shields.io/maven-central/v/com.github.toolarium/toolarium-temporality-handler)](https://search.maven.org/artifact/com.github.toolarium/toolarium-temporality-handler)
[![javadoc](https://javadoc.io/badge2/com.github.toolarium/toolarium-temporality-handler/javadoc.svg)](https://javadoc.io/doc/com.github.toolarium/toolarium-temporality-handler)

# toolarium-temporality-handler

A Java library that manages the complete lifecycle of time-bounded (temporal) records. Instead of
overwriting data in place, it stores each version of a record with a validity interval (`validFrom` /
`validTill`) and automatically splits, terminates, or extends those intervals whenever a new version
is written.

The library handles all the edge cases of temporal data management (eight canonical cases, see below)
and makes all the insert, update, terminate, and delete decisions.

**There are two implementations:**

- **Database handling (recommended):** the JDBC handler does the work directly in your SQL database. It prevents overlaps when several threads or
  application instances write at the same time, and you need no SQL of your own. Available since 1.2.0, for the [supported databases](#supported-databases).
- **In-memory handling:** the handler loads the records with your own DAO, decides in memory what changes, and calls your DAO to store it. It works with any
  storage, but your application must prevent simultaneous writes of the same data key.

## At a glance

Both handlers store the same result, and you write records with the same call:

| | Database handling: JDBC handler (recommended) | In-memory handling: in-memory handler |
|---|---|---|
| **Use it if** | your records are in a [supported database](#supported-databases) | you have another storage, or want to keep your own DAO |
| **Get it** | `factory.getTemporalityJdbcHandler(dataSource)`, create it once and reuse it | `factory.getTemporalityHandler()` |
| **Record class** | implements `ITemporalityRecord`, plus `@TemporalityTable` and `@TemporalityColumn` | implements `ITemporalityRecord` |
| **DAO** | extend `AbstractJdbcDaoService`, no SQL needed | you implement `IDAOService` |
| **Primary key of a new record** | leave it `null`, your database creates it | leave it `null`, your database creates it |
| **Simultaneous writes of the same data key** | the second write waits, so there are no overlaps | you need your own lock |
| **Write** | `handler.writeTemporalityRecord(record, dao)` | `handler.writeTemporalityRecord(record, dao)` |
| **Example** | [JDBC example](#complete-example) | [Quick start](#quick-start) |

`factory` is `TemporalityHandlerFactory.getInstance()`. Do you already use the library? See [Upgrading from 1.1.2 to 1.2.0](#upgrading-from-112-to-120).

### Supported databases

The in-memory handler works with any storage, because your DAO does the access. The JDBC handler is tested with these databases:

| Database | Tested version | Tested JDBC driver |
|---|---|---|
| PostgreSQL | 16 (16.16) | `org.postgresql:postgresql` 42.7.13 |
| Oracle | 21c (XE 21.3) | `com.oracle.database.jdbc:ojdbc11` 23.26.3.0.0 |
| MySQL | 8.0 (8.0.46) | `com.mysql:mysql-connector-j` 9.3.0 |
| MariaDB | 11.8 (11.8.10) | `org.mariadb.jdbc:mariadb-java-client` 3.5.3 |
| SQL Server | 2022 (CU27) | `com.microsoft.sqlserver:mssql-jdbc` 12.10.2.jre11 |
| H2 | 2.3.232 | included in H2 |

Other versions of these databases are not tested. Neither are compatible databases like CockroachDB, YugabyteDB or TiDB: their drivers can report PostgreSQL or MySQL, so
the handler may not recognise and reject them. **Other databases are not supported:** the JDBC handler rejects them with an `IllegalStateException` when you
create it, see [Support another database](#support-another-database). The library does not include a JDBC driver, add the one of your database.

---

## Table of Contents

Above: [At a glance](#at-a-glance), [Supported databases](#supported-databases)

1. [Core concepts](#core-concepts)
2. [Quick start](#quick-start)
3. [API reference](#api-reference)
   - [ITemporalityRecord](#itemporalityrecord)
   - [IDAOService](#idaoservice)
   - [TemporalityActionType](#temporalityactiontype)
   - [TemporalityHandlerFactory](#temporalityhandlerfactory)
4. [Normalizer](#normalizer)
   - [ITemporalityNormalizer](#itemporalitynormalizer)
   - [TemporalityPriority](#temporalitypriority)
5. [JDBC binding](#jdbc-binding)
6. [Temporal cases](#temporal-cases)
7. [Step-by-step example](#step-by-step-example)
8. [What the library covers](#what-the-library-covers)
9. [What the library does NOT cover](#what-the-library-does-not-cover)
10. [Thread safety](#thread-safety)
11. [Dependency setup](#dependency-setup)
12. [Upgrading from 1.1.2 to 1.2.0](#upgrading-from-112-to-120)
   - [A: Update and stay in memory](#a-update-and-stay-in-memory)
   - [B: Switch to the JDBC handler](#b-switch-to-the-jdbc-handler)
13. [Support another database](#support-another-database)
14. [Built with](#built-with)
15. [Versioning](#versioning)

---

## Core concepts

| Concept | Description |
|---|---|
| **Data key** | The logical identity of a piece of data (e.g. a configuration key, an entity ID). Multiple versions of the same data key can coexist, each covering a distinct time interval. |
| **Primary key** | The physical storage key of a single record row. Each version has its own primary key. Normally the database creates it (e.g. an identity column): leave it `null` in a new record. The primary key of a written record is only used to replace the stored record it matches (same `validFrom`, Case H). A stored record with the same interval is updated and keeps its own primary key (Case E1); otherwise the record is saved as a new row with a new primary key, so the row with that primary key keeps its history. |
| **validFrom** | Inclusive start of the interval during which this version is in effect. |
| **validTill** | Exclusive end of the interval. Use `Instant.MAX` for an open-ended ("forever") record: any end after the canonical maximum is replaced by this maximum before storage. The canonical maximum defaults to `9999-12-31T12:00:00Z` and can be changed via `TemporalityHandlerFactory.setMaxValidTill(Instant)`. With a later maximum, `9999-12-31T12:00:00Z` is an ordinary end. |

---

## Quick start

This example uses the in-memory handler. For the database handling see the [JDBC example](#complete-example).

### 1: Implement `ITemporalityRecord`

Your domain object must implement `ITemporalityRecord` and `Cloneable`:

```java
public class ConfigRecord implements ITemporalityRecord<ConfigRecord, Long, String>, Cloneable {

    private Long   primaryKey;
    private String key;        // data key
    private String value;
    private Instant validFrom;
    private Instant validTill;

    // constructor, getters, setters ...

    @Override public Long    getPrimaryKey()            { return primaryKey; }
    @Override public void    setPrimaryKey(Long key)    { this.primaryKey = key; }
    @Override public String  getDataKey()               { return key; }
    @Override public Instant getValidFrom()             { return validFrom; }
    @Override public void    setValidFrom(Instant v)    { this.validFrom = v; }
    @Override public Instant getValidTill()             { return validTill; }
    @Override public void    setValidTill(Instant v)    { this.validTill = v; }

    @Override
    public ConfigRecord clone() {
        try { return (ConfigRecord) super.clone(); }
        catch (CloneNotSupportedException e) { throw new InternalError(e); }
    }

    @Override
    public boolean equals(Object obj) {
        if (!(obj instanceof ConfigRecord)) {
            return false;
        }
        ConfigRecord other = (ConfigRecord) obj;
        // all fields, including the primary key
        return Objects.equals(primaryKey, other.primaryKey) && Objects.equals(key, other.key) && Objects.equals(value, other.value)
            && Objects.equals(validFrom, other.validFrom) && Objects.equals(validTill, other.validTill);
    }

    @Override
    public int hashCode() {
        return Objects.hash(primaryKey, key, value, validFrom, validTill);
    }
}
```

> **Important:** `equals()` must include `primaryKey` in its comparison. The handler uses
> `equals()` to detect whether a record is truly identical to an existing one (Case A).

### 2: Implement `IDAOService`

Bridge between the library and your persistence layer:

```java
public class ConfigRecordDAO implements IDAOService<ConfigRecord> {

    @Override
    public void write(TemporalityActionType actionType, ConfigRecord record) {
        // actionType tells you whether this is a CREATE, UPDATE, or TERMINATE;
        // use it for audit logs or optimistic-lock decisions.
        // record.getPrimaryKey() == null  →  INSERT, the database creates the primary key
        // record.getPrimaryKey() != null  →  UPDATE existing row
        myRepository.save(record);
    }

    @Override
    public void delete(ConfigRecord record) {
        myRepository.deleteById(record.getPrimaryKey());
    }

    @Override
    public List<ConfigRecord> search(ConfigRecord filter) {
        // Return all stored records for filter.getDataKey(), regardless of time range.
        return myRepository.findAllByKey(filter.getDataKey());
    }
}
```

### 3: Write records

```java
IDAOService<ConfigRecord> dao = new ConfigRecordDAO();
ITemporalityHandler handler = TemporalityHandlerFactory.getInstance().getTemporalityHandler();

// First version: valid from 2024-01-01 until forever
handler.writeTemporalityRecord(
    new ConfigRecord("smtpHost", "mail.example.com",
                     Instant.parse("2024-01-01T00:00:00Z"), Instant.MAX),
    dao);

// New version: valid from 2025-06-01 until forever
// → existing record is automatically terminated at 2025-06-01
handler.writeTemporalityRecord(
    new ConfigRecord("smtpHost", "relay.example.com",
                     Instant.parse("2025-06-01T00:00:00Z"), Instant.MAX),
    dao);
```

After these two calls the storage contains:

```
smtpHost = "mail.example.com"   [2024-01-01, 2025-06-01)
smtpHost = "relay.example.com"  [2025-06-01, MAX)
```

---

## API reference

### ITemporalityRecord

```
ITemporalityRecord<R, P, D>
```

| Type param | Role |
|---|---|
| `R` | The concrete record type (self-referential for `clone()`) |
| `P` | Primary key type (e.g. `Long`, `UUID`) |
| `D` | Data key type (e.g. `String`, custom enum) |

| Method | Description |
|---|---|
| `P getPrimaryKey()` | Physical storage key; `null` when the record has not been persisted yet. When writing, the handler uses it only to replace the stored record it matches (Case H). A stored record with the same interval is updated and keeps its own primary key (Case E1); otherwise the record is saved as a new record |
| `void setPrimaryKey(P key)` | Called by the handler to assign or clear the primary key |
| `D getDataKey()` | Logical identity used to locate existing versions. An own class as data key must implement `equals` and `hashCode` by value, otherwise overlapping records are saved. Records with `null` belong together |
| `Instant getValidFrom()` | Inclusive start of validity. Required for a new record; a stored record with `null` has an open start and is treated as starting before every new record |
| `void setValidFrom(Instant)` | Used when splitting or shifting a record's interval |
| `Instant getValidTill()` | Exclusive end of validity; use `Instant.MAX` or the configured canonical maximum (`9999-12-31T12:00:00Z` by default) for open-ended |
| `void setValidTill(Instant)` | Used when truncating a record's interval |
| `R clone()` | Deep copy; called before every mutation so originals are never changed in-place |

### IDAOService

```
IDAOService<R>
```

| Method | Description |
|---|---|
| `void write(TemporalityActionType, R)` | Persist a record. If `getPrimaryKey()` is null the storage layer must assign a new key. The record can be a copy of the one you passed to the handler, so a key set on it does not always reach the caller. |
| `void write(TemporalityActionType, List<R>)` | Optional: persist several records at once. The default calls `write` for each record; the normalizer uses it. Override it to save many records faster. |
| `void delete(R)` | Remove the record identified by its primary key. |
| `List<R> search(R filter)` | Return **all** stored records for `filter.getDataKey()`. The handler evaluates time ranges itself; do not pre-filter by date here. Each record must have its primary key, otherwise the write fails with an `IllegalStateException`. A data key `null` needs `IS NULL` in SQL. |
| `List<R> search(R filter, Instant validTillFrom)` | Optional: return only the records whose `validTill` is `null` or not before `validTillFrom`. The handler calls this method; by default it returns all records of `search(R)`. Override it to avoid loading the whole history on every write. |
| `ChronoUnit getTimestampPrecision()` | Optional: the precision in which the storage keeps `validFrom` and `validTill` (default `NANOS`). The handler truncates a new record to it before comparing. Override it if the storage keeps less (e.g. `MICROS` for most databases), otherwise writing the same record again is not recognised as unchanged. |

### TemporalityActionType

Passed to `IDAOService.write()` as a hint for audit/logging purposes. **Do not choose between SQL `INSERT`
and `UPDATE` by it:** only the primary key decides (`null` = insert, otherwise update). An `UPDATE` without
primary key is a new record, which would be lost by an SQL `UPDATE`.

| Value | Meaning |
|---|---|
| `CREATE` | A new record, without primary key: the new record itself if the search found no stored record to consider, or the rest of a split or trimmed record |
| `UPDATE` | The new record, if there are stored records to consider. Usually it has no primary key yet and must be inserted; with a primary key it replaces that stored record. The normalizer uses it for a stored record whose `validTill` is set to the maximum |
| `TERMINATE` | An existing record changes (it carries its primary key): its validity is shortened, or it is replaced by the new record with the same `validFrom` (Case H) |

### TemporalityHandlerFactory

```java
ITemporalityHandler handler = TemporalityHandlerFactory.getInstance().getTemporalityHandler();
```

- Singleton factory, thread-safe (initialization-on-demand holder).
- Returns a single shared `TemporalityHandlerImpl`, safe to call concurrently from any thread.

**Entry point:**

```java
int written = handler.writeTemporalityRecord(record, daoService);
```

Throws `IllegalArgumentException` if `record`, `daoService`, `validFrom`, or `validTill` is `null`,
or if `validFrom >= validTill` (reversed or zero-length interval). Before this check both are truncated to the precision of the storage
(`getTimestampPrecision()`) and `validTill` is capped to the canonical maximum, so a `validFrom` at or after the maximum is always rejected (see `setMaxValidTill`).
Throws `IllegalStateException`, before anything is changed, if the DAO returns a stored record without primary key.

Returns the number of DAO operations performed (writes + deletes). A return value of `0` means the
record was identical to what is already stored (Case A, no-op). Records of zero length, which the normalizer leaves, are deleted by the
next write whose interval covers them; these deletions count, too.

**Configuring the canonical maximum date (optional):**

```java
// set a custom maximum (call once at startup, before concurrent writes)
TemporalityHandlerFactory.getInstance()
    .setMaxValidTill(Instant.parse("2099-12-31T00:00:00Z"));

// read the current maximum
Instant max = TemporalityHandlerFactory.getInstance().getMaxValidTill();
```

Any `validTill` strictly greater than the configured maximum is capped to it automatically, both
for incoming records and for records returned by `IDAOService.search()`. The default maximum is
`9999-12-31T12:00:00Z`. Call `setMaxValidTill` once at application startup, before concurrent
writes begin.

> **Warning:** `setMaxValidTill` can be called at any time, but lowering the maximum is destructive.
> On the next write of each data key, stored records whose `validFrom` is at or after the new maximum
> are **deleted**, and records whose `validTill` is after it are **capped** to it. This cannot be
> undone by raising the maximum again. Choose the value once and keep it stable.

---

## Normalizer

The normalizer removes the overlaps between the stored records of **one data key**. Gaps between the records stay. A record without `validFrom` is
ignored and stays as it is, also if it overlaps. It is the complement to
`writeTemporalityRecord`: instead of ingesting one new record it reconciles an entire set of
existing records that were written without temporal consistency checks (e.g. bulk imports, data
migrations, or merges from multiple sources).

### Usage

```java
// 1. Load all records for one data key
List<ConfigRecord> records = dao.search(new ConfigRecord("smtpHost", ...));

// 2. Normalize: the dao receives UPDATE / TERMINATE / CREATE callbacks
ITemporalityNormalizer normalizer =
    TemporalityHandlerFactory.getInstance().getTemporalityNormalizer();
normalizer.normalize(records, dao);
```

The records in the list should have a primary key (i.e. they are persisted). A record with a `null`
primary key is treated as not stored yet: it takes part in the timeline like the others, and what is left of
it is inserted with `CREATE`. So a stored record must not be passed without its primary key, otherwise it is
stored twice. A record without primary key and without a usable validity (no `validFrom`, or `validTill` not after it) is not
stored; the number of these records is logged as a warning. All records must have exactly the same data key: a database returns a `CHAR(n)` data
key filled up with spaces, so give new records the data key of a loaded one.

### What the normalizer does

1. Computes the consistent timeline from the input records using the configured priority
   (default: latest `validFrom` wins when intervals overlap). The input records are never modified.
2. Asserts that the resulting timeline is overlap-free before writing anything (throws
   `IllegalStateException` otherwise; this indicates a bug in the priority logic).
3. Records that survived are not written again, unless their `validTill` was open-ended or after the
   maximum: then `dao.write(UPDATE, copy)` stores it capped to the maximum.
4. Calls `dao.write(TERMINATE, copy)` for every record which is covered completely or partly by a
   record with a higher priority, or which starts at or after the maximum or after its own `validTill`, on a copy whose
   `validTill` is set to its own `validFrom` (zero-length = tombstone).
5. Calls `dao.write(CREATE, segment)` for every new trimmed segment produced by the timeline,
   with `primaryKey = null` so the storage layer assigns a new key.

> **Unique constraints:** a terminated record stays stored with `validTill = validFrom`, and a segment it keeps can start at the
> same time. So the table must not have a unique constraint on the data key with `validFrom` or `validTill`, otherwise
> `normalize` can fail.

> **Important:** call `normalize` in a transaction. Without one, a failure during step 4 or 5 loses the
> periods of the segments which are not inserted yet: a retry with newly loaded records does not see them any more.

**Example: two overlapping records, latest-start wins:**

```
Before:
  A [Jan–Mar)   pk=1   value="old"
  B [Feb–Mar)   pk=2   value="new"   ← starts later → higher priority

After normalize():
  dao.write(TERMINATE, copy of A)                  // pk=1, validTill set to validFrom
                                                   // B (pk=2) is unchanged: not written
  dao.write(CREATE,   [Jan–Feb) copy of A, pk=null)   // trimmed leading segment inserted
```

### Custom priority

Pass a `Comparator` as the third argument to override the default priority:

```java
// Earliest-start-wins
normalizer.normalize(records, dao,
    TemporalityPriority.<ConfigRecord>latestStart().reversed());

// Source-ranked priority ("official" beats "import" beats "legacy"; unknown or no source comes last)
List<String> ranking = Arrays.asList("official", "import", "legacy");
Comparator<String> sourceRank = Comparator.comparingInt(source -> {
    int rank = ranking.indexOf(source);
    if (rank < 0) {
        return ranking.size();
    }
    return rank;
});
normalizer.normalize(records, dao,
    TemporalityPriority.byGroup(ConfigRecord::getSource, sourceRank));
```

### ITemporalityNormalizer

```
ITemporalityNormalizer
```

| Method | Description |
|---|---|
| `normalize(records, dao)` | Normalize using the default priority (latest `validFrom` wins) |
| `normalize(records, dao, priority)` | Normalize using the supplied comparator; the highest-priority record is first in comparator order |

Both methods throw `IllegalArgumentException` if any argument is `null` or the records have different data keys, and `IllegalStateException`
if the resulting timeline still contains overlaps.

### TemporalityPriority

Utility class (`com.github.toolarium.temporality.handler.util`) with factory methods for common
priority strategies. All comparators order the **highest-priority record first**.

| Method | Description |
|---|---|
| `latestStart()` | The record with the most recent `validFrom` wins when intervals overlap |
| `latestStart().reversed()` | Earliest-start-wins |
| `byGroup(groupFn, groupOrder)` | Records ranked by their group; within the same group, latest start wins |
| `groupsByCurrentStart(records, groupFn, now, tieBreaker)` | Orders *groups* by the `validFrom` of their currently valid record; groups without a currently valid record come last |

---

## JDBC binding

The JDBC handler gives the same result as the in-memory handler (same stored rows, same return
value, same exceptions), but it works directly in the database: it runs set-based SQL statements
instead of loading the records of a data key into Java.

### Complete example

**1: Create the table** (here for PostgreSQL; other databases: [Table requirements](#table-requirements))

```sql
CREATE TABLE price (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    data_key   VARCHAR(100) NOT NULL,
    amount     DECIMAL(10, 2),
    currency   VARCHAR(3),
    valid_from TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    valid_till TIMESTAMP(6) WITH TIME ZONE
);
CREATE INDEX price_idx ON price (data_key, valid_till);
```

**2: Annotate the record class**

```java
@TemporalityTable("price")                 // the table name
public class PriceRecord implements ITemporalityRecord<PriceRecord, Long, String>, Cloneable {

    // no annotation: these four are known from the interface
    private Long primaryKey;               // column id
    private String article;                // column data_key
    private Instant validFrom;             // column valid_from
    private Instant validTill;             // column valid_till

    // your own data: each field needs @TemporalityColumn with its column name
    @TemporalityColumn("amount")
    private BigDecimal amount;
    @TemporalityColumn("currency")
    private String currency;

    public PriceRecord(Long primaryKey, String article, BigDecimal amount, String currency, Instant validFrom, Instant validTill) {
        this.primaryKey = primaryKey;
        this.article = article;
        this.amount = amount;
        this.currency = currency;
        this.validFrom = validFrom;
        this.validTill = validTill;
    }

    @Override
    public String getDataKey() {
        return article;
    }

    // the other getters and setters, clone(), equals() and hashCode() as in the quick start, with the fields of this class
}
```

The whole class is in the test [ReadmeExampleTest](src/test/java/com/github/toolarium/temporality/handler/jdbc/ReadmeExampleTest.java).

| Rule | Reason |
|---|---|
| Annotate every field which `equals()` compares, except primary key, data key, `validFrom` and `validTill` | A field without annotation is not stored, and a change of it is not noticed |
| Do not annotate primary key, data key, `validFrom` and `validTill` | Each column can be used only once |
| Annotate at least one field | Otherwise the class is rejected with an `IllegalArgumentException` |
| Use types like `String`, `BigDecimal`, `Boolean`, `Integer`, `Long` or `LocalDate`, but no enum and no `Instant` | The database driver must know the type, see [Table requirements](#table-requirements) |

If your columns have other names, set them in the annotation. Only the table name is required, the others have these defaults:

```java
@TemporalityTable(value = "price", primaryKey = "id", dataKey = "data_key",
                  validFrom = "valid_from", validTill = "valid_till", precision = ChronoUnit.MICROS)
```

`validFrom` and `validTill` of a new record are truncated to the `precision`.

**3: Create the DAO** (it only maps a row to a record)

```java
public class PriceDAO extends AbstractJdbcDaoService<PriceRecord> {
    public PriceDAO(DataSource dataSource) {
        super(dataSource, PriceRecord.class);
    }

    @Override
    protected PriceRecord toRecord(ResultSet resultSet) throws SQLException {
        return new PriceRecord(resultSet.getLong("id"), resultSet.getString("data_key"),
                               resultSet.getBigDecimal("amount"), resultSet.getString("currency"),
                               getInstant(resultSet, "valid_from"), getInstant(resultSet, "valid_till"));
    }
}
```

**4: Write records**

```java
// create both once and reuse them
PriceDAO dao = new PriceDAO(dataSource);
ITemporalityHandler handler = TemporalityHandlerFactory.getInstance().getTemporalityJdbcHandler(dataSource);

// the primary key is null: the database creates it
handler.writeTemporalityRecord(new PriceRecord(null, "apple", new BigDecimal("1.20"), "CHF",
    Instant.parse("2027-01-01T00:00:00Z"), Instant.MAX), dao);
handler.writeTemporalityRecord(new PriceRecord(null, "apple", new BigDecimal("1.50"), "CHF",
    Instant.parse("2027-06-01T00:00:00Z"), Instant.MAX), dao);
```

After these two calls the table contains:

```
apple  1.20 CHF  [2027-01-01, 2027-06-01)
apple  1.50 CHF  [2027-06-01, MAX)
```

A statement may take 30 seconds at most, including the wait for the lock of another write (exceptions for H2 and Oracle: see
[Details](#details)). To set another timeout:

```java
factory.getTemporalityJdbcHandler(dataSource, Duration.ofSeconds(10));
```

### Details

The handler uses the same maximum `validTill` as the factory. The databases store dates up to the year 9999, so it
uses the default `9999-12-31T12:00:00Z` instead of a later maximum (e.g. `Instant.MAX`). The database type is detected from
the connection. Each call of the factory creates a new handler: keep it and reuse it, so the column
types of a table are read only at the first write and then again every ten minutes.

A statement which takes longer than the query timeout (30 seconds by default), e.g. because it waits for the lock of another
transaction, fails, and the write throws a `TemporalityDatabaseException`. `null` as timeout switches it off, which is not recommended: a write then waits as long
as the database lets it, and waiting writes can use up the connection pool. On H2 the wait for a lock ends only after H2's own lock timeout
(`LOCK_TIMEOUT`), not after the query timeout. On Oracle the handler locks with `FOR UPDATE WAIT n`
(n = the query timeout in seconds), so Oracle itself ends the wait; only when two writes insert the lock
row of the same new data key at the same moment, the second one waits until the first transaction ends.

If the DAO passed to a write is an `AbstractJdbcDaoService`, the handler writes into its table (e.g. a
table name given to its constructor); any other DAO is not used. The handler always uses its own data source,
so the DAO must belong to the same database; the handler can not check this.

`AbstractJdbcDaoService` implements `IDAOService` from the same annotations, so it also works with the in-memory handler and the normalizer.
It has its own optional query timeout, the last argument of the constructor
`super(dataSource, PriceRecord.class, null, Duration.ofSeconds(30))` (`null` = table name of the annotation).
If you override a `search` method, return only records of the requested data key: the handler does not check it again for this DAO.

The normalizer and the in-memory handler save a change with several DAO calls. The caller is
responsible for the transaction around them (e.g. a transaction-aware `DataSource` of Spring or
JTA); otherwise each call commits on its own, and a failure in the middle leaves a partial change.

The normalizer passes consecutive changes of the same kind together, with `write(TemporalityActionType, List<R>)`. `AbstractJdbcDaoService` saves them in
batches and does not call the `write` of a single record for that, so if you override one of them, override both.

If a record to terminate was deleted in the meantime by another transaction, the DAO throws a
repeatable `TemporalityDatabaseException` instead of inserting it again (see [Error handling](#error-handling)).
On MySQL and MariaDB, do not set the driver option `useAffectedRows=true`: an update without a change would then look
like a deleted record.

### Transactions and locking

- If the connection is in auto-commit mode, the write runs in its own transaction: it commits, or
  rolls back on an error. If the database ends it because of a deadlock, the write is repeated, up to five
  times in total.
- If auto-commit is off (e.g. a transaction-aware `DataSource` of Spring or JTA), the write joins
  the caller's transaction and does not commit. If the write fails, its own changes are undone with a
  savepoint, and the caller's earlier changes are kept. The caller must still roll back the transaction
  after an exception if the connection has no savepoints (e.g. in a distributed XA transaction; otherwise a
  partial change is committed), and after a repeatable error, e.g. a deadlock: MySQL, MariaDB and SQL Server can then have undone
  the whole transaction, including the caller's earlier changes, so only the caller can repeat it.
- **Auto-commit off without a transaction loses the write:** if a connection pool hands out connections with
  auto-commit off and nobody commits, the write is usually rolled back without an error (it depends on the pool
  and driver). The library can not detect this, so either use auto-commit or call it in a transaction. The same applies to `AbstractJdbcDaoService`.
- On SQL Server (2016 or later), writes in a distributed XA transaction need the permission `VIEW SERVER STATE`
  for the database user. Without it, a write ends the XA transaction with an error.
- An own transaction runs with `READ COMMITTED`. If the connections of your pool have another isolation level (the default of
  MySQL and MariaDB is `REPEATABLE READ`), the handler changes and restores it on each write. Setting the pool to
  `READ COMMITTED` saves these calls.
- On MySQL and MariaDB each write reads all versions of the data key, on the other databases only those which end at or after the new `validFrom`.
  This avoids waits between different data keys, but writes become slower if a data key has tens of thousands of versions.
- Concurrent writes of the same data key wait for each other, so they never overlap, see [Lock table](#lock-table).

### Lock table

Two writes of the same data key must not run at the same time: both would read the same stored records, and the results could
overlap. Each write therefore locks the row of its data key in a lock table until its transaction ends. This also works for
the first writes of a new data key, in your own transaction and in a distributed XA transaction. Writes of
different data keys normally do not wait for each other. Exceptions:

- MySQL and MariaDB: if a write joins your transaction with REPEATABLE READ (their default), first writes of new data keys can
  wait for each other or end in a deadlock.
- SQL Server: the first write of a data key in an XA transaction can block the first writes of other data keys until it ends.
  While a table has only a few rows, writes of different data keys can also wait for each other.

There is nothing to set up: one table, `temporality_lock`, serves all record tables, and the handler creates it when it is
created itself, if it is missing. This needs a connection in another thread, so do not create the handler inside of a transaction or a
static initializer; after a minute without a connection it fails. To use another name, or to create the table yourself (e.g. with Flyway or Liquibase, or if the
database user must not create tables):

```java
TemporalityLockTable lockTable = new TemporalityLockTable()
    .setTableName("app.my_lock")   // default: temporality_lock
    .setAllowDdl(false);           // default: true, creates a missing table
ITemporalityHandler handler = TemporalityHandlerFactory.getInstance()
    .getTemporalityJdbcHandler(dataSource, TemporalityHandlerFactory.DEFAULT_QUERY_TIMEOUT, lockTable);
```

With `setAllowDdl(false)`, a missing table is an error, and its message contains the SQL statement to run:

| Database | Statement |
|---|---|
| PostgreSQL, H2 | `CREATE TABLE temporality_lock (lock_key VARCHAR(64) NOT NULL PRIMARY KEY)` |
| Oracle | `CREATE TABLE temporality_lock (lock_key VARCHAR2(64) NOT NULL PRIMARY KEY)` |
| MySQL, MariaDB | `CREATE TABLE temporality_lock (lock_key VARCHAR(64) NOT NULL PRIMARY KEY) ENGINE=InnoDB` |
| SQL Server | `CREATE TABLE temporality_lock (lock_key NVARCHAR(64) NOT NULL PRIMARY KEY)` |

- **All applications which write into the same record tables must use the same lock table**, and the same name of the record table
  (no synonym with another name); otherwise their writes do not wait for each other. If they connect with different database
  users or default schemas, set the name with its schema, e.g. `app.temporality_lock`.
- The database user needs the `SELECT`, `INSERT` and `UPDATE` privileges on it.
- It gets one small row per data key, with a hash and not the data key itself. The handler never deletes these rows.
- The handler runs its own transactions with READ COMMITTED and restores the isolation level afterwards; on MySQL and MariaDB
  (REPEATABLE READ by default) this needs the binary log format `ROW` or `MIXED` (`ROW` is the default of MySQL, `MIXED` of MariaDB).
- If a write joins your transaction, READ COMMITTED is recommended: it avoids the waits on MySQL and MariaDB described above. With a
  stricter isolation level your transaction can also work with outdated data; the write then fails with a repeatable `TemporalityDatabaseException`, and no overlap is stored.
- A deadlock is still possible, e.g. if two transactions write several data keys in a different order. The handler repeats only
  a write in its own transaction, see [Error handling](#error-handling).

### Error handling

The JDBC handler and `AbstractJdbcDaoService` throw a database error as `TemporalityDatabaseException`; the cause is the
original `SQLException`, if there is one. The handler repeats its own transaction after a deadlock. In all other cases
`isRepeatable()` tells what to do, on every database:

- `true`: a conflict with another transaction, a timeout, a lost connection, no free connection or an overloaded database (e.g. too many connections). Roll back your transaction, if there is one, and repeat it, but only a limited number of times, e.g. three.
- `false`: any other error, e.g. a missing table. Repeating does not help. If only the connection failed after the commit, the
  message says that the record is written.

If writing several records with `AbstractJdbcDaoService` (used by the normalizer) fails in auto-commit mode, a part of the records can be stored already. If one of
several records has no primary key, `isRepeatable()` is then always `false`, because repeating could store it twice. Use a transaction to avoid this.

If the connection is lost during the commit, nobody knows whether the change is stored, and the message says so. A write with the JDBC
handler can be repeated, and an update or delete with the DAO, too. For an insert with `AbstractJdbcDaoService` (record without primary key, auto-commit)
`isRepeatable()` is `false`, because it could be stored twice: read the stored records first.

### Table requirements

The table is created by you (e.g. with Flyway or Liquibase). The library reads the real column
types and compares each payload column accordingly. The payload columns must compare the same
way the record's `equals()` does; otherwise a changed record can be treated as unchanged (Case A).

| Database | Validity columns | Text payload | Large text / binary |
|---|---|---|---|
| PostgreSQL | `TIMESTAMP(6) WITH TIME ZONE` | `VARCHAR` | `TEXT` / `BYTEA` |
| Oracle | `TIMESTAMP(6) WITH TIME ZONE` | `VARCHAR2` | `CLOB` / `BLOB` |
| MySQL, MariaDB | `DATETIME(6)` (`TIMESTAMP` ends in 2038), contains UTC | `VARCHAR ... COLLATE utf8mb4_bin` | `LONGTEXT COLLATE utf8mb4_bin` / `LONGBLOB` |
| SQL Server | `DATETIMEOFFSET(6)` | `VARCHAR ... COLLATE Latin1_General_CS_AS` | `TEXT COLLATE Latin1_General_CS_AS` / `IMAGE` |
| H2 | `TIMESTAMP(6) WITH TIME ZONE` | `VARCHAR` | `CLOB` / `BLOB` |

- `valid_from` must be `NOT NULL`; `valid_till` may be `NULL` (open end).
- The handler and `AbstractJdbcDaoService` check the types of both validity columns. Another type, e.g. one without time zone, is rejected with an
  `IllegalStateException` before anything is changed, because the validity could be wrong by hours. On MySQL and MariaDB nobody can see in a `DATETIME`
  column whether it contains UTC or local time: check that yourself, see [Existing times which are not in UTC](#existing-times-which-are-not-in-utc).
- On MySQL and MariaDB, `valid_from` and `valid_till` contain UTC, independent of the time zone of the application. Read them with
  `getInstant` in `toRecord`; in your own SQL, compare them with UTC values. For an `OffsetDateTime` as key or payload the driver
  still uses the time zone of the connection, so prefer a `LocalDateTime` there.
- The primary key is generated by the database (e.g. an identity column, `AUTO_INCREMENT`, or a
  sequence default on SQL Server): the handler inserts new rows without a primary key.
- Create an index on `(data_key, valid_till)`. The handler locks and reads the rows of a data key with these columns;
  without the index every write scans the table, and MySQL, MariaDB and SQL Server then lock far more rows than
  those of one data key.
- Text must compare case-sensitively (see the collations above), as `String.equals` does. Trailing spaces
  count, also on SQL Server, MySQL and MariaDB, which ignore them in a comparison: `"a"` and `"a "` are
  different payloads and different data keys.
- On SQL Server, a text payload is compared exactly, whatever collation its column has: many collations treat e.g. two emojis or full-width and
  normal characters as equal.
- On SQL Server, the primary key and data key columns can be `VARCHAR` or `NVARCHAR` with any case-sensitive collation, also an
  SQL collation (`SQL_...`): the handler compares it so that the index is used. If the table name is a
  synonym, the collation is not known; then use a Windows collation or `NVARCHAR`. While a table has only a few
  rows, SQL Server can scan it anyway, and writes of different data keys can wait for each other.
- Primary key, data key and payload fields need a Java type which the JDBC driver can bind: `String`, `byte[]`,
  `Boolean`, integer types, `BigDecimal`, `UUID`, `LocalDate`, `LocalDateTime` or `OffsetDateTime` (depending on the database).
  An enum or an `Instant` is rejected with an `IllegalArgumentException`; use e.g. the name of the enum as `String`
  and an `OffsetDateTime`.
- A time as data key must not be more precise than microseconds, see [Precision of times](#precision-of-times).
- On Oracle, an empty text as data key is rejected with an `IllegalArgumentException`, because Oracle stores it as `NULL`. For the same
  reason the JDBC handler treats an empty text or `byte[]` and `null` as the same payload there; the in-memory handler writes such a record again.
- `CHAR(n)` columns are compared without trailing spaces: `equals()` must ignore them too. In a `CHAR(n)` data key column trailing spaces are ignored as well.
- `BINARY(n)` columns are filled up with zeros by MySQL, MariaDB, SQL Server and H2: `equals()` must ignore trailing zeros, otherwise the
  in-memory handler writes an unchanged record again.
- The database compares a `BigDecimal` payload by its value, so `1.2` and `1.20` are the same. `BigDecimal.equals` treats them as different: the in-memory
  handler then writes the record again, the JDBC handler does not. Use the scale of the column to get the same result.
- Other `byte[]` payloads must be compared with `Arrays.equals` in `equals()`. If `equals()` compares the data key, it must do so by value, too
  (`byte[]`, `BigDecimal` with another scale); otherwise the in-memory handler writes an unchanged record again.
- Floating point (`FLOAT`, `REAL`, `DOUBLE`), `JSON` and `XML` payload columns are rejected with an
  `IllegalStateException`, because the database can not compare them exactly.

### Precision of times

Java times can have nanoseconds, but most databases store only microseconds and may round the rest. The JDBC handler and
`AbstractJdbcDaoService` therefore work with microseconds:

| Time used as | More precise than microseconds, e.g. `12:00:00.123456789` |
|---|---|
| `validFrom`, `validTill` | Truncated to the `precision` of `@TemporalityTable` (default `ChronoUnit.MICROS`) |
| Data key | Rejected with an `IllegalArgumentException`: after rounding, two different data keys could become the same one and their records could overlap |
| Payload | Not checked: truncate it yourself, otherwise an unchanged record can be written again |

Truncate a data key before you use it, for writing and for searching:

```java
LocalDateTime dataKey = time.truncatedTo(ChronoUnit.MICROS);
```

If a column stores less than microseconds, e.g. `DATETIME` on MySQL (seconds) or on SQL Server (about 3 milliseconds), use only values
which the column can store exactly. The handler does not check this.

The in-memory handler with your own DAO does not reject such data keys; there, your DAO is responsible for the precision, see
`getTimestampPrecision()` in [IDAOService](#idaoservice) for the validity.

### Limitations

- The data key is a single column.
- Each column can be used only once, and a record class needs at least one `@TemporalityColumn` field; otherwise it is rejected
  with an `IllegalArgumentException`.
- Table and column names are used as given (not quoted). Only plain SQL names are accepted (letters,
  digits, `_`, `$`, `#` except on MySQL and MariaDB, optionally `schema.table`); anything else is rejected with an `IllegalArgumentException`.
- A `validFrom` before the year 1 is rejected with an `IllegalArgumentException`.
- A primary key generated by the database is not set back on the record.
- Only writes with the JDBC handler use the lock table. The in-memory handler, the normalizer and your own SQL do not wait for them: if they
  change the same records, use a lock of your own around all of them, also around the writes with the JDBC handler.
- The normalizer still works in memory through the `IDAOService`.
- On the module path, the library is the module `com.github.toolarium.temporality.handler`. It reads the
  payload fields of a record by reflection, so a module with record classes must open their package to it:
  `opens com.example.records to com.github.toolarium.temporality.handler;`.

### Database tests

The normal build tests the JDBC handler on H2. The tests on PostgreSQL, Oracle, MySQL, MariaDB
and SQL Server are integration tests in `src/integration`. They run in containers (Testcontainers) and
fail if no container engine is running:

```
cb integration
cb integration --tests "*TemporalityJdbcOracleTest"
```

---

## Temporal cases

The diagram notation is: time flows left → right. Each row shows the **before** state (1) and the
**after** state (2) once the new record `B` is written.

---

### Case A: Identical record (no-op)

```
1)  <-------(A)------->
2)  <-------(A)------->   (unchanged)
```

New record is equal to the stored record (same data key, same interval, same data). The primary key of the new
record does not matter: it can be missing or differ. Nothing is written. `writeTemporalityRecord` returns `0`.

---

### Case B: New record starts after existing ends

```
1)  <--(A)-->
2)  <--(A)-->  <--(B)-->
```

The new record's `validFrom` is after the existing record's `validTill`. There is no overlap.
The existing record is not touched; the new record is inserted.

---

### Case C: New record ends before or exactly when existing starts

```
1)           <--(A)-->
2)  <--(B)-->  <--(A)-->
```

The new record's `validTill` is less than or equal to the existing record's `validFrom`. There is
no overlap. The existing record is not touched; the new record is inserted.

---

### Case D: New record starts inside existing, ends later

```
1)  <------(A)------>
2)  <-(A)-><----(B)---->
```

The existing record is truncated: its `validTill` is set to the new record's `validFrom`.
The new record is then inserted.

---

### Case E: New record starts earlier, ends inside existing

```
1)        <------(A)-->
2)  <-(B)--><----(A)-->
```

The existing record's `validFrom` is shifted forward to the new record's `validTill`.
The new record is inserted.

Special sub-case **E1**: if the new record's `validTill` equals the existing record's `validTill`, the new record replaces the
existing one. If the existing record starts later, it lies within the new record: it is deleted and the new record is inserted (Case G).
If both have the same interval, but the new record has other data and another primary key, the existing record is updated in-place and keeps its
primary key.

---

### Case F: New record is fully contained within existing

```
1)  <-----------(A)----------->
2)  <-(A)-><-(B)-><-----(A)--->
```

The existing record is split into two parts:

- **Left part**: original record, `validTill` truncated to new record's `validFrom`.
- **New record**: inserted as-is.
- **Right part**: clone of original record, `validFrom` advanced to new record's `validTill`, new
  primary key assigned by storage.

---

### Case G: New record spans multiple existing records

```
1)  <-(A)-><-(B)-><-(C)->
2)  <----------(D)------->
```

All existing records that are fully contained within the new record's interval are **deleted**.
This includes records that start after the new record's `validFrom` and end at or before the new
record's `validTill` (equal `validTill` is covered). The new record is inserted covering the
entire span.

---

### Case H: Same `validFrom`, new record ends earlier

```
1)  <-----------(A)----------->
2)  <-----(B)----><-----(A)--->
```

The existing record is updated in-place (primary key preserved, data replaced with new record's
data, `validTill` updated). If the existing record extended beyond the new record's `validTill`, a
**remainder** clone of the old record is inserted with `validFrom = newRecord.validTill` and a new
primary key.

If the two intervals are identical (same `validFrom` and same `validTill`), the record is updated
in-place (functionally equivalent to Case A with changed data).

---

## Step-by-step example

Below is a complete, self-contained walkthrough that demonstrates Cases D and H together.

```java
IDAOService<ConfigRecord> dao    = new ConfigRecordDAO();
ITemporalityHandler       handler = TemporalityHandlerFactory.getInstance().getTemporalityHandler();

Instant t1 = Instant.parse("2024-01-01T00:00:00Z");
Instant t2 = Instant.parse("2025-01-01T00:00:00Z");
Instant t3 = Instant.parse("2026-01-01T00:00:00Z");

// Step 1: create initial record [t1, MAX)
handler.writeTemporalityRecord(new ConfigRecord("host", "alpha", t1, Instant.MAX), dao);
// Storage: alpha [t1, MAX)

// Step 2: write a record that starts inside → Case D
// alpha is truncated; beta is appended
handler.writeTemporalityRecord(new ConfigRecord("host", "beta", t2, Instant.MAX), dao);
// Storage: alpha [t1, t2)
//          beta  [t2, MAX)

// Step 3: write a short record with the validFrom of beta → Case H
// gamma replaces beta, the rest of beta is kept
handler.writeTemporalityRecord(new ConfigRecord("host", "gamma", t2, t3), dao);
// Storage: alpha [t1, t2)     (unchanged)
//          gamma [t2, t3)     (replaced beta)
//          beta  [t3, MAX)    (remainder)

// Step 4: replace gamma with the same validFrom but an earlier validTill → Case H
Instant t25 = Instant.parse("2025-07-01T00:00:00Z");
handler.writeTemporalityRecord(new ConfigRecord("host", "delta", t2, t25), dao);
// Storage: alpha [t1,  t2)    (unchanged)
//          delta [t2,  t25)   (replaced gamma)
//          gamma [t25, t3)    (remainder of gamma)
//          beta  [t3,  MAX)   (unchanged)
```

---

## What the library covers

- **All temporal record mutations** via a single method: `writeTemporalityRecord`.
- **Eight canonical overlap cases** (A–H) including remainder preservation when an existing record
  extends beyond a newly written record that shares the same `validFrom`.
- **Any record type** via generics: primary key, data key, and record type are all type parameters.
- **Any persistence backend** via the `IDAOService` interface (relational DB, NoSQL, in-memory map, etc.).
- **Audit hints** via `TemporalityActionType` passed to every `write()` call of the DAO. The JDBC handler does not call the DAO.
- **Open-ended intervals** using `Instant.MAX` for "valid forever"; it is replaced by the canonical maximum before storage.
- **Automatic max-date enforcement**: any `validTill` exceeding the configured maximum is capped; DB entries beyond the maximum are corrected or deleted on the next write touching that key.
- **Configurable canonical maximum date** via `TemporalityHandlerFactory.setMaxValidTill(Instant)` (default `9999-12-31T12:00:00Z`).
- **Normalizer** (`ITemporalityNormalizer`) to reconcile already-persisted overlapping records into a consistent timeline, with pluggable priority strategies via `TemporalityPriority`.

---

## What the library does NOT cover

| Concern | Notes |
|---|---|
| **Persistence** | You must implement `IDAOService`. For JDBC, `AbstractJdbcDaoService` does most of it (see [JDBC binding](#jdbc-binding)). |
| **Transactions** | Temporal mutations may result in multiple DAO calls. Wrapping them in a transaction is the caller's responsibility. |
| **Concurrency / optimistic locking** | Concurrent writes to the same data key are not coordinated by the in-memory handler: take a lock per data key which also works for the first record of a new data key (`SELECT ... FOR UPDATE` on the records does not). The JDBC handler does this in the database, see [Lock table](#lock-table). |
| **Bi-temporal modelling** | The library manages one time axis (valid time). It does not track transaction time / system time (the second axis of full bi-temporal modelling). |
| **Querying by point in time** | Reading "which record was valid at time T?" is not part of the library. Implement it as a separate query, not in `IDAOService.search()`: the handler needs all records there. |
| **Cascade / referential integrity** | The library operates on a single data key at a time. Cross-key constraints are the caller's responsibility. |
| **Schema migration** | No DDL or schema tooling is provided for your tables. The JDBC binding lists the required column types per database. |

---

## Thread safety

`TemporalityHandlerFactory.getInstance()` uses an initialization-on-demand holder, so the singleton
is created lazily and safely without any synchronization cost after the first access.

`getTemporalityHandler()` returns a single shared `TemporalityHandlerImpl` instance.
Calls of `writeTemporalityRecord` share no changeable data except the maximum `validTill`, so any number of threads can call it
at the same time.

The one mutable field, `maxValidTill`, is declared `volatile`. `setMaxValidTill` should be called
once at application startup, before concurrent writes begin. Changing it while writes are in
flight is safe at the JVM level but may cause some in-flight calls to use the old value and others
the new one.

Several threads can also share the normalizer, for different data keys. While a data key is normalized, nothing else may change
its records.

With the in-memory handler, concurrent writes to the **same data key** still require external
coordination (see [What the library does NOT cover](#what-the-library-does-not-cover)). The JDBC
handler does this itself with its [lock table](#lock-table).

Several threads can share one JDBC handler if the `DataSource` is thread-safe. They can also share one
`AbstractJdbcDaoService` if, in addition, your subclass keeps no changeable state of its own.

---

## Dependency setup

The library requires Java 21 or newer.

### Gradle

```groovy
dependencies {
    implementation "com.github.toolarium:toolarium-temporality-handler:1.2.0"
}
```

### Maven

```xml
<dependency>
    <groupId>com.github.toolarium</groupId>
    <artifactId>toolarium-temporality-handler</artifactId>
    <version>1.2.0</version>
</dependency>
```

---

## Upgrading from 1.1.2 to 1.2.0

These are two separate steps. The new version alone does not switch you to the JDBC handler.

| | A: Update and stay in memory | B: Switch to the JDBC handler |
|---|---|---|
| **When** | with the new version | optional, at any time later |
| **Your code** | normally no change | annotations, and another method to get the handler |
| **Your table** | no change | must meet the requirements; on MySQL and MariaDB the validity is stored in UTC |
| **Risk** | low | higher: test it with a copy of your data first |

Do A first, and B later as a step of its own.

### A: Update and stay in memory

Raise the version to `1.2.0` (see [Dependency setup](#dependency-setup)). **You don't have to change anything** if your database creates the primary keys (e.g. an identity column or a sequence) and
your DAO sets them on the records it reads. This is the normal case.

Check these points only if they apply to you:

| Only if | Change in 1.2.0 | What to do |
|---|---|---|
| your application creates the primary keys, not the database | a primary key which you set on a new record no longer reaches the DAO | create it in `IDAOService.write` if `getPrimaryKey()` is `null` |
| `IDAOService.search` returns stored records without primary key | the write fails with an `IllegalStateException`; before, overlapping records could be saved | set the primary key when you read the records |
| overlapping records with the same `validFrom` are already stored | a write with this `validFrom` removes the overlap and can delete the surplus records; before, the new record was stored several times | check your data before, e.g. with `TemporalityOverlapCheck.findOverlaps(records, 100)`, which stops after 100 overlaps |
| your DAO relies on being called for unchanged records by the normalizer | the normalizer no longer writes them | do not rely on it |
| your application uses the Java module path | the `impl` classes are no longer accessible | use `TemporalityHandlerFactory` |

The library requires Java 21 or newer. The [CHANGELOG](CHANGELOG.md) lists all changes.

### B: Switch to the JDBC handler

You get the handler with another method, the write call stays the same:

```java
ITemporalityHandler handler = factory.getTemporalityHandler();                // before
ITemporalityHandler handler = factory.getTemporalityJdbcHandler(dataSource);  // after
```

**Create the JDBC handler once at startup, outside of a transaction, and reuse it.** Do not call the method before each write: it creates a new
handler every time and accesses the database.

Then check these points:

1. **Record class:** add `@TemporalityTable` and `@TemporalityColumn`, see the [complete example](#complete-example).
2. **DAO:** you can keep it. You still pass it, but the handler does not call it: it writes directly into the table of
   `@TemporalityTable`. If your DAO does more than saving, e.g. an audit log, this no longer happens.
3. **Table:** the database must create the primary key, `valid_from` must be `NOT NULL`, and an index on data key and `valid_till` is needed.
   Compare the column types with the [table requirements](#table-requirements). If your DAO stored local times, convert them first, see
   [Existing times which are not in UTC](#existing-times-which-are-not-in-utc).
4. **Transactions:** a write joins your transaction only if the `DataSource` returns the connection of this transaction with auto-commit
   off, e.g. in Spring or JTA. Otherwise it commits on its own, see [Transactions and locking](#transactions-and-locking).
5. **Lock table:** the handler creates `temporality_lock` itself. If the database user must not create tables, create it
   yourself, see [Lock table](#lock-table).
6. **Switch all applications which write into the table at the same time.** The in-memory handler does not wait for the lock, so
   a mix can still store overlaps.

#### Existing times which are not in UTC

It depends on the type of the columns `valid_from` and `valid_till`:

| Column type | What to do |
|---|---|
| With time zone or offset (`TIMESTAMP WITH TIME ZONE`, `DATETIMEOFFSET`) | Nothing, if the stored offset is right: `00:00+02:00` and `22:00Z` are the same instant |
| MySQL, MariaDB: `DATETIME` with UTC | Nothing |
| MySQL, MariaDB: `TIMESTAMP` | Change the type to `DATETIME(6)`, see below |
| MySQL, MariaDB: `DATETIME` with local time | **Convert the values to UTC.** The handler reads them as UTC, so each validity would be wrong by the offset, **without an error** |
| PostgreSQL, Oracle, SQL Server, H2: without time zone (`TIMESTAMP`, `DATETIME2`, `DATE` on Oracle) | Change the column to the type with time zone, and state the zone of the old values in the conversion |

**Check** (example for the table `price`). First the column types:

```sql
-- PostgreSQL: "timestamp with time zone" is right
SELECT column_name, data_type FROM information_schema.columns
WHERE table_name = 'price' AND column_name IN ('valid_from', 'valid_till');

-- Oracle: "TIMESTAMP(6) WITH TIME ZONE" is right
SELECT column_name, data_type FROM user_tab_columns
WHERE table_name = 'PRICE' AND column_name IN ('VALID_FROM', 'VALID_TILL');

-- SQL Server: "datetimeoffset" is right
SELECT column_name, data_type FROM information_schema.columns
WHERE table_name = 'price' AND column_name IN ('valid_from', 'valid_till');

-- MySQL, MariaDB: "datetime" is right, if it contains UTC
SELECT column_name, data_type FROM information_schema.columns
WHERE table_schema = DATABASE() AND table_name = 'price' AND column_name IN ('valid_from', 'valid_till');
```

If the types are right, check a record whose validity you know, because the old DAO could have stored a wrong offset or a local time:

```sql
-- PostgreSQL, Oracle, SQL Server (only for columns with time zone)
SELECT valid_from AT TIME ZONE 'UTC' FROM price WHERE id = 1;

-- MySQL, MariaDB
SELECT valid_from FROM price WHERE id = 1;
```

A record which is valid from 2027-06-01 00:00 in Zurich must show `2027-05-31 22:00`. Then there is nothing to convert.

**Convert a column without time zone**, with the zone in which the application stored the times:

```sql
-- PostgreSQL, the same for valid_till
ALTER TABLE price ALTER COLUMN valid_from TYPE TIMESTAMP(6) WITH TIME ZONE
    USING valid_from AT TIME ZONE 'Europe/Zurich';
```

Oracle can not change the type of a column which contains data, so new columns replace the old ones:

```sql
ALTER TABLE price ADD (valid_from_tz TIMESTAMP(6) WITH TIME ZONE, valid_till_tz TIMESTAMP(6) WITH TIME ZONE);
-- for DATE columns: FROM_TZ(CAST(valid_from AS TIMESTAMP), 'Europe/Zurich'), the same for valid_till
UPDATE price SET valid_from_tz = FROM_TZ(valid_from, 'Europe/Zurich'), valid_till_tz = FROM_TZ(valid_till, 'Europe/Zurich');
COMMIT;
-- check the new columns before you drop the old ones
DROP INDEX price_idx;
ALTER TABLE price DROP (valid_from, valid_till);
ALTER TABLE price RENAME COLUMN valid_from_tz TO valid_from;
ALTER TABLE price RENAME COLUMN valid_till_tz TO valid_till;
ALTER TABLE price MODIFY (valid_from NOT NULL);
CREATE INDEX price_idx ON price (data_key, valid_till);
```

SQL Server, for `DATETIME2` and `DATETIME`. It uses the zone names of Windows, `W. Europe Standard Time` is the one of Zurich and has summer time, too:

```sql
ALTER TABLE price ADD valid_from_tz DATETIMEOFFSET(6), valid_till_tz DATETIMEOFFSET(6);
GO
UPDATE price SET valid_from_tz = valid_from AT TIME ZONE 'W. Europe Standard Time',
                 valid_till_tz = valid_till AT TIME ZONE 'W. Europe Standard Time';
GO
-- check the new columns before you drop the old ones
DROP INDEX price_idx ON price;
ALTER TABLE price DROP COLUMN valid_from, valid_till;
GO
EXEC sp_rename 'price.valid_from_tz', 'valid_from', 'COLUMN';
EXEC sp_rename 'price.valid_till_tz', 'valid_till', 'COLUMN';
GO
ALTER TABLE price ALTER COLUMN valid_from DATETIMEOFFSET(6) NOT NULL;
CREATE INDEX price_idx ON price (data_key, valid_till);
```

**Convert local times in `DATETIME` columns** on MySQL and MariaDB. The type stays the same, only the values change:

```sql
-- must show 2027-05-31 22:00:00; NULL means that the time zone tables are not loaded
SELECT CONVERT_TZ('2027-06-01 00:00:00', 'Europe/Zurich', 'UTC');

-- dates which the UPDATE converts wrongly: write down the result, and set the right UTC values by hand after the UPDATE
SELECT id, valid_from, valid_till FROM price
WHERE valid_from < '1970-01-02' OR valid_from >= '2038-01-01'
   OR valid_till < '1970-01-02' OR (valid_till >= '2038-01-01' AND valid_till < '9999-12-31');

UPDATE price SET
    valid_from = CONVERT_TZ(valid_from, 'Europe/Zurich', 'UTC'),
    valid_till = CASE WHEN valid_till >= '9999-12-31' THEN '9999-12-31 12:00:00'
                      ELSE CONVERT_TZ(valid_till, 'Europe/Zurich', 'UTC') END;
```

A `TIMESTAMP` column of MySQL and MariaDB already contains the exact time. Only change its type, with UTC as time zone of the session:

```sql
SET time_zone = '+00:00';
ALTER TABLE price MODIFY valid_from DATETIME(6) NOT NULL, MODIFY valid_till DATETIME(6) NULL;
```

**Before each conversion:** stop all applications which write into the table, make a backup, and convert the data exactly once. Then compare some records with the values your
old DAO returns. Mind these points:

- Take a zone like `Europe/Zurich`, not a fixed offset: it differs between summer and winter.
- In the hour which occurs twice at the end of daylight saving time, a local time is ambiguous. Check such values by hand.
- Set the end of open-ended records to exactly `9999-12-31 12:00:00` UTC, or to `NULL`.
- `CONVERT_TZ` of MySQL and MariaDB ignores daylight saving time after 2037, so summer dates are wrong by one hour, and does not convert dates before 1970.

---

## Support another database

There are two ways if your database is not in the list of [supported databases](#supported-databases), e.g. DB2:

| | Use the in-memory handler | Extend the JDBC handler |
|---|---|---|
| **For whom** | everybody, works today | contributors: it needs a change of this library |
| **What to do** | implement `IDAOService` with your own SQL, see the [quick start](#quick-start) | add a dialect and its tests, see below |
| **Simultaneous writes of the same data key** | you need your own lock | the lock table does it |

There is no plug-in interface: a new database can not be added from outside of the library.

### Extend the JDBC handler

The database needs transactions with `READ COMMITTED`, row locks which are kept until the end of the transaction, and a JDBC driver which
reports the column types.

**1: Write the test first.** Add a class to `src/integration/java`, in the package `com.github.toolarium.temporality.handler.impl.jdbc`, which extends
`AbstractTemporalityJdbcParityTest`. It runs all cases with the in-memory handler and the JDBC handler and compares the stored rows.
`TemporalityJdbcPostgresTest` is a short example. Add the driver and the container to `build.gradle` as `integrationImplementation`.

| Method | What it does |
|---|---|
| `createConnection()` | connects to the test database (required) |
| `createXADataSource()` | data source for distributed transactions (required) |
| `getCreateTableStatements(...)`, `getDropTableStatements(...)`, `getColumnType(...)` | override them if the SQL or the column types differ |
| `isQueryTimeoutOnLockWait()` | return `false` if the query timeout does not end the wait for a lock |
| `getBlockedSessionsQuery()` | optional: counts the sessions which wait for a lock |
| `getOutdatedIsolation(...)` | override it if another isolation level is needed to work with outdated data |

**2: Add the dialect.** All differences between the databases start in the enum `TemporalityJdbcDialect`. Add a constant and check each of these methods:

| Method | Question |
|---|---|
| `detect` | What is the product name which the driver reports? |
| `checkValidityColumn`, `toJdbcTimestamp`, `readTimestamp` | Which type stores an exact point in time, and how does the driver report, bind and read it? |
| `getCreateLockTable` | How is the lock table created? |
| `appendLockedTable`, `appendForUpdate` | How are rows locked: `FOR UPDATE`, or a hint like on SQL Server? |
| `isRepeatable`, `isTimeout`, `isDuplicateKey` | Which error codes mean a deadlock, a timeout, or an existing key? |
| `isTemporary`, `isOverloaded` | Which error codes mean a lost connection or an overloaded database? |

**3: Check the other places which use the dialect:**

- `TemporalityJdbcColumns`: comparison of data keys and payloads, e.g. upper and lower case, trailing spaces, empty texts, large texts and binary data.
- `TemporalityJdbcLock`: two first writes of a new data key at the same moment must not fail or store an overlap.
- `TemporalityJdbcHandler` and `AbstractJdbcDaoService`: search for `TemporalityJdbcDialect` to find special cases.

**4: Run all tests.** `cb` for the normal build, `cb integration` for the databases. The new database is only supported if all tests of the parity test pass,
above all the ones with concurrent writes.

**5: Complete the README:** [Supported databases](#supported-databases) with the tested version, the statement of the [lock table](#lock-table), and the
column types in the [table requirements](#table-requirements). Then open a pull request.

---

## Built with

* [cb](https://github.com/toolarium/common-build): The toolarium common build

---

## Versioning

We use [SemVer](http://semver.org/) for versioning. For available versions, see the
[tags on this repository](https://github.com/toolarium/toolarium-temporality-handler/tags).
