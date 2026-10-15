# Phase 6 review report 04: code-reviewer, review of the Spark adoption, the `tests/**` updates and the core comment nits

Assembled by the orchestrator from the subagent's final report, verbatim. It is agent-generated and is not a human decision.

## Scope and inputs given to the reviewer

The reviewer was given:
- **The whole untracked `modules/spark/**` module,** covering repair-04 (the full adoption) and repair-06 (`matchPath`). There is no snapshot from before repair-04. `spark-r06.diff` isolates repair-06.
- **`tests-r05.diff` and `tests-r08.diff`** (test-engineer).
- **`core-nits-final.diff`** (domain-engineer comment nits, after scalafmt).
- **Four human checks:**
  - A: can the driver-safety detector be fooled by misidentifying a receiver's type?
  - B: is every allowlist row bound enforced by code?
  - C: is matching on line numbers brittle?
  - D: is the `summaryId`/loader decision (D-01) recorded with both storage tests?

Gate evidence (2026-10-15 full `sbt check`):
- exit 0, FRESH marker;
- core 264, entityResolution 145 (1 known cancel), hadoop 135, sparkAnalytics 52, crossModuleTests 307, all with 0 failed.

The harness indented every line by two spaces, and that indentation has been removed. Nothing else is changed.

## Orchestrator correction

The orchestrator's earlier consumer analysis (step 3 of the human's 2026-10-14 instructions) and D-01's context paragraph wrongly said that a `sourceVersion` or `metricVersion` change "keeps the same key". This review's MIN-2 corrects that.

## Human decisions after this review (2026-10-15)

- D-02 supersedes D-01's keying premise. See `decisions.md`.
- Repairs are dispatched in order:
  1. spark-engineer: the D-02 key, the MIN-2 docstrings, NIT-1.
  2. test-engineer: MAJ-1, done as a pinned list of excluded production calls with no scope heuristics; MIN-1; MIN-4; NIT-2; fixtures.
  3. The full `sbt check`.
  4. A re-review.
- NIT-3 goes to the Phase 7 backlog.

---

## 1. Summary

**Verdict: REQUEST_CHANGES**

**Scope:** I read all of `modules/spark/src/main/**`, the main Spark tests (`AnchorSpec`, `PipelineSpec` excerpts, `ContractSpec`, `MatchPathRejectSpec`), `spark-r06.diff`, `tests-r05.diff`, `tests-r08.diff`, `core-nits-final.diff`, the current `SparkDriverSafetySpec.scala`, `docs/agent-runs/phase-06/decisions.md`, and the relevant parts of review reports #1 to #3.

**Rationale:** every prior finding that repair-04/05/06/08 claimed to resolve is resolved in the code and has a covering test, and the core nits are comment and whitespace only. One finding blocks: human check A is not met. `SparkDriverSafetySpec` picks the receiver's type from the nearest earlier declaration of that name anywhere in the file, ignoring scope. So a Dataset `.take` or `.collect` is excluded as "proven String/collection" when a same-named `case ujson.Str(v)` binding (the new repair-08 rule), a typed `val`, or a parameter appears earlier in a different scope. I traced concrete counter-examples below. None of them is reachable in today's `modules/spark`: I verified all six current exclusions by hand. This is a defect in the safety guard, not in production code.

## 2. Artifacts changed
None (read-only reviewer).

## 3. Tests/commands run
None (no Bash). I relied on:
- the orchestrator's pasted `sbt check` result (exit 0; sparkAnalytics 52 tests, crossModuleTests 307 tests; marker FRESH);
- the scratchpad diffs `spark-r06.diff`, `tests-r05.diff`, `tests-r08.diff`, `core-nits-final.diff`;
- files on disk, verified with Read and Grep.

## 4. Gate status
**REQUEST_CHANGES**: critical 0, major 1, minor 4, nit 3.

## 5. BLOCKED-ON
None.

## 6. Open issues

### 6.1 Resolution of prior findings

| Finding | Status | Evidence (code; test) |
|---|---|---|
| R1 M1 (flag and audit) | Resolved | `Identity.scala:214-248` (audit table, per-outcome/path counters), `:412-414` (LINKED_WITH_INTERNAL_DISAGREEMENT); cluster kept. CONFLICT and rule-path REJECTED stay invariant failures (`:195-212`), as the README states. Tests: `PipelineSpec:162`, adversarial "M1 flag-and-audit" (tests-r05 1012-1027). |
| R1 M2 (v2 IDs anchored on a source person key) | Resolved | `Anchors.scala:45-88` delegates to core UDFs; contested keys are computed run-wide over linked clusters (`:56-63`). Tests: `AnchorSpec:88-133` compare with `ResearcherAnchor.assign` and `contestedKeys`. |
| R1 M3 (provenance on every exported table) | Resolved | `CoauthorGraph.scala:198`; `Analytics.scala:147, 205, 264, 292`. Test: `PipelineSpec:449-485` iterates over all 36 tables. |
| R1 m2 | Resolved | `SparkAnalytics.scala:124-153`. Test: `PipelineSpec:593-599`. |
| R1 m3 | Resolved | Run-scoped checkpoint dir deleted on COMPLETE (`SparkAnalytics.scala:115, 166-170`). Reliable checkpoints are kept with a justification (`RunContext.scala:39-52`, README 130-143). Test: `PipelineSpec:530-544`. |
| R1 m4 | Resolved | `RunReport.scala:44-46`; status fields on every manifest. Tests: `ContractSpec:255`, `PipelineSpec:519-528`. |
| R1 m5 | Resolved | `SparkJobSettings.scala:196-237`. Test: `PipelineSpec:580-617`. |
| R1 m6 (test-engineer, repair-05/08) | Partly resolved | Receiver, chain and count allowlist with a whole-source scan. Scope-blind type proof remains: see A and **MAJ-1**. |
| R1 m7 | Resolved | `InputDigests.scala:14-47, 84-86`. Test: `PipelineSpec:556-578`. |
| R1 m8 | Resolved | `Temporal.scala:101-108`. Tests: `PipelineSpec:392`; adversarial test asserts the delta IS null on both sides (tests-r05 1215-1229). |
| R1 m9 | Resolved | `Summaries.scala:44-50`. Test: `PipelineSpec:434`. |
| R1 m10, R3 m1 (core ComponentId, CommunityId, PathId) | Resolved | `Udfs.scala:186-214`; `Analytics.scala:184-269` with the `component_seed_not_smallest_member` invariant; `PathStage.scala:98-103`. Tests: `PipelineSpec:282-325`; cross-module tests-r05 1110-1206. |
| R1 n1-n6 | Resolved | n1 `KnownGraphSpec:244`; n2 README:128; n3 `SparkAnalytics.scala:155-160` plus restore; n4 `SparkJobSettings.scala:171-209`; n5 `PipelineSpec:546-553` checks file states; n6 `RunContext.scala:172-207`. |
| R2 m3 (no mixed v1/v2 run) | Resolved | `SparkAnalytics.scala:203-219`, `Identity.scala:148-150`. Tests: `AnchorSpec:135`; adversarial "run invariant". |
| R2 m4 (Spark anchors equal `assign`) | Resolved | `AnchorSpec:88-133`; adversarial cross-module test (tests-r05 944-971). |
| R3 n1, n2 (core comments) | Resolved | `core-nits-final.diff` changes scaladoc and comment text only. |
| repair-06 (matchPath) | Resolved | `Decoders.scala:48-65, 198`; echo truncated to 200 characters (`:62`); raw line capped at 2000 (`Inputs.scala:45`). `Identity.scala:60-69, 239-246`. Tests: `ContractSpec:89-128`, `MatchPathRejectSpec`. |
| repair-05 human constraints | Met | No pasted `scr:v2:` strings: grep finds only a comment at `SparkPipelineAdversarialSpec.scala:58`. Expected IDs come from core (`SparkPipelineFixture.identities`). The temporal test asserts null. Every `Allowed` row states its bound. Cross-module checks of metrics and path IDs are present. |
| repair-08 (detector `ujson.Str` rule) | Rule itself is correct | Scope leak: see **MAJ-1**. |

### 6.2 Section A: can a real Dataset/RDD action be excluded by mistyping its receiver?

**Yes.** The root cause is in `tests/adversarial/scholarchain/tests/adversarial/SparkDriverSafetySpec.scala:373-408` (`nearestDecl`). It takes the textually nearest declaration of the name *before* the call, anywhere in the file, regardless of scope. When that declaration is "proven Scala", `rootIsScala` (`:429-448`) excludes the call. The doc claim at `:23-32`, "Anything not proven is treated as a Spark Dataset/RDD action (fail closed)", is therefore false.

Counter-examples I traced through the code. None is reachable today.

1. **New `case ujson.Str` rule; the binding leaks past the end of its case body (same method):**
   ```scala
   def f(v: Dataset[Row], o: ujson.Value): Array[Row] =
     o match
       case ujson.Str(v) => println(v)
       case _ => ()
     v.take(1000000)   // the Dataset parameter
   ```
   The `extracted` match at line 3 comes after `(v: Dataset[Row]` (param regex, line 1), so `Right(Some("String"))` wins and the call is excluded.
2. **Nearest declaration wins across methods; a name used as both a Dataset and a pattern variable:**
   ```scala
   object Stage:
     private lazy val rows: DataFrame = SparkSession.active.table("edges")
     private def parse(o: ujson.Obj) = o.value.get("p") match
       case Some(ujson.Str(rows)) => rows.trim
       case _ => ""
     def run(): Array[Row] = rows.collect()
   ```
   Excluded. The same leak predates repair-08 with a typed `val` or parameter in another method, for example `def a() = { val rows = Vector(1); rows.size }` placed before `rows.collect()`.
3. **Forward reference to a member (legal in Scala):** only declarations before the call are considered, so an earlier unrelated `val df = Vector(...)` in another method wins over `lazy val df: DataFrame` declared later.
4. **Declaration forms the scanner does not model:** `def v`, `given v`, `object v`, `v*` bindings, and `import x.v`/`import x.*` let an earlier proven binding of the same name leak through.
5. **Type aliases and rename imports:** `type Vector = DataFrame` or `import org.apache.spark.sql.{Dataset as Seq}`, then `x: Seq[Row]` followed by `x.collect()`, is excluded. `typeHead` (`:365-368`) matches by name only.
6. **Conversions:** `isScalaChain` (`:451-467`) treats any segment named `toVector`/`toSeq`/... as an origin. An extension `def toVector` on DataFrame makes `df.toVector.collect()` excluded. This one needs deliberate code.

**Lexical misses** (the call is never detected at all; `Collecting` and `Forbidden` at `:44-46`), see **MIN-1**:
- trailing-dot chains (`df.` at line end, then `collect()` on the next line);
- `df. collect()`, and `df./* c */collect()`, which blanking turns into whitespace after the dot;
- `` df.`collect`() ``;
- alphanumeric infix `df take 5`. Scala 3 accepts it; `build.sbt:58-65` sets neither `-source:future` nor `-Werror`;
- RDD and Dataset actions in neither list: `collectAsMap`, `countByValue`, `countByKey`, `takeOrdered`, `top`, `takeSample`, `lookup`, and collection accumulators.

**Verified safe:**
- the `case` rule's guard, expression, and unqualified variants (echo probe lines 44, 48, 53);
- a nearer `val v = d` shadow (line 39);
- a lambda or `for` rebinding (`v =>`, `v <-`), where unknown wins (fail closed);
- `${...}` interpolations (probe line 29) and leading-dot multi-line chains (probe line 16);
- comment and string blanking (probe lines 22-23);
- a one-line `case Some(ujson.Str(v)) => v.take(3)`, which is correctly a String.

**Reachability today:** grep finds 19 collecting calls in production. 13 are allowlisted. The other 6 are excluded, and each is genuinely Scala:
- `Decoders.scala:62` (`v: String`);
- `RunReport.scala:29` (`toIndexedSeq` on a Row's field names);
- `RunReport.scala:67` twice (`distAggs` is a `Seq`);
- `RunContext.scala:178` (a `Vector`);
- `SparkJobSettings.scala:251` (a `Vector(...)` constructor).

The lexical-miss and RDD-action greps over production return nothing. Only 2 of the 6 exclusions (Decoders, RunContext) are pinned by tests.

### 6.3 Section B: is each allowlist bound enforced by code?

Every row's bound is enforced by code structure. None relies on a comment alone.

| Row | Enforced by |
|---|---|
| `Inputs` `.first` | `agg` with no grouping returns exactly 1 row (`Inputs.scala:70-71`). |
| `CoauthorGraph` dropReason | 4 literal `when` branches with no `otherwise`, filtered `isNotNull` (`:106-117`): at most 4. |
| `Identity` resolutionStatus | 4 `when` branches plus `otherwise`, all literals (`:168-175`): at most 5. |
| `Identity` internalDisagreements | Outcome is core `MatchOutcome` (4 values, `Enums.scala:48-52`, minus ACCEPTED at `:215`). matchPath is limited by the decoder (`Decoders.scala:58-65`) and again by `isin(KnownPaths)` (`:240`): at most 12. |
| `InputDigests` | 1:1 `map` over the driver-held `all` (`:96-103`). Bounded by the driver's own file list, which has no numeric cap. |
| `PathStage` status | 3 literals plus FOUND/DEPTH_EXCEEDED (`:57-93`). |
| `RunReport` windowSummary, metrics by `gk`, lengthEstimates | One row per window by left joins on gk-unique aggregates (`Analytics.scala:413-454`, `PathStage.scala:189-208`, `Algorithms.scala:364-366`). Core rejects duplicate windows (`Config.scala:322`). |
| `RunReport` communities and components | `floor(log2(size))` buckets (`RunReport.scala:69`). |
| `RunReport` paths.results | Queries x windows (`PathStage.scala:43-52`). |
| `Summaries` documentType | 5 `lit` unions (`:496-497`). |

The rows whose bounds rest only on configuration size, which has no numeric maximum (pathQueries, windows, input file count), are noted as nit **NIT-3**.

### 6.4 Section C: line-number brittleness

The production allowlist does not use line numbers: `covers` is file suffix, receiver and exact chain (`:636-637`), plus a per-entry count (`:649-655`) and a per-file total (`:657-660`). Line numbers appear only in the self-tests over the spec's own synthetic strings, which is stable and self-contained.

Matching on chain, file, receiver and count is safe enough, and line numbers would add churn without adding semantics.

What is lost:
- Two identical chains in one file share one entry (count 2) and one rationale.
- A call moved within a file to a place where the same receiver name refers to a different frame still passes. Line numbers would not catch that either.

A cheap disambiguator, if wanted, is the enclosing `def` name.

### 6.5 Section D: D-01 and the storage hand-off

What D-01 gets right (`decisions.md:17-29`): rules 1-4 are stated (text-only intent, always overwrite metadata, delete absent keys, model and version in the skip decision), and tests (a) and (b) are required in storage-engineer's Phase 7 work order.

What the code matches:
- `summaryId = ChunkId(entityId, sourceVersion, documentType, textHash)` (`Summaries.scala:498-506`, `Udfs.scala:98-103`);
- `sourceVersion = summarySourceVersion(cfg.digest, inputs) + "#" + window` (`SparkAnalytics.scala:122`, `InputDigests.scala:117-119`);
- the digest excludes `codeVersion` and `attempt` (`SparkJobSettings.scala:198, 233-237`);
- the s3vectors manifest is keyed on `summaryId` (`RunReport.scala:166-191`);
- README:193-197 is consistent with all of this.

The inaccuracies and gaps are **MIN-2** and **MIN-3**.

On whether the hand-off is sufficient: no. It depends on a fresh Phase 7 orchestrator session reading `decisions.md`. It omits named tests for rules 3 and 4, for "never delete from a non-COMPLETE manifest", and for a no-op rerun. It does not reconcile the delete step with escalation rule 2.

### 6.6 New findings

#### Major

**MAJ-1. The driver-safety detector's type proof ignores scope, so a real Dataset or RDD action can be excluded as a Scala collection.**
- **Where:** `tests/adversarial/scholarchain/tests/adversarial/SparkDriverSafetySpec.scala:373-408` (`nearestDecl`, including the repair-08 `extracted` rule at `:384-393`) and `:429-448` (`rootIsScala`). The doc claim at `:23-32` is false.
- **Failure input:** counter-examples 1-5 in section 6.2. For example, a `case ujson.Str(v) =>` arm followed after the `match` by `v.take(1000000)` on a Dataset parameter `v`.
- **Impact:** an unbounded driver collection passes CI. This breaks the README promise "nothing graph-sized is collected" and fails the human's check A. There is no production defect today: all 6 current exclusions are verified correct.
- **Fix:** test-engineer:
  - pins the exact set of excluded production calls (file, receiver, chain, count) as a second reviewed list, asserted both ways like the allowlist. Any new exclusion then needs review, which closes every misclassification class, including aliases and extensions.
  - optionally, makes proofs fail closed: treat a name as unknown whenever the file holds another declaration of it (any form, before or after the call) with a different or unmodelled type, and limit an `extracted` binding to its own line and the indented case body.
  - adds probes for counter-examples 1-3.
- **Owner:** test-engineer.

#### Minor

**MIN-1. Lexical gaps in `Collecting` and `Forbidden`.**
- **Where:** `SparkDriverSafetySpec.scala:44-46`.
- **Failure input:**
  - `df.` followed by `collect()` on the next line;
  - `df. collect()`;
  - `` df.`collect`() ``;
  - `df take 5`;
  - `rdd.collectAsMap()`, `countByValue()`, `takeOrdered(n)`, `top(n)`.
- **Impact:** the call is never detected. None of these appears in production (grep).
- **Fix:** allow whitespace and comments between the dot and the name, accept backticks, add an infix form, and add the RDD actions to `Forbidden`, with probes for each.
- **Owner:** test-engineer.

**MIN-2. D-01's premise is wrong in part, and two Spark docstrings overstate dedup.**
- **Where:**
  - `docs/agent-runs/phase-06/decisions.md:13` says a change to `metricVersion` or `sourceVersion` "keeps the same key", and `:20` lists `sourceVersion` as metadata to overwrite under an existing key.
  - In code, `sourceVersion` is itself a ChunkId input (`Summaries.scala:503-506`), and `metricVersion` is in the logical digest: it is not in `OperationalJobKeys` or `ManifestJobKeys` (`SparkJobSettings.scala:196-209, 230-237`).
  - The summary source version digests every input's content (`InputDigests.scala:117-119`).
- **Failure scenario:** a new snapshot changes any input file. Every `summaryId` changes, including summaries whose text is identical. Under rule 3 the loader then deletes and re-embeds the whole corpus on every snapshot. Dedup holds only for reruns with identical inputs and config.
- **Overstated docstrings:** `InputDigests.scala:112-116` ("unchanged text keeps its summary (chunk) ID and is not re-embedded") and `Summaries.scala:17-18`.
- **Impact:** storage-engineer's test (a) and the Phase 8 cost expectations rest on a wrong premise. In practice only `evidenceIds` (through a code change) can change under a fixed key.
- **Fix:** the human amends or confirms D-01: either accept a full re-key per snapshot and record the cost and deletion scale, or open a design decision on narrowing the key. spark-engineer corrects the two docstrings.
- **Owners:** human (decisions.md is human-owned evidence); spark-engineer (docstrings).

**MIN-3. The storage hand-off is incomplete.**
- **Where:** `decisions.md:25-31`.
- **Failure scenario:** the loader applies "delete keys absent from the current run's load manifest" to a manifest with `runStatus` COMPLETED_WITH_INVARIANT_FAILURES (`loadable=false`; README:183-185). The previous good vector set is mostly deleted.
- **Gaps:**
  - no named test for rule 4 (a model or version change forces a re-embed);
  - no test that deletion happens only from a COMPLETE manifest with the marker;
  - no test that an unchanged rerun makes no embed calls and no deletes;
  - no reconciliation with escalation rule 2 (vector deletion needs a human decision and before/after inventories);
  - no hand-off artifact beyond a phase evidence file that a fresh Phase 7 session may not read.
- **Fix:** the human or orchestrator adds tests (c)-(e) and the rule-2 mechanism to D-01, and pins them in the Phase 7 work order or `human-gate.md`.
- **Owner:** human / orchestrator.

**MIN-4. The ER match-path set is hand-copied and nothing pins it to entity resolution.**
- **Where:** `Decoders.scala:48-49`. There is no test against `scholarchain.er.model.MatchPath.values` (grep of `tests/**` finds none). The ER enum is at `ErDecision.scala:23-36`.
- **Failure scenario:** entity resolution adds a path. Every such decision becomes `decode_failed`, so ACCEPTED links are dropped and researchers are under-merged. The run still ends COMPLETE, because `identity_er_decision_unknown_match_path` stays 0 after the decoder.
- **Fix:** add a cross-module contract test under `tests/contracts/**` asserting `Decoders.ErMatchPaths == MatchPath.values.map(_.wire)` and `ErRulePaths` membership.
- **Owner:** test-engineer.

#### Nit

**NIT-1.** No test bypasses the decoder, so the `isin(KnownPaths)` filter and the non-zero branch of the unknown-match-path invariant are never exercised.
- **Where:** `Identity.scala:66-69, 240`. `MatchPathRejectSpec` only reaches them through the decoder.
- **Fix:** add a unit test that calls `Identity.run` with a hand-built decisions frame holding an unknown path.
- **Owner:** spark-engineer.

**NIT-2.** `covers` and the per-file sum use `endsWith(a.file)` without a `/` boundary.
- **Where:** `SparkDriverSafetySpec.scala:636-637, 658`.
- **Example:** `xpipeline/Identity.scala` would match `pipeline/Identity.scala`.
- **Owner:** test-engineer.

**NIT-3.** Some allowlist bounds rest only on configuration size, which has no cap.
- **Where:** `pathQueries` count (`SparkJobSettings.scala:155-162`), window count (core `Config.scala:308-322`), input file count.
- **Fix:** add maxima if the human wants hard bounds.
- **Owners:** spark-engineer and domain-engineer.

### 6.7 Verified as not findings
- The core nits diff changes comment text and scalafmt line wrapping only (`SchemaVersions.scala:29-31`, `WireContractSpec.scala:22-23`).
- Ownership:
  - the untracked paths match their owners (spark-engineer in `modules/spark/**`, test-engineer in `tests/**`);
  - the core files changed in the working tree are domain-engineer's and outside this review beyond the nits;
  - `sparkAnalytics` does not link `entityResolution`; `tests/**` may.
- CONFLICT and rule-path REJECTED remaining invariant failures is consistent with M1 (the human decided the probabilistic case).
- The reject detail echo is bounded: the value is capped at 200 characters and the raw line at 2000 (`Inputs.scala:45`). Counter names come from fixed keys only.
- The Anchors contested set is computed run-wide over linked clusters only, matching core rule 3.

### 6.8 Unverified questions
1. I assumed Scala 3 accepts alphanumeric infix (`df take 5`) without a warning that would fail the build under the current `scalacOptions`. Please confirm when MIN-1 is repaired.
2. Was the human aware, when choosing option 1, that the summary source version covers every input's content (MIN-2)?

## 7. Handoff to orchestrator
- **test-engineer:** MAJ-1 (pin the excluded-call set; fail-closed scope rule; probes for counter-examples 1-3), MIN-1, MIN-4, NIT-2.
- **spark-engineer:** the MIN-2 docstrings (`InputDigests.scala:112-116`, `Summaries.scala:17-18`), NIT-1, NIT-3 (path-query maximum).
- **domain-engineer:** NIT-3 (window-count maximum, optional).
- **Human decisions:**
  - Amend or confirm D-01 (MIN-2): key scope versus a full re-key per snapshot, with its cost and deletion scale.
  - Extend the storage hand-off (MIN-3): tests (c) a model/version change re-embeds, (d) no deletion from a manifest that is not COMPLETE or lacks the marker, (e) an unchanged rerun makes no embed calls and no deletes; plus the escalation rule-2 inventory and approval for vector deletions. Record them where the Phase 7 session will read them, such as `human-gate.md` or the Phase 7 work order.
  - Severity of MAJ-1: no production defect today, but it fails your stated check A.
