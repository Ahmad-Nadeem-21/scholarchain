# Phase 5 review report 06: code-reviewer, focused re-review of repair-05

Assembled verbatim by the orchestrator from the subagent's final report. Agent-generated; not a human decision.

---

## 1. Summary

Re-review of Phase 5 repair-05 within `modules/entity-resolution/**` only. Nothing under `gold/labels/` was read, listed, opened or searched. Grep searches were rooted at `modules/entity-resolution/src` and `modules/core/src/main/scala`.

Files read: `docs/agent-runs/phase-05/review-report-05.md`; `docs/agent-runs/phase-05/repair-05.md`; `MatchPolicySpec.scala:1-70`; `ErVersions.scala` (whole); `ComponentGraph.scala` (whole); `PolicyV2Spec.scala:195-299`; `NoLabelLeakageSpec.scala` (whole); `ContentHash.of` at `modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala:59`.

**Verdict: APPROVE.** All three items (n2-r04, m1-r04, n1-r04) fixed as claimed. The only main-code change is instrumentation, and `edgesIn` returns exactly what it did before. No regression found. Two documentation nits remain.

## 2. Artifacts changed
none (read-only reviewer)

## 3. Tests/commands run
none (no Bash). Evidence from `repair-05.md`: the orchestrator's checks (marker FRESH, exit 0; `git status --porcelain`; sha256 v1 `52bc3ab6…bce`, v2 `2eab6a44…101e`, queue `729f9950…e175`, `865cd206…bd4d`, `ce92d7eb…12eb2`); the agent's pasted sbt output (final `sbt check` exit 0, entityResolution 145 passed, 0 failed, 1 canceled; Phase4SampleSpec v1 and v2 tables passing; demo (a) failing at `PolicyV2Spec.scala:251` and `NoLabelLeakageSpec.scala:266`; demo (b) failing at `:281` after 300,008 ms).

Limitation: `modules/entity-resolution/` is untracked, so no git diff. "Nothing else changed in main code" confirmed only by reading the changed region and finding the sole production caller of `edgesIn` (`Resolver.scala:813`).

## 4. Gate status
**APPROVE**: critical 0, major 0, minor 0, nit 2.

## 5. BLOCKED-ON
none

## 6. Open issues

### Checks in the order requested

**1. n2-r04: verified.** `MatchPolicySpec.scala:44-55` pins v2 exactly as v1 at `:28-36` (same resource loader, CR stripped, `ContentHash.of` = `"sha256:" + sha256Hex(UTF-8)`). The pinned digest equals the orchestrator's raw-file sha256 `2eab6a44…101e`, so the file has no CR bytes. `ErVersions.scala:53-57` correctly says that after the first gold evaluation any change to weights, thresholds, bands, qualifying lists, rules or feature parameters needs `er-policy-v3`, never an in-place edit. The pin is stricter (fails any edit now), consistent with the statement; see n1-r05 for wording.

**2. m1-r04: verified.**
- Work counted independently of output: `ComponentGraph.scala:195-203` adds `1 + es.length` per per-block array read, before sorting or returning.
- `edgesIn` output identical: each edge belongs to exactly one block (`blockEdges` built from `blockOf` at `:175-178`), so concatenating requested blocks' arrays gives the same multiset as `blocks.iterator.flatMap(blockEdges)`; `.sorted` on `Int` gives the same `Vector`; out-of-range still throws via `blockEdges(b)`; sole production caller `Resolver.scala:813` uses `edgesIn` unchanged.
- Main-code change instrumentation only: `private[er]`, no other side effects.
- Expected work on the small graph derived independently: `PolicyV2Spec.scala:246` computes `blockSize` from `blockOf`, not from the counter; `:251` asserts work = k + Σ block sizes; `:254-255` cover all-blocks and empty cases; correctness checks at `:237-242` still compare against a naive filter.
- 300 s bound catches a scanning rewrite even with a faked counter: checked after every call (`:280-284`), timer starts after graph build; scanning costs ~400k checks per call, crossing 300 s after ~10^4 calls, well before the 50,000-call loop ends. Demo (b) failed at k=134544 after 300,008 ms, consistent with the 1,388 s measured in repair-02. Counter catches an honest scanning rewrite immediately (demo (a) at `:251`).
- Flake risk acceptable: fixed form ~6 s, ~50× margin.

**3. n1-r04: verified.** `NoLabelLeakageSpec.scala:63-75`: if the body throws (incl. `assume` cancellation), cleanup runs, any cleanup exception attached via `addSuppressed`, body's exception rethrown; if the body succeeds, `cleanup(root)` at `:74` runs outside the try, so a cleanup failure propagates. Links never followed: `deleteTree` (`:51-56`) uses `Files.walk` without `FOLLOW_LINKS`, deepest first, `deleteIfExists` removes the link itself. Test at `:262-286` covers both failure paths, removal of both trees, and the normal return value; demo (a) showed it fails against the old `try/finally`.

**4. Regressions: none found.** No policy, feature or resolution behaviour change. v1 and v2 pins hold; policy hashes unchanged; Phase4SampleSpec tables pass (pasted evidence). `ErVersions` text contains no `labels` tokens or paths (leakage scan `NoLabelLeakageSpec.scala:94-116` would catch them).

**5. Ownership: verified.** Every touched file under `modules/entity-resolution/**`. `git status` shows only the five existing `datasets/**` changes, `docs/agent-runs/phase-05/`, `modules/entity-resolution/`. Policy and queue hashes match the repair-05 values.

### Findings (owner for both: entity-resolution-engineer)

**n1-r05. Nit: `ErVersions.scala:53-54` credits review-report-05 with approving the finality.** Text reads "er-policy-v2 is likewise FINAL, as approved in review-report-05". The reviewer cannot approve finality; review-report-05 only recommended that the human record it. The decision is the human's and is not yet recorded in `human-gate.md`. Scenario: a later reader treats a reviewer report as the authority for freezing v2. Impact: documentation provenance only. Fix: credit the human decision (repair-05, "All three now") and the record in `human-gate.md`; cite review-report-05 only as the source of the pinned digest. The pinned-digest comment at `MatchPolicySpec.scala:50` is accurate.

**n2-r05. Nit: cost statements at `ComponentGraph.scala:19-20` and `:180-181` give `edgesIn` as O(m log m).** The cost is O(k + m log m) for k requested blocks, which is what the new counter measures (k + m). Impact: documentation precision only. Fix: add the k term.

Neither nit blocks the gold evaluation.

### Human decisions (not defects)
1. Record in `human-gate.md` that er-features-v2 and er-policy-v2 (sha256 `2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e`) are final, before the first GoldEvalCli run.
2. Accept the residual risk of the wall-clock bound: possible flake on a machine ~50× slower; a scanning regression takes ~5 minutes to fail under `sbt check`.
3. Carried from review-report-05: decision 1 under-merge; decision 2 score-only residual; hold-out only; minors 9 and 10 deferred; manifest `runId` vs policy digest.

### Unverified questions (carried)
1. Is an S2 venue of "arXiv" reliable evidence of a preprint?
2. Do DBLP profiles list bare names as variants?
3. Do UMR and CNRS act as generic tokens?

### May the first gold evaluation run?
**Yes.** Once labels exist, GoldEvalCli may run with `--policy er-policy-v2` on the hold-out partition only (default, without `--include-calibration`), provided: the human has first recorded v2 finality, with its digest, in `human-gate.md`; the code is unchanged from this review, or any later source change has passed `sbt check` with a FRESH marker; any policy or feature change after the run gets a new version (`er-policy-v3`, plus a new feature version where needed) and is disclosed. Nits n1-r05 and n2-r05 may be fixed before or after the run (documentation only; policy bytes unaffected).

## 7. Handoff to orchestrator
- entity-resolution-engineer: n1-r05 (`ErVersions.scala:53-54`) and n2-r05 (`ComponentGraph.scala:19-20`, `:180-181`). Optional nits. Any fix is a source change: `sbt check`, then a fresh marker check by the orchestrator.
- human: record v2 finality in `human-gate.md`, finish labeling, then dispatch the hold-out-only GoldEvalCli run.
- No other owners affected.
