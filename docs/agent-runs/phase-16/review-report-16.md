# Phase 16 v2: code-reviewer pass on the retrieval pilot parse-error fix (P16-V2-R10), assembled by the orchestrator

## Trigger

The human ran the retrieval pilot:

`run_retrieval.py ... --label "REAL-DATA (LOCAL)" --k 10 --limit 5 --approved-by "..."`

It printed only `error: Extra data: line 1 column 3 (char 2)` and stopped before any AWS spend. `--dry-run` succeeded.

## Root cause

Verified by rag-engineer, who captured the services main's stdout in `--serve --no-aws`:

- logback-classic 1.5.18 on the services classpath has no configuration, so it defaults to DEBUG on stdout.
- The first stdout line from Parquet was `19:13:06.254 [main] DEBUG org.apache.parquet.hadoop.ParquetFileReader -- File length 654871`.
- That line reached the bridge's first protocol read, `meta()`. `json.loads` parsed `19` and then failed on the `:`.
- The harness's handler printed only the exception message.

## Changes

**rag-engineer P16-V2-R5**

- The bridge passes `-Dlogback.configurationFile=modules/rag/tools/logback-stderr.xml`: all logs go to stderr, root level WARN.
- Non-protocol stdout lines are skipped, counted and echoed to stderr.
- `{"ok"` lines are parsed strictly. A bad line raises an error with its source, the line and a traceback.
- At most 2000 lines are skipped per response.
- Bridge tests: 9/9.

**experiment-engineer P16-V2-X7**

- The harness's `report_failure` names the stage, the offending text and the traceback, and states whether OUT exists.
- `read_jsonl` errors name the file and line.
- New `test_run_retrieval_errors.py` (11 tests). E suite: 69/69.

## Verdict

**APPROVE** (critical 0, major 0, minor 3, nit 4).

What holds:

- The root cause is consistent. The dry run returns before the child process starts (`run_retrieval.py:157`).
- The logback override uses an absolute path and is passed as a list element. Only `logback.configurationFile` counts as already set.
- The skip policy cannot drop a real response, because the Scala writer always emits compact `{"ok"`-first JSON (`OfflineProtocol.scala:98-104,128,133`).
- `except Exception` does not catch KeyboardInterrupt or SystemExit, and OUT is never created partially.
- **LocalVectorLoadMain is not affected.** Its driver outputs show the SLF4J NOP logger, with no DEBUG lines, bucket, host or account. This corrects the orchestrator's earlier guess that the running load was writing AWS SDK DEBUG lines.
- Ownership is clean.

## Findings

| # | Sev | Owner | Finding |
|---|---|---|---|
| 1 | minor | rag-engineer | `bridge:111-126` can hang or fall out of step. A stray `print` with no newline before a response is skipped together with the response. `readline()` has no timeout. Fix: treat `{"ok"` found mid-line as a desync error, and add a per-response deadline. |
| 2 | minor | rag-engineer | `bridge:80-81,121`. No run-time check that the logback XML exists. If it is missing, DEBUG output comes back to stdout, and skipped lines are echoed to stderr unredacted (they could include AWS SDK request data). Fix: fail fast if the file is missing, and optionally redact the echo. |
| 3 | minor (pre-existing) | service-engineer (or build-engineer) | The services runtime ships no `logback.xml` (`build.sbt:288`, `docker/services/Dockerfile:34`). The deployed REST service and the bare offline main log DEBUG to stdout, and on ECS that goes to CloudWatch: unbounded volume and request metadata. Unverified: if the Apache HttpClient header logs reach logback, `Authorization` and `X-Amz-Security-Token` could be logged, which would be critical. |
| n1 | nit | experiment-engineer | The exit-code docstring does not cover the change from 1 to 2 for unexpected errors (`run_retrieval.py:37,181`). |
| n2 | nit | rag-engineer | The non-object branch cannot be reached, and its test exercises the malformed-JSON path instead (`bridge:132-133`, test `:120-123`). |
| n3 | nit | rag-engineer | `test_the_old_failure_text_is_gone` duplicates `:138` and would pass if error reporting broke. |
| n4 | nit | experiment-engineer | The whole-file `json.loads` snippet shows the file head, not a window around `e.pos` (`run_retrieval.py:106`). |

## Unverified

- The services Runtime classpath was not inspected for a commons-logging to SLF4J bridge (affects finding 3).
- The NOP logger on the storage classpath hides SDK WARN and ERROR messages.
- The OldBridge shim could not be compared with HEAD.
