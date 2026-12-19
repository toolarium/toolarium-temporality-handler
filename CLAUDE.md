# CLAUDE.md

## Design decisions

### maxValidTill cleanup is intentional
- `TemporalityHandlerImpl.writeTemporalityRecord` deletes stored entries with `validFrom >= maxValidTill`
  and caps entries with `validTill > maxValidTill`. This is by design. Do not report it as a bug or
  propose removing it.
- `setMaxValidTill` stays settable at any time and any number of times (decided 2026-12-19, no
  set-once restriction). The risk is documented in the README instead: lowering the value deletes or
  caps stored records on the next write of each data key. Do not propose a set-once restriction again.

### Remote common-gradle-build script is trusted
- `build.gradle` applies `common.gradle` from the `master` branch of `toolarium/common-gradle-build`.
  This is by design: the repo is our own and trusted, and every project picks up updates automatically.
  Do not report it as a supply-chain risk or propose pinning it.
