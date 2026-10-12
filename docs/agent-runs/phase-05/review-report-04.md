# Phase 5 review report 04: code-reviewer, focused re-review of repair-03

Assembled verbatim by the orchestrator from the subagent's final report. Agent-generated; not a human decision. The reviewer's run was cut off once by a usage limit and resumed with its context.

---

## 1. Summary

Scope: re-review of repair-03 under `modules/entity-resolution/**` only. Nothing under `gold/labels/` was read, listed or opened; the one Grep of `src/main` for "labels" returned only file names.

Files read:
- Main code: `Features.scala` (FeatureParams, affiliationNameSimilarity, researcher), `MatchPolicy.scala` (featureParams, stopWordErrors, errors), `Resolver.scala` (decide :280-299, gates :338-341 and :568-573, post-pass :705-840), `ComponentGraph.scala` (whole file), `ExactIdentifiers.scala` (:72-93, :246-323), `LabelPathGuard.scala` (whole file), `ErVersions.scala` (whole file), `ErNormalize.scala` (text/fold), `Similarity.jaccard`, `GoldEvalCli.scala` (hold-out default).
- Policy: `er-policy-v2.json` (whole file).
- Tests: `PolicyV2Spec.scala:200-540`, `FeaturesSpec.scala:345-375`, `MatchPolicySpec.scala:25-119`, `NoLabelLeakageSpec.scala:153-191`.

**Verdict: APPROVE.** R1, R2, R3 and N1-N4 are closed as the report describes. v1 behaviour untouched; no over-merge or label-leakage regression found. Remaining: 1 minor gap in stopword coverage, 3 nits, and a human decision about the R1 residual, recommended to be settled before the first GoldEvalCli run.

## 2. Artifacts changed
none (read-only reviewer)

## 3. Tests/commands run
none (no Bash). Evidence relied on:
- The files above, read directly.
- `docs/agent-runs/phase-05/repair-03.md`: orchestrator's marker check (FRESH) and `git status`; sha256 values for v1 and the three queue files; the agent's sbt output (entityResolution 138 passed, 0 failed, 1 canceled; `sbt check` exit 0); the agent's statement that the old version-of block was restored and the R2 test failed against it (not replayable by the reviewer; taken from the pasted output).
- v1 digest also pinned by a test (`MatchPolicySpec.scala:35-36`).
- Stopword entries counted (102) and sort order checked by hand; Jaccard values worked out by hand.

## 4. Gate status
**APPROVE**: critical 0, major 0, minor 1, nit 3.

## 5. BLOCKED-ON
none

## 6. Open issues

### Closure check (verified against code)

**R1: closed.**
- Filtering and symmetry: defined at `Features.scala:280-295`; the same `toks` (ErNormalize.text tokens minus the stop set) applied to both lists. Pair filter `stop.isEmpty || (x.nonEmpty && y.nonEmpty)` symmetric; Jaccard symmetric. Accent folding before removal (`ErNormalize.scala:117-123`: NFKD drops Latin marks, ü→u), so "fur", "fakultat", "universitat" match accented forms. Wired in at `Resolver.scala:292`.
- Versioned config: list only in `er-policy-v2.json:100-115`, no literal list in code. Validation `MatchPolicy.scala:200-209`, `:239`: non-empty, one normalized token per entry, sorted and distinct. v1 may not carry the field (`:233-234`); unknown keys refused (`MatchPolicySpec.scala:107-111`). 102 entries, distinct and sorted.
- Absence rule: as described; a name pair skipped when either side keeps no token; feature absent when no pair left. Sound: both gates use `> 0.0` (`Resolver.scala:340`, `:573`), absent contributes nothing to the score, so "absent" and "0" have the same effect, and a generic-only affiliation cannot become positive evidence. Best pair over all comparable pairs is correct for multi-affiliation lists (`FeaturesSpec.scala:367`).
- v1: with an empty list, `stop.isEmpty` restores comparability of every pair; Oxford vs Cambridge = 0.5 under v1 (`FeaturesSpec.scala:360`, `PolicyV2Spec.scala:466-467`). v1 cannot take parameters; outcome table still pinned.
- Tests: reviewer's input → 0.0, UNRESOLVED / `accept-lacks-qualifying-evidence` (`PolicyV2Spec.scala:438-468`); control ({statistics, oxford} vs {oxford} = 0.5) → ACCEPTED (`:470-482`).
- Principled? Classes 1-3 are type nouns, function words and legal-form words; nothing alone names a single institution. "polytechnique", "polytechnic", "politecnico", "hochschule" are institution-type nouns in nearly every name containing them. Effects of removal: (a) a bare proper name such as "École Polytechnique" becomes empty → feature absent → only under-merge (disclosed); (b) two institutions in the same city collapse to their shared location token ("Politecnico di Milano" vs "Università di Milano" → {milano} vs {milano} = 1.0). (b) does not change the gate (without removal the pair still shares "milano"); it raises the score contribution by at most the 1.0 weight; the root cause is the location residual. These four entries are defensible, not a defect.

**R2: closed.**
- `Resolver.scala:789-808` raises a violation only for a (preprint, DOI-member) pair sharing the arXiv ID for which `ExactIdentifiers.workRelation(pw, pa, sw, sa)` holds.
- `workRelation` (`ExactIdentifiers.scala:295-299`) is the exact pairwise rule: arXiv the only authoritative agreement, DOI on exactly one side, disagreements between record keys only, side without a DOI has preprint evidence.
- ID sets from `idsOf(member).authoritative`, same source as `decide` (`:288-289`). Extra `preprints` and `withDoi` filters redundant but consistent.
- Reviewer's CoRR plus DBLP-key input stays ACCEPTED with 0 violations (`PolicyV2Spec.scala:339-377`).
- A1 control intact: in `PolicyV2Spec.scala:323-336` the pre–oaVor pair satisfies `workRelation`; the test asserts the `component-violation:version-of:2101.00031` code specifically, not just the downgrade, and 2 downgraded edges.
- Failing on repair-02 code rests on the agent's pasted output (`Conflict did not equal Accepted …`), consistent with the old block's behaviour as reviewed in review-report-03.

**R3: closed.**
- `ComponentGraph.scala:175-184` builds one ascending edge list per block in a single pass; `edgesIn` concatenates lists for disjoint blocks and sorts: no duplicates, deterministic. Assumes every edge has a block (`blockOf >= 0`), guaranteed by the Tarjan pass.
- Cost statements now accurate: `ComponentGraph.scala:15-21` build O((V+E) log(V+E)), tree path ≤ 2b+1 nodes; `Resolver.scala:732-738` many-terminal violation costs the sum of tree paths, version-of O(preprints × DOI members). Marking cost bounded by output size; a huge single block marked many times is inherent, not hidden.
- Correctness half of the test compares per-block lists with a naive filter on a graph with cycles, bridges and two components.
- Flake risk of the 60 s bound: low. Only the marking loop is timed; ~17x headroom at 3.5 s vs old 1388 s. Still a wall-clock assertion (n3).

**N1: closed.** `PolicyV2Spec.scala:484-508`: shipped policy, Y. Wang / L. Wang input, score ≥ 0.95, `authors.overlap` = 0 → UNRESOLVED; same pair ACCEPTED under v1. Comment at `:511-512` corrected.

**N2: closed** (`ExactIdentifiers.scala:81-87`).

**N3: closed** (`Resolver.scala:715-720`).

**N4: closed.** `NoLabelLeakageSpec.scala:153-191` runs `realPath` with no symlink in five cases (existing anchor, multi-segment missing tail, `..` normalization, labels segment in the tail, relative path) and checks nothing was created; real-path branch exercised via a resolver wrapping `realPath`. Temp directory only; never touches the real `gold/labels`.

**Regressions.**
- v1 unchanged: every new branch gated; `featureParams` refused for v1.
- Over-merge: none introduced. Stopword removal can only lower Jaccard or make the feature absent, except where location tokens remain. Narrowing R2 restores only edges the pairwise rule already accepted on two agreeing namespaces.
- Under-merge: generic-only affiliation names disclosed.
- Label leakage: none. Only "labels" matches in main code are `LabelPathGuard`, the eval package, `GoldEvalCli`, and prose in `ErVersions:44`. GoldEvalCli still defaults to hold-out only (`GoldEvalCli.scala:44`, `:89-91`). Stopword list contains no "label" token.

**Ownership.** `git status` (repair-03.md) shows only `?? modules/entity-resolution/` for this repair; `datasets/**` changes are dataset-engineer's and predate it. v1 sha256 `52bc3ab6…bce` pinned by a test and confirmed by the orchestrator. Queue hashes unchanged per orchestrator (`729f9950…e175`, `865cd206…bd4d`, `ce92d7eb…12eb2`).

### Findings (owner for all: entity-resolution-engineer)

**m1. Minor: the stopword list misses ASCII-transliterated and non-Latin forms of its own class 2 words.**
- Where: `er-policy-v2.json:101-114`, applied at `Features.scala:286`.
- Failure input: "Universitaet Stuttgart" vs "Universitaet Bonn" → {universitaet, stuttgart} vs {universitaet, bonn}, Jaccard 1/3 > 0, qualifies the A2 accept. The R1 failure again for German spellings without umlauts, common in older and ASCII-only affiliation strings. Same for "fuer" (vs listed "fur"). Non-Latin forms are kept by `ErNormalize.text` and not listed (e.g. Cyrillic "университет", "институт").
- Impact: homonyms at different institutions sharing only a generic word are accepted without other evidence — what the human's R1 decision was meant to stop.
- Suggested fix: add transliterated forms (at least "universitaet", "fuer"); add the main non-Latin type nouns or document that they are not covered; add a FeaturesSpec case.
- If the human removes `affiliation.name_similarity` from `acceptRequiresAnyOf` (recommendation below), this becomes nit-level (score only).

**n1. Nit: `ErVersions.scala:42-43` states the absence rule wrongly.** It says the feature is "absent when either name keeps no other token"; the implemented rule (correct at `Features.scala:140-142`, tested at `FeaturesSpec.scala:367`) works per name pair: absent only when no pair is comparable. Reword.

**n2. Nit: the R2 test comment says the old post-pass raised a violation on {P, C}.** `PolicyV2Spec.scala:343-344`. C (Crossref, DOI only) has no arXiv ID and could never be a version-of member; the agent's own failure output shows a single version-of code on P–S. Correct the comment.

**n3. Nit: test hygiene.** (a) `PolicyV2Spec.scala:257` is a wall-clock bound; a step-count assertion (e.g. `edgesIn` result size against calls, or an instrumented counter) would be deterministic; or a 300 s bound would still distinguish the old 1388 s. (b) `NoLabelLeakageSpec.scala:156` creates a temp directory never deleted; at `:190` the `Files.list` stream is never closed.

### Unverified questions (carried)
1. Is an S2 venue of "ArXiv" or "arXiv.org" reliable preprint evidence? (review-report-03 Q1)
2. Do DBLP www profiles list bare names as variants? (review-report-03 Q2)
3. Do French "UMR nnnn" unit codes, and "CNRS" as a shared umbrella token, act as generic shared tokens in real affiliation strings? Not measured; same class as the R1 residual.

### Human decisions (not defects)
1. **R1 residual (disclosed by the agent).** Shared location, discipline and qualifier tokens still qualify an accept: "Department of Computer Science, X" vs "…, Y" → 0.5; "Technical University of Munich" vs "… of Denmark" → 1/3; "National University of Singapore" vs "Seoul National University" → 1/3; address strings both ending in a country name. A minimum value per qualifying feature does not close this ("Department of Computer Science" alone on both sides gives 1.0). **Recommendation:** in er-policy-v2, remove `affiliation.name_similarity` from `researcher.acceptRequiresAnyOf`, and probably from `llmRequiresAnyOf` too; keep it as a scored feature and let `affiliation.id_overlap` (institution IDs) be the only affiliation-based qualifier. Alternative: keep it and accept and document the residual in human-gate.md. Either way, **decide before the first GoldEvalCli run**; changing v2 after seeing hold-out numbers would contaminate the hold-out.
2. **er-features-v2 corrected in place** (`ErVersions.scala:43-44`), although `ErVersions.scala:6` says definitions are never edited in place. Acceptable because all fixes go into v2 and v2 is unevaluated. Record in human-gate.md that the v2 feature definition is now final; any change after evaluation uses a new version.
3. Carried from review-report-03: the authoritative-author-ID under-merge, and the manifest `runId` differing from what the current policy file would produce (only `policyVersion` is cross-checked).

### May the first gold evaluation run?
**Yes.** Once labels exist, GoldEvalCli may run with `--policy er-policy-v2` on the hold-out partition only (the default; no `--include-calibration`), on one condition: the human first records a decision on the R1 residual (human decision 1), and m1 is fixed if the affiliation name stays a qualifying feature. Any v2 change after that run needs a new policy version and must be disclosed.

## 7. Handoff to orchestrator
- entity-resolution-engineer: m1, n1, n2, n3. Fix m1 before GoldEvalCli unless the human removes `affiliation.name_similarity` from `acceptRequiresAnyOf`; in that case apply that policy change instead, in er-policy-v2, with a test. Nits in the same repair.
- human: decide the R1 residual before the first evaluation; record in human-gate.md that the v2 feature definition is final; labeling continues unaffected (queue files frozen and policy-independent).
- No other owners affected.
