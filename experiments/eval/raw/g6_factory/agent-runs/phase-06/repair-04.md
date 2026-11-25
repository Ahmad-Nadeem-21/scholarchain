# Phase 6 repair-04: spark-engineer, adoption of the core contracts plus all open Spark findings

Assembled by the orchestrator. The owner's report below is a **faithful summary, labeled as such**, of spark-engineer's final report from 2026-10-14; it is not verbatim. Agent-generated, not a human decision.

## Trigger
- `review-report-03.md` new m1: Spark stamped `researcher-metrics-v2` but built cmp, cmty and pth IDs with its own formulas.
- `review-report-02.md` m3 and m4 (run-level checks).
- `review-report.md` M1, M2, M3, m2-m5, m7-m10 and n1-n6.

## Owner
spark-engineer (`modules/spark/**`).

## Human decisions in force
- M1: flag and audit.
- M2: anchor on a source person key.
- Prefix reuse: accepted.
- `researcher-metrics-v1`: stays readable.
- The two domain-engineer comment nits were NOT given to spark-engineer, because of ownership. They were routed as repair-07.

## Work order summary
- **(A)** Core `ComponentId`, `CommunityId` and `PathId` replace `SparkIds`.
- **(B)** v2 researcher IDs via `personKeyOrNone`, with contested keys computed run-wide, then `ofCluster` or `unlinked`.
- **(C)** Metrics v2.
- **(D)** Run-level checks for "all IDs anchored (v2)" and "one ID per cluster", plus an equivalence test against `ResearcherAnchor.assign`.
- **(E)** M1, M3, m2-m5, m7-m9 and n1-n6.
- Do not edit `tests/**`. Report BLOCKED-ON test-engineer if only `tests/**` fails.

## Files changed
- Created: `pipeline/Anchors.scala`, `src/test/.../pipeline/AnchorSpec.scala`.
- Modified:
  - `README.md`, `SparkAnalytics.scala`, `common/Udfs.scala`, `config/SparkJobSettings.scala`, `graph/Algorithms.scala`;
  - `pipeline/{Analytics, CoauthorGraph, Export, Identity, InputDigests, PathStage, RunContext, RunReport, Summaries, Temporal}.scala`;
  - tests `ContractSpec`, `PipelineSpec`, `graph/KnownGraphSpec`, `testkit/Fixture`.

## Diff
None archived: `modules/spark/` is untracked and there was no snapshot before this repair. `review-report-04.md` reviewed the whole module.

## Owner's report (faithful summary)
- **STATUS:** BLOCKED-ON test-engineer. Everything in `modules/spark/**` was done, with `sparkAnalytics/test` at 47/0. The full check exited 1, with only 12 failures, all in `tests/**`, all caused by the intended contract change (v1 IDs, the old allowlist, the old temporal rule).
- **Iterations:**
  - compile: exit 1, a nested comment, fixed;
  - `spark-r04-test1.log`: 25/22, a dropped `workSource` column, fixed;
  - `spark-r04-test2.log`: 21/2, a fixture issue and `attempt`/`codeVersion` in the digest, fixed;
  - `spark-r04-test3.log`: 47/0.
- **Full check** (`evidence/spark-r04-check.log`, `commands.md` run 5): crossModuleTests 281/12.
- **Resolutions, each with its covering test, as listed in its table:**
  - core graph IDs;
  - M1: the `identity/internal_disagreements` table and `LINKED_WITH_INTERNAL_DISAGREEMENT`;
  - M2: `Anchors.scala`;
  - M3: provenance on all 36 exported tables;
  - m2: listener detach and config restore;
  - m3: run-scoped checkpoints deleted on COMPLETE;
  - m4: manifest status fields;
  - m5: digest exclusions, with `codeVersion` and `attempt` also excluded;
  - m7: broadcast Hadoop conf;
  - m8: null deltas;
  - m9: delimited source text;
  - n1-n6;
  - review-02 m3/m4 invariants.
- **Assumptions:**
  - the community metric version reuses the existing `metricVersion` setting;
  - CONFLICT and rule-path REJECTED keep their invariant;
  - reliable stage cuts are kept, with a justification.
- **Hand-offs:**
  - test-engineer: fixtures and allowlist;
  - storage-engineer: manifest status;
  - infra-engineer: checkpoint cleanup inventory;
  - rag-engineer: `source_*` fields are untrusted;
  - entity-resolution-engineer: the M1 upstream post-pass.

## Gate rerun evidence
- `evidence/spark-r04-check.log` (run 5): exit 1, `tests/**` only.
- After repair-05, run 6 (`evidence/te-r05-full-check.log`): EXIT=0, FRESH.

## Before routing on
The orchestrator traced every consumer of the config digest at the human's request (`decisions.md` D-01 context). That analysis was later corrected in D-02.

## Review
`review-report-04.md`: REQUEST_CHANGES. Every prior finding was resolved; the open issues were MAJ-1, a test-guard defect that does not affect production, and MIN-2, the `summaryId` keying premise.

## Outcome
Resolved, with follow-ups in repair-05, repair-06, repair-09 and repair-11.
