# Phase 6 review report 05: code-reviewer, scoped re-review of repair-09 (Spark), repair-10 (`tests/**`) and D-02

Assembled by the orchestrator from the subagent's final report, verbatim. It is agent-generated and is not a human decision.

## Scope and inputs given to the reviewer

The reviewer was given:
- `spark-r09.diff` (spark-engineer repair-09, against a snapshot taken just before it);
- `tests-r10.diff` (test-engineer repair-10, against a snapshot taken just before it);
- `decisions.md` D-01, D-02 and the Backlog;
- review #4.

Gate evidence: the full `sbt check` of 2026-10-15 passed on this tree.
- core 264, entityResolution 145 (1 known cancel), sparkAnalytics 62, hadoop 135, crossModuleTests 319, all with 0 failed;
- `markTestRun: all checks passed`, `[success] Total time: 1304 s`, marker FRESH.
- Claude Code stopped the wrapping shell for low memory, so the log has no `EXIT=` line. sbt finished on its own.

The harness indented every line by two spaces, and that indentation has been removed. Nothing else is changed.

## Human decisions after this review (2026-10-15)

- MIN-A is accepted as D-03. See `decisions.md`.
- The MAJ-1 residual risk is accepted, with NIT-A.
- The storage hand-off additions (provenance overwrite; one vector index per environment or scope) are in D-03.
- Repairs are dispatched in order:
  1. spark-engineer NIT-B;
  2. test-engineer MIN-B, MIN-C, NIT-A and NIT-C;
  3. the full `sbt check`;
  4. a scoped re-review.
- MIN-D: the human writes `human-gate.md` and the Phase 7 work order from orchestrator-drafted text.

---

## 1. Summary

**Verdict: APPROVE**

**Scope.** I read `spark-r09.diff` and `tests-r10.diff` and checked them against the files on disk:
- Spark: `Summaries.scala`, `RunReport.scala`, `InputDigests.scala`, `Udfs.scala`, `Identity.scala`, `Decoders.scala`, `README.md`, `PipelineSpec.scala`, `SummaryKeySpec.scala`, `IdentityUnknownMatchPathSpec.scala`.
- Tests: all of `SparkDriverSafetySpec.scala`, `SparkErMatchPathContractSpec.scala`, and `SparkPipelineAdversarialSpec.scala:946-952`.
- Core and ER: `StableIds.scala` (ChunkId at :839-865, EvidenceId at :902-922, CommunityId at :1027-1060), `Config.scala:306-325`, ER `ErDecision.scala:23-36`, `Resolver.scala:755-756`, `Evaluator.scala:243`.
- Records: `decisions.md` (D-01, D-02, Backlog), `review-report-04.md`, and `course-spec.md:1093`.

**Rationale.** MAJ-1, MIN-1, MIN-2, MIN-4, NIT-1 and NIT-2 are resolved in code and each has a test. MIN-3 is resolved in D-02. NIT-3 is in the backlog. The D-02 key is implemented, tested, and fits the core ChunkId contract. I found no critical or major issue. Four new minors and three nits are listed below, none of which is reachable in production today. spark-engineer's `metricVersion` finding is correct, and it needs a human note on D-02.

## 2. Artifacts changed
None (read-only reviewer).

## 3. Tests/commands run
None (no Bash). I relied on:
- the orchestrator's pasted `sbt check` result: sparkAnalytics 7 suites / 62 tests, crossModuleTests 34 / 319, 0 failed, `markTestRun: all checks passed`, and `verify-tests-ran.sh --check` FRESH;
- the two scratchpad diffs and the files on disk.

The test counts match the diffs. sparkAnalytics went from 52 to 62: SummaryKeySpec 6, IdentityUnknownMatchPathSpec 3, PipelineSpec +1. crossModuleTests went from 307 to 319: 9 new tests in SparkDriverSafetySpec and 3 in SparkErMatchPathContractSpec. The missing `EXIT=` line is noted. I accepted sbt's own `[success]` line together with the FRESH marker.

## 4. Gate status
**APPROVE.** Critical 0, major 0, minor 4, nit 3.

## 5. BLOCKED-ON
None.

## 6. Open issues

### 6.1 Resolution table

| Finding | Status | Evidence |
|---|---|---|
| MAJ-1 | Resolved (residual risk below) | `SparkDriverSafetySpec.scala:780-843` pins 6 exclusions. `checkPinned` (diff :228-244) checks unlisted calls, duplicates, per-entry counts and per-file totals. `audit` routes each call by the type rule's verdict. Production test at `:883-892` asserts `calls.size == 13 + 6`. I checked all 6 pins against the source: `Decoders.scala:62`, `RunReport.scala:29`, `:58`/`:67` (twice), `RunContext.scala:160/178`, `SparkJobSettings.scala:251`. Probes for counter-examples 1-3 and the count and stale self-tests are present. No scope heuristics were added. The doc at `:26-43` no longer claims a proof. |
| MIN-1 | Resolved for every form listed in review #4 | Dot form `\.\s*` with backticks is at `:102`; infix at `:108-109` with the `InfixKeywords` filter at `:201-227`; Forbidden lists at `:71-97`. There are positive and negative probes. Production keeps 19 calls with 0 forbidden (test `:902-905`). New residual gaps: **MIN-B**. |
| MIN-2 | Resolved | Docstrings are corrected at `InputDigests.scala:112-123`, `Summaries.scala:10-38, 49-58` and `README.md:193-217`. |
| MIN-3 | Resolved in D-02 | `decisions.md:49-56` holds tests (a)-(e) and item 5: the loader never deletes; it writes a deletion plan with before and after inventories, and the human approves it. Item 7 says the decision lands in `human-gate.md` and the Phase 7 work order, both written by the human. Neither exists yet in `docs/agent-runs/phase-06/`, so this is a human action at acceptance. |
| MIN-4 | Resolved | `SparkErMatchPathContractSpec.scala` checks set equality, distinct values and size against `MatchPath.values`. It decodes every path through ER's own codec. It also checks that the rule and scored groups partition the enum. I confirmed the rule/score split against `Resolver.scala:755-756` and `Evaluator.scala:243`, and the enum at `ErDecision.scala:23-36`. |
| NIT-1 | Resolved | `IdentityUnknownMatchPathSpec` calls `Identity.run` directly with a `BOGUS_PATH` row and a NULL row. It asserts that the per-path counters hold only known groups, which proves the `isin` filter at `Identity.scala:240`, and that the invariant at `Identity.scala:66-69` equals 2. |
| NIT-2 | Resolved | `fileMatches` (diff :217) is used in `covers`, in the per-file totals, and in the allowlist test (`:878`). A test covers both the `xpipeline` and `XIdentity` cases. |
| NIT-3 | Backlogged, as you decided | `decisions.md:66`. |

### 6.2 Required question 2 (MAJ-1): can a real Dataset or RDD action pass CI unreviewed?

**Through type misclassification: not in any new form.** Every call the type rule marks as "proven Scala" must match a pinned (file, receiver, chain) entry with an exact count.
- **A new exclusion that collides with an existing pinned key:** the count rises from 1 to 2, so the check reports "found 2, listed 1", and the per-file total fails too. The self-test at diff :476-483 asserts exactly that.
- **A call that moves between the two lists:** if a new declaration flips an allowlisted call to "proven Scala" or the reverse, the entry it left becomes stale (found 0) and fails.
- **The residual class:** an edit that changes what a pinned receiver means while keeping the same file, receiver, chain and count still passes. Examples:
  - the `v` in `Decoders.matchPath` becomes a Dataset parameter;
  - in one diff, a pinned call is removed and a misclassified Dataset call with the identical key is added.

  This is acceptable: the edit has to be in one of 4 named files and keep the exact chain text, so a reviewer reading that file's diff would see it. However, the residual risk is **not written down in the artifact** (grep finds no mention). See NIT-A.

**Do the probes exercise the production lists?** Partly.
- `assertPinnedListCatches` runs `checkPinned` and `audit` against the real `excluded` and `allowed` lists, so it does use them.
- Its probe files (`z/...`) can never match a production pin by file, so the probes show only the "unlisted" path. They do not show a collision with a real pin.
- The collision and count paths are tested with synthetic pins (`:467-495`). That is sufficient. A stronger probe would append a misclassified Dataset `v.take` to the real `Decoders.scala` text and expect "found 2, listed 1". This is optional.

**Through lexical non-detection: yes, in forms not raised before.** See MIN-B.

### 6.3 Required question 3 (MIN-1): the new lexical rules

**False positives on production: none.** The production assertions pass: 19 calls equal to 13 + 6, 0 forbidden. The negative probes cover keyword declarations, comments, strings, `topK` and `def lookup`. `shown` at `Decoders.scala:62` does not match `show\b`. The only `reduce` in production is `Anchors.scala:111` (`Seq[DataFrame].reduce(_.unionByName(_))`), which happens on the driver at plan level and is not an action.

**False negatives:** all the forms review #4 listed are now caught. The gaps that remain are in MIN-B.

### 6.4 Required question 4 (D-02 and the ChunkId interpretation)

**Is the format version in the source-version slot within the core contract?** Yes, and no core change is needed.
- `ChunkId.of` checks only that `sourceVersion` is non-blank (`StableIds.scala:854`).
- The scaladoc (`:839-841`) and `course-spec.md:1093` say only "source version", with no definition.
- ChunkId is a one-way hash, and no core validator compares it with any other field.
- Collisions with other ChunkId producers are impossible: the planned abstract chunks would use the snapshot and document type `abstract`, while summaries use `spark-summary-format-v1` and their own five document types.
- One semantic note: core fixtures use a snapshot as the source version (`Fixtures.scala:437`). A one-line clarification in the core scaladoc would prevent misreadings in rag and storage. That is domain-engineer's call and optional, so I make it neither a finding nor a blocker.
- D-02 names the arguments in a different order than core's signature. The implementation follows the core signature, and the inputs are the ones D-02 names.

**Is per-window uniqueness sound?** Yes.
- Every per-window document type puts its window into its text:
  - profile: `Summaries.scala:238-242`, "Window: %d-%d";
  - community: `:364-367`, and the communityId hashes the window as well;
  - path: `:440-445`, "in window %s", and the pathId hashes the window.
- Core rejects duplicate `YearWindow`s (`Config.scala:322`).
- Two queries that find the same path give different text, because the query ID is in it.
- `summary_id_duplicate` (`:597-598`) adds to `invariantFailures`. That makes the run `COMPLETED_WITH_INVARIANT_FAILURES` with no completion marker (`RunReport.scala:45`, `SparkAnalytics.scala:593-594`), so any collision blocks the load instead of overwriting.

**Is spark-engineer's metricVersion finding correct?** Confirmed. See MIN-A.
- `CommunityId.of` hashes `metricVersion` (`StableIds.scala:1040-1059`). This is deliberate (`:1032-1034`).
- The communityId appears in profile text (`Summaries.scala:257-261`) and in community text (`:364`), and it is the community document's `entityId` (`:359`).
- ComponentId and PathId do not include `metricVersion` (`:1019-1023`, `:1064-1066`).
- So a `metricVersion` bump re-keys every researcher-profile and community document in every window, which is most of the corpus. Paper, topic and path documents keep their keys.
- Effect on storage test (a): small. Test (a) is defined at the loader level (same key, different metadata), and a `sourceVersion` or `evidenceIds` change still produces it. The real effect is on D-02 item 2's wording and on the cost and deletion-scale expectations for a `metricVersion` bump: one large re-embed, plus a large deletion plan for you to approve.
- I make no policy decision.

### 6.5 New findings

#### Minor

**MIN-A. D-02 item 2 calls `metricVersion` "metadata", but a `metricVersion` bump re-keys most summaries through their text.**
- **Where:** `docs/agent-runs/phase-06/decisions.md:47`; mechanism at `StableIds.scala:1040-1059` and `Summaries.scala:257-261, 359, 364`.
- **Scenario:** the human bumps `job.metricVersion`. Every researcher-profile and community document gets a new `summaryId`. All of them are re-embedded, and all of their old keys go into the deletion plan.
- **Impact:** the Phase 7 and 8 cost expectations and the expected deletion-plan size are wrong for this case. The code is correct and documented (`Summaries.scala:30-33`, `README.md:206-208`).
- **Fix:** the human adds a note to D-02 and the Phase 7 work order that a `metricVersion` bump is a text change for profile and community documents. Alternatively, the human decides on a different policy, which would need a core CommunityId change by domain-engineer.
- **Owner:** human.

**MIN-B. Lexical and API forms the driver-safety scan still misses.**
- **Where:** `SparkDriverSafetySpec.scala:61` (`CollectingNames`), `:71-97` (Forbidden lists), `:108-109` (`infixForm` needs an operand on the same line).
- **Failure inputs**, all legal Scala 3 and all invisible to `scan` and `forbidden`:
  1. A leading backticked infix operator on a new line, `val x = df` followed by the line `` `take` 5 ``. Scala 3 accepts this as a leading infix operator.
  2. Bare calls after an import from a value: `import df.*` then `collect()`, or `import df.{collect as grab}` then `grab()`. The dot-form regex does not match `.{`.
  3. Driver-returning RDD and Dataset actions with no name in either list: `rdd.reduce(_ ++ _)`, `fold`, `aggregate`, `treeAggregate`, `treeReduce`, and `SparkPlan.executeCollect`/`executeTake`.
- **Impact:** an unbounded driver transfer passes CI. None of these appears in production. I grepped for them; the only `reduce` is a Scala `Seq[DataFrame]` at `Anchors.scala:111`.
- **Fix:**
  - Add the leading-infix form: a line that starts with a backticked name after a line ending in an operand.
  - Flag `import <lowercase identifier>.` imports in the Spark sources for review.
  - Add `reduce|fold|aggregate|treeAggregate|treeReduce` to the receiver-typed collecting names, so `Anchors.scala:111` becomes a pinned exclusion. Add `executeCollect|executeTake|executeToIterator` to Forbidden.
  - Add probes for each.
- **Owner:** test-engineer.

**MIN-C. The cross-module shuffled-input test still treats `summaryId` as volatile, which hides the D-02 property.**
- **Where:** `tests/integration/scholarchain/tests/integration/SparkPipelineAdversarialSpec.scala:949`.
- **Scenario:** `summaryId` regresses to the old formula, which re-keys on any change to input content or layout. This test still passes, because it drops `summaryId` before comparing.
- **Impact:** the only end-to-end coverage of D-02 is spark-engineer's `PipelineSpec:632-694`. The independent adversarial suite does not cover it. D-02 routed "test-engineer updates fixtures", and this was not done.
- **Fix:** remove `summaryId` from `volatile`, so that unchanged text across shuffled part files keeps its summary IDs. Keep `sourceVersion` volatile.
- **Owner:** test-engineer.

**MIN-D. `human-gate.md` and the Phase 7 work order do not record D-02 yet.**
- **Where:** `decisions.md:57`. `docs/agent-runs/phase-06/` holds no `human-gate.md` (Glob).
- **Scenario:** a fresh Phase 7 session never reads `decisions.md`, so tests (a)-(e) and the deletion-plan gate are lost. This was the core of review #4 MIN-3.
- **Fix:** the human writes both records at phase acceptance.
- **Owner:** human.

#### Nit

**NIT-A.** The MAJ-1 residual risk is not documented in the artifact.
- **Where:** `SparkDriverSafetySpec.scala:33-43, 780-786`. They say "a new exclusion fails until a reviewer has read it" but do not say that changing the declaration context of an already-pinned call passes.
- **Fix:** add one sentence telling reviewers to re-check pinned entries whenever `Decoders.scala`, `RunReport.scala`, `RunContext.scala` or `SparkJobSettings.scala` change.
- **Owner:** test-engineer.

**NIT-B.** `Udfs.scala:98-103` still names the UDF's second argument `sourceVersion` and documents it as "ChunkId.of(entityId, sourceVersion, ...)". Summaries now passes `FormatVersion` there.
- **Fix:** rename it, or reword the doc to "source-version slot (Summaries passes FormatVersion)".
- **Owner:** spark-engineer.

**NIT-C.** The MAJ-1 probes use files under `z/`, so they cannot show a collision with a real pinned entry.
- **Fix (optional):** add a probe that appends a misclassified `v.take` to the real `Decoders.scala` text and expects "found 2, listed 1".
- **Owner:** test-engineer.

### 6.6 Verified as not findings

**Ownership.**
- Every path in `spark-r09.diff` is under `modules/spark/**`.
- Every path in `tests-r10.diff` is under `tests/**`.
- No core file changed in these repairs.

**Regressions.**
- `keyed` keeps the same `sourceVersion` and `textHash` formulas as before. Only the ChunkId source-version argument changed, and `lit(FormatVersion)` is never NULL, so `summary_id_underivable` is not affected.
- The `metricVersion` column value is unchanged.
- `duplicateKeys` uses only `count()`, so there is no new driver collection, and the 19-call total is unchanged.
- The `Forbidden` regex became private `ForbiddenNames`, and nothing else references it (grep).
- The allowlist test now uses `fileMatches`.
- Every resolution from review #4 still holds.

**Tests.**
- SummaryKeySpec compares the new key with the old formula in each test, so the tests fail on the old key.
- The new PipelineSpec end-to-end test changes the snapshot, an unrelated input and the config digest. It asserts that `summaryId` stays the same, that `sourceVersion` changes, and that the key equals `Summaries.summaryId`.
- The metadata columns asserted in the s3vectors manifest match `RunReport.scala:181-188`.

**Test isolation.** `setCheckpointDir` in `IdentityUnknownMatchPathSpec` follows the same pattern as `KnownGraphSpec:16`, and Spark tests are forked (`build.sbt:91-94`).

### 6.7 Unverified questions
1. **Provenance on reused vectors.** The s3vectors `metadataColumns` do not include the `provenance` struct (runId, snapshot). Under D-02 a vector outlives the run that created it. Should storage-engineer also overwrite `runId` and `snapshot` metadata from the manifest's top-level `runId` on every load? This is not a Spark defect, because the manifest carries `runId`.
2. **Bounded runs sharing an index.** A bounded sample run that loads into a vector index shared with a full run would put most of the index into the deletion plan. Human approval of the plan limits the damage. Should the Phase 7 work order require one index per environment or per scope?
3. **Excluded paths in the diff.** The diff excluded `modules/spark/modules` and `artifacts` (`-x`). I could not confirm that repair-09 left those orphan directories untouched (a backlog item).

## 7. Handoff to orchestrator
- **test-engineer:** MIN-B (leading-infix, import-member and reduce/fold/aggregate/executeCollect gaps, with probes), MIN-C (`SparkPipelineAdversarialSpec.scala:949`, stop treating `summaryId` as volatile), NIT-A (document the residual risk), NIT-C (optional real-file collision probe).
- **spark-engineer:** NIT-B (`Udfs.scala:98-103` parameter name and doc).
- **domain-engineer:** none required. Optionally, clarify in the `ChunkId` scaladoc that the source version may be a producer or format version for derived documents.
- **Human decisions:**
  1. MIN-A: confirm that a `metricVersion` bump intentionally re-keys every profile and community summary. CommunityId includes the metric version by design. Note it in D-02 and in the Phase 7 cost and deletion-plan expectations, or choose another policy.
  2. MIN-D: write D-02 (tests (a)-(e), the deletion plan with inventories and your approval, D-01 rules 2-4) into `human-gate.md` and the Phase 7 work order.
  3. Accept or reject the MAJ-1 residual risk: a pinned call whose receiver changes meaning with identical chain text. My recommendation is to accept it, with NIT-A documenting it.
  4. Unverified questions 1 and 2, for the storage hand-off.
