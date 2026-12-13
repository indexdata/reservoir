# Investigating issue 356

Run from the repository root with Java 25, Maven and Docker available:

```sh
STRESS_SEED=-2152592685859587614 STRESS_ROUNDS=100 STRESS_SHARED_KEYS=false \
  mvn -B -pl server -am -Dtest=ConcurrencyStressTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

The seed repeats generated operations, not UUIDs or transaction scheduling. Rounds
share the seeded data and stop at the first failed assertion. All operation-success
and clustering-invariant assertions remain enabled.

| Environment variable | Default |
| --- | ---: |
| `STRESS_ROUNDS` | 3 |
| `STRESS_SEED_RECORDS` | 1500 |
| `STRESS_KEYS` | 800 |
| `STRESS_WORKERS` | 8 |
| `STRESS_OPS_PER_WORKER` | 60 |
| `STRESS_INIT_BATCH_SIZE` | 50 |
| `STRESS_HOT_RECORDS` | 8 |

All integer settings must be positive; keys must be at least workers. Without
`STRESS_SEED`, the test chooses and logs a random seed. `STRESS_SHARED_KEYS` is
disabled unless exactly `true`; leave it disabled while investigating this issue
because shared keys also expose a separate clustering race. If the initial run
does not reproduce, try `STRESS_HOT_RECORDS=2`, then a smaller
`STRESS_INIT_BATCH_SIZE`, recording each configuration separately.

TestBase enables PostgreSQL lock-wait logging, verbose error reports and failing
SQL statements, with backend PID and transaction ID in each log prefix. The
default deadlock timeout is unchanged. Container output is forwarded to the test
log and saved before container shutdown in
`server/target/postgresql-logs/<container-id>.log`. Both Maven CI jobs upload these
logs and Surefire reports, including on failure. Stress failures include the seed,
round, worker, operation, stack trace and PostgreSQL exception fields. Server logs
are needed for the statements of all participants in a deadlock cycle.

## Source review before the fix

The issue's CI report records `40P01` on `delete h4`, seed
`-2152592685859587614`, round 0. The original report has no PostgreSQL deadlock
cycle: <https://github.com/indexdata/reservoir/issues/356>. The following describes
the implementation at the time of the reproduction, before the fix below.

- `GlobalRecordRepository.lockForDeleteByKey` discards the `SELECT FOR UPDATE`
  result. `IngestService.delete` subsequently touches metadata and deletes using
  the natural key again. A missing row followed by a concurrent insert remains
  a candidate explanation, not a confirmed deadlock cycle.
- CQL-delete uses the UUIDs returned by its ordered locking query for both the
  metadata update and deletion.
- Ingest retries only `23505`; neither delete path retries deadlocks.
- Metadata updates use joins or `ANY(uuid[])` without explicitly ordered row
  locking. Merge writes and unique-index conflicts remain other candidates.
- Initialization takes an exclusive pool advisory lock before reading its batch;
  live ingest and deletes take shared pool locks before record writes. Although
  cluster-record inserts have a foreign key to global records, an initialization
  cycle must also account for this advisory-lock exclusion.

## Local reproduction, 2026-12-13

At checkout `8a37d10c67e9095ff47796cffe1b1cfd153fe55b`, with the diagnostic
changes, Java 25.0.5.1 GraalVM and PostgreSQL 16.11 from `postgres:16-alpine`, the
100-round command above failed at **round 22, worker 4, `delete h0`**, SQLSTATE
`40P01`. Rounds 0 through 21 passed. All other stress settings had their defaults;
no delay or production-code change was applied. The existing assertion stopped
the run, so it did not complete all 100 rounds.

The server report at `2026-12-13 16:19:50.094 UTC` contains:

```text
Process 72 waits for ShareLock on transaction 11172; blocked by process 70.
Process 70 waits for ShareLock on transaction 11173; blocked by process 72.
Process 72: DELETE FROM tenant1_mod_reservoir.global_records
  WHERE local_id = $1 AND source_id = $2 AND source_version = $3
Process 70: UPDATE tenant1_mod_reservoir.cluster_meta AS m
  SET datestamp = $4
  FROM tenant1_mod_reservoir.global_records, tenant1_mod_reservoir.cluster_records AS r
  WHERE m.cluster_id = r.cluster_id AND r.record_id = id
    AND local_id = $1 AND source_id = $2 AND source_version = $3
```

Adjacent lock-wait messages identify process 72 as deleting tuple `(72,2)` in
`global_records`, and process 70 as updating tuple `(75,52)` in `cluster_meta`.
These SQL statements identify **both participants as single-record deletes**.
Together with their transaction sequence, this establishes the inverted order:
process 72 holds metadata and waits for the record; process 70 holds the record
and waits for metadata. Initialization (process 71) waits for an exclusive pool
advisory lock held by both deletes; it is not a participant in this cycle.

The report confirms a record/metadata lock-order inversion, but does not contain
the result of the earlier `SELECT FOR UPDATE`. It therefore does not distinguish
an initially absent row from one skipped after a concurrent delete, followed by
a replacement insert. A deterministic test should exercise that gap before
implementing the UUID-only single-delete fix. No `40P01` retry has been added.

Full local evidence is retained in `/tmp/reservoir-356-evidence/` (PostgreSQL log
and failing Surefire reports) and `/tmp/reservoir-356-stress.log`. The container
log also remains under `server/target/postgresql-logs/` as
`4a89157feb72b84d136797b1aa11cbe1f1f7dbba98eb0a427aab008e9bef36c3.log`.

Validation after capture: `BatchClusteringTest` (14 tests) and the original
three-round `ConcurrencyStressTest` with the reported seed passed, as did Maven's
configured Checkstyle checks. The GitHub Actions artifact-upload steps have not
been exercised locally.

## Preventing the observed lock-order inversion

Single-record delete now uses only the UUID returned by `SELECT FOR UPDATE`, for
both the cluster datestamp update and record deletion. An empty locking result
ends the operation without writes. This follows the existing CQL-delete approach
and removes the natural-key queries that could reach an unlocked replacement.
It adds no retries and leaves the pool-lock and transaction boundaries unchanged.

`BatchClusteringTest.deleteSkipsReplacementCommittedWhileLocking` controls a
concurrent replacement using a transaction barrier and observes the delete's
actual row-lock wait through `pg_stat_activity`. The replacement commits after
the locking query has taken its snapshot. The test verifies that both the
replacement and its cluster datestamp remain unchanged. It fails on the original
implementation because delete touches the replacement's cluster. No timing delay
or production test hook is needed.

This establishes a concrete way the locking query can return no UUID while later
statements see a replacement; it does not claim that every possible clustering
deadlock has been eliminated.

With the fix, the reported seed completed all **100 rounds** with the original
contention defaults and shared keys disabled. All 15 `BatchClusteringTest` tests,
including the new regression, and all 3 `ReservoirServiceTest` tests passed.
`MainVerticleTest.testOaiDatestamp` also passed, checking the datestamp behavior of
normal single-record deletion. Checkstyle passed. The pre-fix regression failure is recorded in
`/tmp/reservoir-356-regression-before.log`, and the passing run in
`/tmp/reservoir-356-fix-validation.log`.
