# Phase 5 agent report: entity-resolution-engineer, dispatch #1

Assembled verbatim by the orchestrator from the subagent's final report. Agent-generated; not a human decision.

Orchestrator verification after the report:
- `bash .claude/hooks/verify-tests-ran.sh --check`: `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` (exit 0)
- `git status --porcelain`: only `?? modules/entity-resolution/`. No changes outside the owned tree.
- `modules/entity-resolution/gold/labels/`: empty (0 entries).

---

STATUS: BLOCKED-ON
OWNER: entity-resolution-engineer
WORK ORDER: Phase 5, entity resolution (orchestrator → entity-resolution-engineer)
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: `modules/entity-resolution/gold/labels/` is empty (`ls -la` shows only `.` and `..`). The gold-set evaluation exits 2 with `GoldEvalCli: BLOCKED: no gold label files (*.jsonl) under modules\entity-resolution\gold\labels; human labeling is required`. Everything else in my tree is done, and `sbt check` passed after the last source change (exit 0; marker FRESH).
NEXT GATE: The human labels at least 200 pairs from `gold/queue/er-review-queue-v1.jsonl` into `gold/labels/*.jsonl`. Then I run GoldEvalCli and do error analysis and calibration in a fresh dispatch. After that, code-reviewer reviews the match policy and checks for label leakage. Then phase acceptance.

## 1. Summary
I built entity resolution in `modules/entity-resolution/**`. It covers normalization, exact-identifier rules, documented features, a versioned policy file with separate accept, reject, unresolved, and conflict outcomes, LLM adjudication behind a port with a fake for tests, a cache, and strict schema checks. It also includes a blind review queue of 240 pairs, a label format, and an evaluator with a leakage guard. `sbt check` passes (er 84 tests, all green). The gold-set evaluation cannot run until a human labels the queue.

## 2. Artifacts changed (all created; nothing modified or deleted outside or inside the tree)
Main code, under `modules/entity-resolution/src/main/scala/scholarchain/er/`: `ErVersions.scala`, `normalize/ErNormalize.scala`, `ids/ExactIdentifiers.scala`, `features/Similarity.scala`, `features/Features.scala`, `model/ErContext.scala`, `model/ErDecision.scala`, `policy/MatchPolicy.scala`, `policy/Resolver.scala`, `adjudication/Adjudication.scala`, `blocking/ErBlockingKeys.scala`, `queue/ReviewQueue.scala`, `eval/GoldLabels.scala`, `eval/Evaluator.scala`, `io/ErIo.scala`, `cli/ErCli.scala` (ResolveCli), `cli/QueueCli.scala`, `cli/GoldEvalCli.scala`.

Resources, under `src/main/resources/scholarchain/entity-resolution/`: `policy/er-policy-v1.json`, `prompts/er-adjudicate-prompt-v1.txt`.

Tests, under `src/test/scala/scholarchain/er/`: `ErFixtures.scala`, `ErNormalizeSpec.scala`, `FeaturesSpec.scala`, `ResolverSpec.scala`, `MatchPolicySpec.scala`, `AdjudicationSpec.scala`, `Phase4SampleSpec.scala`, `ReviewQueueSpec.scala`, `EvaluatorSpec.scala`, `NoLabelLeakageSpec.scala`, `CliSpec.scala`.

Test fixture, under `src/test/resources/phase4-sample/`: `works.jsonl`, `profiles.jsonl`, `match-candidates.jsonl` (verbatim, line-sorted copies of the Phase 4 run `run:v1:aa2577283d060cc4d4153d33bb0d652c` outputs) and `README.md` (provenance and sha256 values).

Generated queue, under `gold/queue/`: `er-review-queue-v1.jsonl`, `er-review-queue-v1.strata.jsonl`, `er-review-queue-v1.manifest.json`, `README.md` (queue and label format).

`gold/labels/**` was not touched.

## 3. Tests/commands run
- `sbt -batch -no-colors check > <scratchpad>/check.log 2>&1` → exit=0. verifyBuildPins: 11 dependencies pinned. verifySourceCoverage: all 127 Scala/Java sources checked. core 229/229; entityResolution 84 run, 10 suites, 84 succeeded, 0 failed; hadoop 135/135; crossModuleTests 245/245. Log ends with `markTestRun: all checks passed; wrote ...\.claude\.last-test-run` and `[success] Total time: 350 s`.
- `bash .claude/hooks/verify-tests-ran.sh --check` → `FRESH`, exit 0 (after check and again at the end).
- `QueueCli --target 240 --minimum 200 --output modules/entity-resolution/gold/queue` → exit 0. 240 items: RESEARCHER 175, WORK 65. By origin: hadoop-candidate 133, recall-probe-other 107 (available 133 and 423). errors: []. ER runId `run:v1:dc16c873f2b0a084220c042e3d9bc973`.
- `GoldEvalCli --labels modules/entity-resolution/gold/labels ...` → exit 2, `GoldEvalCli: BLOCKED: no gold label files ...`.
- `ResolveCli` over the sample → exit 0. Unresolved rate: RESEARCHER 0.39166, WORK 0, ALL 0.35338. Conflict rate 0.
- `sbt entityResolution/scalafmtAll` → reformatted own sources only.
- Guard events, disclosed: a `cat` over a 3-level glob was blocked (`secret-read`), `find` used instead; a combined `sed` + `runMain` command with `$S` in an output path was blocked (`opaque-write-argument`), edit made with the Edit tool and re-run with literal paths.

## 4. Gate status
- No silent conflict merges: PASS. Authoritative identifier disagreement gives CONFLICT; disagreement against "same" evidence gives CONFLICT; CONFLICT and UNRESOLVED never carry a targetId (ResolverSpec, Phase4SampleSpec). DBLP homonyms Pell Ruskin 0001/0002 are REJECTED via `id-disagree:dblp-person`.
- LLM can abstain: PASS. Schema allows accept/reject/abstain. Abstain, invalid output, model error, exhausted budget, and oversized prompt leave the pair UNRESOLVED. Extra keys (e.g. a record edit) and identifiers absent from the candidates are rejected. Cache key = input hash + prompt version + model version + policy version (AdjudicationSpec). No live model was called.
- Examples traceable to source: PASS. Every decision carries left/right `sourceDataset`, `sourceRecordId`, snapshot, Phase 4 runId, ER runId, policyVersion, contentHash, and match path (envelope field and `rulesFired` `path:<PATH>`). LLM decisions also carry promptVersion and modelVersion. Every decision passes core `Validation`.
- Human-reviewed gold labels: NOT RUN (BLOCKED-ON human). Queue ready; no labels created.
- Separate precision and recall: PASS on synthetic test fixtures only (P, R, F1, coverage, 2x4 confusion matrix plus AMBIGUOUS row, per kind and per path; EvaluatorSpec checks hand-computed values). Not gold results.
- No label leakage: PASS. NoLabelLeakageSpec fails if any main file outside `eval/` and `GoldEvalCli` references the eval package or `gold/labels`, or if resources mention labels.
- `sbt check`: PASS (exit 0, marker fresh).
- Match-policy review: pending (code-reviewer).

## 5. BLOCKED-ON
BLOCKED-ON human: labeling at least 200 queue pairs. Non-blocking follow-ups for hadoop-engineer, dataset-engineer, domain-engineer are listed under Open issues.

## 6. Open issues

**Versions:** policy `er-policy-v1`; features `er-features-v1`; normalizer `er-normalize-v1`; decision envelope `er-decision-v1`; adjudication schema `er-adjudication-v1`; prompt `er-adjudicate-prompt-v1`; queue `er-review-queue-v1`; labels `er-gold-label-v1`; block keys `er-block-keys-v1`. Model version: none (no client; comes from port configuration, never hardcoded).

**Policy disclosure.** er-policy-v1 values were changed twice in-session before any output left the scratchpad; version stayed v1 because nothing was published or committed. Code review may require v2; that is a human decision.
- Draft 1 (bias -4) let name + venue + year reach accept, turning the Pell Ruskin homonym pair into a CONFLICT. Weights re-set from a priori principles: P1 a matching name alone never reaches ACCEPTED; P2 name plus full coauthor overlap is ACCEPTED; P3 incompatible given names are REJECTED.
- Researcher reject threshold lowered 0.3 → 0.2 (P4: compatible names with only different coauthors stay UNRESOLVED), after seeing three "B. Tamarind"/"Bexley Tamarind" pairs rejected on the sample. No labels used, but the synthetic scenario in `datasets/samples/README.md` is known, so treat P4 as calibrated from observation.
- P1–P4 are tests in ResolverSpec and should be re-checked against gold labels.

**Thresholds.**
| | Researcher | Work |
|---|---|---|
| Accept | 0.90 | 0.95 |
| Reject | 0.20 | 0.20 |
| Unresolved band | [0.20, 0.90) | [0.20, 0.95) |
| LLM band | [0.50, 0.90) | [0.50, 0.95) |
| Bias | -6 | -5 |

- Researcher weights: jaro_winkler 1.5, surname_equal 1.5, given_compatibility 3, order_swapped 0.5, position_equal 1, coauthor.overlap 3, affiliation.id_overlap 2, affiliation.name_similarity 1, work.title 0.5, work.year 0.25, work.venue 0.5, work.same -6, work.linked 0.5, citation 2.
- Work weights: title 5, year 1, venue 1, authors.overlap 2.5, first_author 1, count_ratio 0.5, repository 1, citation 2.
- Exact-ID confidence 0.99. Deterministic confidence 0.97.
- Source reliability shrinks score toward 0.5: dblp 1.0, orcid 1.0, crossref 0.97, openalex 0.95, semantic_scholar 0.93, scholarchain 0.97.
- LLM limits: ≤50 calls per run, 12000 prompt characters, 2000 response characters.

**Feature definitions** (full in `features/Features.scala`; all in [0,1]; absent never treated as 0):
- Researcher: name Jaro-Winkler; surname equality (1, 0.5 compound, 0); initials compatibility (1, 0.8, 0.6, 0); name-order swap; author position (same work only); coauthor Jaccard on surname|initial keys; affiliation ID and name compatibility; work title, year (1/(1+|Δ|)), venue (abbreviation-aware); same-work; linked-work; citation overlap (absent everywhere today; work-v2 carries no references).
- Work: title, year, venue, author overlap, first author, author-count ratio, shared repository.
- Exact identifiers: DOI, arXiv, DBLP key, OpenAlex, S2, repository URL (not authoritative). Mentions: ORCID, DBLP person, OpenAlex author, S2 author, including values asserted by the source author profile.
- Normalizer matches hadoop-normalize-v2 (Latin/Greek folding incl. ς→σ; Cyrillic/Indic marks kept; pinned by tests). Versioned divergences: title markup stripped, `Family, Given` reordered, Jr/Sr dropped, more DOI/arXiv/ORCID URL forms accepted. ER recomputes all features and does not use `hadoop-mc-features-v1` for scoring.

**Confusion matrix:** not available until labels exist.

**Unresolved rate on the Phase 4 sample (observed, not gold).** 251 candidates → 133 distinct pairs. Per pair: researcher 47/120 = 39.2%; work 0/13; overall 47/133 = 35.3%. Per candidate: 82/251 = 32.7% (researcher 82/213). Conflicts 0. 36 of 47 unresolved pairs fall in the LLM band.

| Kind | Path | Outcome | Count |
|---|---|---|---|
| RESEARCHER | EXACT_ID | ACCEPTED | 48 |
| RESEARCHER | EXACT_ID | REJECTED | 2 |
| RESEARCHER | DETERMINISTIC_BIBLIOGRAPHIC | ACCEPTED | 21 |
| RESEARCHER | PROBABILISTIC | ACCEPTED | 2 |
| RESEARCHER | PROBABILISTIC | UNRESOLVED | 47 |
| WORK | EXACT_ID | ACCEPTED | 13 |

Threshold sensitivity on the 49 probabilistic researcher pairs: accept 0.80 → 9 accepted; 0.85 or 0.90 → 2; 0.95 → 1; reject 0.3 instead of 0.2 → 3 more rejected. Over all 423 pairs not produced by Hadoop blocking, ER would accept 0, leave 18 unresolved, reject 405; none shares an er-block-keys-v1 key, so blocking lost no recall on this sample.

**Representative FP/FN:** not measurable without labels. Informal observations against the fictional scenario, not gold:
- Initial-only "B. Tamarind" vs "Bexley Tamarind" pairs with disjoint coauthors are UNRESOLVED (0.249–0.254).
- DBLP "Zoë Ångström-Vœl" on W4 (no year, single author, no ORCID) stays UNRESOLVED against OpenAlex, S2, Crossref Zoe mentions.
- DBLP duplicate author slot on W5 accepted by exact ID `same-work-repeated-identifier` and probabilistically against OpenAlex.

**Ambiguous examples needing human labels:** OpenAlex "P. Ruskin" (A0000000004, W2) vs DBLP "Pell Ruskin 0002" (W3); DBLP W4 Zoë vs other Zoë mentions; "Bexley Tamarind" on Crossref-only work .0099 vs every other Bexley; work pairs involving DBLP W4 (no DOI, no year); preprint vs version-of-record policy (CONFLICT under v1).

**Blocking-family decision** (251 candidates collapse to 133 pairs):
- `mention-normalized-name`: DROP for names of ≥2 tokens (all 87 candidates duplicate surname-initial pairs); replace with `mention-mononym` for one-token names.
- `mention-surname-initial`: CONFIRM on the er-normalize name; sub-block oversize blocks by `mention-surname-initial-coauthor` instead of only capping (`tamarind|b`: 11 mentions → 55 candidates).
- `mention-orcid`: CONFIRM and WIDEN to `mention-external-id` (ORCID, DBLP person, OpenAlex author, S2 author, including profile-asserted IDs). No DBLP mention carried an ORCID; links come from profiles.
- `work-normalized-title`: CONFIRM on the markup-free title.
- `work-normalized-title-year`: DROP as standalone (all 13 candidates duplicate title pairs); keep only as sub-key for oversize title blocks.
- `work-doi`: CONFIRM and WIDEN to `work-external-id` (DOI, arXiv, DBLP key, OpenAlex, S2).
- ADD `mention-sorted-name-tokens` for name-order variants.
- Hadoop implementation is hadoop-engineer's; definitions in `blocking/ErBlockingKeys.scala`. Open: Hadoop would need to join profiles to mentions, and the er-normalize name rules would need sharing (via core: domain-engineer decision).

**`reference/` recommendation:** exclude from `dblp-subset-v1` by default; if included, flag them and leave them out of publication counts and coauthor metrics. Final call human's; manifest change dataset-engineer's.
- Encyclopedia chapters: in the S7 prefix all 22,224 records are `reference/`, 20,259 carry `publtype=encyclopedia`.
- ~1.02 authors per record (22,716 authors): almost no coauthor pairs.
- For ER: name-only mentions without coauthor context → UNRESOLVED (P1), loading the LLM band and enlarging common surname-initial blocks.
- Work-level exact matching is easy (20,595 doi.org ee links), but work matching is not the bottleneck.
- `publtype` is not captured in work-v2.

**Core contract gaps (domain-engineer; not blocking):**
- MatchDecision has no match path and no member provenance; carried in module envelope `er-decision-v1` and `rulesFired`. `match-decision-v2` may be needed if Spark must read them.
- Core config has a single `match.accept/reject_threshold` pair, which cannot express per-kind thresholds and the LLM band; thresholds come from the policy file, only `match.policy_version` is cross-checked (`MatchPolicy.checkAgainst`).

**Live LLM client:** not built. Needs a human-approved model/config, Secrets Manager credentials, and possibly a library (build-engineer).

## 7. Handoff to orchestrator
- Human labels the queue (guidance in `modules/entity-resolution/gold/queue/README.md`; do not show `er-review-queue-v1.strata.jsonl` to labelers). Queue data is synthetic, so a gold set from it measures policy logic only; a real-data gold set needs an approved bounded DBLP extract later.
- After labeling, re-dispatch fresh to run GoldEvalCli, error analysis, calibration; any policy change becomes er-policy-v2.
- Route code-reviewer for match-policy review and label-leakage check.
- Human decides: v1 vs v2 for the pre-release policy edits; the blocking-family spec (then hadoop-engineer); `reference/` inclusion (then dataset-engineer); whether MatchDecision v2 and config gaps go to domain-engineer; whether preprints and versions of record count as the same work.
