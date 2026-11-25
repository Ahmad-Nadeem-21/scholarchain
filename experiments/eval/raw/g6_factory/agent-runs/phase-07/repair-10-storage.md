# Phase 7 S1 repair round, step 2 (D-12): storage-engineer, repairs and deliberate-failure probe

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The status is BLOCKED-ON orchestrator by design: the full `sbt check` waits for the human's foreground gate (D-12 item 1).

## Orchestrator verification (2026-10-20)

- `sha256sum -c` against the agent's pre-probe snapshot (`e4685e1d-…/scratchpad/storage-before.sha`) reports all 14 storage files **OK**. The probe left no mutation behind.
- `git status` shows no new changes outside `modules/storage/` beyond earlier, already-reviewed paths.

## Repairs

### m1 and nit c: escaping

- `ObjectStoreRules.show` now delegates to core `ConfigText.escape`, cut at 200 characters.
- Every `StorageError.message` also passes through `StorageError.ascii` as a backstop.
- Raw interpolations were fixed in LoadManifest, S3RunLoader (`WireCodec` errors, metrics runId and runScope), TargetScope and ObjectStore.
- `TargetScope.parse` checks `environment` against core `DeploymentEnvironment`. An unknown value is reported as `Invalid` and the marker is left untouched.
- New `MessageSafetySpec`: 11 hostile code points across all input surfaces and every error case. Every resulting message must be printable ASCII.
- Field rename: `InvalidArgument`, `IntegrityFailure` and `Transient` have their field renamed `message` → `text`. Positional use is unchanged.

### m2: completion marker pinned

- `LoadManifests.CompletionMarker = "_RUN_SUCCESS"` (from `SparkAnalytics.scala:48`).
- The reader refuses any other marker name.
- The gate looks only for `_RUN_SUCCESS`, never for a name taken from the manifest.

### m3

The doc comment was reworded: the reader is pinned only to a hand-written fixture. The cross-module test is assigned to test-engineer.

### Nits a, b and e

- **Nit a:** partial-failure rerun test. A conflicting record is pre-seeded. The rerun reports Unchanged, writes nothing, and the key set is identical.
- **Nit b:** an isolated test for the run-directory-name check.
- **Nit e:** the record gains `loadManifestUri` and `loadManifestHash`. As a result `s3-run-record-v1` becomes **`s3-run-record-v2`**. v1 was never released.
- **Nit d:** declined and left untouched.

### Snapshot labels (Q2)

- These checks run **before** the target-scope claim, and a failure writes nothing:
  - the run-metrics snapshot must pass `SnapshotLabel.parse`;
  - every run-manifest input snapshot must pass `SnapshotLabel.parseSet`.
- The v2 record has a new field `inputSnapshots`.
- No label ever appears in a key, and a test asserts it.

## Tests and commands

All sbt commands ran with JAVA_HOME set to Temurin 17.0.20.1.

| Command | Result |
|---|---|
| `storage/testOnly scholarchain.storage.*` | 107/107 passed. One earlier failure was the agent's own expectation in the nit a test, and was fixed. |
| `storage/scalafmtCheck storage/Test/scalafmtCheck` | success, exit 0 |

Two guard refusals came up. Neither was retried; both edits were redone with the Edit tool:
- `sed -i`: `opaque-write-argument`
- a python heredoc containing `run.key`: `secret-read`, a known over-block

## Deliberate-failure probe (human-approved, D-12 item 2)

Each mutation was applied on its own, followed by `testOnly` on the affected suites only, then reverted with Edit. Every file's sha256 was restored. `git status` stayed `?? modules/storage/`, and `git diff --stat` stayed empty.

| # | Mutation | Suites | Observed | Failing tests (summary) |
|---|---|---|---|---|
| 1 | Scope gate removed | S3RunLoaderSpec, LoadManifestSpec | 52 pass / 3 fail | admit ordering; bounded↔full refusals |
| 2 | Fake returns Unchanged instead of Conflicting | ObjectStoreContractSpec, S3RunLoaderSpec | 46 / 5 | different-content, concurrent puts, transient, changed run file, partial failure |
| 3 | Marker check removed | S3RunLoaderSpec, LoadManifestSpec | 52 / 3 | admit ordering; missing marker; heads `_RUN_SUCCESS` |
| 4 | Stable key includes `scope=` | KeyLayoutSpec | 12 / 1 | stable keys carry no scope, run or snapshot |
| 5 | Run prefix drops `scope=` | KeyLayoutSpec, S3RunLoaderSpec | 38 / 4 | run-scoped keys; bounded vs full; D-05 key audit; separate targets |
| 6 | Run-ID integrity check replaced with `true` | S3RunLoaderSpec | 28 / 1 | derived run ID mismatch |
| 7 | Marker scope compare disabled | TargetScopeSpec, S3RunLoaderSpec | 35 / 3 | bounded on full target; claim race; other-scope target |
| 8a | m2 reader pin reverted | LoadManifestSpec, S3RunLoaderSpec | 53 / 2 | marker pinned; other root object refused |
| 8b | m2 gate uses the manifest-provided name | LoadManifestSpec, S3RunLoaderSpec | 54 / 1 | gate heads `_RUN_SUCCESS` only (unit test with a tampered header) |
| 9 | Metrics `SnapshotLabel.parse` removed | S3RunLoaderSpec | 28 / 1 | non-plain metrics label refused |

Every mutation was caught by at least one test. For 8b, the end-to-end loader test did not fail: the reader pin makes the two names equal, so only the unit gate test isolates this mutation.

## SDK proposal (nothing added)

- **Proposed:** AWS SDK for Java v2 **2.55.8**, released **2026-09-29**, exactly 3 weeks before the check.
  - Source: the Maven Central listing at https://repo1.maven.org/maven2/software/amazon/awssdk/bom/, accessed 2026-10-20. The BOM and all five modules (`s3`, `dynamodb`, `s3vectors`, `neptunedata`, `apache-client`) show 2026-09-29 20:54/20:55.
  - The official release notes were not checked.
- **Alternatives:**
  - 2.55.11 (2026-10-02) and 2.55.10 (2026-10-01) are slightly newer.
  - 2.55.12 and anything later is too new for the 2-3 week rule.
- Proposed only, not added: DynamoDBLocal, Testcontainers and LocalStack were not considered (D-12).

## Assumptions and risks

- **Which labels are validated.** The "provenance-derived labels" are taken to be the run manifest's input snapshots. They are checked with `parseSet` and recorded in the v2 record. No set label is written into S3 object metadata.
- **Record v2 is incompatible with v1.** A target that already holds a v1 record would report a conflict. None should exist.
- **Strict input-snapshot checks** could refuse a real Spark run whose inputs carry non-conforming labels. It fails cleanly with zero writes.
- **The marker is stale** until the full `sbt check` gate runs.
