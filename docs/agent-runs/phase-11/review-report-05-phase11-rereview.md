# Review report 05: code-reviewer, Phase 11 re-review of the repair loop

The orchestrator archived this from the reviewer's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **Scope:** the repairs after review-report-04: S-8, R-R4, S-9s, RD-4, R-S2, R-H2, R-E1, S-9 and T-F.
- **Verdict:** **REQUEST_CHANGES**. 0 critical, 0 major, 6 minor, 4 nit.
  - 3 of the minors block only because the orchestrator routed config echoes as security-class findings (D-02).
  - If the human reclassifies config echoes as backlog (review-report-04 human decision 7), **nothing blocks and the verdict becomes APPROVE.**

## P2-M1: closed (verified end to end)

- **Storage:** the reference is re-ensured on Replay with any request ID and on recordAnswer and recordFailure, including AlreadyApplied. It is read first, and a different item is never replaced.
- **rag:** the hook is called at all sites, and a throwing hook is contained.
- **services:** a counter and a closed log event with 4 fields.
- **Tests:** T-F's `ServicesQueryRefSpec` repairs the reference through a real replay with a new request ID, and through the terminal write.
- **No regressions** against the D-C5, D-C1, D-C2 and D-B1 fixes or the breaker.

## Blocking only if config echoes stay security-class (each minor, single owner)

| # | Where | Echo | Owner |
|---|---|---|---|
| B1 | `modules/core/.../config/ServicesConfig.scala:375-376` | A relation message prints both configured numbers ("23999 is below 6 x services.max_question_chars 4000"). The digits sentinel `918273645` is outside these keys' ranges, so no test fires. | domain-engineer |
| B2 | `modules/spark/.../config/SparkJobSettings.scala:184, 187, 191` | `must be >= 1, got $v`, plus `maxPathQueries` and `maxInputFiles`: numeric echoes. Only string sentinels are tested. The comment at `:163` is stale. | spark-engineer |
| B3 | `modules/hadoop/.../HadoopPipeline.scala:53` | `unknown stages: ...` prints the CLI stage arguments raw, unescaped (a line feed can forge a log line). | hadoop-engineer |

## Backlog

- **N1:** the updated `DynamoRunLoaderSpec` pin is weaker. It should also assert the error type, and that the message names the snapshot field and rule. Owner: storage.
- **N2:** at `begin` on a new incarnation, a reference integrity conflict is still Left after the session is committed as RECEIVED. The key is then wedged until its TTL. This predates S-8 and is reachable only by tampering. Owner: storage.
- **N3:** services classifies the warning kind by parsing storage's text. `QueryRefWarning` should carry a `transient` flag. Owners: rag, then services.
- **N4:** stale Scaladoc in `QueryRef.scala:165-167` and `QuerySession.scala:575-576`. Owner: storage.
- **N5:** the best-effort `recordFailure` in `storeFailed` drops its status. Owner: rag.
- **N6:** stale "escaped" wording in `SnapshotLabelSettingsSpec`. Owner: spark.
- **N7:** `Resilience.scala:257-258` has a deadline comment that is still partly stale. Owner: services.

## Status of the original findings

| Finding | Status |
|---|---|
| P2-M1 | closed |
| P1-M1 / P3-m6 | closed |
| P1-M2 | closed for the listed lines; B3 is a new instance |
| P1-M3 | closed for the listed lines; B2 remains |
| P1-M7 | mostly closed; B1 slipped past the sentinel |
| P1-N5 | closed |
| P3-m1 | closed |
| P3-m2 | closed |
| P2-m2 | closed, with residual nit N7 |
| P2-n2 | closed |

## Questions (not findings)

- **Q1:** are file paths covered by D-C4? Spark removed them, but these still echo paths:
  - `DblpExtractJob.scala:59, 85, 96`, the DTD path;
  - `GoldEvalCli.scala:51` and `:59`, a path plus `getMessage`.
- **Q2:** `StableIds.scala:192, 275, 299` echo configured policy versions. Unverified whether config rejects them first.
- **Q3:** `QueryRef.scala:283` compares the stored and rebuilt items with `==` on every Replay and terminal write. If a real DynamoDB round trip changes number formatting, every write would be counted as `integrity`. Check this in the adapter step.
- **Q4:** for the new no-echo specs, failure without the change was not shown (the same point as P3-Q1).
