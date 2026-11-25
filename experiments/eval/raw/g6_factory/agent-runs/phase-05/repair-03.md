# Phase 5 repair-03: entity-resolution-engineer fixes for review-report-03.md (R1-R3, N1-N4)

Assembled by the orchestrator. Agent output below is verbatim and agent-generated. Human decisions are quoted from the human's own message in the Phase 5 orchestrator session; this file records them but is not itself a ratification.

## Trigger

code-reviewer APPROVE with findings (`review-report-03.md`): R1, R2, R3 minor; N1-N4 nits, owner entity-resolution-engineer. The reviewer recommended fixing them before the first GoldEvalCli run.

## Human decisions (2026-10-04, Phase 5 orchestrator session; verbatim)

> R1: fix via stopword filtering on affiliation comparison (strip "University", "of",
> "Department" and similar common tokens before scoring affiliation similarity).
> Send repair-03 now: R1 (above), R2, R3, N1-N4, to run in parallel with human labeling
> — it doesn't touch the queue files.
> Confirm: reference/ exclusion stays key-prefix-based (not publtype), per the
> reviewer's repeated recommendation.

The orchestrator's work order added three constraints: the agent must not read, list or write `gold/labels/**` while the human labels in parallel; it must not modify or regenerate `gold/queue/**`; and it must keep `er-policy-v1.json` frozen.

The `reference/` key-prefix confirmation needs no change: dataset-engineer's manifest (`dataset-report.md`) already matches on the key prefix, and review-report-02 Part B approved it.

## Orchestrator verification after the report

- `bash .claude/hooks/verify-tests-ran.sh --check`: `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` (exit 0)
- `git status --porcelain`: the five `datasets/**` files (dataset-engineer), `?? docs/agent-runs/phase-05/`, `?? modules/entity-resolution/`. Nothing else.
- sha256, measured by the orchestrator, all unchanged from repair-01 and repair-02:
  - `er-policy-v1.json`: `52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce`
  - `er-review-queue-v2.jsonl`: `729f9950b43b09dbbed46229206007ba3ed6aa895b5a00b896373c261978e175`
  - `er-review-queue-v2.manifest.json`: `865cd2060793ea8648855a07869b21ea7330a99dac24f13b11d058f59a19bd4d`
  - `er-review-queue-v2.strata.jsonl`: `ce92d7eb5c44c96978a85374ac561ac23b34f45e56a2532e4a9a6fac91412eb2`
- The orchestrator did not list or read `gold/labels/` this time, because the human is labeling there.

---

## Agent report (verbatim)

STATUS: BLOCKED-ON
OWNER: entity-resolution-engineer
WORK ORDER: Phase 5 repair-03. Fix R1–R3 and N1–N4 from review-report-03.md inside er-policy-v2, with no version bump (human decision 1). er-policy-v1, the gold/queue files and gold/labels are frozen or off-limits.
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: The gold labels are still pending. The human is labeling `modules/entity-resolution/gold/queue/er-review-queue-v2.jsonl` (168 items, 88 hold-out), and GoldEvalCli cannot run until that is done. Everything else is done: `sbt check` passed after the last source change and the marker is FRESH.
NEXT GATE: code-reviewer re-reviews repair-03 (R1 first, then R2, R3). Then the human finishes labeling. Then a fresh dispatch runs GoldEvalCli on the hold-out partition only.

### 1. Summary
All seven findings (R1, R2, R3, N1–N4) are fixed in er-policy-v2, and every fix has a test. On the Phase 4 sample nothing moved: the outcome table, the unresolved rates, the queue and the strata are identical to repair-02. er-policy-v1 is byte-identical (`52bc3ab6…bce`).

### 2. FILES CREATED
None.

### FILES MODIFIED (all under modules/entity-resolution/)
- `src/main/scala/scholarchain/er/features/Features.scala`: new type `FeatureParams`, new function `affiliationNameSimilarity`, `researcher(...)` now takes `params`, feature definition doc updated.
- `src/main/scala/scholarchain/er/policy/MatchPolicy.scala`: new field `featureParams` and its validation (`stopWordErrors`; v1 policies may not carry the field).
- `src/main/scala/scholarchain/er/policy/Resolver.scala`: passes `featureParams` to the features; R2 post-pass fix; N3 and R3 doc corrections.
- `src/main/scala/scholarchain/er/policy/ComponentGraph.scala`: R3 per-block edge lists and corrected cost statement.
- `src/main/scala/scholarchain/er/ids/ExactIdentifiers.scala`: N2 doc.
- `src/main/scala/scholarchain/er/cli/LabelPathGuard.scala`: N4, `realPath` now `private[er]` so a test can call it. Behavior unchanged.
- `src/main/scala/scholarchain/er/ErVersions.scala`: records the in-place correction of er-features-v2.
- `src/main/resources/scholarchain/entity-resolution/policy/er-policy-v2.json`: `featureParams.affiliationStopWords` added. sha256 `7dd60eaa…81e3` → `c191c85dcac2f1d07a387103ec7b1d29dca3f5a74b630d839d13440d5458c036`.
- Tests: `PolicyV2Spec`, `FeaturesSpec`, `MatchPolicySpec`, `NoLabelLeakageSpec`.
- Not modified: `er-policy-v1.json`, all `gold/queue/**`, `gold/labels/**`, the prompt, anything outside the tree. The `datasets/**` changes in `git status` belong to dataset-engineer.

### 3. COMMANDS RUN
1. `sbt -batch -no-colors "entityResolution/testOnly scholarchain.er.PolicyV2Spec"` with the new tests on the unfixed code → `Tests: succeeded 20, failed 4`. R3 FAILED: `1388.2633439 was not less than 60.0` (old code took 23 minutes). R1 FAILED: `Some(0.5) did not contain 0.0`. R1 control FAILED: `Some(0.6) did not contain 0.5`. R2 FAILED on a fixture error (DOI not normalized); fixture fixed. N1 passed as expected (rule already existed; fix is a comment plus a test).
2. Old version-of block temporarily restored; `sbt -batch -no-colors "entityResolution/testOnly scholarchain.er.PolicyV2Spec -- -z R2"` FAILED with `Conflict did not equal Accepted Vector(id-agree:arxiv, id-agree:dblp, component-conflict, component-violation:version-of:2101.00031)`, the reviewer's defect. Fix put back.
3. `sbt -batch -no-colors "entityResolution/scalafmtAll" "entityResolution/Test/scalafmtAll" "entityResolution/test"` → `Tests: succeeded 138, failed 0, canceled 1`.
4. QueueCli with the repair-02 arguments, scratchpad only (`--policy er-policy-v2 --target 240 --minimum 150 --random-per-kind 10 --holdout-fraction 0.5 --snapshot synthetic-sample --code-version 3693bb790b6b328eb9e3b6f6c4c1403dd435cac7 --decided-at 2026-10-04T00:00:00Z`, phase4-sample inputs, `--output <scratchpad>/queue-r03`) → `items: 168`, `errors: []`.
5. ResolveCli with the same inputs to `<scratchpad>/resolve-r03`, to find which sample decisions carry the affiliation feature (§7).
6. First `sbt -batch -no-colors check` passed. After a doc edit to ErVersions the rerun stopped at scalafmtCheck (`1 files must be formatted`, exit 1); ran `sbt "entityResolution/scalafmtAll"`, then:
7. `sbt -batch -no-colors check` → `sbt-exit=0`.
8. `bash .claude/hooks/verify-tests-ran.sh --check` → `FRESH: …` (exit 0).

### TEST RESULTS (final `sbt check`, exit 0, `[success] Total time: 358 s`)
- `verifyBuildPins: 11 dependencies pinned from the ledger`
- `verifySourceCoverage: all 130 Scala/Java sources are checked`
- core: 7 suites, 229 succeeded, 0 failed.
- entityResolution: 11 suites, 138 succeeded, 0 failed, 1 canceled (8 new since repair-02's 130).
- hadoop: 18 suites, 135 succeeded, 0 failed.
- crossModuleTests: 28 suites, 245 succeeded, 0 failed.
- `markTestRun: all checks passed; wrote …\.claude\.last-test-run`.
- The log does not name modules; suite and test counts assigned by matching repair-02's counts.
- Canceled test still `review A7: a symbolic link…` (no symlink rights). The new N4 test now runs `realPath` without symlinks.

### 4. Per-finding table
| Finding | Fix | file:line | Test |
|---|---|---|---|
| R1 | Generic affiliation words removed before the token Jaccard. A name pair counts only when both names keep at least one token; feature absent when no pair counts. Word list is policy data, validated non-empty, one normalized token per entry, sorted and distinct; v1 policies may not carry it. | Features.scala:93, :280, :319; MatchPolicy.scala:146, :200, :234, :239; Resolver.scala:292; er-policy-v2.json:101 | PolicyV2Spec:439 "review-03 R1: generic affiliation tokens are not qualifying evidence (Oxford vs Cambridge)" (A2 pair → UNRESOLVED, feature = 0.0; all-generic names → absent; v1 still 0.5); PolicyV2Spec:470 "R1 control" (`Department of Statistics, University of Oxford` vs `University of Oxford` → 0.5, ACCEPTED); FeaturesSpec:350; MatchPolicySpec:88 |
| R2 | Post-pass raises one version-of violation per (preprint, DOI-side) pair, only when `ExactIdentifiers.workRelation` holds for that pair; terminals are just that pair. | Resolver.scala:796–807 | PolicyV2Spec:339 "review-03 R2…": reviewer's CoRR-key input; P–S and S–C stay ACCEPTED, 0 violations, 0 downgrades. A1 control with real preprint evidence still downgrades 2 edges. |
| R3 | `blockEdges` built once with the graph, so `edgesIn` costs O(m log m) for the m edges it returns. Cost statements corrected in both files. | ComponentGraph.scala:15, :175, :184; Resolver.scala:732 | PolicyV2Spec:222 "review-03 R3…": per-block lists checked against a naive filter on a graph with cycles, bridges and two components; then 50,000 violations on a 400,000-edge chain. New: 3.5 s. Old: 1388 s. |
| N1 | Test comment calling the rule "inert" corrected. New test with the shipped policy and the reviewer's Y. Wang / L. Wang input: score ≥ 0.95, `authors.overlap` = 0 → UNRESOLVED. Under v1 the same pair is ACCEPTED. | PolicyV2Spec:484 | PolicyV2Spec:484 |
| N2 | IdRules doc lists the homonym-number rule and the unique-name rule. | ExactIdentifiers.scala:81–87 | none (doc only) |
| N3 | Post-pass doc states clustering is transitive, with the reasoning (co-published papers with two DOIs; identity guard covers persons). | Resolver.scala:715–720 | none (doc only) |
| N4 | `realPath` package-visible. New test runs it without symlinks: existing anchor, missing multi-segment tail, `..`, labels segment in the tail, relative path; checks nothing is created. | LabelPathGuard.scala:36 | NoLabelLeakageSpec:153 "review-03 N4…" |

### 5. Stopword list and rationale (er-policy-v2 `featureParams.affiliationStopWords`, 102 entries)
Chosen by principle before running anything; sample outcomes not consulted. Three classes:
1. Function words.
   - English: a, an, and, at, for, in, of, on, the, to.
   - Romance, German and Dutch: da, das, de, del, della, der, des, di, die, do, dos, du, e, el, en, et, fur, het, la, le, les, und, van, voor, y.
2. Institution-type and unit nouns (what kind of body, not which one).
   - English: academy, association, center, centre, college, department, division, faculty, foundation, graduate, group, hospital, institute, institution, laboratories, laboratory, polytechnic, research, school, society, unit, university.
   - Abbreviations: ctr, dept, inst, lab, labs, univ.
   - Other languages (after accent folding): academia, akademie, centro, centrum, departamento, departement, dipartimento, ecole, escola, escuela, facultad, faculdade, faculte, fakultat, hochschule, hopital, institut, instituto, istituto, laboratoire, laboratorio, politecnico, polytechnique, scuola, universidad, universidade, universita, universitat, universite, universiteit, universitet, zentrum.
3. Legal-form words: company, corp, corporation, gmbh, inc, llc, ltd. Two-letter forms such as "sa" and "ag" left out as ambiguous.

Deliberately excluded: location words (cities, countries, "uk", "usa"); discipline words ("computer", "science"); generic qualifiers ("national", "state", "technical", "technology"). They name no institution type and have no principled stopping point. MatchPolicySpec:88 pins these exclusions.

Feature versioning: er-features-v2 corrected in place (unpublished, never evaluated); ErVersions.scala records this. v1 unchanged: an empty list means the v1 definition; FeaturesSpec checks v1 still gives 0.5 for Oxford vs Cambridge.

Absent rule: applied per name pair. A pair counts only if both names keep a token, so a generic-only name on one side also makes the pair absent, matching the module rule that a feature is present only when both records carry its inputs. Scores unaffected (0 × positive weight = absent; neither qualifies).

### 6. v2 policy diff since repair-02 (version string unchanged)
- Added top-level `"featureParams": { "affiliationStopWords": [ …102 entries… ] }`.
- Nothing else changed: thresholds, bands, weights, biases, reliabilities, LLM limits, `llmRequiresAnyOf`, `acceptRequiresAnyOf`, `rules`.
- Code-defined changes: er-features-v2 affiliation definition (R1); post-pass version-of precondition (R2).

### 7. v2 outcomes on the Phase 4 sample (observed, not gold)

| Kind | Path | Outcome | v1 | v2 (repair-02) | v2 (repair-03) |
|---|---|---|---|---|---|
| RESEARCHER | EXACT_ID | ACCEPTED | 48 | 21 | 21 |
| RESEARCHER | EXACT_ID | REJECTED | 2 | 1 | 1 |
| RESEARCHER | DETERMINISTIC_BIBLIOGRAPHIC | ACCEPTED | 21 | 29 | 29 |
| RESEARCHER | DETERMINISTIC_BIBLIOGRAPHIC | UNRESOLVED | 0 | 4 | 4 |
| RESEARCHER | PROBABILISTIC | ACCEPTED | 2 | 4 | 4 |
| RESEARCHER | PROBABILISTIC | REJECTED | 0 | 1 | 1 |
| RESEARCHER | PROBABILISTIC | UNRESOLVED | 47 | 60 | 60 |
| WORK | EXACT_ID | ACCEPTED | 13 | 13 | 13 |

Unresolved rate: researcher 0.5333, work 0.0000, all 0.4812 (same as repair-02; v1: 0.3917 / 0 / 0.3534). Post-pass: 0 violations, 0 downgraded edges. Why nothing moved: only 3 sample decisions carry `affiliation.name_similarity`, all comparing the same string ("Synthetic Institute of Graph Studies"), so 1.0 before and after; no CoRR plus DOI work pair in the sample; R3 changes cost only.

### 8. Queue strata check (scratchpad only)
| File | Committed | Regenerated | Result |
|---|---|---|---|
| er-review-queue-v2.jsonl | 729f9950…e175 | 729f9950…e175 | byte-identical |
| er-review-queue-v2.strata.jsonl | ce92d7eb…12eb2 | ce92d7eb…12eb2 | byte-identical |
| er-review-queue-v2.manifest.json | 865cd206…bd4d | 1eddbcfd…d491 | one line differs: `runId` db65143f… → c284b8a7… (derived from the policy file digest) |

Strata do not move; committed queue not rewritten.

Gold access: nothing under `gold/labels/` read, listed, opened or written. `gold/queue/**` read only (sha256 of the three v2 files, a grep of the manifest settings, `cmp`/`diff` against scratchpad copies); nothing modified; hashes match repair-02. One Grep had the module root as path with exclusion glob `!gold/labels/**`, so no label file opened; all other searches under `src/`.

### 9. Gate status
- No silent conflict merges: PASS (R2 removes a false CONFLICT; real version-of violations still downgrade, A1 control).
- LLM can abstain: PASS (unchanged).
- Examples traceable to source: PASS.
- Human-reviewed gold labels: NOT RUN (BLOCKED-ON human).
- Separate precision and recall: PASS on synthetic fixtures only; no gold run.
- No label leakage: PASS (NoLabelLeakageSpec; policy resource contains no "label" token).
- `sbt check`: PASS (exit 0, marker FRESH).
- Match-policy review: pending (code-reviewer).

### VALIDATION RESULTS
er-policy-v1 sha256 `52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce` unchanged and pinned by MatchPolicySpec. Queue hashes unchanged. Marker FRESH.

### ASSUMPTIONS
- R2 precondition is exactly `ExactIdentifiers.workRelation` on the (preprint, DOI member) pair.
- R3 timing test uses a 60 s bound (fix 3.5 s, old 1388 s); could in theory flake on a very slow machine.

### RISKS
- R1 residual: affiliations sharing location, discipline or qualifier tokens still give a small positive overlap and qualify the accept. Examples: "Department of Computer Science" at two universities → {computer, science} both sides → 1.0; full address strings sharing "uk"; "University of Science and Technology of China" vs "Hong Kong University of Science and Technology" → 0.4. Closing these needs a human decision (minimum value per qualifying feature, or more word classes).
- Institutions named only with generic words (e.g. "École Polytechnique") lose the feature; fails toward UNRESOLVED.
- Version-of check is O(preprints × DOI members) per shared arXiv ID.
- A violation with many terminals still costs the sum of tree paths from the first terminal.

### Open issues
- Versions: policy er-policy-v2; features er-features-v2 (corrected in place); normalizer er-normalize-v2; prompt er-adjudicate-prompt-v1; no model, no live calls.
- No confusion matrices or FP/FN until labels exist.
- Ambiguous examples unchanged from repair-01. Minors 9 and 10 still deferred. Non-blocking follow-ups unchanged (domain-engineer: VERSION_OF in core; dataset-engineer: B3).

### MANUAL ACTION REQUIRED
1. Human finishes labeling `gold/queue/er-review-queue-v2.jsonl`.
2. Human decision: close the R1 residual risk (shared discipline or location tokens) before the first GoldEvalCli run, e.g. with a minimum value per qualifying feature?

### Handoff to orchestrator
Route to code-reviewer for repair-03: R1 (`Features.scala:280`, `MatchPolicy.scala:200`), R2 (`Resolver.scala:796`), R3 (`ComponentGraph.scala:175`), then the §4 tests. After APPROVE and labeling, a fresh dispatch runs GoldEvalCli with `--policy er-policy-v2`, hold-out only. Its runId will differ from the committed manifest's; only `policyVersion` is cross-checked.
