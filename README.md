[![License](https://img.shields.io/github/license/toolarium/toolarium-temporality-handler)](https://github.com/toolarium/toolarium-temporality-handler/blob/master/LICENSE)
[![Maven Central](https://img.shields.io/maven-central/v/com.github.toolarium/toolarium-temporality-handler)](https://search.maven.org/artifact/com.github.toolarium/toolarium-temporality-handler)
[![javadoc](https://javadoc.io/badge2/com.github.toolarium/toolarium-temporality-handler/javadoc.svg)](https://javadoc.io/doc/com.github.toolarium/toolarium-temporality-handler)

# toolarium-temporality-handler

A Java library that manages the complete lifecycle of time-bounded (temporal) records. Instead of
overwriting data in place, it stores each version of a record with a validity interval (`validFrom` /
`validTill`) and automatically splits, terminates, or extends those intervals whenever a new version
is written.

The library handles all the edge cases of temporal data management (eight canonical cases, see below).
Your application only needs to supply a thin DAO adapter; the library drives all the insert, update,
terminate, and delete decisions.

---

## Table of Contents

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
12. [Built with](#built-with)
13. [Versioning](#versioning)

---

## Core concepts

| Concept | Description |
|---|---|
| **Data key** | The logical identity of a piece of data (e.g. a configuration key, an entity ID). Multiple versions of the same data key can coexist, each covering a distinct time interval. |
| **Primary key** | The physical storage key of a single record row. Each version has its own primary key. `null` means the storage layer should assign a new one. The primary key of a written record is only used to replace the stored record it matches (same `validFrom`, Case H; same `validTill`, Case E1); otherwise the record is saved as a new row with a new primary key, so the row with that primary key keeps its history. |
| **validFrom** | Inclusive start of the interval during which this version is in effect. |
| **validTill** | Exclusive end of the interval. Use `Instant.MAX` (or `9999-12-31T12:00:00Z`) for an open-ended ("forever") record. Both are accepted and normalised to the canonical maximum before storage; `Instant.MAX` is never written to the DAO. The canonical maximum defaults to `9999-12-31T12:00:00Z` and can be changed via `TemporalityHandlerFactory.setMaxValidTill(Instant)`. |

---

## Quick start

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

    // equals() and hashCode() must compare ALL fields including primaryKey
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
        // record.getPrimaryKey() == null  →  INSERT (assign a new PK)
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
| `P getPrimaryKey()` | Physical storage key; `null` when the record has not been persisted yet. When writing, the handler uses it only to replace the stored record it matches (Case H, E1); otherwise the record is saved as a new record |
| `void setPrimaryKey(P key)` | Called by the handler to assign or clear the primary key |
| `D getDataKey()` | Logical identity used to locate existing versions |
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
| `void write(TemporalityActionType, R)` | Persist a record. If `getPrimaryKey()` is null the storage layer must assign a new key. |
| `void delete(R)` | Remove the record identified by its primary key. |
| `List<R> search(R filter)` | Return **all** stored records for `filter.getDataKey()`. The handler evaluates time ranges itself; do not pre-filter by date here. |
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

Returns the number of DAO operations performed (writes + deletes). A return value of `0` means the
record was identical to what is already stored (Case A, no-op).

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

The normalizer removes the overlaps between the stored records of **one data key**. Gaps between the records stay. It is the complement to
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
stored twice.

### What the normalizer does

1. Computes the consistent timeline from the input records using the configured priority
   (default: latest `validFrom` wins when intervals overlap). The input records are never modified.
2. Asserts that the resulting timeline is overlap-free before writing anything (throws
   `IllegalStateException` otherwise; this indicates a bug in the priority logic).
3. Records that survived are not written again, unless their `validTill` was open-ended or after the
   maximum: then `dao.write(UPDATE, copy)` stores it capped to the maximum.
4. Calls `dao.write(TERMINATE, copy)` for every record which is covered completely or partly by a
   record with a higher priority, on a copy whose
   `validTill` is set to its own `validFrom` (zero-length = tombstone).
5. Calls `dao.write(CREATE, segment)` for every new trimmed segment produced by the timeline,
   with `primaryKey = null` so the storage layer assigns a new key.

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

The JDBC handler gives the same result as the default handler (same stored rows, same return
value, same exceptions), but it works directly in the database: it runs set-based SQL statements
instead of loading the records of a data key into Java.

### Usage

**1: Annotate the record class**

```java
@TemporalityTable("my_record")          // primaryKey "id", dataKey "data_key", validFrom "valid_from", validTill "valid_till"
public class MyRecord implements ITemporalityRecord<MyRecord, Long, String> {
    @TemporalityColumn("payload")       // every field compared by equals() is a payload column
    private String value;
    ...
}
```

`@TemporalityTable` also sets the timestamp `precision` (default microseconds): `validFrom` and
`validTill` of a new record are truncated to it.

**2: Write records**

```java
ITemporalityHandler handler = TemporalityHandlerFactory.getInstance().getTemporalityJdbcHandler(dataSource);
int written = handler.writeTemporalityRecord(record, daoService);
```

The handler uses the same maximum `validTill` as the factory. The databases store dates up to the year 9999, so it
uses the default `9999-12-31T12:00:00Z` instead of a later maximum (e.g. `Instant.MAX`). The database type is detected from
the connection. Each call of the factory creates a new handler: keep it and reuse it, so the column
types of a table are read only once.

With a query timeout, a statement which takes longer (e.g. because it waits for the lock of another
transaction) fails, and the write throws a `TemporalityDatabaseException`. Without it, a write waits as long
as the database lets it. On H2 the wait for a lock ends only after H2's own lock timeout
(`LOCK_TIMEOUT`), not after the query timeout. On Oracle the handler locks with `FOR UPDATE WAIT n`
(n = the query timeout in seconds), so Oracle itself ends the wait; only when two writes insert the lock
row of the same new data key at the same moment, the second one waits until the first transaction ends:

```java
ITemporalityHandler handler = TemporalityHandlerFactory.getInstance().getTemporalityJdbcHandler(dataSource, Duration.ofSeconds(30));
```

If the DAO passed to a write is an `AbstractJdbcDaoService`, the handler writes into its table (e.g. a
table name given to its constructor); any other DAO is not used.

**3: A DAO without SQL (optional)**

`AbstractJdbcDaoService` implements `IDAOService` from the same annotations. Only the mapping of
a row to a record is left:

```java
public class MyRecordDAO extends AbstractJdbcDaoService<MyRecord> {
    public MyRecordDAO(DataSource dataSource) {
        super(dataSource, MyRecord.class);
    }

    @Override
    protected MyRecord toRecord(ResultSet resultSet) throws SQLException {
        return new MyRecord(resultSet.getLong("id"), resultSet.getString("data_key"), resultSet.getString("payload"),
                            getInstant(resultSet, "valid_from"), getInstant(resultSet, "valid_till"));
    }
}
```

The DAO has its own optional query timeout, the last argument of the constructor
`super(dataSource, MyRecord.class, null, Duration.ofSeconds(30))` (`null` = table name of the annotation).

The normalizer and the in-memory handler save a change with several DAO calls. The caller is
responsible for the transaction around them (e.g. a transaction-aware `DataSource` of Spring or
JTA); otherwise each call commits on its own, and a failure in the middle leaves a partial change.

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
  for the database user, with and without a lock table. Without it, a write ends the XA transaction with an error.
- The rows of the data key are locked with `SELECT ... FOR UPDATE` (SQL Server:
  `WITH (UPDLOCK, HOLDLOCK)`, with a lock table `WITH (UPDLOCK)`), so concurrent writes of the same data key wait for each other.
- This lock is only complete with a [lock table](#lock-table-optional). Without one, concurrent writes of
  the same data key can overlap if there is no row left to lock: the data key is new, or another write has
  just replaced all of its rows by a new one (Case G).

### Lock table (optional)

A lock table makes sure that writes of the same data key never overlap, also the very first two
writes of a new data key. Writes of different data keys do not wait for each other.
It also works in a distributed XA transaction. Only on SQL Server, the first write of a new data key then also
locks the range up to the next data key: writes of that one, and of new data keys in between, wait until the
transaction ends.

Without a lock table, writes of different data keys can also get in each other's way: on MySQL and MariaDB
parallel first writes of new data keys can end in a deadlock (repeated, unless the write joins the caller's
transaction), on SQL Server they can wait for each other.

**1: Create the lock table** once, next to the record table. It has a single column, named and
typed like the data key column of the record table, as primary key:

```sql
CREATE TABLE my_record_key (data_key VARCHAR(100) NOT NULL PRIMARY KEY);
```

Use the same type and collation as the data key column (e.g. `VARCHAR2(100)` on Oracle,
`VARCHAR(100) COLLATE utf8mb4_bin` on MySQL and MariaDB, `VARCHAR(100) COLLATE Latin1_General_CS_AS` on
SQL Server).

**2: Declare it on the record class:**

```java
@TemporalityTable(value = "my_record", lockTable = "my_record_key")
public class MyRecord implements ITemporalityRecord<MyRecord, Long, String> { ... }
```

That is all: records are written as before. The handler fills the lock table itself, one row per
data key, and never deletes these rows.

**How it works:** each write locks the row of its data key in the lock table until its transaction
ends; a write of the same data key waits until then. For a new data key the write inserts the row
first. If two writes insert the same new data key at the same time, the second write waits until
the first one commits. The second write then does not insert the row but locks the existing one, so it sees the record
of the first write. On MySQL and MariaDB every write inserts the row, and an existing row is locked by the
insert (`ON DUPLICATE KEY UPDATE`). The database user needs the `SELECT`, `INSERT` and `UPDATE` privileges on the lock table. A
data key `null` is not locked through the lock table.

A deadlock is still possible in rare cases, e.g. on MySQL and MariaDB if several writes wait for the first
write of the same new data key and that one is rolled back. The handler repeats a write in its own transaction.

The lock table must accept a row with only the data key (no other required columns). If there is a lock table, the handler runs its own transactions with READ
COMMITTED and restores the isolation level afterwards; on MySQL and MariaDB (REPEATABLE READ by default) this
needs the binary log format `ROW` or `MIXED` (`ROW` is the default of MySQL, `MIXED` of MariaDB).

If the write joins your transaction, READ COMMITTED is recommended. With a stricter isolation level the write can find that your
transaction works with outdated data; it then fails with a repeatable `TemporalityDatabaseException`, and no overlap is stored.
On MySQL and MariaDB with REPEATABLE READ, parallel first writes of different new data keys can end in a deadlock.

### Error handling

The JDBC handler and `AbstractJdbcDaoService` throw a database error as `TemporalityDatabaseException`; the cause is the
original `SQLException`, if there is one. The handler repeats its own transaction after a deadlock. In all other cases
`isRepeatable()` tells what to do, on every database:

- `true`: a conflict with another transaction, a timeout or a lost connection. Roll back your transaction, if there is one, and repeat it.
- `false`: any other error, e.g. a missing table. Repeating does not help. If only the connection failed after the commit, the
  message says that the record is written.

### Table requirements

The table is created by you (e.g. with Flyway or Liquibase). The library reads the real column
types and compares each payload column accordingly. The payload columns must compare the same
way the record's `equals()` does; otherwise a changed record can be treated as unchanged (Case A).

| Database | Validity columns | Text payload | Large text / binary |
|---|---|---|---|
| PostgreSQL | `TIMESTAMP(6) WITH TIME ZONE` | `VARCHAR` | `TEXT` / `BYTEA` |
| Oracle | `TIMESTAMP(6) WITH TIME ZONE` | `VARCHAR2` | `CLOB` / `BLOB` |
| MySQL, MariaDB | `DATETIME(6)` (`TIMESTAMP` ends in 2038), server time zone UTC | `VARCHAR ... COLLATE utf8mb4_bin` | `LONGTEXT COLLATE utf8mb4_bin` / `LONGBLOB` |
| SQL Server | `DATETIMEOFFSET(6)` | `VARCHAR ... COLLATE Latin1_General_CS_AS` | `TEXT COLLATE Latin1_General_CS_AS` / `IMAGE` |

- `valid_from` must be `NOT NULL`; `valid_till` may be `NULL` (open end).
- The primary key is generated by the database (e.g. an identity column, `AUTO_INCREMENT`, or a
  sequence default on SQL Server): the handler inserts new rows without a primary key.
- Create an index on `(data_key, valid_till)`. The handler locks and reads the rows of a data key with these columns;
  without the index every write scans the table, and MySQL, MariaDB and SQL Server then lock far more rows than
  those of one data key.
- Text must compare case-sensitively (see the collations above), as `String.equals` does. Trailing spaces
  count, also on SQL Server, MySQL and MariaDB, which ignore them in a comparison: `"a"` and `"a "` are
  different payloads and different data keys.
- On SQL Server, the data key column can be `VARCHAR` or `NVARCHAR` with any case-sensitive collation, also an
  SQL collation (`SQL_...`): the handler compares it so that the index is used. If the table name is a
  synonym, the collation is not known; then use a Windows collation or `NVARCHAR`. While a table has only a few
  rows, SQL Server can scan it anyway, and writes of different data keys can wait for each other.
- Primary key, data key and payload fields need a Java type which the JDBC driver can bind: `String`, `byte[]`,
  `Boolean`, integer types, `BigDecimal`, `UUID`, `LocalDate`, `LocalDateTime` or `OffsetDateTime` (depending on the database).
  An enum or an `Instant` is rejected with an `IllegalArgumentException`; use e.g. the name of the enum as `String`
  and an `OffsetDateTime`.
- `CHAR(n)` columns are compared without trailing spaces: `equals()` must ignore them too.
- `byte[]` payloads must be compared with `Arrays.equals` in `equals()`.
- Floating point (`FLOAT`, `REAL`, `DOUBLE`), `JSON` and `XML` payload columns are rejected with an
  `IllegalStateException`, because the database can not compare them exactly.

### Limitations

- The data key is a single column.
- Each column can be used only once, and a record class needs at least one `@TemporalityColumn` field; otherwise it is rejected
  with an `IllegalArgumentException`.
- Table and column names are used as given (not quoted). Only plain SQL names are accepted (letters,
  digits, `_`, `$`, `#`, optionally `schema.table`); anything else is rejected with an `IllegalArgumentException`.
- A primary key generated by the database is not set back on the record.
- Without a lock table, concurrent writes of the same data key can overlap (see
  [Transactions and locking](#transactions-and-locking)).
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

New record is equal to the stored record (same data key, same primary key, same interval, same
data). Nothing is written. `writeTemporalityRecord` returns `0`.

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

Special sub-case **E1**: if the new record's `validTill` equals the existing record's `validTill`,
the existing record is updated in-place with the new data and the earlier `validFrom`.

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

Below is a complete, self-contained walkthrough that demonstrates Cases D, F, and H together.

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

// Step 3: insert a short record inside beta's range → Case F
// beta is split around gamma
handler.writeTemporalityRecord(new ConfigRecord("host", "gamma", t2, t3), dao);
// Storage: alpha [t1, t2)     (unchanged)
//          gamma [t2, t3)     (new)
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
- **Audit hints** via `TemporalityActionType` passed to every `write()` call.
- **Open-ended intervals** using `Instant.MAX` or `9999-12-31T12:00:00Z` as a sentinel for "valid forever"; both are normalised to the canonical maximum before storage.
- **Automatic max-date enforcement**: any `validTill` exceeding the configured maximum is capped; DB entries beyond the maximum are corrected or deleted on the next write touching that key.
- **Configurable canonical maximum date** via `TemporalityHandlerFactory.setMaxValidTill(Instant)` (default `9999-12-31T12:00:00Z`).
- **Normalizer** (`ITemporalityNormalizer`) to reconcile already-persisted overlapping records into a consistent timeline, with pluggable priority strategies via `TemporalityPriority`.

---

## What the library does NOT cover

| Concern | Notes |
|---|---|
| **Persistence** | You must implement `IDAOService`. For JDBC, `AbstractJdbcDaoService` does most of it (see [JDBC binding](#jdbc-binding)). |
| **Transactions** | Temporal mutations may result in multiple DAO calls. Wrapping them in a transaction is the caller's responsibility. |
| **Concurrency / optimistic locking** | Concurrent writes to the same data key are not coordinated by the default handler: use database-level locking or application-level synchronization. The JDBC handler locks the data key in the database; only with a [lock table](#lock-table-optional) is this complete. |
| **Bi-temporal modelling** | The library manages one time axis (valid time). It does not track transaction time / system time (the second axis of full bi-temporal modelling). |
| **Querying by point in time** | Reading "which record was valid at time T?" is not part of the library. Implement range queries in your `IDAOService.search()` or in a separate query layer. |
| **Cascade / referential integrity** | The library operates on a single data key at a time. Cross-key constraints are the caller's responsibility. |
| **Schema migration** | No DDL or schema tooling is provided. The JDBC binding lists the required column types per database. |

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

With the default handler, concurrent writes to the **same data key** still require external
coordination (see [What the library does NOT cover](#what-the-library-does-not-cover)). The JDBC
handler locks the data key in the database; declare a [lock table](#lock-table-optional) to
make sure that concurrent writes never overlap.

Several threads can share one JDBC handler if the `DataSource` is thread-safe. They can also share one
`AbstractJdbcDaoService` if, in addition, your subclass keeps no changeable state of its own.

---

## Dependency setup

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

## Built with

* [cb](https://github.com/toolarium/common-build): The toolarium common build

---

## Versioning

We use [SemVer](http://semver.org/) for versioning. For available versions, see the
[tags on this repository](https://github.com/toolarium/toolarium-temporality-handler/tags).
