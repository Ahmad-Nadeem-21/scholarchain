# Review report 07: code-reviewer, 14-R7 (14-INC-01 fixes F1 and F2)

The orchestrator archived this from the reviewer's final report on 2026-11-10. It is condensed.

**Verdict: APPROVE.** Critical 0, major 0, minor 0, nit 2.

## Checks
- **F1, the Dockerfile:**
  - **Placement:** the step sits after the root-only steps (user at `:14-16`, jar at `:20`) and before `USER 10001:10001` (`:30`). Only `USER` and `ENTRYPOINT` follow the `VOLUME`, so no later write to `/tmp` is discarded.
  - **0700 is enough:** every process in every task runs as 10001. No task sets `user`, ECS Exec is off (`ecs/main.tf:163,287`), and there are no sidecars.
  - **All five task definitions mount volume `tmp` at `/tmp`** with `readOnly = false`: api `:114-116,132-137`, worker `:244-246,256-262`, loaders `:349-350,365-367,377-383`.
  - No property redirects `java.io.tmpdir` or the snappy tempdir.
- **F2, `LoaderCommon`:**
  - `case e: LinkageError` comes before `NonFatal` (`LoaderCommon.scala:306-311`). `VirtualMachineError`, `ThreadDeath`, `InterruptedException` and `ControlThrowable` still propagate.
  - Only the class name is printed, and the exit table is unchanged.
  - All three loaders enter through `guarded`, and `finally built.close()` still runs first. There is no thread hand-off on the loader path.
  - The tests (`GraphLoaderMainSpec.scala:213-241`) are meaningful.

## Nits (backlog, build-engineer)
- A local `docker run` without `--rm` creates anonymous volumes. Advise `--rm`.
- The comment states the Fargate copy behaviour as fact. Optionally cite the docs URL from D-15.

## Notes and follow-ups
- **The JVM crash log is lost on the read-only `/app`.** Backlog: `-XX:ErrorFile=/tmp/hs_err_%p.log` (infra-engineer, or build-engineer in `ENTRYPOINT`).
- **Not checked:** whether the HTTP server of the api buffers large bodies to disk. If it does, it now uses the writable `/tmp`.
- **Incident follow-ups F4 and F5** (a smoke probe; an image test decoding a SNAPPY Parquet file with `--read-only --user 10001`) are recommended before the next deploy cycle.
- **The real proof is the S9 rerun:** the run loader exits 0 with no `snappy` or `UnsatisfiedLinkError`, and the image tag matches the plan's commit.
- **Before COMPLETE is accepted, F2 needs `sbt check`** plus the marker freshness check, because a Scala source changed.
