# Phase 7 Step 2 S1 (ordinary S3): code-reviewer report

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

**Verdict: APPROVE.** Critical 0, major 0, minor 3, nit 5.

## Verified

1. **D-05.** The manifest reader enforces each rule:
   - `runScope` goes through exact `RunScope.parse` (`LoadManifest.scala:214-221`).
   - The run-scope sentence must appear verbatim (`:222`), and Spark's `RunScopeRule` does contain it.
   - `requiresCompletionMarker` cannot be waived (`:228`).
   - `loadable` must agree with the run status (`:230`).
   - Gates run in the order status → scope → marker, before any write (`:325-334`). A scope mismatch writes nothing (`S3RunLoaderSpec:153-172`).
   - `snapshotId` appears in no key. `runScope` appears only in the run prefix and the target marker.
   - The target marker design is sound (`TargetScope.scala:123-134`).
2. **Spark fidelity, by reading.**
   - Top-level, table and metrics keys match `Export.scala:28-40,176-185` and `RunReport.scala:84-94,183-195`.
   - `outputRoot` matches `SparkAnalytics.scala:122,165`.
   - A real Spark manifest would be accepted, but no test pins this (m3).
3. **Idempotency.** `putIfAbsent` is correct. The no-delete reflection test is meaningful, because it checks exact name-set equality. A `DeletionPlan` is data only. A partial failure fails closed.
4. **Provenance.** Every artifact carries core `Provenance`, and `ObjectHash` equals `ContentHash`. A reload produces byte-identical output, and this is tested.
5. **Boundaries.** storage depends only on core. There are no Spark or AWS imports and nothing hardcoded. The constants 1000 and 1024 are AWS limits. The 64 MiB and 4 MiB bounds are policy backstops (human decision).
6. **Each of the seven probe mutations is caught by a named test**, by reading:

   | # | Mutation | Catching tests |
   |---|---|---|
   | 1 | Scope gate | `S3RunLoaderSpec:153,163`; `LoadManifestSpec:255` |
   | 2 | Fake reports Unchanged | `ObjectStoreContractSpec:78,91`; `S3RunLoaderSpec:131` |
   | 3 | Marker check | `S3RunLoaderSpec:202`; `LoadManifestSpec:264` |
   | 4 | Stable key includes scope | `KeyLayoutSpec:70-74` |
   | 5 | Run prefix drops scope | `KeyLayoutSpec:46-67`; `S3RunLoaderSpec:344-366` |
   | 6 | Run-ID integrity | `S3RunLoaderSpec:272` |
   | 7 | Marker scope compare | `TargetScopeSpec:39,118`; `S3RunLoaderSpec:174` |

7. **Key safety.** Every write goes through `layout.runScoped` and `KeySegments.relative`. Nothing can be written outside the run prefix or the marker key. `listAll` is bounded.

## Findings

| # | Sev | Where | Finding | Owner |
|---|---|---|---|---|
| m1 | minor | `LoadManifest.scala:220`; `S3RunLoader.scala:200,224,226`; `TargetScope.scala:61-69,90` | Error text is escaped inconsistently, against the D-09 m2 convention. Raw manifest, metrics or marker values reach messages, including raw `WireCodec` and upickle text. The marker's `environment` is never validated. | storage-engineer |
| m2 | minor | `LoadManifest.scala:224-225`; `LoadGate.checkMarker` `:314-322` | The completion-marker name is trusted from the manifest instead of being pinned to `_RUN_SUCCESS` (`SparkAnalytics.scala:48`). Fix: add a `CompletionMarker` constant and refuse any other value. | storage-engineer |
| m3 | minor | `LoadManifest.scala:11-13` vs `Fixtures.scala:50-56,83-118` | No cross-module test pins storage's reader to Spark's real `LoadManifests.of` output, and the doc claim that one exists is unsupported. `crossModuleTests` already links both modules (`build.sbt:223-232`). | test-engineer (test); storage-engineer (doc) |
| n1 | nit | `S3RunLoader.scala:317-327` | The partial-failure rerun (record conflict after files are Created) is untested. | storage-engineer |
| n2 | nit | `S3RunLoaderSpec:252-262`; `S3RunLoader.scala:140-147` | The run-directory-name check is not isolated by its own test. | storage-engineer |
| n3 | nit | `ObjectStore.scala:220-228` | `ObjectStoreRules.show` does not escape `\` or quote the value. Align it with `ConfigText.escape`. | storage-engineer |
| n4 | nit | `LoadManifest.scala:214-221`; `S3RunLoader.scala:309` | An unreachable `RunScope.Bounded` placeholder and an unreachable `getOrElse` default. Use `Option` instead. | storage-engineer |
| n5 | nit | `S3RunLoader.scala:294-315` | The load record lacks the content hash and URI of `load-manifests/s3.json`. | storage-engineer |

## Unverified questions

- **Q1.** Large full runs may produce a `run-metrics.json` over 64 MiB, because path results are bounded only by `maxPathQueries` up to 1000 and windows up to 1024. Such a run would be refused (fail closed). Should the bound be configurable before S5? (human)
- **Q2.** Is the snapshot label ASCII-restricted?
  - **Orchestrator read-only check (2026-10-20).** Hadoop restricts it: `modules/hadoop/src/main/scala/scholarchain/hadoop/common/Settings.scala:74` requires `[A-Za-z0-9][A-Za-z0-9._-]{0,63}`. Spark checks only that it is not blank (`SparkJobSettings.scala:159`).
  - Core has no central rule.
  - A non-ASCII Spark snapshot label would therefore fail storage's metadata check only at put time, after the target scope claim. This is a gap between core and Spark (domain-engineer or spark-engineer), not between core and storage.
- **Q3.** Under the scope-per-bucket-and-environment design, bounded and full runs need separate artifact buckets in each environment. Is that acceptable for Phase 12? (human, infra-engineer)
