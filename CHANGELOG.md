# toolarium-temporality-handler

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [ 1.2.1 ] - 2026-12-30

## [ 1.2.0 ] - 2026-12-25
### Added
- JDBC handler which works directly in the database: `TemporalityHandlerFactory.getTemporalityJdbcHandler(DataSource)`, for PostgreSQL, Oracle, MySQL, MariaDB, SQL Server and H2.
- `@TemporalityTable` and `@TemporalityColumn` describe the table of a record class; `AbstractJdbcDaoService` is a ready-made DAO based on them.
- Query timeout for the JDBC handler (default 30 seconds) and optionally for the DAO (default none).
- The JDBC handler prevents overlaps by concurrent writes of the same data key, with a lock table which it creates itself. `TemporalityLockTable` sets its name (default `temporality_lock`) and whether a missing table is created (default `true`).
- The JDBC handler rejects databases which are not supported, and `validFrom` and `validTill` columns which do not store an exact point in time, e.g. without time zone.
- The JDBC handler and `AbstractJdbcDaoService` reject a time as data key which is more precise than microseconds, because databases may round it and records could overlap.
- `TemporalityDatabaseException` for database errors of the JDBC handler and DAO; `isRepeatable()` tells whether repeating the change can help.
- Optional `IDAOService.write(TemporalityActionType, List<R>)` to write several records at once; the normalizer uses it. Without an override, `write` is called for each record as before.
- Optional `IDAOService.getTimestampPrecision()` (default `NANOS`); override it if your storage is less precise.
- The library is the Java module `com.github.toolarium.temporality.handler`.
- `TemporalityOverlapCheck` is now part of the API in the package `util`, e.g. to verify a migration; the class in the `impl` package is deprecated. `findOverlaps(records, maxOverlaps)` stops at a maximum number of overlaps, for large data.

### Changed
- The normalizer no longer writes unchanged records.
- New records are always saved with a new primary key. If you assign primary keys yourself, do it in the DAO.
- `writeTemporalityRecord` throws an `IllegalStateException` if `IDAOService.search` returns a stored record without primary key; before, overlapping records could be saved.
- On the module path, the `impl` classes are no longer accessible; use `TemporalityHandlerFactory` and `ITemporalityHandler.DEFAULT_MAX_VALID_TILL`.

### Fixed
- Writing a loaded record again with a changed `validFrom` could overwrite its history.
- Stored records without `validFrom` were deleted or shortened by a write.
- A new record was stored several times if stored records with the same `validFrom` already overlapped; now it is stored once, and only the record which ends last keeps its rest.
- `TemporalityPriority.groupsByCurrentStart` ignored open-ended records.
- The orders of `TemporalityPriority` failed for records without `validFrom`; now they have the lowest priority.
- The normalizer could insert records of zero length if the storage is less precise than the validity.
- The normalizer dropped records without primary key and without a usable validity silently; now it logs their number as a warning.
- The normalizer left an open-ended record which starts exactly at the maximum `validTill` open; now it is terminated.
- The normalizer terminated unchanged records with an array as primary key, e.g. `byte[]`.
- Stored records were ignored if the data key is a `byte[]`, or the same number or time in another notation; overlapping records could be saved.

## [ 1.1.2 ] - 2026-12-19
### Added
- Added `ITemporalityHandler.writeTemporalityRecord`, the correctly spelled replacement of `writeTemporlityRecord`.
- Added the optional `IDAOService.search(R recordFilter, Instant validTillFrom)` to load only the records still relevant for a write instead of the whole history. Without an override nothing changes.
- Added a `TemporalityNormalizerImpl` constructor which takes the maximum `validTill`; the factory normalizer uses the maximum set via `setMaxValidTill`.

### Changed
- Fewer DAO writes: records which would not change are no longer written again.
- `ITemporalityNormalizer.normalize` checks for overlaps before writing anything.
- `ITemporalityNormalizer.normalize` no longer modifies the input records.
- Faster normalization of data keys with many records.
- Documented the `equals` contract of `ITemporalityRecord`, the transaction requirements of `IDAOService`, and the action types passed to `IDAOService.write`.
- README: added a warning that lowering the maximum `validTill` deletes or caps stored records.

### Deprecated
- `ITemporalityHandler.writeTemporlityRecord` (misspelled); use `writeTemporalityRecord`.

### Fixed
- A record whose `validFrom` is at or after the maximum `validTill` is rejected with an `IllegalArgumentException`.
- `ITemporalityNormalizer.normalize` rejects records of different data keys instead of terminating records of other data keys.
- `writeTemporalityRecord` no longer touches records of another data key returned by `IDAOService.search`.
- `ITemporalityNormalizer.normalize` no longer loses the `validTill` of a record without `validFrom`.
- `ITemporalityNormalizer.normalize` no longer terminates open-ended records (`validTill` `null`); they are treated as ending at the maximum `validTill`, like in `writeTemporalityRecord`.
- A retry of `ITemporalityNormalizer.normalize` after a failed DAO write no longer leaves records active.
- Fixed a `NullPointerException` in `writeTemporalityRecord` when a stored record had no primary key.

## [ 1.1.1 ] - 2026-09-26
### Changed
- Changed the default canonical maximum `validTill` from `9999-12-31T00:00:00Z` to `9999-12-31T12:00:00Z`.

## [ 1.1.0 ] - 2026-09-26
### Added
- Added `ITemporalityNormalizer` to reconcile already-persisted overlapping records for one data key into a consistent, gap-free timeline: records that survived unchanged receive `UPDATE`, replaced records receive `TERMINATE` (with `validTill` set to `validFrom`), and new trimmed segments are inserted with `CREATE`.
- Added `TemporalityTimeline` (sweep-line timeline computation) and `TemporalityOverlapCheck` (pairwise overlap detection).
- Added `TemporalityPriority` utility class in `com.github.toolarium.temporality.handler.util` with priority-comparator factories: `latestStart()`, `byGroup()`, and `groupsByCurrentStart()`.
- Added `TemporalityHandlerFactory.getTemporalityNormalizer()` as the factory entry point for the normalizer.

## [ 1.0.3 ] - 2026-09-26
### Fixed
- Fixed Case G: a future record `[futureDate, MAX]` was not deleted when a new open-ended record `[now, MAX]` was written, causing both to be valid simultaneously from `futureDate` onward. The new record now correctly supersedes the future record, restoring the one-value-at-any-time invariant.
- Fixed Case C boundary: existing record starting exactly at the new record's `validTill` (adjacent, zero gap) fell through to Case E and triggered an unnecessary DAO write. Case C now uses `!isBefore` (`>=`) instead of `isAfter` (`>`).

### Changed
- Canonical maximum `validTill` is now `9999-12-31T00:00:00Z`. Both `Instant.MAX` and any near-MAX value (year ≥ 9999, December 31) supplied as input are accepted as open-ended sentinels and normalised to this canonical value before any logic runs. The DAO therefore never receives `Instant.MAX` as a `validTill`.
- Existing DB entries returned by `IDAOService.search()` whose `validTill` exceeds the configured maximum are automatically capped and written back before case logic runs. Entries whose `validFrom` is at or beyond the maximum are deleted on the same pass.
- The canonical maximum `validTill` can be overridden at runtime via `TemporalityHandlerFactory.getInstance().setMaxValidTill(Instant)`. Default remains `9999-12-31T00:00:00Z`.

## [ 1.0.2 ] - 2026-09-25
### Changed
- Input validation added to `writeTemporlityRecord`: `record`, `daoService`, `validFrom`, `validTill`, and a valid (non-reversed) interval are now enforced at the entry point.
- Removed `Serializable` from `TemporalityHandlerImpl`; the class is stateless and serialization is not a library requirement.

### Fixed
- Fixed `writeTemporlityRecord` dropping the remainder of an existing record when the new record has the same `validFrom` but an earlier `validTill` (Case H). The part of the existing record after the new record's `validTill` is now preserved as a separate entry, consistent with the split behaviour applied in Case F.
- Fixed `isMaxInstant` using `getDayOfYear()` (returns 1 to 366, never reached 9999, so it was dead code) instead of `getYear()`; also replaced `ZoneId.systemDefault()` with `ZoneOffset.UTC` to make the check timezone-independent.
- Fixed `TemporalityHandlerFactory.getInstance()` race condition: non-volatile static field could allow two threads to each create a separate factory instance on first access. Replaced with an initialization-on-demand holder.
- Fixed `ThreadLocal` memory leak in `TemporalityHandlerFactory`: handler instances were never removed in thread-pool environments. Replaced with a single shared handler instance (`TemporalityHandlerImpl` is stateless).
- Fixed `readTemporalityRecordList` silently treating a DAO `search()` failure as "no records found", which caused a ghost `CREATE` instead of propagating the error. Exception is now re-thrown after logging.
- Fixed `writeTemporalRecord` and `deleteTemporalRecord` swallowing DAO exceptions, leaving temporal data in an inconsistent state with no caller feedback. Exceptions are now re-thrown after logging.
- Fixed potential `ConcurrentModificationException` when iterating the list returned by `IDAOService.search()` while the loop body calls `write()`/`delete()`. The result is now defensively copied into a new `ArrayList` before iteration.

## [ 1.0.1 ] - 2024-06-28
### Changed
- Update build dependencies.

## [ 1.0.0 ] - 2022-02-17
### Fixed
- Update build dependencies.

## [ 0.9.2 ] - 2021-06-17
### Fixed
- Stability fix.

## [ 0.9.1 ] - 2021-06-17
### Fixed
- First CREATE entry.

## [ 0.9.0 ] - 2021-06-09
### Changed
- Setup initial version.
