# Phase 5 gold-evaluation addendum: entity-resolution-engineer, report-only

Assembled verbatim by the orchestrator from the subagent's final report. Agent-generated; not a human decision. It corrects `gold-eval.md` per `review-report-07.md` (m1-m4, n1-n3), as the human decided ("Yes, write the addendum").

## Placement note

The work order told the agent to write `modules/entity-resolution/eval-results/gold-er-policy-v2/report-addendum.md`. The harness refused the agent's Write with: `Subagents should return findings as text, not write report files. Include this content in your final response instead.` The agent did not work around the refusal and returned the text instead. The orchestrator records it here, in the phase evidence, which the orchestrator assembles. No file was created in `modules/entity-resolution/`. The agent's report proposed this placement as option (a).

## Orchestrator verification

The agent reported unchanged sha256 for both evaluator outputs, both policy files and the three v2 queue files, and an unchanged `git status --porcelain`. It ran only read-only commands; no file in the repository changed.

---

## Agent report header (verbatim)

STATUS: BLOCKED-ON
OWNER: entity-resolution-engineer
WORK ORDER: Phase 5 gold-evaluation report addendum. Report only. Write `modules/entity-resolution/eval-results/gold-er-policy-v2/report-addendum.md` covering m1 (corrected summary), m2, m3, m4, n1, n2 and n3. Change no other file, do not re-run the evaluation, and do not touch the calibration partition.
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN (all read-only):
1. Python reads of eval-report.json for its structure, `overall`, `confusion`, `byPath`, `endToEnd`, `acceptSweep`, `rejectSweep` and `calibration` for both kinds, plus reason-code counts of `unresolvedMatches`. Exit 0.
2. `grep -c '0.6612\|071289c6'` on both evaluator files → 0 and 0 (the AMBIGUOUS pair's ID and score are not in the evaluator output).
3. Python count of `featureParams.affiliationStopWords` → 102.
4. Read Features.scala, er-policy-v2.json, ErVersions.scala, MatchPolicy.scala:28-50, Resolver.scala (37-44, 339-340, 569-579), Evaluator.scala (150-176, 201-250, 284-295), ErIo.scala (74-94), repair-04.md:128-136.
5. `sha256sum` (exit 0): eval-report.json e606054714a739645274c66db2adef3874e24e4f5d1bd201c30a2f4f134f392a; eval-summary.txt d78f72af97033c198485a5a1881e1eb926e1da2eec925997134283a66bc6360a; er-policy-v1.json 52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce; er-policy-v2.json 2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e; er-review-queue-v2.jsonl 729f9950b43b09dbbed46229206007ba3ed6aa895b5a00b896373c261978e175; manifest 865cd2060793ea8648855a07869b21ea7330a99dac24f13b11d058f59a19bd4d; strata ce92d7eb5c44c96978a85374ac561ac23b34f45e56a2532e4a9a6fac91412eb2. All match.
6. `ls eval-results/gold-er-policy-v2/` → only eval-report.json and eval-summary.txt.
7. `git status --porcelain` (exit 0) unchanged.
TEST RESULTS: none (no source change).
VALIDATION RESULTS: every addendum figure checked against the JSON; m4 derived columns use TP = R×33, FP = TP/P − TP, AMBIGUOUS = Accepted − TP − FP, giving whole numbers on every row and agreeing with coverage × 35; reason-code counts recompute to 12/13/5/2; nothing computed or inspected from the calibration partition.
ASSUMPTIONS: "the three queue files" = v2 queue, manifest, strata; the "Human note" column in gold-eval.md is quoted from human-owned labels, not re-read.
RISKS: the "Why the policy did not accept" column in gold-eval.md remains unverified agent interpretation (now labeled as such).
BLOCKED-ON OWNER: human (or orchestrator routing).
BLOCKED-ON EVIDENCE: the Write to `modules/entity-resolution/eval-results/gold-er-policy-v2/report-addendum.md` returned `tool_use_error: Subagents should return findings as text, not write report files. Include this content in your final response instead.`
MANUAL ACTION REQUIRED: record the addendum, either (a) orchestrator appends to `docs/agent-runs/phase-05/`, or (b) human authorizes a different placement; then record its sha256.
NEXT GATE: place the addendum; the human reviews the m1 summary and makes review-07 decisions 1-5 in human-gate.md before Phase 5 is accepted.

---

## ADDENDUM TEXT (verbatim)

# Addendum to the Phase 5 gold-set evaluation report (er-policy-v2, hold-out)

Author: entity-resolution-engineer. This addendum is report text only. It corrects `docs/agent-runs/phase-05/gold-eval.md` (cited below as "gold-eval.md:N") following code-reviewer findings m1-m4 and n1-n3 (`docs/agent-runs/phase-05/review-report-07.md`). The evaluation was not re-run, and no source, policy, threshold, feature, test, queue, label, or build file changed. The calibration partition was not inspected.

Sources and citation keys:
- `JSON` = `modules/entity-resolution/eval-results/gold-er-policy-v2/eval-report.json` (sha256 e606054714a739645274c66db2adef3874e24e4f5d1bd201c30a2f4f134f392a). Paths are given as JSON paths, with file line numbers where useful. `R` = `partitions[0].kinds[0]` (RESEARCHER, starting at line 14). `W` = `partitions[0].kinds[1]` (WORK, starting at line 1226). `partitions[0].partition` = `"holdout"` (line 10).
- `SUM` = `modules/entity-resolution/eval-results/gold-er-policy-v2/eval-summary.txt` (sha256 d78f72af97033c198485a5a1881e1eb926e1da2eec925997134283a66bc6360a), cited by line.
- Any figure that comes from neither file is marked **[non-evaluator]** and its source is named.

## 1. Corrected summary (m1, n2; replaces gold-eval.md:29-32)

On the hold-out partition, er-policy-v2 accepted only pairs labeled MATCH: 32 researcher pairs and 8 work pairs. **This does not show that the policy is accurate.** The hold-out could not test the reject path or precision against negatives, for these reasons:

1. **The hold-out has zero REJECTED outcomes for either kind.** Every REJECTED cell is 0: `R.confusion.rows.{MATCH,NON_MATCH,AMBIGUOUS}.REJECTED` (JSON lines 101, 107, 113), `W.confusion.rows.*.REJECTED` (lines 1313, 1319, 1325), and SUM:9-11, 24-26. The evaluator counts FN only as MATCH→REJECTED and TN only as NON_MATCH→REJECTED (`Evaluator.scala:154-155`). So **FN = 0 and TN = 0 are structural and carry no information**, and the reject threshold (0.2) and the reject logic were never exercised. The earlier headline "no false negatives" (gold-eval.md:30, :115) is literally true but empty. The 32 researcher MATCH pairs the policy did not accept are abstentions (UNRESOLVED). They lower recall (`Evaluator.scala:159`: recall = TP / all MATCH), but they are not counted as FN. Among the 36 scored researcher pairs, every `R.acceptSweep` row has `rejected: 0` at reject 0.2 (lines 827-988), and the reliability bins 0.0-0.1 and 0.1-0.2 have `count: 0` (`R.calibration[0..1]`). No scored hold-out pair fell below the reject threshold.
2. **No NON_MATCH pair was accepted or rejected in either kind.**
   - RESEARCHER: 2 NON_MATCH candidate pairs, both UNRESOLVED (`R.confusion.rows.NON_MATCH` = 0/0/2/0; `R.overall.unresolvedNonMatch` = 2; SUM:10).
   - WORK: 0 NON_MATCH candidate pairs (`W.confusion.rows.NON_MATCH` all 0; SUM:25).
   - The other 13 hold-out NON_MATCH labels are recall probes: RESEARCHER `recall-probe-random` 3 (SUM:15), WORK `recall-probe-name-affinity` 7 and `recall-probe-random` 3 (SUM:29-30). The evaluator never treats probes as decided pairs (`Evaluator.scala:290`). That makes 2 + 13 = 15 hold-out NON_MATCH labels, and none received an ACCEPTED or REJECTED decision.
   - So FP = 0 and P = 1.000 mean only that all 40 accepts (32 + 8) were MATCH pairs. **Precision was never tested by a negative that received a decision.**
3. **The data is synthetic.** The inputs are the synthetic Phase 4 sample (`--snapshot synthetic-sample`, gold-eval.md:47) **[non-evaluator: CLI arguments]**. These numbers test the policy logic on fictional fixtures. They are not evidence of real-world accuracy.
4. **The gold set is 168 pairs, not 200, and 88 of them are in the hold-out.** `labelCount` = 168 (JSON line 6; SUM:1). `partitions[0].labelCount` = 88 (JSON line 11; SUM:2). The 200-pair target comes from the work order and `docs/course-spec.md` **[non-evaluator]**.

Corrected figures (n2 wording):
- **RESEARCHER:** Of 64 MATCH candidate pairs, 32 were ACCEPTED and 32 came out UNRESOLVED. P = 1.000, R = 0.500, F1 = 0.667, coverage = 0.485 (= 32/66: the 67 labeled candidate pairs minus 1 AMBIGUOUS). TP = 32, FP = 0, TN = 0, FN = 0 (`R.overall`, JSON lines 15-30; SUM:3). By path (`R.byPath`; SUM:4-7): EXACT_ID 13/13 accepted, DETERMINISTIC_BIBLIOGRAPHIC 16 of 18, PROBABILISTIC 3 of 36 (35 non-ambiguous), LLM_ADJUDICATED 0 labeled (empty, because no model is wired).
- **WORK:** 8 MATCH candidate pairs, all EXACT_ID and all ACCEPTED (`W.overall`, `W.byPath`; SUM:18-22). DETERMINISTIC_BIBLIOGRAPHIC, PROBABILISTIC, and LLM_ADJUDICATED have 0 labeled pairs, so the work score, the work thresholds, and the work reject path were not exercised at all.
- **End-to-end recall** (`R.endToEnd`; SUM:16): in-sample 0.500, IPW 0.474 (`weightedRecall` 0.47448…, weightedTp 53.0 / weightedMatches 111.7), `unobservedPairs` 3.

### Wording corrections

| Location | Old text | Corrected text |
|---|---|---|
| gold-eval.md:30 | "made **no false positives and no false negatives** for either kind" | "accepted only MATCH-labeled pairs (FP = 0). It made no REJECTED decision at all, so FN = TN = 0 is structural and the reject path was not exercised. No NON_MATCH pair received an accept or reject decision." |
| gold-eval.md:31 (n2) | "Of 64 MATCH pairs the policy decided, 32 came out UNRESOLVED" | "Of 64 MATCH candidate pairs, 32 came out UNRESOLVED" |
| gold-eval.md:32 | "all 8 decided pairs were correct EXACT_ID accepts. The hold-out has no WORK non-match among decided pairs" | "all 8 WORK candidate pairs were MATCH and were accepted on EXACT_ID. The hold-out has no WORK NON_MATCH candidate pair, so work precision is untested on negatives." |
| gold-eval.md:199 | "The hold-out has almost no negatives (RESEARCHER 2 NON_MATCH, WORK 0 among decided pairs)" | "RESEARCHER has 2 NON_MATCH candidate pairs, both UNRESOLVED, so neither was accepted or rejected. WORK has 0 NON_MATCH candidate pairs. No NON_MATCH pair in either kind received an accept or reject decision, and the hold-out has zero REJECTED outcomes." |

## 2. Provenance of figures in gold-eval.md (m2)

The header at gold-eval.md:55 should read:

> VALIDATION RESULTS (hold-out partition, 88 items). Metrics, confusion matrices, per-path and per-origin counts, end-to-end recall, the unresolved-match list (IDs, paths, scores, reason codes), sweeps, and reliability bins come from eval-report.json / eval-summary.txt. The items listed in the addendum §2 table do not come from the evaluator.

Content in gold-eval.md that is **not** evaluator output:

| gold-eval.md | Content | Actual source |
|---|---|---|
| :45 | Input digests (d88dc856…, a6d9ed4c…, d1651b2e…) | Agent recomputation with `ErIo.digest`, compared to the queue manifest **[non-evaluator]** |
| :58-60 | Feature, normalizer, block-key, split, prompt, and schema versions; thresholds | Versions: `ErVersions.scala:34, 67, 77, 80, 88, 101`. Thresholds: `er-policy-v2.json:6-8, 43-45` **[non-evaluator]**. Only `policyVersion`, `queuePolicyVersion`, and `reportFormat` are in the evaluator output (JSON lines 2-4). |
| :59 | "No model: the CLI's Adjudicator has no client" | Agent statement about CLI wiring **[non-evaluator]**. The evaluator shows only that LLM_ADJUDICATED has 0 labeled pairs (`R.byPath.LLM_ADJUDICATED`). |
| :101 | The three unobserved cells (EXACT_ID/ACCEPTED/0.0-0.2, …) | Queue strata and manifest **[non-evaluator]**. The evaluator gives only the count `unobservedPairs` = 3. |
| :102 | IPW weights 345/3 = 115 and 63/3 = 21 | Manifest `availableByCell` and strata counts **[non-evaluator]**. The evaluator gives only `weightedMatches` 111.7, `weightedTp` 53.0, and `weightedRecall`. |
| :105 | AMBIGUOUS pair ID `erp:v1:071289c6…5f4b`, **score 0.6612**, reason codes `score-in-llm-band` and `llm-ineligible-no-non-name-evidence` | **Scratchpad ResolveCli run, not the evaluator.** Neither the ID nor 0.6612 appears in either evaluator file (grep count 0). The human note comes from the human-owned label file. The evaluator output does confirm one AMBIGUOUS→UNRESOLVED (`R.confusion.rows.AMBIGUOUS.UNRESOLVED` = 1) on the PROBABILISTIC path (`R.byPath.PROBABILISTIC.ambiguous` = 1). It also bounds the score: by the arithmetic in §4, the AMBIGUOUS score lies in [0.65, 0.70), which agrees with 0.6612 but does not show it. |
| :106 | Calibration-partition item `0b5081ff…` labeled AMBIGUOUS | Label lookup outside the hold-out **[non-evaluator]**. Not used here (review n4). |
| :109-110 | Unresolved rate 35/67 = 0.522 | Agent's division of `R.confusion` counts (32 + 2 + 1 UNRESOLVED over 67 labeled). Labeled as such in the original. |
| :111 | Rates over all 133 pairs | Scratchpad ResolveCli **[non-evaluator]**. Labeled as such in the original. |
| :125-138, "Why the policy did not accept" column | Explanations such as "ORCID 001X stated on one side", "Crossref side bare", "transitive DOI/cluster chain" | **The agent's interpretation of the fixture records, not evaluator output.** It is unverified: the reviewer confirmed row 1 only. The queueItemId, Path, Score, and Reason-code columns in the same rows *are* evaluator output (`R.unresolvedMatches[*]`). The "Human note" column is quoted from the human-owned gold labels. |
| :145 | NON_MATCH pair IDs `4241ccf7…`, `4d2a66db…` and scores 0.3943 / 0.3965 | Scratchpad ResolveCli, with IDs from the strata **[non-evaluator]**. Labeled as such in the original. The evaluator output puts both NON_MATCH scores in [0.35, 0.40) (see §4). |
| :164 | "consistent with the two NON_MATCH scores of 0.394 and 0.397" | Relies on the scratchpad scores above **[non-evaluator]**. The evaluator-only statement is that both NON_MATCH scores lie in [0.35, 0.40) (§4). |
| :176 | "200" pairs; "about 95% positive" | 200: work order and course-spec **[non-evaluator]**. 95%: 64/67 = 0.955 from `R.byOrigin.hadoop-candidate` (arithmetic). |
| :178 | runId values | Scratchpad ResolveCli and queue manifest **[non-evaluator]**. See §7. |
| :50, :204 | Label-set hash d176da84…6dbc | sha256 over the label files **[non-evaluator]** |

The reason-code counts at gold-eval.md:118-121 (12 / 13 / 5 / 2) *are* evaluator output: they come from counting `R.unresolvedMatches[*].reasonCodes`, which has 32 entries (30 PROBABILISTIC, 2 DETERMINISTIC_BIBLIOGRAPHIC).

## 3. er-features-v2 feature definitions with er-policy-v2 weights and qualifying lists (m3)

Read from the code on 2026-10-11:
- `modules/entity-resolution/src/main/scala/scholarchain/er/features/Features.scala` (cited as F:N)
- `modules/entity-resolution/src/main/resources/scholarchain/entity-resolution/policy/er-policy-v2.json` (sha256 2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e; cited as P:N)
- `ErVersions.scala` (cited as V:N)

`featureVersion` is `er-features-v2` (P:3; V:67). ErVersions declares er-features-v2 FINAL (V:48-51) and er-policy-v2 FINAL (V:53-57).

**General rules.**
- Every feature value lies in [0, 1].
- A feature is present only when both records carry its inputs. An absent feature means "not comparable" and is never treated as 0 (F:10-12).
- **Score:** `sigmoid(bias + Σ weight × value over present features)`. Absent features add nothing (`Resolver.scala:40-41`). The result is then shrunk toward 0.5 by source reliability, `0.5 + (p - 0.5) × reliability` (`Resolver.scala:43-44`; reliabilities at P:70-77).
- **Qualifying lists:**
  - `llmRequiresAnyOf`: a pair in the LLM band goes to the adjudicator only when at least one listed feature is present **and > 0** (`Resolver.scala:339-340`; `MatchPolicy.scala:35-39`). Otherwise the reason is `llm-ineligible-no-non-name-evidence`.
  - `acceptRequiresAnyOf`: a PROBABILISTIC or LLM_ADJUDICATED ACCEPTED needs at least one listed feature present **and > 0**. Otherwise the pair is downgraded to UNRESOLVED with `accept-lacks-qualifying-evidence` (`Resolver.scala:569-579`; `MatchPolicy.scala:41-47`).

### RESEARCHER (bias -6.0, P:9; weights P:10-27; llmRequiresAnyOf P:28-34; acceptRequiresAnyOf P:35-40)

| Feature | Definition (as coded) | Code | Weight | LLM-qualifying | Accept-qualifying |
|---|---|---|---|---|---|
| `name.jaro_winkler` | Jaro-Winkler of the two full normalized names. Present when both names are non-empty. | F:99, F:323 | 1.5 (P:11) | no | no |
| `name.surname_equal` | 1 if family tokens are equal; 0.5 if one family token occurs among the other name's non-first tokens; else 0. Present when both names are non-empty. | F:100-101, F:171-176, F:324 | 1.5 (P:12) | no | no |
| `name.given_compatibility` | Given tokens compared in order up to the shorter list; any incompatible pair gives 0; any initial-only pair gives 0.6; all equal with equal counts gives 1; all equal with different counts gives 0.8. Absent if either side has no given token. | F:102-106, F:179-189, F:325 | 3.0 (P:13) | no | no |
| `name.order_swapped` | 1 when the token multisets are equal but the order differs; else 0. Present when both names are non-empty. | F:107-108, F:326-328 | 0.5 (P:14) | no | no |
| `author.position_equal` | 1 when the 1-based author positions are equal. Present only when `work.linked` holds. | F:109-110, F:329-331 | 1.0 (P:15) | no | no |
| `coauthor.overlap` | Jaccard of the coauthor keys (`surname\|initial`, or the surname alone for one-token names) from the other positions of each work. Absent if either side has no coauthor; 0 if both have coauthors and share none. | F:111-113, F:168-169, F:274-276, F:332-333 | 3.0 (P:16) | yes (P:29) | yes (P:36) |
| `affiliation.id_overlap` | 1 if the mentions share an affiliation ID, 0 if both carry IDs and share none; absent otherwise. | F:114-117, F:334-336 | 2.0 (P:17) | yes (P:30) | yes (P:37) |
| `affiliation.name_similarity` | Best token Jaccard over the *comparable* pairs of printed affiliation names, after the stopword rule below. | F:115-117, F:137-144, F:280-295, F:318-319, F:337 | 1.0 (P:18) | no | no |
| `work.title_similarity` | max(1 - normalized Levenshtein, token Jaccard) of the two works' normalized titles. Absent if either is empty. | F:118-119, F:201-206, F:338 | 0.5 (P:19) | no | no |
| `work.year_closeness` | 1 / (1 + \|y1 - y2\|). Absent if either year is missing. | F:148, F:208-209, F:339 | 0.25 (P:20) | no | no |
| `work.venue_compatibility` | Same venue-ID namespace: 1 if equal, else 0. Otherwise the abbreviation-aware containment of venue-name tokens (venue stopwords and digits removed). Absent if no comparison is possible. | F:149-152, F:165-166, F:211-224, F:340 | 0.5 (P:21) | no | no |
| `work.same` | 1 when both mentions are on the same work record, else 0. Always present. | F:120-121, F:341 | -6.0 (P:22) | no | no |
| `work.linked` | 1 when the mentions are on different work records that share an authoritative work identifier and disagree on none, or (rule `versionOfRelation`) agree only on arXiv with a DOI on one side; else 0. Always present. | F:122-123, F:132-134, F:266-272, F:342 | 0.5 (P:23) | yes (P:31) | yes (P:38) |
| `citation.overlap` | Jaccard of the works' cited-work sets. Absent if either has no known references. Code comment: no current source contract carries references, so it is absent everywhere today. | F:124-126, F:226-231, F:343 | 2.0 (P:24) | yes (P:33) | yes (P:39) |
| `id.asserted.agree` | 1 when, in a person-identity namespace where both sides carry a value and at least one side's value is profile-asserted, the values share one; asserted DBLP values count only when they resolve to one DBLP person key. Absent otherwise. | F:127-131, F:135-136, F:309-315, F:344 | 1.5 (P:25) | **yes** (P:32) | **no** |
| `id.asserted.disagree` | Same condition, but the values share none. Absent otherwise. | F:127-131, F:309-315, F:345 | -3.0 (P:26) | no | no |

### WORK (bias -5.0, P:46; weights P:47-56; llmRequiresAnyOf P:57-61; acceptRequiresAnyOf P:62-66)

| Feature | Definition (as coded) | Code | Weight | LLM-qualifying | Accept-qualifying |
|---|---|---|---|---|---|
| `title.similarity` | max(1 - normalized Levenshtein, token Jaccard) of normalized titles | F:147, F:201-206, F:245 | 5.0 (P:48) | no | no |
| `year.closeness` | 1 / (1 + \|y1 - y2\|); absent if a year is missing | F:148, F:246 | 1.0 (P:49) | no | no |
| `venue.compatibility` | As `work.venue_compatibility` | F:149-152, F:247 | 1.0 (P:50) | no | no |
| `authors.overlap` | Jaccard of the works' author keys (`surname\|initial`) | F:153, F:233-234, F:248 | 2.5 (P:51) | yes (P:58) | yes (P:63) |
| `authors.first_author_match` | 1 when the first authors' family tokens are equal | F:154, F:238-239, F:249 | 1.0 (P:52) | no | no |
| `authors.count_ratio` | smaller author count / larger; present when both > 0 | F:155, F:242, F:250-253 | 0.5 (P:53) | no | no |
| `id.repository.agree` | 1 if the works share a normalized repository URL, 0 if both carry URLs and share none | F:156-157, F:240-241, F:254-256 | 1.0 (P:54) | yes (P:59) | yes (P:64) |
| `citation.overlap` | As for researchers | F:158, F:257 | 2.0 (P:55) | yes (P:60) | yes (P:65) |

### Stopword rule and per-pair absence rule (`affiliation.name_similarity`)

- **Stopword rule:** the 102 single-token entries of `featureParams.affiliationStopWords` (P:98-112) are removed from each printed affiliation name's `ErNormalize.text` tokens: `toks(x) = tokens(text(x)).toSet.diff(stop)` (F:285-286; documented at F:137-140 and in FeatureParams, F:86-93).
- **Per-pair absence rule:** a pair of printed names is comparable only when both names keep at least one token after removal (`if stop.isEmpty || (x.nonEmpty && y.nonEmpty)`, F:292). The feature is the best Jaccard over the comparable pairs (`scores.maxOption`, F:295). It is absent only when no pair is comparable (F:140-144). So an affiliation made only of generic words is "not comparable", neither 0 nor positive. With an empty list (er-features-v1), every pair is comparable.
- **Known residual, recorded in code (V:59-65):** the list has no ASCII transliterations and no non-Latin forms. The feature appears in neither qualifying list (P:28-40), so this residual can raise a score but cannot by itself produce an accept or an LLM call.

## 4. Complete RESEARCHER accept sweep (m4)

Source: `R.acceptSweep`, JSON lines 827-988 (row `acceptThreshold` lines 829, 839, …, 979). Reject is fixed at 0.2, and `rejected` = 0 in every row.

**Scope:** the 36 hold-out RESEARCHER pairs on the PROBABILISTIC or LLM_ADJUDICATED path that have a score (`Evaluator.scala:242-244`). That is 33 MATCH (`R.byPath.PROBABILISTIC` tp 3 + unresolvedMatch 30), 2 NON_MATCH (unresolvedNonMatch 2), and 1 AMBIGUOUS. The LLM path has 0 pairs.

**Note:** the *Accepted* count is `os.count(_ == Accepted)` over all 36 scored pairs, **including the AMBIGUOUS pair** (`Evaluator.scala:215`). P, R, and coverage exclude it: P = TP/(TP+FP), R = TP/33, coverage = (TP+FP+TN+FN)/35 (`Evaluator.scala:152-159, 175`).

The last three columns are **derived by arithmetic** from the four evaluator columns: TP = R × 33; FP = TP/P - TP; AMBIGUOUS accepted = Accepted - TP - FP.

| Accept threshold | P | R | Coverage | Accepted | Unresolved | TP (derived) | FP (derived) | AMBIGUOUS accepted (derived) |
|---|---|---|---|---|---|---|---|---|
| 0.25 | 0.943 (0.94286) | 1.000 | 1.000 | 36 | 0 | 33 | 2 | 1 |
| 0.30 | 0.941 (0.94118) | 0.970 (0.96970) | 0.971 (0.97143) | 35 | 1 | 32 | 2 | 1 |
| 0.35 | 0.938 (0.9375) | 0.909 (0.90909) | 0.914 (0.91429) | 33 | 3 | 30 | 2 | 1 |
| 0.40 | 1.000 | 0.909 (0.90909) | 0.857 (0.85714) | 31 | 5 | 30 | 0 | 1 |
| 0.45 | 1.000 | 0.909 (0.90909) | 0.857 (0.85714) | 31 | 5 | 30 | 0 | 1 |
| 0.50 | 1.000 | 0.848 (0.84848) | 0.800 | 29 | 7 | 28 | 0 | 1 |
| 0.55 | 1.000 | 0.636 (0.63636) | 0.600 | 22 | 14 | 21 | 0 | 1 |
| 0.60 | 1.000 | 0.606 (0.60606) | 0.571 (0.57143) | 21 | 15 | 20 | 0 | 1 |
| 0.65 | 1.000 | 0.485 (0.48485) | 0.457 (0.45714) | 17 | 19 | 16 | 0 | 1 |
| 0.70 | 1.000 | 0.394 (0.39394) | 0.371 (0.37143) | 13 | 23 | 13 | 0 | 0 |
| 0.75 | 1.000 | 0.394 (0.39394) | 0.371 (0.37143) | 13 | 23 | 13 | 0 | 0 |
| 0.80 | 1.000 | 0.333 (0.33333) | 0.314 (0.31429) | 11 | 25 | 11 | 0 | 0 |
| 0.85 | 1.000 | 0.121 (0.12121) | 0.114 (0.11429) | 4 | 32 | 4 | 0 | 0 |
| 0.90 (current) | 1.000 | 0.091 (0.09091) | 0.086 (0.08571) | 3 | 33 | 3 | 0 | 0 |
| 0.95 | undefined (JSON `null`: 0 accepted) | 0.000 | 0.000 | 0 | 36 | 0 | 0 | 0 |
| 0.99 | undefined (JSON `null`: 0 accepted) | 0.000 | 0.000 | 0 | 36 | 0 | 0 | 0 |

What follows from these rows by arithmetic alone (accept rule `score >= accept`, `Evaluator.scala:201-204`):
- Both NON_MATCH scores lie in **[0.35, 0.40)**: FP = 2 at 0.35 and FP = 0 at 0.40. This agrees with reliability bin 0.3-0.4 (count 4, matchRate 0.5, so 2 MATCH and 2 NON_MATCH).
- The AMBIGUOUS score lies in **[0.65, 0.70)**: it is among the accepted at 0.65 and not at 0.70.
- Precision is 1.000 at every threshold ≥ 0.40 only because the 2 NON_MATCH scores fall below 0.40. Two negatives give almost no evidence about precision.

WORK: `W.acceptSweep` (from JSON line 1366) has 0 scored pairs, so every row is P/R/coverage `null` with 0 accepted, 0 rejected, and 0 unresolved. `W.rejectSweep` is the same.

The researcher reject sweep (`R.rejectSweep`, lines 989-1160, accept fixed at 0.9) was reported correctly at gold-eval.md:166 and is unchanged here. It cannot separate TN from FN in counts, and it does not change the fact that the actual policy (reject 0.2) produced no REJECTED outcome.

## 5. Scope of the reliability bins (n1)

Replaces the scope statement at gold-eval.md:170. `R.calibration` (JSON lines 1161-1222) covers **only hold-out RESEARCHER pairs on the PROBABILISTIC or LLM_ADJUDICATED path that have a score, with AMBIGUOUS removed: 35 pairs** (`Evaluator.scala:242-249`). This field is not the calibration partition, and EXACT_ID and DETERMINISTIC_BIBLIOGRAPHIC decisions are not included.

| Bin | 0.0-0.1 | 0.1-0.2 | 0.2-0.3 | 0.3-0.4 | 0.4-0.5 | 0.5-0.6 | 0.6-0.7 | 0.7-0.8 | 0.8-0.9 | 0.9-1.0 |
|---|---|---|---|---|---|---|---|---|---|---|
| count | 0 | 0 | 1 | 4 | 2 | 8 | 7 | 2 | 8 | 3 |
| matchRate | null | null | 1.0 | 0.5 | 1.0 | 1.0 | 1.0 | 1.0 | 1.0 | 1.0 |

The counts sum to 35. `W.calibration` (from JSON line 1710) has count 0 in every bin.

## 6. Gold-eval.md:31 wording (n2)

"Of 64 MATCH pairs the policy decided, 32 came out UNRESOLVED" is replaced by **"Of 64 MATCH candidate pairs, 32 came out UNRESOLVED"**. The 64 is `R.endToEnd.matchLabels` = `R.byOrigin.hadoop-candidate.matches` = 64; the 32 is `R.confusion.rows.MATCH.UNRESOLVED`.

## 7. runId difference: explained (n3)

Replaces gold-eval.md:178 ("Cause not verified; probably …").

The ER run manifest's `configDigest` is the content hash of the serialized policy: `configDigest = ContentHash.of(upickle.default.write(policy))` (`modules/entity-resolution/src/main/scala/scholarchain/er/io/ErIo.scala:86`). The runId is derived from that manifest (`ErIo.runId(m) = RunId.of(m)`, `ErIo.scala:94`). Any edit to the content of er-policy-v2 therefore changes the runId.

`docs/agent-runs/phase-05/repair-04.md:133` records that regenerating the queue after the repair-04 edit to v2 produced exactly `run:v1:e99cbd4f…` instead of the committed manifest's `run:v1:db65143f…`, with byte-identical queue and strata files. The eval-time ResolveCli run produced the same `run:v1:e99cbd4fd9bd24a7bd5db9e4226a4896` **[non-evaluator: scratchpad ResolveCli]**.

So the difference is not an anomaly. It **confirms that the policy evaluated was the final, pinned er-policy-v2** (sha256 2eab6a44…101e), and that the committed queue manifest predates the repair-04 policy edit. The evaluator itself does not emit a runId. It cross-checks only `policyVersion` = `queuePolicyVersion` = `er-policy-v2` (JSON lines 3-4; SUM:1).

## 8. Future work (no change to v2)

er-policy-v2 and er-features-v2 are final (V:48-57). Nothing in this addendum proposes a change to them. Any v3 candidate, for example wiring LLM adjudication for the 12 `llm-disabled` researcher pairs or revisiting the accept threshold, is future work only. It must be validated on new labeled data that includes NON_MATCH pairs which receive accept or reject decisions and pairs that exercise the reject path. This hold-out has neither.
