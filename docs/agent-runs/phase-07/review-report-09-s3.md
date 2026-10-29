# Phase 7 S3 (Neptune): code-reviewer full review

Assembled by the orchestrator from the subagent's final report. This is model output (Opus, read-only), not a human decision.

**Verdict: REQUEST_CHANGES.** Critical 0, major 1, minor 6, nit 2.

The reviewer read every in-scope file directly from disk, plus the Spark sources the contract depends on (`Identity.scala`, `Analytics.scala`, `Algorithms.scala`, `SparkAnalytics.scala`, `RunReport.scala`) and `build.sbt`. It ran no commands.

## Findings

### M1 (major, needs a human decision): stale properties are served as current data by the read port

**Cause.** Writes merge properties and never remove them (`GraphTarget.scala:257-263`). The "covers" rule treats a node that still carries stale properties as unchanged (`GraphModel.scala:126-128`). Per-window row provenance is checked but not stored (`GraphColumnContract.scala:419-423`). The read side reads every `m_*` key and infers optional fields from whether the key is present (`read/GraphReadPort.scala:357-371, 432-435`).

**Scenarios.**
1. **Dropped window.** Run A has windows W1 and W2; run B has only W1.
   - After loading A then B, the W2 properties remain, and the node's `prov_runId` is B's.
   - `researcher()` still returns a W2 view.
   - `coauthors` and `neighbourhood` still return the W2 edge, because its deletion is only planned.
2. **Optional value dropped inside a window that B still produces.**
   - A's `communityId`, `communitySize`, `bridgeScore` and `coreness` remain.
   - The view mixes them with B's counts, for example `bridgeScore = Some(x)` alongside `distinctCoauthorCount = 0`.
3. **Window build-up.** Windows accumulate across runs that are never cleaned. A node can then pass `MaxMetricWindows`, and the read side makes that researcher unreadable (`GraphReadPort.scala:365`).

**Impact.** Runtime evidence would cite metrics that the latest run did not produce, attributed to that run. That breaks both "every runtime claim traces to evidence" and "uncertainty stays visible".

**Reviewer's options.**
- (a) Record the loaded run ID and its window set on the graph, for example on the `ScopeClaim`, and filter or refuse anything else.
- (b) Store a per-window `m_<w>_runId`, and drop windows whose run ID differs from `prov_runId`.
- (c) Write every optional property with an explicit sentinel. This covers scenario 2 only.
- (d) Accept the behaviour and document it.

**Owner.** storage-engineer after the human decides. test-engineer adds a read-back after run B.

### Minors and nits (auto-fixable under D-31 item 3a unless noted)

| # | Finding | Where | Owner |
|---|---|---|---|
| m1 | `mentionIds` is never read, although proposal-01 says "checked by count (C2)". A malformed or wrong-size list is accepted. This is weaker than accepted, so agent-report-12 deviation 7 is mislabelled. Fix: read it strictly; its size must equal `mentionCount` and its set must equal the resolving mentions. | `GraphColumnContract.scala:201-206`, `GraphRunDecoder.scala:394-432` | storage-engineer |
| m2 | The in-memory target replaces relationship properties wholesale, which contradicts the `GraphTarget` "removes none" contract. agent-report-09's statement that "relationship property sets are fixed" is wrong: optional `policyVersion` and `prov_*` exist. Consequence: a stale edge property is never planned, and the edge is rewritten on every load. Fix: merge relationship properties in the fake and in `afterLoad`, and correct the docs. Edge property removals stay in the D-28 item 4 backlog. | `GraphTarget.scala:265-269`, `GraphDeletionPlan.scala:206-208`, `GraphRunDecoder.scala:310-313, 653` | storage-engineer |
| m3 | The D-28 item 2 confinement is correct in code but only partly tested at the `runFiles` level. Missing cases are listed below the table. | `NeptuneManifestSpec.scala:110-117`; code `s3/KeyLayout.scala:47-66`, `LoadManifest.scala:543-561` | storage-engineer |
| m4 | Compile-fail tests can pass for the wrong reason. Most assert only `nonEmpty`. Line 77 fails on arity. `WriterCredential(r)`, `new RenderedQuery`, and `bind` have no positive control. Fix: assert access or type error messages, use correct arities, and add in-package positive controls. | `consumer/ReadOnlySeparationSpec.scala:77, 88, 163-208` | storage-engineer |
| m5 | A literal U+202E appears in 5 storage test files. Fix: use `\u202E` escapes, and optionally extend the code-point guard to storage. | `GraphQuerySpec.scala:172`, `NeptuneManifestSpec.scala:246`, `ReadScopeCheckSpec.scala:163`, `GraphRunDecoderSpec.scala:508`, `GraphCredentialsSpec.scala:135` | storage-engineer |
| m6 | `private[storage]` is a package boundary, not a module boundary. A rag or services file declaring `package scholarchain.storage.x` could build a writer credential or a raw query. Fix: an architecture test that no other module declares a `scholarchain.storage` package, and that services never references the in-memory fakes. | `GraphCredentials.scala:55,100`, `read/GraphQuery.scala:153,314` | test-engineer |
| n1 | The dropped-window pin checks `expectedAfterDigest` only for inequality. Compare it with a fresh load of run B, and add a read-back after B (tied to M1). | `SparkStorageLoadContractSpec.scala:1666-1668` | test-engineer |
| n2 | Informational: test-report-08's "formatting gap" is mistaken. `tests/integration` is in `crossModuleTests` sources (`build.sbt:253-256`), and `check` runs `scalafmtCheckAll` (`:337`, `:324`). | none | none |

**Missing m3 cases:**
- backslash (`..\x`, `a\b`);
- drive letters (`C:/x`, `C:\x`);
- `file:///x` and `s3a://`;
- a trailing `/`, and lone `.` or `..`;
- `%2e%2e/x` and non-ASCII look-alike dots;
- an explicit other-run path, `../run=run_v1_<other>/...`;
- a message assertion for the `s3://` case.

### Deviations from proposal-01 (agent-report-12)

- **1, 3, 5, 8:** acceptable.
- **2, 4, 6:** contract tightenings that refuse a whole run on drift. All three are verified correct against Spark today.
  - **2:** the closed `resolutionStatus` set on RESOLVES_TO.
  - **4:** the exact C6 rule.
  - **6:** the cap of 4 source datasets, also applied to Works. `SourceType` has 5 values, including orcid.

  Under D-31 item 3a these need a one-line human confirmation. The reviewer recommends accepting them.
- **7:** weaker than accepted, not stricter (see m1).

## Asks answered (summary)

1. **Run-file confinement.**
   - Confined in code: no `..`, absolute paths, `\`, `:`, `%` or non-ASCII, and the root is pinned to `run=<runId>`.
   - Content authentication also catches a manifest copied from another run.
   - Tests are partial (m3).
2. **openCypher parameters only.**
   - Confirmed for all 5 templates: constant text, with validation before any executor call.
   - Limits are enforced, and the probes were meaningful.
3. **Read-only by type.**
   - This holds, with caveats:
     - m6, package scope;
     - `ReaderCredential` accepts any ARN, so IAM (D-28 item 4) is the real barrier;
     - a public `GraphTarget` (D-29 item 3);
     - `typeCheckErrors` re-runs only on a clean build. That is covered by D-29 item 1, and by CI building from a fresh checkout.
4. **D-05.** Confirmed on both the loader side and the read side.
5. **No deletes.**
   - Confirmed: no delete method, and plan v2 is data only. The digests are correct, and "covers" cannot hide a changed value.
   - Fails closed when hashes are unreported.
   - Caveats: m2 and M1.
6. **Column contract.**
   - All 128 columns are classified, and an unlisted column is refused.
   - C1–C7 match Spark.
   - The Double-vs-long comparison of `crossCommunityWeight` with W is exact below 2^53.
7. **v3.**
   - Confirmed: all three readers refuse v2.
   - `coauthor_support` is never loaded, and the evidence pointer is taken from the manifest.
8. **Provenance.**
   - Confirmed: derived records must carry this run's provenance, and pass-through records keep theirs, after validation.
   - IDs are used verbatim.
   - Gap: per-window provenance is not stored (it feeds M1).
9. **Vacuous tests.**
   - See m4, m3 and n1.
   - C6 statuses are fully covered by unit tests.
   - The 32-window limit is covered on both sides.
   - Before the gate, only a read-back after run B is needed (with M1).
10. **Ownership.** No file sits outside its owner's tree, based on the orchestrator's `find` and sha256 checks. Untracked files cannot be checked for authorship independently.
11. **Formatting.** Covered (n2).

## Unverified, for the bounded AWS profile

- **Q1.** Does Neptune's openCypher bulk loader treat an empty CSV cell as "absent"? An empty AUTHORED `matchOutcomes` would be written as `""`, and the hashes would never match.
- **Q2.** Does the Neptune Double parser accept `Double.toString` scientific notation, for example `1.0E-5`?
