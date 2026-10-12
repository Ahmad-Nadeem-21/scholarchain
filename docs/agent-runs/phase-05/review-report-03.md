# Phase 5 review report 03: code-reviewer, focused re-review of repair-02

Assembled verbatim by the orchestrator from the subagent's final report. Agent-generated; not a human decision.

---

## 1. Summary

Scope: re-review of repair-02 under `modules/entity-resolution/**` only. Part B not re-reviewed.

Files read: main code `ids/ExactIdentifiers.scala`, `policy/Resolver.scala`, `policy/ComponentGraph.scala` (new), `policy/MatchPolicy.scala`, `features/Features.scala`, `model/ErContext.scala`, `normalize/ErNormalize.scala` (relevant helpers), `cli/LabelPathGuard.scala`, `cli/GoldEvalCli.scala`, `ErVersions.scala`; policy `er-policy-v2.json`; specs `PolicyV2Spec`, `MatchPolicySpec`, relevant cases in `FeaturesSpec`, `ResolverSpec`, `NoLabelLeakageSpec`, `Phase4SampleSpec`, `ReviewQueueSpec`; `gold/queue/README.md`.

**Verdict: APPROVE.** A1 is closed: VERSION_OF is issued only with positive preprint evidence, and the arXiv-only shape gives UNRESOLVED with nothing able to override it. A2 through A9 are closed. Remaining: 3 minor findings and 4 nits, none critical or major. Two minors are fail-closed (under-merge or slow). The third weakens the A2 rule, which the human chose to require.

**Labeling may begin.** The queue files are frozen and do not depend on the policy, so none of the open findings changes what the human labels. Recommendation: fix R1–R3 before GoldEvalCli is run for the first time, so that policy changes are not made after labels exist.

## 2. Artifacts changed
none (read-only reviewer)

## 3. Tests/commands run
none (no Bash). Evidence relied on:
- The files listed above, read directly.
- `docs/agent-runs/phase-05/repair-02.md`: orchestrator's marker check (FRESH), `git status`, sha256 values for v1 and the queue files.
- The agent's sbt output: 130 passed, 0 failed, 1 canceled; `sbt check` exit 0.
- `gold/labels/` empty (Glob shows only `gold/queue/*`).
- v1 digest also pinned by a test (`MatchPolicySpec.scala:35-36`).
- Score arithmetic in R1 and N1 computed by hand from `er-policy-v2.json`. Nothing executed.

## 4. Gate status
**APPROVE**: critical 0, major 0, minor 3, nit 4.

## 5. BLOCKED-ON
none

## 6. Open issues

### Closure check (verified against code)

| Finding | Status | Evidence |
|---|---|---|
| A1 | Closed | See detail. |
| A2 | Closed, with R1 | See detail. |
| A3 | Closed | See detail. |
| A4 | Closed, with R2 (behavior) and R3 (cost) | See detail. |
| A5 | Closed | `ErVersions.scala:12-17`; `Phase4SampleSpec.scala:70-74`. |
| A6 | Closed | `ReviewQueueSpec.scala:33`. |
| A7 | Closed | See detail. |
| A8 | Closed | `GoldEvalCli.scala:87-99`: hold-out only by default; calibration only with `--include-calibration true`, in separate files. Top-level `labelCount` is a total count, not a metric. |
| A9 | Closed | `gold/queue/README.md:69-72` neutral, no policy reference. |

**A1 detail**
- `ExactIdentifiers.scala:246-252` finds the arXiv-only agreement shape; `:270-285` defines the evidence; `:292-296` builds the relation from evidence on the side without a DOI only.
- `Resolver.scala:462-479`: with evidence → REJECTED with relation; without → UNRESOLVED on EXACT_ID path, confidence 0, decided before scoring or any LLM call; later accept rule and identity guard act only on ACCEPTED outcomes, so nothing can override it.
- Post-pass `Resolver.scala:766-781`: a version-of violation needs both "no DOI" and evidence.
- Misfire checks: a version of record whose venue contains "arXiv" — venue checked only on the side without a DOI, never consulted. A `journals/corr/` key on the version-of-record side — same, never consulted. A work with both a 10.48550 DOI and a journal DOI — under er-normalize-v2 the arXiv DOI goes to the arXiv namespace (`ErNormalize.scala:296-299`), so the work is the DOI side; never counted as a preprint in the post-pass, which requires an empty DOI set (`Resolver.scala:776`).
- `FeaturesSpec.scala:276-334` covers all four kinds, the no-evidence case, a journal venue, and a non-CoRR key.
- `PolicyV2Spec.scala:244-257` asserts UNRESOLVED with 0 model calls; `:269-298` asserts 0 downgrades with an evidence control. Repair-01 returned REJECTED / VERSION_OF and downgraded the edge, so both fail on it.

**A2 detail**
- Rule at `Resolver.scala:567-580`, covers PROBABILISTIC and LLM_ADJUDICATED accept paths, reads only `base` features. Tests `PolicyV2Spec.scala:329-353`.
- Lists in `er-policy-v2.json:36-42` and `:64-68` follow the stated principle at the feature level; `MatchPolicySpec.scala:59-86` pins the exclusions.
- The WORK rule is **not** inert (N1).

**A3 detail**
- `ExactIdentifiers.scala:304-320`, `ErContext.scala:35-56`.
- Homonym-number rule sound: asserted values never decide EXACT_ID; a crafted or stale `Name NNNN` can only add `id.asserted.agree` (+1.5, which A2 stops from accepting on its own) or `id.asserted.disagree` and the identity guard, both failing toward UNRESOLVED; an unknown numbered key can agree only with another asserted value (a stated DBLP key is by definition in the snapshot); remaining risk is snapshot vs S2-crawl skew, which only leads to under-merge. Doc comment out of date (N2).

**A4 detail**
- Tarjan (`ComponentGraph.scala:60-108`) hand-checked correct: parent edge skipped by edge ID; back edge pushed only toward an earlier-discovered vertex; block popped when `low(v) >= disc(u)`.
- Block-vertex tree, LCA walk (`:142-159`) and Steiner union (`:164-167`) correct; an edge lies on some simple u–v path exactly when its block lies on the tree path between them (standard lemma for 2-connected blocks). Union of paths between members of different clusters equals the Steiner tree of all terminals.
- Determinism: vertices and adjacency sorted, edges ordered by pair ID, codes sorted.
- Removing `maxComponentSize` safe for outcomes; `RulePolicy` uses `@allowUnknownKeys(false)`, so a policy still setting it is refused (`MatchPolicySpec.scala:144-151`).
- Stricter id-disagree rule: not a defect; a pair agreeing in one namespace and disagreeing in another is already CONFLICT pairwise (`Resolver.scala:480-487`).
- Transitive clustering: not a blocking defect; for persons the identity guard keeps multi-valued members out of ACCEPTED edges; for works a record with two DOIs is often one co-published paper, and a candidate A–C pair is still caught as a decided violation. Recorded as N3. The grouping approach was the reviewer's own suggestion in review-report-02 A4.

**A7 detail**
- `LabelPathGuard.scala:35-48`. Substituted-resolver test (`NoLabelLeakageSpec.scala:141-151`) covers only the combining logic; `realPath` is not run against a real link on this account. `isLabelPath` on ordinary existing paths (`:102-104`) does run `realPath`, showing no false flags. Adequate for a nit-level defence-in-depth control.

**Regressions**
- v1 untouched: every new branch gated (`versionOf`, non-empty `acceptRequiresAnyOf` rejected for v1 by `MatchPolicy.scala:210-211`, `assertedDblpRequiresKey`, `componentConsistency`); v1 table pinned (`Phase4SampleSpec.scala:44-54`).
- No label leakage found.
- The Phase 4 sample exercises none of the new logic; coverage rests on unit tests, adequate for A1, A3, A4 but missing the R1, R2, N1 cases.

**Ownership**: only `modules/entity-resolution/**` changed for the ER part; `gold/labels/` empty; v1 digest pinned by test; queue hashes taken from the orchestrator.

### Findings (owner for all: entity-resolution-engineer)

**R1. Minor: `affiliation.name_similarity > 0` counts as qualifying evidence, and generic tokens make it positive. Undermines the A2 rule.**
- Where: `er-policy-v2.json:39`; gate at `Resolver.scala:572` (`> 0.0`); feature at `Features.scala:277-285, 303` (token Jaccard over `ErNormalize.text` tokens, no stop-word removal).
- Failure input: the A2 pair from `PolicyV2Spec.scala:329` with affiliations "University of Oxford" and "University of Cambridge". Jaccard {university, of, oxford} vs {university, of, cambridge} = 2/4 = 0.5. z 2.75 → 3.25: raw 0.963, ≈0.914 after 0.95 shrinkage, above 0.90; passes the rule.
- Impact: homonyms whose affiliations both contain "University" or "Department of" are accepted on name, assertion and context alone — what the human's A2 decision forbids; frequent on real OpenAlex and Crossref data.
- Suggested fix (human decision; changes the A2 rule): affiliation tokens without stop words or generic words (feature definition change), or a minimum value per qualifying feature in the policy. Decide before GoldEvalCli runs; add a test with this input.

**R2. Minor: the post-pass version-of constraint is broader than the pairwise rule; it downgrades exact-ID ACCEPTED edges the pairwise rule deliberately accepted.**
- Where: `Resolver.scala:766-781` checks only "shares an arXiv ID + no DOI + evidence" against "has a DOI". The pairwise rule (`ExactIdentifiers.scala:246-252`) also requires arXiv as the *only* agreement and any disagreement only between record keys.
- Failure input: DBLP CoRR record P (key `journals/corr/abs-2101-00031`, arXiv DOI → no DOI under v2, CoRR evidence); S2 or OpenAlex record S (journal DOI X, arXiv 2101.00031, `externalIds("dblp")` = same CoRR key). Pairwise they agree on arXiv and DBLP → P–S ACCEPTED on EXACT_ID at 0.99. Post-pass raises `version-of:2101.00031` with terminals {P, S} and downgrades P–S itself to CONFLICT.
- Impact: systematic, visible under-merge (fails closed); self-contradictory decision record. No test covers it.
- Suggested fix: raise the component version-of violation only for (preprint, DOI-side) member pairs that also satisfy the pairwise preconditions (no shared value in any other authoritative namespace). Add a test with this input.

**R3. Minor: per-violation edge marking scans every ACCEPTED edge of the kind, so the post-pass is O(violations × E), not linear.**
- Where: `ComponentGraph.scala:170-171` (`edgesIn` filters `ends.indices`, all edges), called once per violation at `Resolver.scala:786`. Claims "linear" (`Resolver.scala:705-706`), "building is O(V + E)" (`ComponentGraph.scala:15`) and the report's "O(terminals × tree depth)" leave this out.
- Failure input: ~10^6 accepted researcher edges and ~10^4 CONFLICT or rule-rejected pairs inside components → ~10^10 steps.
- Impact: A4's scaling problem returns by another route now that the size cap is gone.
- Suggested fix: build one edge list per block at construction and have `edgesIn` union those; correct the cost statements; add a many-violations large-graph test.

**N1. Nit: "WORK accept rule currently inert" is false, and its test uses a test-only bias instead of the shipped policy.**
- Where: `PolicyV2Spec.scala:356-358`; repair report §5.
- Failure input: Crossref work {DOI} vs DBLP work {no DOI}, same title, year, venue, single authors "Y. Wang" and "L. Wang". first_author_match 1, count_ratio 1, authors.overlap 0. z = 5 + 1 + 1 + 1 + 0.5 − 5 = 3.5 → raw 0.9707 → 0.9566 after 0.97 shrinkage ≥ 0.95. The rule is what keeps it UNRESOLVED.
- Suggested fix: correct the comment; test the rule with the shipped policy using this input.

**N2. Nit: out-of-date documentation for the A3 key rule.** `ExactIdentifiers.scala:81-84` says "resolves to one DBLP person key known in the snapshot"; `dblpPersonKey` (`:304-308`) also accepts homonym-numbered keys not in the snapshot. Reword.

**N3. Nit: comment does not disclose transitive clustering.** `Resolver.scala:712-714` says "two identities in one component". A work member carrying {X, Y} joins A{X} and C{Y} into one cluster though A–C would disagree pairwise. State this with the reasoning (co-published papers with two DOIs).

**N4. Nit: the A7 `realPath` code has no executed test on this account.** `LabelPathGuard.scala:35-40`. When symlinks cannot be created, test `realPath` with an existing ancestor and a not-yet-existing tail, or document that the symlink test must pass on a platform that can create links.

### Unverified questions
1. Whether an S2 venue of "ArXiv" / "arXiv.org" is reliable preprint evidence for a merged S2 paper with no DOI (`ErNormalize.text` turns "arXiv.org" into `arxiv`). Plausible, not measured; the input has the A1 shape.
2. Whether real DBLP www profiles list bare names (no homonym number) as variants. If so, `dblpNameKeys` uniqueness is relative to the bounded snapshot, not to DBLP. The sample has no DBLP profiles.

### Human decisions (not defects)
1. R1: whether "present and positive" should include affiliation-token overlap, or require a minimum value or stop-word filtering. Changes the A2 rule; decide before GoldEvalCli runs.
2. Treating OpenAlex and S2 author IDs as authoritative person identities predates this repair. Those IDs are known to split one person into several. The stricter component rule now applies that pairwise CONFLICT across whole components, so expect more under-merge on real data. Keep it, or revisit when the real-data queue is built.
3. The committed manifest's `runId` differs from what the current policy file would produce. Only `policyVersion` is cross-checked, so this is fine; already disclosed.

## 7. Handoff to orchestrator
- entity-resolution-engineer: R1 (after the human decides), R2, R3, then N1–N4, preferably in a repair-03 before the first GoldEvalCli run. None blocks labeling.
- human: R1 policy semantics; the authoritative-author-ID decision; record in human-gate.md that the A1 fix landed in er-policy-v2. Labeling of `gold/queue/er-review-queue-v2.jsonl` may begin.
- No other owners affected.
