# Phase 7 D-12/D-13/D-14 round: code-reviewer scoped re-review

Assembled by the orchestrator from the subagent's final report. It is model output, not a human decision.

**Verdict: APPROVE.** Critical 0, major 0, minor 2, nit 5. The full `sbt check` has not run yet (D-12 item 1).

## Verified

1. **S1 findings closed.**
   - **m1:** `show` goes through `ConfigText.escape` (`ObjectStore.scala:226-229`). The `ascii` backstop applies to every message (`StorageError.scala:29-91`). The marker environment is validated (`TargetScope.scala:70-75`).
   - **m2:** the reader pins `_RUN_SUCCESS` (`LoadManifest.scala:235-237`), and the gate uses only the constant (`:329-337`).
   - **m3:** the test exists. Its doc comment is now stale (see m-2 below).
   - **Nits a, b, e:** done. **Nit d:** untouched, as decided.
2. **Core SnapshotLabel and InputSnapshot.**
   - The pattern is equivalent to `IdSyntax` (`StableIds.scala:92`).
   - `render` is byte-identical, `parse` is strict, and the kinds match `InputPaths.all`.
   - Errors are escaped. No wire, schema or RunId change.
3. **Run identity unchanged.** `InputSnapshotRenderSpec:123-153` pins pre-change literals. These pins would fail if the rendered bytes changed, because `StableIds.scala:952` hashes `i.snapshot`.
4. **Storage loader order.** `InputSnapshot.parse` and the check that input labels equal the metrics label both run before `verifyOrClaim` (`S3RunLoader.scala:134-137,215-218`). There are zero writes on failure (`S3RunLoaderSpec:504-554`).
   - The single-label trace through Spark is confirmed.
   - The record v2 fields are correct.
   - The `message`→`text` rename is safe: no named-argument uses.
5. **The m3 test is a real end-to-end pin.** It runs `SparkAnalytics.run` against `s3a://` and copies the bytes unchanged.
   - `TestS3aLocalFs` is test-only (`build.sbt:251`), and no SDK client is created.
   - The confinement scan does not flag itself, and its planted-line check is non-vacuous.
6. **Build.** Only `storage` has the SDK (`build.sbt:175-189`). `apache-client` is Runtime scope. `Versions.awsSdk = "2.55.8"` (`project/Versions.scala:36`). Nothing is worse than `repair-18` reported.
7. **Entity resolution.** All three CLIs validate `--snapshot` before writing output (`ErCli.scala:61-62,73`). `RunInput.snapshot` stays plain. The Q-c fixture uses code points, and the guard is non-vacuous.
8. **Hadoop.** Acceptance is unchanged, and the message is escaped (`Settings.scala:71-76`).
9. **Docs.** The scaladoc in `SparkJobSettings.scala:252-303` matches the code. One README cell is wrong (see m-1).
10. **Hygiene.** No literal invisible characters were found in `modules/**` or `tests/**`. Ownership is respected, and no values are hardcoded.

## Findings

| # | Sev | Where | Finding | Owner |
|---|---|---|---|---|
| m-1 | minor | `modules/spark/README.md:72` (with `:69`) | The run-ID row's Excludes cell inherits `configDigest`'s exclusion of "input content digests". That is wrong: `RunId.of` hashes `i.sha256` (`StableIds.scala:952`). Fix: add "except input content digests", or list the run ID's exclusions explicitly. | spark-engineer |
| m-2 | minor | `modules/storage/src/main/scala/scholarchain/storage/manifest/LoadManifest.scala:11-17` | The doc still says the cross-module test "does not exist yet". It now exists: `SparkStorageLoadContractSpec`. | storage-engineer |
| n1 | nit | `InputDigests.scala:98` | The raw `'$kind'` is interpolated without escaping. Use `ConfigText.escape`. | spark-engineer |
| n2 | nit | `S3RunLoader.scala:253` | `show(p)` double-escapes an already-escaped message. | storage-engineer |
| n3 | nit | `InputDigests.scala:168,185` | The doc says "(snapshot label, content digest)", but the hashed value is `<label>#<kind>`. | spark-engineer |
| n4 | nit | `AwsSdkConfinementContractSpec.scala:62,87` | A missing `src` directory still counts as "scanned". Assert that each root exists, or list absent roots. | test-engineer |
| n5 | nit | `InputSnapshotRenderSpec.scala:155-163` | The in-JVM "legacy" comparison is tautological. The recorded literals carry the real proof. | spark-engineer |

## Unverified questions

- **Q-a.** Is `modules/entity-resolution/gold/**` untouched?
  - **Resolved by the orchestrator (2026-10-21):** `git status --short -- modules/entity-resolution/gold` printed nothing (exit 0), so nothing under `gold/**` is modified or untracked.
- **Q-b (human, before Phase 8/9).** Rule 5 allows LLM and embedding calls in `rag`, and bounded adjudication in entity resolution. If those calls use AWS SDK model clients such as Bedrock, `AwsSdkConfinementContractSpec` will fail. Options: an allowlist for model-client packages, or a port for model calls.
- **Q-c (build-engineer, before Phase 10).** `services/assembly` and `packageJobs` have not been run with the SDK bundled. It is also unconfirmed whether the Runtime-scoped `apache-client` reaches the services fat jar.
- **Q-d (test-engineer).** `SparkStorageLoadContractSpec:170` installs the test `s3a` filesystem in the shared `SparkLocal` session and never removes it.
