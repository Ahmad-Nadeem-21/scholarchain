# Phase 16 v2: the final code-reviewer pass over the full Phase 16 v2 diff (P16-V2-R11), assembled by the orchestrator

## Scope and routing rule

**Scope:** everything since `b49b41f`. That covers commits `0833beb`, `56e0bc2`, `8c6e3aa`, `ff35791` and `a4d8d71`, plus the uncommitted Experiment E run, evidence, bridge, `docs/evaluation.md` and the gate draft. The reviewer checked every number in the evaluation against the frozen results it cites.

**Routing rule, human's wording:** "findings on docs/eval only get routed; code findings go to deferred-to-phase-17.md."

## Verdict

**REQUEST_CHANGES** (critical 0, major 1, minor 9, nit 8).

Confirmed:

- Almost every number matches its frozen source. This covers G3 point estimates, CIs, paired differences, call counts and latencies; G2 v3; G1; G4; G5 v3; and G7.
- The required framings hold:
  - graph-only is a ceiling;
  - runtime fused is NOT EVALUATED;
  - real-data P/R is NOT MEASURED;
  - HEAP-SENSITIVITY is never reported as 8g;
  - SF-2 is untested;
  - latency is not like-for-like (293/293 cache hit against 293/293 miss);
  - the pilot is not scored.
- Every new raw and derived directory has SHA256SUMS.
- The committed copies pass the redaction scan.

## Findings and disposition

| # | Sev | Class | Finding | Disposition |
|---|---|---|---|---|
| 1 | **major** | DOCS/EVAL (evidence assembly) | `deferred-to-phase-17.md` silently left out the review-14 and review-16 findings, including the IndexMissing identifier leak and the services DEBUG logging. Review-15:58 falsely said review-14 had been included. | **Fixed by the orchestrator:** review-14, review-16, review-17 CODE, and review-15 nits 8 and 10 sections added. Correction note appended to review-report-15. |
| 2 | minor | DOCS/EVAL | `evaluation.md:374` full-run retrieval cost should be 0.00390022, not 0.00389022. | Routed: documentation-engineer (P16-V2-D7). |
| 3 | minor | DOCS/EVAL | A-4 and A-5 status contradicts itself across the gate draft and `evaluation.md`. | Gate draft fixed (human A-4 statement quoted; A-5 from `0833beb`). `evaluation.md`: D7. `docs/agents.md` text: factory-engineer, only on the human's instruction. |
| 4 | minor | DOCS/EVAL | `:342` calls `researcher_name` "single-target"; only `topic_lookup` is. | D7. |
| 5 | minor | DOCS/EVAL | "Partly the oracle's contribution" understates the data: rank-fusion never beats graph-only and equals it on `community_of_researcher`. | Gate draft fixed; `evaluation.md`: D7. |
| 6 | minor | DOCS/EVAL | `:36` and §1.2 say "no AWS / no JVM" and "G3 fixture only", which the Experiment E run made stale. | D7. |
| 7 | minor | DOCS/EVAL | The human's "sbt check green 2026-11-29" (`a4d8d71`) is not mentioned, and the current check is not frozen. | Gate draft fixed; `evaluation.md`: D7. G7 freeze still open (gate item 2). |
| 8 | minor | DOCS/EVAL | Stale gate-draft statements: "no review on part 1", "(v2, part 1)", "15 review files". | Fixed by the orchestrator. |
| 9 | minor | DOCS/EVAL now + CODE deferred | The code that produced G3 is not pinned, because the runner records HEAD only. | Freeze of post-run file hashes and mtimes: experiment-engineer (P16-V2-X9). Runner change: deferred. |
| 10 | minor | CODE | The services image ships no `logback.xml`, so it logs DEBUG to stdout and on to CloudWatch. | Deferred; it was already review-16 #3. |
| 11 | nit | DOCS/EVAL | `:21` stale manifest caveat. | D7. |
| 12 | nit | DOCS/EVAL | `:227` and `:659` say the v2 M1 figures are not frozen. | D7. |
| 13 | nit | DOCS/EVAL | "Answered 15" should be "ran 15" (11 answered, 4 abstained). | Gate draft fixed; `evaluation.md`: D7. |
| 14 | nit | DOCS/EVAL | The profile name also survives in `VECTOR-LOAD-v2/summary.json` and the driver outputs. | Gate draft disclosure extended. |
| 15 | nit | DOCS/EVAL | The gate-draft heading "worked around the guard" contradicts its own body. | Fixed. |
| 16 | nit | DOCS/EVAL | The QueryVectors ledger charge is a deliberate upper bound (1 GB per call), and this is not stated. | D7. |
| 17 | nit | DOCS/EVAL | Latency: rank-fusion serves 50 hits against vector-only's 10. | D7. |
| 18 | nit | CODE | `freeze_p16v2_x8.py` hardcodes the OS username and the bucket naming scheme. | Deferred. |

## Unverified questions

| # | Question | Where it goes |
|---|---|---|
| Q1 | Were any tool or bridge files edited after the run? | Answered by X9 from file mtimes. |
| Q2 | The S3 Vectors data is still stored (idle cost). | Gate deviation 13 and open item 5. |
| Q3 | Which run is the "green 2026-11-29" `sbt check`? | Gate open item 2. |
| Q4 | The services commons-logging bridge: possible critical. | Deferred, with review-16 #3. |
