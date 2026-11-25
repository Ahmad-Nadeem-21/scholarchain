# Phase 6 review report 06: code-reviewer, short scoped re-review of repair-11 (Spark), repair-12 (`tests/**`) and D-03

Assembled by the orchestrator from the subagent's final report, verbatim. It is agent-generated and is not a human decision.

## Scope and inputs given to the reviewer

The reviewer was given:
- `spark-r11.diff` (NIT-B rename in `Udfs.scala`);
- `tests-r12.diff` (MIN-B, MIN-C, NIT-A, NIT-C; against a snapshot taken just before repair-12);
- `decisions.md` D-03, read with D-02.

Gate evidence (full `sbt check` of 2026-10-15, on exactly this tree):
- EXIT=0, `[success] Total time: 1544 s`;
- core 264, entityResolution 145 (1 known cancel), hadoop 135, sparkAnalytics 62, crossModuleTests 328, all with 0 failed;
- marker FRESH.

The harness indented every line by two spaces, and that indentation has been removed. Nothing else is changed.

## Human decisions after this review (2026-10-15)

- D-04 is recorded in `decisions.md`. It covers m1 (manifest provenance fields), m2 (`runScope` plus environment, with index pairing), and the n3 correction of D-03's reason. m1 and m2 are the first Phase 7 item.
- The Phase 7 backlog gains n1, n2, n4, `runApproximateJob`, and the accepted package-rooted import gap.
- Unverified question 3 was traced by the orchestrator, read-only. No paper or topic summary text depends on `metricVersion`; see the D-04 note.

---

## 1. Summary

**Verdict: APPROVE.**

I reviewed three items: spark-engineer repair-11 (`spark-r11.diff`), test-engineer repair-12 (`tests-r12.diff`), and decision D-03 in `C:\Users\konum\Documents\scholarchain\docs\agent-runs\phase-06\decisions.md`, read together with D-01 and D-02. I checked each against the current source in `modules/spark/src/main` and core `StableIds.scala`.

- NIT-B, MIN-B, MIN-C, NIT-A and NIT-C are all resolved correctly.
- All 4 new pins and all 11 new allowlist entries are genuinely Scala `Option`, `Seq` or `Either` operations, not Spark actions.
- The MIN-C test would fail if `summaryId` went back to the old formula.
- There are no critical or major findings. Two minor gaps in the storage hand-off (D-03) and four nits remain. None of them blocks Phase 6.

## 2. Artifacts changed

None (read-only reviewer).

## 3. Tests/commands run

None. I have no Bash tool.

I relied on:
- the scratchpad diffs `spark-r11.diff` and `tests-r12.diff`;
- the orchestrator's pasted `sbt check` gate output: EXIT=0; core 264 tests, entityResolution 145 (1 canceled), hadoop 135, sparkAnalytics 62, crossModuleTests 328, 0 failed; `markTestRun` passed; the marker is FRESH.

I read these files directly:
- `modules/spark/src/main/scala/scholarchain/spark/common/Udfs.scala`
- `modules/spark/src/main/scala/scholarchain/spark/pipeline/{Summaries,Anchors,RunContext,Export,RunReport}.scala`
- `modules/spark/src/main/scala/scholarchain/spark/io/Decoders.scala`
- `modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala`
- `tests/adversarial/scholarchain/tests/adversarial/SparkDriverSafetySpec.scala`
- `docs/agent-runs/phase-06/decisions.md`

## 4. Gate status

**APPROVE.** Critical 0, major 0, minor 2, nit 4.

## 5. BLOCKED-ON

None.

## 6. Open issues

### Resolution table

| Item | Status | Basis |
|---|---|---|
| NIT-B | Resolved | `Udfs.scala:98-109`: only the parameter is renamed, and the scaladoc is accurate. The only caller is `Summaries.scala:90`, which passes `lit(formatVersion)` by position (a repository-wide grep found no other caller). Renaming a Java UDF4 parameter does not change behaviour. The allowlist chain at `SparkDriverSafetySpec.scala:900` uses the new name. |
| MIN-B | Resolved | Details under check 2. |
| MIN-C | Resolved | Details under check 3. |
| NIT-A | Resolved (one nit, n2) | The residual-risk paragraphs at `:45-52` and `:964-969` list the same 6 files as the pinned set. |
| NIT-C | Resolved | Test at `:1841`. Expected strings are built from `pin.why` and `listed = pins.map(_.count).sum`. A baseline check runs first, and a misclassification precondition is asserted. The test also requires that the full production audit reports exactly those 2 lines and nothing else. |

### Check 2 (MIN-B)

**Listed forms caught.**
- The collecting names now include `treeAggregate|treeReduce|aggregate|reduce|fold`.
- The forbidden list adds all six `execute*` names, longer names first.
- `leadingForm` handles only backticked names. That is correct: in Scala 3 a leading infix operator must be symbolic or backticked.
- `valueImports` with `PackageRoots` flags `import`/`export` from lowercase or backticked roots.

**Negative tests.**
- Form `d` (`:1636`) uses a Dataset receiver and form `a` (`:1621`) uses a `Dataset[DataFrame]` receiver. The others use RDD receivers. Each must be non-Scala and an unreviewed driver collection.
- `SeqReduce` (`:1680` onward) checks that a proven-Scala `Seq.reduce` outside `pipeline/Anchors.scala` still fails.
- Gap: there is no case with the exact `map { ... }.reduce` shape on a Dataset. See nit n1.

**4 pins, each verified against the source.**

| Pin | Source | What it is |
|---|---|---|
| `Anchors.scala:111` | `:106` declares `sources: Seq[(DataFrame, String)]`; `.map{}` returns a `Seq[DataFrame]` | Scala `Seq.reduce(_.unionByName(_))`, which builds a plan, not an action |
| `Decoders.scala:213` | `def opt(x: Option[String])` | `Option.fold` |
| `Export.scala:27` | `def opt(o: Option[String])` | `Option.fold` |
| `RunContext.scala:121` | `:114` is the signature line, with `policy: Option[String]` | `Option.fold` to a literal `Column`; one call, count 1 is correct |

**11 allowlist entries, return types checked in `StableIds.scala`.**

| Function | Line | Return type |
|---|---|---|
| `CanonicalOrder.pair` | `:84` | `Either[String,(String,String)]` |
| `ResearcherId.ofCluster` | `:295-299` | `Either[String,String]` |
| `ResearcherId.unlinked` | `:310` | `Either[String,String]` |
| `ResearcherAnchor.choose` | `:643-646` | `Either[String,ResearcherAnchor]` |
| `CoauthorEdgeId.of` | `:808-813` | `Either[String,String]` |
| `ChunkId.of` | `:845-851` | `Either[String,String]` |
| `GraphEdgeId.of` | `:875-881` | `Either[String,String]` |
| `ComponentId.of` | `:993-997` | `Either[String,String]` |
| `CommunityId.of` | `:1040-1045` | `Either[String,String]` |

- `PathId.of` follows the same core pattern, and `Udfs.scala:217` folds its result with `(_ => null, identity)`.
- `Decoders.scala:267` explicitly types the receiver as `r: Either[Vector[ValidationError], Any]`.
- A grep of `modules/spark/src/main` for the new names finds exactly these 15 sites, which matches the reported count rising from 19 to 34.

**Broadened allowlist.** Acceptable as-is. The `not an action:` prefix makes these entries easy to find, and they get the same count and stale-entry checks as other entries. A separate list, or a mechanical rule for such entries, would be cleaner. See nit n4.

**New false negatives.** None new beyond what the human already accepted. Details under "Unverified questions".

### Check 3 (MIN-C)

The test would fail on a regression.
- `:717-718` assert that every run1 and run3 `summaryId` equals `ChunkId.of(entityId, Summaries.FormatVersion, docType, None, ContentHash.of(text))`, computed independently of the production table.
- If the key again included a config- or input-derived `sourceVersion`, that equality fails. It would also fail the identical-text branch, because the inputs and snapshot differ in run3.
- The test checks `viaCore == viaSpark`, so a changed default in `Summaries.summaryId` is caught too.
- `same > 0 && differ > 0` is asserted, and the retitled P03 document is located by its text.
- No IDs are pasted into the test.
- The shuffled-input test now compares `semantic/summaries` including `summaryId`.

### Check 4 (NIT-A and NIT-C)

- NIT-C: the counts are computed, not hard-coded.
- NIT-A: the file set is a correct literal, but it is not derived from the doc text. See nit n2.

### Check 5 (D-03)

D-03 matches the code on the main points.
- `CommunityId.of` takes `metricVersion` (`StableIds.scala:1040-1060`).
- Researcher-profile and community text include `communityId` (`Summaries.scala:258-293`, `:355-365`).
- The path text (`Summaries.scala:437-454`) contains no community IDs and no metric version.
- The s3vectors manifest records `keyFormula`, `summaryFormatVersion` and `metadataColumns` (`RunReport.scala:174-192`), consistent with D-02.

Gaps that a Phase 7 storage-engineer would hit are findings m1 and m2.

### Check 6 (ownership)

- `spark-r11.diff` touches only `modules/spark/.../Udfs.scala`.
- `tests-r12.diff` touches only the two `tests/**` files.
- That diff excluded `end-to-end`, but `tests/end-to-end` contains no files.
- No regression: the gate is green and the new tests show the existing allowlist audit is unchanged apart from the listed additions.

### New findings

**m1 (minor).** `C:\Users\konum\Documents\scholarchain\modules\spark\src\main\scala\scholarchain\spark\pipeline\RunReport.scala:181-188`, read with D-03 item 3.
- **Scenario:** D-03 requires the loader to overwrite `runId` and `snapshot` provenance on every load. The s3vectors manifest's `metadataColumns` lists `documentType`, `entityId`, `windowKey`, `evidenceIds`, `sourceVersion` and `metricVersion`. It omits `provenance`, which the `semantic/summaries` table does carry (the MIN-C test reads `provenance.snapshot`). The manifest base (`Export.scala:145-151`) has `runId` but no `snapshot`.
- **Impact:** a loader built only from the manifest contract would not carry snapshot provenance, so a reused vector could keep stale provenance. That conflicts with D-03 and the provenance rule.
- **Fix:** the human decides whether the manifest must declare `provenance` (or `runId` and `snapshot`) as overwritten metadata. If yes, spark-engineer adds it to `metadataColumns` (and optionally a top-level `snapshot`) and updates the manifest tests. Either way, record the rule in the Phase 7 work order.
- **Owner:** human (decision), then spark-engineer.

**m2 (minor).** D-03 item 3 in `docs/agent-runs/phase-06/decisions.md` (around line 78); `RunReport.scala:167-197`; `Export.scala:136-154`.
- **Scenario:** D-03 says the loader must refuse an index whose "recorded scope" does not match "the run's scope". No Spark output records a scope (bounded vs full) or an environment. A grep of `modules/spark/src/main` for scope, bounded and environment found none in manifest or run-metrics output, and no decision defines the allowed scope values or who sets them.
- **Impact:** storage-engineer cannot implement the hard requirement without inventing a contract. Inventing it risks scope drift, or deletion plans computed against a shared index, which is exactly what D-03 forbids.
- **Fix:** the human defines what scope means, its allowed values, and its source (for example a config field). That routes to domain-engineer if the config contract changes, and then to spark-engineer to emit `scope` in `load-manifests/s3vectors.json`. Alternatively, D-03 states that the loader takes scope from its own deployment config. Record the result in the Phase 7 work order.
- **Owner:** human (decision), then domain-engineer and spark-engineer as needed.

**n1 (nit).** `tests/adversarial/scholarchain/tests/adversarial/SparkDriverSafetySpec.scala:1621`.
- **Scenario:** the comment says "Exactly the Anchors.scala:111 shape, with a Dataset receiver", but form `a` is a plain `sources.reduce`. The real `map { ... }.reduce` shape is tested only over an RDD (form `b`, `:1628`).
- **Impact:** wording only; the mechanism is the same. Still, the case the work order asked about (Anchors shape on a Dataset) has no literal test.
- **Fix:** add a `Dataset[(DataFrame, String)]` `map { ... }.reduce` form, or correct the comment.
- **Owner:** test-engineer.

**n2 (nit).** `SparkDriverSafetySpec.scala:1848-1857`.
- **Scenario:** the NIT-A check compares `excluded.map(_.file).toSet` with a literal set copied from the doc paragraphs at `:45-52` and `:964-969`. It does not read those paragraphs, so a future pinned file could be added to the test set without updating the notes. The check also sits inside the test named "NIT-C".
- **Impact:** possible drift between the docs and the test, and a mislabelled failure.
- **Fix:** move the check into its own NIT-A test. Optionally, derive the expected set by parsing this spec file's own residual-risk paragraph.
- **Owner:** test-engineer.

**n3 (nit).** D-03 item 1 in `decisions.md` (around line 72); `Summaries.scala:30-33`.
- **Scenario:** both say a `metricVersion` bump re-keys community summaries "because ... community IDs appear in that text". For community documents the `entityId` itself is the `communityId` (`Summaries.scala:359`), which is also a key input. So community documents re-key even if their text were unchanged.
- **Impact:** the stated cost and deletion expectation is right, but the stated reason is incomplete.
- **Fix:** add "and is the community document's entityId" to the Summaries scaledoc (spark-engineer). The orchestrator may annotate D-03 in the human-owned evidence file.
- **Owner:** spark-engineer (scaladoc); orchestrator or human (`decisions.md`).

**n4 (nit).** `SparkDriverSafetySpec.scala:869-954`.
- **Scenario:** non-actions now share the bounded-collection allowlist. Nothing mechanically ties a `not an action:` reason to a non-action method. For example, a future real RDD `fold` could be listed with that prefix.
- **Impact:** only reviewer diligence separates the two kinds of entry.
- **Fix:** either move these entries to a separate reviewed `nonActions` list, or add a test requiring every `not an action:` entry to use method `fold` with a receiver that is a core ID object name or an explicitly typed `Either` or `Option`.
- **Owner:** test-engineer.

### Verified as not findings

- `RunContext.scala:114` is the `provenance` signature, not a second `fold` call. Count 1 is correct.
- `Decoders.scala:278` `r.fold` is on an explicitly typed `Either` (`:267`).
- The production `valueImports` list is empty, which is consistent with the green gate. No `spark.implicits` import exists in Spark main.
- `\b` boundaries keep `reduceByKey`, `aggregateByKey` and `foldByKey` (transformations) from matching.
- MIN-C: `val _ = run1` forces the earlier run, and the key sets of run1 and run3 are asserted equal before comparison.
- D-02 tests (d) and (e) are supported by the manifest's `runStatus`, `loadable`, `completionMarker` and `requiresCompletionMarker` fields (`Export.scala:128-134`).

### Unverified questions

1. **Accepted import gaps.** Still open, consistent with "lowercase root at minimum": imports from an uppercase or package-rooted stable path that holds a Dataset, such as `import Holder.df.*` or `import scholarchain.spark.X.df.*`. Should the human confirm these remain accepted?
2. **`SparkContext.runApproximateJob`.** It is not on the forbidden list. It is a DeveloperApi whose results are combined by an evaluator, so it is low risk. Should it be added for completeness?
3. **Paper and topic text.** I did not trace every paper and topic template. It is unverified that their text has no value that depends on `metricVersion`, which D-03 assumes when it says `metricVersion` is metadata for those types.
4. **Collapsed keys in MIN-C.** The `docs` map in the MIN-C test (`SparkPipelineAdversarialSpec`, around `:1062`) would silently collapse duplicate `(documentType, entityId, windowKey)` keys. Only run3's `summary_id_duplicate` invariant guards this. It is probably harmless.

## 7. Handoff to orchestrator

- **Human decisions:**
  - m1: must the manifest declare `provenance`, or `runId` and `snapshot`, as overwritten metadata?
  - m2: define vector-index scope (values, source, where it is recorded) before the Phase 7 work order.
  - Unverified question 1: confirm the accepted import-root gaps.
- **spark-engineer:**
  - m1 and m2: manifest fields, after the human decides.
  - n3: Summaries scaladoc wording.
- **domain-engineer:** m2, only if scope becomes a core config field.
- **test-engineer:** n1, n2 and n4 (optional, in the Phase 7 backlog).
- **Orchestrator or human:** n3, an optional annotation to D-03 in `docs/agent-runs/phase-06/decisions.md`. Carry m1 and m2 into the Phase 7 storage hand-off along with D-01 to D-03.
