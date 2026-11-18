# Agent report 68: hadoop-engineer, work order hadoop-h7 (Phase 15: fail fast on a missing dtd-path, D-08 item 5)

The orchestrator archived this final report from the subagent hand-back (condensed).

Results label (M5): FIXTURE. STATUS: edits complete; TESTS PENDING (no sbt or Metals, as ordered; nothing compiled, formatted or run).

Behaviour: DblpExtractJob.run fails with a fixed IllegalArgumentException (`DblpExtractJob.MissingDtdMessage` plus `(input: <path>)`; names the setting and path, never file contents) when `scholarchain.hadoop.dblp.dtd-path` is unset or blank and an input prologue's DOCTYPE has a SYSTEM or PUBLIC identifier and no internal subset. The check runs in the driver after the idempotency guard returns "Run" and before newJob (fails once, deterministically, inputs checked in sorted path order, before submission and before any output directory exists; a per-mapper failure would retry per mapreduce.map.maxattempts). A rerun whose output already has _SUCCESS is skipped without the check.
Files (modules/hadoop): modified src/main/.../dblp/DblpEntities.scala (`externalDoctypeWithoutSubset(head)`, false when the head ends inside the DOCTYPE), DblpXmlInputFormat.scala (`inputFiles(job)`, sorted), DblpExtractJob.scala (`MissingDtdMessage`, `requireDtdPath`, call in run); created src/test/.../dblp/DblpDtdPathRequiredSpec.scala (synthetic fixtures).
Unchanged: internal subset without dtd-path (also with a SYSTEM identifier) works; dtd-path set works; no DOCTYPE works (only predefined and numeric references resolve; `&uuml;` records rejected MALFORMED_SYNTAX; job does not fail).
Tests: SYSTEM-only, PUBLIC-only and gzip SYSTEM-only without dtd-path fail with the message and no output; lexing unit test; SYSTEM-only with dtd-path succeeds (plain and gzip, `&uuml;` resolved); internal subset without dtd-path succeeds; no DOCTYPE: `&uuml;` records rejected, an `&amp;` plus numeric-reference record accepted; failure messages contain neither the author `SECRETNAME` nor `uuml`. No existing test relied on the old behaviour (sample.xml has an internal subset). Uncertainty: the expected author `A & B C` depends on the normalizer.
## Test run after the D-10 sbt go (2026-11-16)
`sbt -batch "hadoop/scalafmt" "hadoop/Test/scalafmt" "hadoop/test" "hadoop/scalafmtCheckAll"`: exit 0 on the first run, no code changed after the edit; hadoop/test 168 run, 168 succeeded, 0 failed/canceled/ignored/pending (was 161); format tasks success; the `A & B C` normalizer expectation passed. sbt check not run. STATUS now COMPLETE (module scope).

Next (as written before the run): run hadoop/scalafmt, hadoop/Test/scalafmt, hadoop/test, hadoop/scalafmtCheckAll when allowed. infra-a6 adds dtd-path to the EMR step args.
