# Phase 15 — human gate records (human-owned; agents must not edit)

## s1-exp-a-emr
Approved by Ahmad Nadeem on 2026-11-18: S1 experiment A (EMR two-cluster pipeline, 10k/30k/100k, REAL-DATA) per experiments/S1/run-sheet.md and experiments/exp-a-emr/exp-a-emr.manifest at the S1 commit. Caps: S1 USD 5.50; EMR-phase stop figure per D-17; teardown starts by the run sheet's latest time or immediately on A4/A5/A11. Dev plan checksum: recorded below before apply.

## s1-exp-a-smoke
Approved by Ahmad Nadeem on 2026-11-18: real-data smoke after the S1 load per experiments/exp-a-smoke/exp-a-smoke.manifest.

## s1-exp-s2-scaling
Approved by Ahmad Nadeem on 2026-11-21: the single-session plan (option (a), n10000; D-22) in-session scaling and failure experiments (C, F, D, E as reduced) per experiments/exp-s2-scaling/exp-s2-scaling.manifest at the session commit. Session cap USD 3.50; teardown immediately after; no Neptune snapshot.

## final-run-2026-11-22
Approved by Ahmad Nadeem on 2026-11-22: the final AWS run under the instructor's one-time exception (docs/agent-runs/phase-15/instructor-approval-2026-11-21.md), reusing #s1-exp-a-emr, #s1-exp-a-smoke and #s1-exp-s2-scaling for this run's manifests (exp-a-emr 284c0ad7…, exp-a-smoke 7dfa0d45…, template 9dfd1d42…). Baseline 27.06 gross, ceiling 30.06 including idle through Nov 30, session cap USD 2.00. Local real-data rehearsal PASS before the run (experiments/A/raw/LOCAL-REHEARSAL/). Demo: Foster/Ghadar path; Guo/Li as the identity-uncertainty demonstration. Teardown immediately after.
Manual actions by me, disclosed: (1) `sbt sparkAnalytics/scalafmt` on Inputs.scala and InputDigests.scala (formatting only); (2) renamed the rehearsal helper scripts to *.scala.txt; (3) regenerated the Spark smoke fixture with SMOKE_FIXTURE_WRITE=1 (only the new counter input.oversize-teams.paths_missing changed).
DEVIATION D-36: committed on a targeted gate (scalafmtCheckAll + sparkAnalytics/test) after full gate run 3 was green in every other suite; package.sh run with --skip-check-gate; the full sbt check reruns after the session.
