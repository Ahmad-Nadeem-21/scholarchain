# Phase 5 gold-set evaluation: entity-resolution-engineer, measurement run

Assembled by the orchestrator. The agent report below is verbatim and agent-generated. Gold labels are human-authored.

## Orchestrator pre-flight (before dispatch)

- `bash .claude/hooks/verify-tests-ran.sh --check`: FRESH (exit 0).
- sha256 unchanged from repair-05: er-policy-v1.json `52bc3ab6…6bce`, er-policy-v2.json `2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e`, queue `729f9950…e175`, manifest `865cd206…bd4d`, strata `ce92d7eb…2eb2`.
- Label check (Python, read-only): 17 files `gold/labels/er-gold-labels-ahmad-01..17.jsonl`, 168 labels, all valid JSON, all `er-gold-label-v1`; every queueItemId labeled exactly once; no unknown IDs; entityKind matches the queue for all 168. Counts: MATCH 125, NON_MATCH 41, AMBIGUOUS 2.

## Orchestrator verification after the report

- Marker check: FRESH (exit 0).
- `git status --porcelain`: unchanged (five `datasets/**` files, `?? docs/agent-runs/phase-05/`, `?? modules/entity-resolution/`).
- Policy and queue sha256: all five unchanged.
- Evaluator outputs exist with the reported hashes:
  - `modules/entity-resolution/eval-results/gold-er-policy-v2/eval-report.json`: `e606054714a739645274c66db2adef3874e24e4f5d1bd201c30a2f4f134f392a`
  - `modules/entity-resolution/eval-results/gold-er-policy-v2/eval-summary.txt`: `d78f72af97033c198485a5a1881e1eb926e1da2eec925997134283a66bc6360a`
- Label set: `cat gold/labels/*.jsonl | sha256sum` = `d176da840040ce24169f0a5d623e5007f89156203340bcb283b268235b9e6dbc`, matching the agent's `d176da84…6dbc`.

---

## Agent report (verbatim)

STATUS: COMPLETE
OWNER: entity-resolution-engineer
WORK ORDER: Phase 5 gold-set evaluation. Measurement only: run GoldEvalCli with `--policy er-policy-v2` on the hold-out partition (no `--include-calibration`), report the results, and change no source, policy, threshold, feature, test, build or gold/ file.

### 1. Summary
The hold-out evaluation ran (exit 0, labelErrors=0). On the hold-out, er-policy-v2 made **no false positives and no false negatives** for either kind.
- Researchers: the misses are all abstentions. Of 64 MATCH pairs the policy decided, 32 came out UNRESOLVED, so P=1.000, R=0.500, F1=0.667 and coverage 0.485.
- Works: all 8 decided pairs were correct EXACT_ID accepts. The hold-out has no WORK non-match among decided pairs, so precision is not tested on negatives for works.

### FILES CREATED
- `modules/entity-resolution/eval-results/gold-er-policy-v2/eval-report.json` (sha256 e606054714a739645274c66db2adef3874e24e4f5d1bd201c30a2f4f134f392a)
- `modules/entity-resolution/eval-results/gold-er-policy-v2/eval-summary.txt` (sha256 d78f72af97033c198485a5a1881e1eb926e1da2eec925997134283a66bc6360a)

Scratchpad files, outside the repo: `goldeval.log` (sbt log of the eval run); `resolve.log`; `resolve-v2/{decisions,errors}.jsonl` and `resolve-v2/summary.json`. ResolveCli was run with identical arguments, only to get scores and reason codes for the hold-out items the evaluator does not list (the 2 unresolved NON_MATCH pairs and the AMBIGUOUS pair).

### FILES MODIFIED
None. No *.scala, *.sbt, project/**, policy, test or gold/ file was touched, so `sbt check` was not required.

### COMMANDS RUN
1. Pre-run hashes (`sha256sum`): all five match the work order (er-policy-v1.json `52bc3ab6…6bce`, er-policy-v2.json `2eab6a44…101e`; queue `729f9950…e175`, manifest `865cd206…bd4d`, strata `ce92d7eb…2eb2`). `verify-tests-ran.sh --check` gave `FRESH` (exit 0).
2. Input check. Recomputed `ErIo.digest` (sha256 over the "sha256:"+hex string) for the phase4-sample works, profiles and candidates. All three equal the manifest's `inputDigests` (d88dc856…, a6d9ed4c…, d1651b2e…). The manifest has no decided-at field; used `2026-10-04T00:00:00Z`, the value repair-01:79 records for queue generation.
3. Evaluation:
   `cd /c/Users/konum/Documents/scholarchain && sbt -batch -no-colors "entityResolution/runMain scholarchain.er.cli.GoldEvalCli --works modules/entity-resolution/src/test/resources/phase4-sample/works.jsonl --profiles modules/entity-resolution/src/test/resources/phase4-sample/profiles.jsonl --candidates modules/entity-resolution/src/test/resources/phase4-sample/match-candidates.jsonl --snapshot synthetic-sample --code-version 3693bb790b6b328eb9e3b6f6c4c1403dd435cac7 --decided-at 2026-10-04T00:00:00Z --policy er-policy-v2 --queue modules/entity-resolution/gold/queue/er-review-queue-v2.jsonl --strata modules/entity-resolution/gold/queue/er-review-queue-v2.strata.jsonl --manifest modules/entity-resolution/gold/queue/er-review-queue-v2.manifest.json --labels modules/entity-resolution/gold/labels --output modules/entity-resolution/eval-results/gold-er-policy-v2" > <scratchpad>/goldeval.log 2>&1`
   → `sbt-exit=0`, header `er-eval-report-v2 policy=er-policy-v2 queuePolicy=er-policy-v2 labels=modules/entity-resolution/gold/labels count=168 labelErrors=0`. Only hold-out files written; no calibration-partition output produced or read.
4. Supplementary ResolveCli (same arguments, `--output <scratchpad>/resolve-v2`): `sbt-exit=0`, 133 decisions, 0 errors. All 32 evaluator unresolved-match entries agree with it exactly on score and outcome.
5. Post-run checks: all five hashes unchanged; `git status --porcelain` unchanged from the start; `find -mmin -30` (excluding target) lists only the two eval-results files and gold/labels files 15–17 (mtimes 21:55:14, 21:58:57, 22:00:10; eval output written 22:03:42; no command of the agent writes to gold/labels); marker check still FRESH (exit 0); label set concatenated sha256 d176da84…6dbc, 168 labels (MATCH 125, NON_MATCH 41, AMBIGUOUS 2).

### TEST RESULTS
No tests run (no source change, `sbt check` not required).

### VALIDATION RESULTS (all figures from eval-report.json / eval-summary.txt, hold-out partition, 88 items)

#### Versions and thresholds
- Policy er-policy-v2 (sha256 2eab6a44…101e), features er-features-v2, normalizer er-normalize-v2, block keys er-block-keys-v2, split er-queue-split-v1.
- Report format er-eval-report-v2, prompt er-adjudicate-prompt-v1, adjudication schema er-adjudication-v1. No model: the CLI's Adjudicator has no client.
- Researcher thresholds: accept 0.9, reject 0.2, LLM band [0.5, 0.9). Work thresholds: accept 0.95, reject 0.2, LLM band [0.5, 0.95).

#### RESEARCHER, decided pairs (67 labeled, 1 AMBIGUOUS)
P=1.000, R=0.500, F1=0.667, coverage=0.485; TP=32, FP=0, TN=0, FN=0.

| Gold | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT |
|---|---|---|---|---|
| MATCH | 32 | 0 | 32 | 0 |
| NON_MATCH | 0 | 0 | 2 | 0 |
| AMBIGUOUS | 0 | 0 | 1 | 0 |

| Path | Labeled | P | R | F1 | Coverage | Detail |
|---|---|---|---|---|---|---|
| EXACT_ID | 13 | 1.000 | 1.000 | 1.000 | 1.000 | TP 13 |
| DETERMINISTIC_BIBLIOGRAPHIC | 18 | 1.000 | 0.889 | 0.941 | 0.889 | TP 16, unresolved MATCH 2 |
| PROBABILISTIC | 36 (1 ambiguous) | 1.000 | 0.091 | 0.167 | 0.086 | TP 3, unresolved MATCH 30, unresolved NON_MATCH 2 |
| LLM_ADJUDICATED | 0 | n/a | n/a | n/a | n/a | Empty: no model is wired |

#### WORK (counts)
8 decided pairs, all EXACT_ID: 8 MATCH → 8 ACCEPTED. TP 8, FP 0, TN 0, FN 0, 0 unresolved, 0 conflict. DETERMINISTIC_BIBLIOGRAPHIC, PROBABILISTIC, LLM_ADJUDICATED: 0 labeled. No NON_MATCH work pair decided in the hold-out, so work precision is not tested on negatives.

#### By origin
| Origin | RESEARCHER | WORK |
|---|---|---|
| hadoop-candidate | 67 (64 MATCH / 2 NON_MATCH / 1 AMBIGUOUS) | 8 (8 MATCH) |
| recall-probe-random | 3 (all NON_MATCH) | 3 (all NON_MATCH) |
| recall-probe-name-affinity | 0 | 7 (all NON_MATCH) |
| recall-probe-shared-key | 0 | 0 |

Blocking misses: 0 for both kinds.

#### End-to-end recall
| Measure | RESEARCHER | WORK |
|---|---|---|
| MATCH labels | 64 | 8 |
| Resolver TP | 32 | 8 |
| Recall, in-sample | 0.500 | 1.000 |
| Weighted matches / weighted TP | 111.7 / 53.0 | 13 / 13 |
| Recall, IPW | 0.474 | 1.000 |
| unobservedPairs | 3 | 0 |

- The 3 unobserved researcher pairs are three single-pair cells with no hold-out label: EXACT_ID/ACCEPTED/0.0-0.2, EXACT_ID/REJECTED/0.6-0.8, PROBABILISTIC/REJECTED/0.0-0.2.
- IPW variance very high: weight = cellAvailable / hold-out labels in the cell; random-probe cells weigh 345/3 = 115 per label (RESEARCHER) and 63/3 = 21 (WORK). None of the 6 hold-out random probes was a MATCH. A single MATCH among them would add 115 to the researcher denominator, more than the current 111.7. The IPW figure rests on 3 random draws per kind.

#### AMBIGUOUS labels
- erp:v1:071289c6…5f4b (hold-out, RESEARCHER): PROBABILISTIC, score 0.6612, UNRESOLVED, reasons `score-in-llm-band`, `llm-ineligible-no-non-name-evidence`. Human note: "homonym: same name, no shared coauthor or identifier…". Counted in `ambiguous=1` and the AMBIGUOUS→UNRESOLVED cell; excluded from P, R, F1, coverage. Policy also abstained.
- erp:v1:0b5081ff…68a9 is in the calibration partition; not reported, not inspected.

#### Unresolved and conflict rates on the hold-out (agent's division of confusion-matrix counts)
- RESEARCHER: 35/67 UNRESOLVED (0.522), 0/67 CONFLICT.
- WORK: 0/8 UNRESOLVED, 0/8 CONFLICT.
- Context (scratchpad ResolveCli over all 133 pairs): unresolved RESEARCHER 0.5333, WORK 0, ALL 0.4812; conflict 0; componentViolations 0.

#### Error analysis
- False positives: exactly 0 (RESEARCHER and WORK).
- False negatives: exactly 0 (RESEARCHER and WORK).

The policy's errors are abstentions on true matches, all 32 RESEARCHER (`unresolvedMatches`). Shared reason codes:
- `score-in-llm-band` + `llm-disabled` (score in [0.5, 0.9), LLM-eligible, no model): 12.
- `score-in-llm-band` + `llm-ineligible-no-non-name-evidence`: 13.
- `score-in-unresolved-band` (score in [0.2, 0.5)): 5.
- `ambiguous-linked-name` (deterministic path): 2.

| # | queueItemId | Path | Score | Reason codes | Why the policy did not accept | Human note |
|---|---|---|---|---|---|---|
| 1 | erp:v1:000dc563…523e | DET | 0.9537 | ambiguous-linked-name | DBLP record lists "Bexley Tamarind" twice on the linked work, so the deterministic rule refuses to pick a mention | none |
| 2 | erp:v1:31b5c2b0…0193 | DET | 0.9616 | ambiguous-linked-name | Same duplicated-author DBLP fixture | none |
| 3 | erp:v1:0959f67a…cd | PROB | 0.8266 | llm-disabled | S2 profile-asserted dblp-person:Alda Quorvane agrees with DBLP's stated key, but asserted IDs only qualify for the LLM, which is off | none |
| 4 | erp:v1:0c4ec97f…5e79615 | PROB | 0.8201 | llm-disabled | ORCID 001X stated on one side, only profile-asserted on the other; LLM off | none |
| 5 | erp:v1:495fdb9a…dd5df | PROB | 0.8728 | llm-disabled | Different works; asserted dblp-person agreement only; just below 0.9 | none |
| 6 | erp:v1:55ffeb19…c606 | PROB | 0.8392 | llm-disabled | Name variant "B. Tamarind" plus asserted key; LLM off | none |
| 7 | erp:v1:b450a6fd…7cd1 | PROB | 0.8358 | llm-disabled | crossref ORCID vs DBLP key (different namespaces, no direct agreement); LLM off | none |
| 8 | erp:v1:18ca3d59…9144 | PROB | 0.6217 | llm-ineligible-no-non-name-evidence | Crossref side has no IDs and no coauthors | "same pairing-type as item 24 but left carries profile-asserted dblp-person:Bexley Tamarind, the identity confirmed independently in item 31" |
| 9 | erp:v1:1d69c61a…3bd2 | PROB | 0.5596 | llm-ineligible-no-non-name-evidence | Crossref side bare | "consistent with item 39 precedent…" |
| 10 | erp:v1:e81c200e…c4ef | PROB | 0.5415 | llm-ineligible-no-non-name-evidence | Crossref side bare; the human used a transitive link that is not modelled | "left shares openalex-author:A0000000002 with 52a912ae (item 159)…" |
| 11 | erp:v1:bd0cd751…a7 | PROB | 0.3402 | score-in-unresolved-band | Different works; identity comes from a transitive DOI/cluster chain the policy does not use | "different works … right-side work (doi …0002) is confirmed same as DBLP QuorvaneR21…" |
| 12 | erp:v1:c13b1226…b12 | PROB | 0.2545 | score-in-unresolved-band | Crossref side bare, low name and context similarity | "right carries profile-asserted dblp-person:Bexley Tamarind…" |
| 13 | erp:v1:2f05aba6…aef4d8e8 | PROB | 0.4657 | score-in-unresolved-band | Initial-only name "B. Tamarind", different works | none |
| 14 | erp:v1:41b6b5af…0111 | PROB | 0.3166 | score-in-unresolved-band | Initial-only name vs a bare crossref record | none |

The other 18, all PROBABILISTIC, same patterns:
- llm-disabled: 45dadbad (0.822), 5d60027b (0.8289), 69a6a094 (0.6734), 97a9cd03 (0.7614), 9cf33895 (0.7614), a6f57041 (0.6734), e31f0ec6 (0.8266).
- llm-ineligible: 2d904be8 (0.6429), 35b1723e (0.6399), 3b757a1e (0.545), 447a631d (0.5424), 44a1b6e0 (0.54), 5007b16f (0.6578), 53a244de (0.545), 738d6832 (0.5459), 932b7b43 (0.6269), d51e74b0 (0.544).
- unresolved band: 32f39de2 (0.4657).

Unresolved NON_MATCH (correct abstentions; scores from the scratchpad ResolveCli run): erp:v1:4241ccf7…532f (0.3943) and erp:v1:4d2a66db…fabf6 (0.3965). Both Pell Ruskin homonym pairs, `score-in-unresolved-band`, no notes.

#### Threshold sensitivity (RESEARCHER, PROBABILISTIC + LLM scored pairs: 36, 35 non-ambiguous; information only)
Accept sweep, reject fixed at 0.2:

| Accept threshold | P | R | Coverage | Accepted |
|---|---|---|---|---|
| 0.99 / 0.95 | n/a | 0 | 0 | 0 |
| 0.9 (current) | 1.000 | 0.091 | 0.086 | 3 |
| 0.85 | 1.000 | 0.121 | — | — |
| 0.8 | 1.000 | 0.333 | — | 11 |
| 0.7 | 1.000 | 0.394 | — | — |
| 0.6 | 1.000 | 0.606 | — | — |
| 0.5 | 1.000 | 0.848 | 0.800 | — |
| 0.4 | 1.000 | 0.909 | 0.857 | — |
| 0.35 | 0.9375 | 0.909 | — | — |
| 0.3 | 0.941 | 0.970 | — | — |
| 0.25 | 0.943 | 1.000 | — | 36 |

Precision first drops at 0.35, consistent with the two NON_MATCH scores of 0.394 and 0.397.

Reject sweep, accept fixed at 0.9: P=1.000 and R=0.091 at every point. Rejected counts rise from 0 (r ≤ 0.25) through 1 (0.3), 7 (0.5), 23 (0.7) to 32 (0.85). The sweep does not split TN from FN; since 33 of the 35 scored pairs are MATCH, raising the reject threshold would mostly turn unresolved matches into false negatives.

WORK: no PROBABILISTIC pairs; every sweep point n/a.

Hold-out score bins (field `calibration`; hold-out reliability bins, not the calibration partition): 0.3-0.4 has count 4 and match rate 0.5; every other nonzero bin has match rate 1.0.

Candidates for a future er-policy-v3, to be validated on new data only: wire LLM adjudication for the 12 llm-disabled pairs; re-examine the accept threshold given precision stayed 1.0 down to 0.4. Caveat: only 2 non-matches in the scored hold-out set, so precision is barely tested. No change to v2 proposed.

#### Validity
- Synthetic Phase 4 sample, a handful of fictional people across overlapping fixtures: these numbers test the policy's logic, not real-world accuracy.
- Gold set 168 pairs, not the work order's 200; only 88 hold-out. The hold-out is about 95% positive among decided researcher pairs.
- GoldEvalCli does not emit the eval runId. Only policyVersion is cross-checked (policy=er-policy-v2 matches queuePolicy=er-policy-v2).
- A same-argument ResolveCli run produced runId run:v1:e99cbd4fd9bd24a7bd5db9e4226a4896 vs the manifest's run:v1:db65143f8458b47c375cb42448c8d656 although input digests match. Cause not verified; probably a policy-serialization or code difference after queue generation.

### Gate status
| Gate | Status | Evidence |
|---|---|---|
| No silent conflict merges | PASS | 0 CONFLICT; nothing merged silently |
| LLM can abstain | PASS (unchanged) | LLM_ADJUDICATED empty, no model |
| Examples traceable to source | PASS | Every error example carries pairId, left/right IDs and sources |
| Human-reviewed gold labels | PASS | 168 human labels, 0 label errors |
| Separate precision and recall | PASS | Per kind and per path |
| No label leakage | PASS | No code change; labels read only by GoldEvalCli and read-only analysis |
| `sbt check` | NOT RUN | Not required: no source change; marker FRESH |

Match-policy review pending.

### ASSUMPTIONS
- decided-at `2026-10-04T00:00:00Z` from repair-01; the manifest does not record it.
- Researcher unresolved and conflict rates are the agent's division of confusion-matrix counts.
- The scratchpad ResolveCli run is supplementary, not an evaluator output.

### RISKS
- The hold-out has almost no negatives (RESEARCHER 2 NON_MATCH, WORK 0 among decided pairs), so precision=1.000 is weakly supported.
- IPW recall is high-variance (random-cell weights 115 and 21).
- gold/labels files 15–17 were last modified 21:55–22:00, just before dispatch. The evaluator loaded exactly 168 labels with 0 errors, matching the orchestrator's counts.

### MANUAL ACTION REQUIRED
- Human confirms the label set used: concatenated sha256 d176da84…6dbc (per-file hashes on request).
- Human decides whether 168 pairs, with this few negatives, are acceptable for phase acceptance.

### BLOCKED-ON OWNER
none

### BLOCKED-ON EVIDENCE
none

### Open issues
- Declined requests: none.
- No new ambiguous examples (071289c6 already labeled AMBIGUOUS).
- Carried: reviewer nits n1-r05 and n2-r05 (documentation only); unverified questions (S2 "arXiv" venue, DBLP bare-name variants, UMR/CNRS tokens).

### NEXT GATE
code-reviewer reviews this evaluation (including a label-leakage check) and the match policy. The human then accepts or rejects Phase 5. Any policy change goes to er-policy-v3, validated on new data.
