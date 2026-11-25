# Phase 5 review report 05: code-reviewer, focused re-review of repair-04

Assembled verbatim by the orchestrator from the subagent's final report. Agent-generated; not a human decision.

---

## 1. Summary

Scope: focused re-review of Phase 5 repair-04, limited to `modules/entity-resolution/**`. Nothing under `gold/labels/` was read, listed, opened or Grepped; Grep searches were rooted at `src/main` and `src/main/scala` only.

Files read: `docs/agent-runs/phase-05/review-report-04.md`; `docs/agent-runs/phase-05/repair-04.md`; `er-policy-v2.json` (whole); `ErVersions.scala` (whole); `ComponentGraph.scala` (whole); `MatchPolicy.scala:30-64`; `Resolver.scala:325-364`, `:560-590`; `Features.scala:134-145`, `:276-296`; `PolicyV2Spec.scala:1-130`, `:200-600`; `MatchPolicySpec.scala:25-134`; `NoLabelLeakageSpec.scala` (whole).

**Verdict: APPROVE.** Decision 1 is applied exactly; n1 and n2 are fixed. Each decision-1 test asserts an outcome and would fail on the repair-03 policy. v1 untouched; no over-merge or label-leakage regression found. Two caveats: n3(a) now gives a deterministic count, but the count is tautological, so it does not prove the work is proportional to the output (minor); n3(b) is correct, with one nit.

## 2. Artifacts changed
none (read-only reviewer)

## 3. Tests/commands run
none (no Bash). Evidence: the files above, read directly; from `repair-04.md`, the orchestrator's checks (marker FRESH, exit 0; `git status --porcelain`; sha256 v1 `52bc3ab6…bce`, v2 `2eab6a44…101e`, queue `729f9950…e175` / `865cd206…bd4d` / `ce92d7eb…12eb2`) and the agent's pasted sbt output (pre-change run 2 passed, 5 failed; `D1 control` failing on repair-03 at `:562`; final `sbt check` exit 0, entityResolution 143 passed, 0 failed, 1 canceled).

## 4. Gate status
**APPROVE**: critical 0, major 0, minor 1, nit 2.

## 5. BLOCKED-ON
none

## 6. Open issues

### Checks in the order requested

**1. `er-policy-v2.json:28-40`: verified.** `llmRequiresAnyOf` = [coauthor.overlap, affiliation.id_overlap, work.linked, id.asserted.agree, citation.overlap]; `acceptRequiresAnyOf` = the same without id.asserted.agree. `affiliation.name_similarity` keeps weight 1.0 (`:18`). Everything else unchanged and pinned: stopword block `:99-112` same layout as review-04, size 102 pinned at `MatchPolicySpec:114`; thresholds, bias and weights match v1 apart from asserted-ID weights (`MatchPolicySpec:44-57`); work lists pinned (`MatchPolicySpec:106-109`). No main code reads `affiliation.name_similarity` by name except the feature definition (`Features.scala:23,337`); no other path treats it as evidence.

**2. `PolicyV2Spec:491-580`: verified.**
- `:517` asserts feature = 0.5, score ≥ accept threshold, UNRESOLVED/PROBABILISTIC, `accept-lacks-qualifying-evidence`, `rule:accept-evidence`. On repair-03, 0.5 > 0 qualified the pair at `Resolver.scala:573` → ACCEPTED, so the test fails there.
- `:530` asserts score in band (`Band.contains` is `[low, high)`, `MatchPolicy.scala:23`), `id.asserted.agree` absent, 0 model calls, `llm-ineligible-no-non-name-evidence` (`Resolver.scala:340-347`). On repair-03 the gate passed on name_similarity → 1 call.
- Removing the profile assertion in the LLM test is valid and necessary: `id.asserted.agree` is in `llmRequiresAnyOf`, so with it present the pair is eligible whatever its affiliation. The `:545` precondition guards this; the A2 LLM test at `:448-457` still covers the asserted case.
- R1 control at `:491-510` correctly inverted to UNRESOLVED, with the 0.5 value and score preconditions kept.
- D1 control `:552-578`: first half isolates `id_overlap` (neither printed names (1.0) nor the assertion qualifies any more); second half (different IDs, identical names) fails on repair-03 per the agent's pasted output at `:562`; it asserts only `!= Accepted` — adequate, not maximally specific.

**3. `MatchPolicySpec:90-115`: verified.** All four lists pinned exactly; the only `affiliation.*` entry in either researcher list is `id_overlap`; weight 1.0 and stopword count 102 pinned; `:74` adds name_similarity to the exclusion list.

**4. `ComponentGraph.scala:183-196` with `PolicyV2Spec:222-267`.** `edgesIn` keeps its behaviour (delegates to `edgesInCounted`, same `blocks.iterator.flatMap(blockEdges).toVector.sorted`; correctness half `:237-242` still compares against a naive filter). Count deterministic (`out` forced by `.toVector` before `examined` is read; sorted result independent of Set iteration order). Does not prove work proportional to output: see m1-r04.

**5. `NoLabelLeakageSpec:44-60`, `:233`: verified.** `entryCount` closes the stream in `finally`. `withTempDir` cleans up in `finally`, so also on failure or `assume` cancellation. `Files.walk` without `FOLLOW_LINKS`: links visited as entries, never traversed; `deleteIfExists` removes the link, not its target. Deepest first by name count, correct since everything walked lies under the root. `:233` proves removal after a failing body. All three temp-dir tests use the helper (`:124`, `:178`, `:218`). Nit n1-r04.

**6. `ErVersions.scala:37-60`: verified.** n1 wording `:43-46` matches the per-pair rule (`Features.scala:286-295`, `:140-142`). m1 residual `:53-59` accurate; "cannot by itself turn UNRESOLVED into ACCEPTED or send it to the model" holds under both gates (it can still raise the score of a pair with another qualifying feature; "by itself" covers that). Finality `:48-51` declares er-features-v2 final; no equivalent record or mechanical pin for er-policy-v2 (n2-r04).

**7. Regressions: none found.** Policy change can only turn ACCEPTED into UNRESOLVED, or an LLM-eligible pair into ineligible; cannot over-merge. ComponentGraph change is instrumentation only. v1 unaffected (byte-pinned `MatchPolicySpec:35-36`, sha256 unchanged per orchestrator, no gates `MatchPolicy.scala:233-237`). No label leakage. Under-merge for sources without institution IDs disclosed.

**8. Ownership: verified.** All modified files under `modules/entity-resolution/**`; orchestrator's `git status` shows only the pre-existing `datasets/**` changes, `docs/agent-runs/phase-05/` and `modules/entity-resolution/`; v1 and queue hashes match repair-03.

### Findings (owner for all: entity-resolution-engineer)

**m1-r04. Minor: the n3(a) step count is tautological, and the scale test no longer detects an R3 regression.**
- Where: `ComponentGraph.scala:190-196` (counter increments in `.map` after `flatMap`, so it counts output elements); `PolicyV2Spec.scala:255`, `:263`.
- Failure scenario: someone rewrites `edgesInCounted` back to the repair-02 form, scanning every edge per call (`blockOf.indices.filter(e => blocks(blockOf(e)))`), keeping the counter on the filtered result. `steps == es.size` and `examined == marked` still hold; the test passes at 2×10^10 operations.
- Why: the code's own comment (`:187`) says the count equals the result size, so the `steps` assertion adds nothing beyond `es.size == 1`. The wall-clock bound it replaced was the only check able to catch this.
- Impact: a previously reviewed performance defect (R3) has no regression test. Correctness unaffected; current implementation verified by reading.
- Suggested fix: keep the deterministic checks and add either a generous wall-clock bound (e.g. 300 s, as in review-04), or a counter measuring work independently of output (e.g. `blockEdges` arrays accessed plus their lengths, asserted against the number of requested blocks); document that an in-implementation counter only certifies the current implementation.
- Does not block the gold evaluation (test code only; v2 behaviour unchanged).

**n1-r04. Nit: a cleanup failure in `withTempDir` hides the body's failure.** `NoLabelLeakageSpec.scala:56-61`. If `Files.walk` or `deleteIfExists` throws in `finally` (e.g. a file still held open on Windows after a failing CLI call), the cleanup exception replaces the original assertion failure. Fix: catch cleanup exceptions and `addSuppressed` them onto the body's exception, or rethrow the body's exception first.

**n2-r04. Nit: er-policy-v2 is declared final, but nothing enforces it in code.** `MatchPolicySpec.scala:35-36` pins only v1; `ErVersions.scala:48-51` records finality for er-features-v2 only. v2 has been edited in place four times; another in-place edit after the first GoldEvalCli run would pass `sbt check` silently (only `policyVersion` is cross-checked). Fix: pin `sha256:2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e` in a test as for v1, and state policy finality next to feature finality. If applied, do so before the GoldEvalCli run. Test and doc change only; does not alter the policy bytes.

### Human decisions (not defects)
1. Decision 1 (R1 residual: name similarity score only) applied as decided; known cost is under-merge for sources without institution IDs; gold evaluation will show the effect on PROBABILISTIC recall.
2. Decision 2 (m1 not fixed, score-only) accurately recorded at `ErVersions.scala:53-59`.
3. Record in `human-gate.md` that er-features-v2 and er-policy-v2 (sha256 `2eab6a44…101e`) are final before the first GoldEvalCli run.
4. Carried unchanged: profile IDs features only; VERSION_OF requires preprint evidence; hold-out only; minors 9 and 10 deferred; authoritative-author-ID under-merge; manifest `runId` differs from the current policy digest (only `policyVersion` cross-checked).

### Unverified questions (carried)
1. Is an S2 venue of "arXiv" reliable preprint evidence?
2. Do DBLP profiles list bare names as variants?
3. Do UMR and CNRS act as generic tokens? After decision 1, score only.

### May the first gold evaluation run?
**Yes.** Once labels exist, GoldEvalCli may run with `--policy er-policy-v2` on the hold-out partition only (default, without `--include-calibration`), provided: the human first records in `human-gate.md` that v2 is final, with its digest; n2-r04, if applied, lands before the run; any v2 policy or feature change after the run gets a new version and is disclosed. m1-r04 and n1-r04 may be repaired before or after the run (test code only).

## 7. Handoff to orchestrator
- entity-resolution-engineer: m1-r04 (`ComponentGraph.scala:190-196`, `PolicyV2Spec.scala:255,263`): restore a regression check that detects scanning. n1-r04 (`NoLabelLeakageSpec.scala:56-61`). n2-r04 (`MatchPolicySpec.scala:35-36`, `ErVersions.scala:48-51`): pin the v2 digest, preferably before GoldEvalCli. Any repair is a source change: `sbt check`, then a fresh marker check by the orchestrator.
- human: record decisions 1-3 in `human-gate.md`; finish labeling (queue files unchanged and policy-independent).
- No other owners affected.
